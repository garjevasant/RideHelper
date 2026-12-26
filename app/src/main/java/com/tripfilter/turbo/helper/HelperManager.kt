package com.vasant.cab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Collections
import java.util.LinkedList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object SysSettings {
    const val WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS"

    fun canWrite(context: Context): Boolean = runCatching {
        context.checkSelfPermission(WRITE_SECURE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun get(context: Context, key: String): String? = runCatching {
        Settings.Global.getString(context.contentResolver, key)
    }.getOrNull()

    fun getInt(context: Context, key: String, fallback: Int): Int =
        get(context, key)?.trim()?.toFloatOrNull()?.toInt() ?: fallback

    fun put(context: Context, key: String, value: String): Boolean {
        if (!HelperProto.settingAllowed(key, value)) return false
        if (canWrite(context)) {
            val ok = runCatching { Settings.Global.putString(context.contentResolver, key, value) }.getOrDefault(false)
            if (ok) return true
        }
        return HelperTap.setting(key, value)
    }
}

/** Persistent TCP client to the local shell-privileged TapDaemon. */
object HelperTap {
    @Volatile private var ctx: Context? = null
    @Volatile private var ready = false
    @Volatile private var injectBroken = false
    @Volatile private var reportedInjectBlocked = false
    @Volatile private var touchVerified = false
    @Volatile private var version = 0
    @Volatile private var injectPath = ""
    @Volatile private var lastHeard = 0L
    @Volatile private var pingAt = 0L
    @Volatile private var reply: String? = null
    private var sock: Socket? = null
    private var out: OutputStream? = null
    private val lock = Any()
    private val replyLock = Object()
    private val connectingLock = Any()
    private val tapIo: Handler by lazy {
        Handler(HandlerThread("tf-tap-io", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }.looper)
    }

    fun init(context: Context) {
        if (ctx == null) ctx = context.applicationContext
        Helper.init(context)
    }

    fun available(): Boolean = ready && !injectBroken && injectPath != "none"
    fun fastReady(): Boolean = available()
    fun isConnected(): Boolean = ready
    fun isTouchBlocked(): Boolean = ready && (injectBroken || injectPath == "none")
    fun isTouchVerified(): Boolean = available() && touchVerified
    fun version(): Int = version
    fun injectPath(): String = injectPath
    fun why(): String = when {
        injectBroken || (ready && injectPath == "none") -> "Touch injection blocked by device"
        ready -> "ok"
        else -> Helper.reason()
    }

    fun warm() {
        val app = ctx ?: return
        if (!ready) Helper.kick(app, "tap")
    }

    fun tapStyled(x: Int, y: Int, holdMs: Int, zeroHold: Boolean): Boolean {
        if (!zeroHold) return tap(x, y, holdMs)
        if (ready) TurboForegroundService.clearForTap(x, y)
        return sendLine("H $x $y")
    }

    fun tap(x: Int, y: Int, holdMs: Int): Boolean {
        val clamped = holdMs.coerceIn(10, 200)
        if (ready) TurboForegroundService.clearForTap(x, y)
        return sendLine("T $x $y $clamped")
    }

    private fun sendLine(line: String): Boolean {
        if (!ready) {
            warm()
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            tapIo.post { writeLine(line) }
            return true
        }
        return writeLine(line)
    }

    private fun writeLine(line: String): Boolean {
        if (!ready) {
            warm()
            return false
        }
        synchronized(lock) {
            val stream = out ?: run {
                ready = false
                warm()
                return false
            }
            return try {
                stream.write("$line\n".toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                true
            } catch (t: Throwable) {
                drop("lost: ${t.javaClass.simpleName}")
                warm()
                false
            }
        }
    }

    fun connect(port: Int, token: ByteArray, timeoutMs: Int = 2500): Boolean {
        if (ready) return true
        synchronized(connectingLock) {
            if (ready) return true
            return connectNow(port, token, timeoutMs)
        }
    }

    private fun connectNow(port: Int, token: ByteArray, timeoutMs: Int): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress("127.0.0.1", port), minOf(400, timeoutMs))
            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            val banner = reader.readLine()
            if (banner == null || !banner.startsWith("TF ")) {
                socket.close()
                return false
            }
            val parts = banner.split(" ")
            val outStream = socket.getOutputStream()
            val challenge = parts.getOrNull(2).orEmpty()
            outStream.write("A ${HelperProto.answer(token, challenge)}\n".toByteArray(StandardCharsets.UTF_8))
            outStream.flush()
            val ok = reader.readLine()
            if (ok == null || !ok.startsWith("OK ")) {
                socket.close()
                return false
            }
            val okParts = ok.split(" ")
            socket.soTimeout = 0
            synchronized(lock) {
                sock = socket
                out = outStream
                version = okParts.getOrNull(1)?.toIntOrNull() ?: 0
                injectPath = okParts.getOrNull(3).orEmpty()
                injectBroken = injectPath == "none"
                touchVerified = false
                lastHeard = System.currentTimeMillis()
                pingAt = 0L
                ready = true
            }
            ctx?.let { Helper.syncAnimationsIfWanted(it) }
            Thread({ readLoop(socket, reader) }, "tf-helper-read").apply { isDaemon = true }.start()
            true
        } catch (_: Throwable) {
            runCatching { socket.close() }
            false
        }
    }

    internal fun isTouchInjectionFailureLine(line: String): Boolean {
        return line.startsWith("ERR inject ") ||
            line.startsWith("ERR input tap")
    }

    private fun readLoop(socket: Socket, reader: BufferedReader) {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                lastHeard = System.currentTimeMillis()
                if (line.startsWith("PONG")) continue
                if (line.startsWith("G ") || line.startsWith("Y ") || line.startsWith("BYE")) {
                    synchronized(replyLock) {
                        reply = line
                        replyLock.notifyAll()
                    }
                } else if (line.startsWith("OK touch injected") || line.startsWith("OK fast tap injected")) {
                    touchVerified = true
                    if (injectPath != "none") injectBroken = false
                } else if (isTouchInjectionFailureLine(line)) {
                    injectBroken = true
                    touchVerified = false
                    Log.w("ServiceHelper", "TapDaemon blocked, switching to Accessibility tap: $line")
                    if (!reportedInjectBlocked) {
                        reportedInjectBlocked = true
                        ctx?.let { appCtx ->
                            com.vasant.cab.FirebaseUserRepo.recordDiagnosticEvent(
                                appCtx,
                                "Helper",
                                0.0,
                                "Logic: Real-Touch blocked by OEM (${Build.MANUFACTURER} ${Build.MODEL}) [$line]"
                            )
                        }
                    }
                } else if (line.startsWith("ERR") || line.startsWith("WARN")) {
                    Log.w("ServiceHelper", line)
                }
            }
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            if (sock === socket) drop("closed")
        }
    }

    private fun drop(reason: String) {
        val wasReady = ready
        ready = false
        runCatching { sock?.close() }
        sock = null
        out = null
        if (wasReady) {
            Log.w("ServiceHelper", "Helper connection $reason")
            Helper.lost()
        }
    }

    fun ping() {
        if (!ready) return
        val now = System.currentTimeMillis()
        if (pingAt <= 0L || lastHeard >= pingAt) {
            if (sendLine("P")) pingAt = now
        } else if (now - pingAt > 12_000L) {
            synchronized(lock) { drop("ping timeout") }
        }
    }

    fun setting(key: String, value: String): Boolean {
        if (!ready || !HelperProto.settingAllowed(key, value)) return false
        synchronized(replyLock) {
            reply = null
            if (!sendLine("G $key $value")) return false
            val deadline = System.currentTimeMillis() + 3000L
            while (reply == null && System.currentTimeMillis() < deadline) {
                runCatching { replyLock.wait(200L) }
            }
            return reply == "G 0"
        }
    }

    fun settingSystem(key: String, value: String): Boolean {
        if (!ready || version < 3 || !HelperProto.systemSettingAllowed(key, value)) return false
        synchronized(replyLock) {
            reply = null
            if (!sendLine("Y $key $value")) return false
            val deadline = System.currentTimeMillis() + 3000L
            while (reply == null && System.currentTimeMillis() < deadline) {
                runCatching { replyLock.wait(200L) }
            }
            return reply == "Y 0"
        }
    }

    fun quit() {
        sendLine("Q")
        disconnect()
    }

    fun disconnect() {
        synchronized(lock) {
            ready = false
            runCatching { sock?.close() }
            sock = null
            out = null
        }
    }
}

/** Manages Wireless Debugging pairing, ADB key storage, and TapDaemon startup/recovery. */
object Helper {
    private const val CONNECT_TYPE = "_adb-tls-connect._tcp"
    private const val PAIR_TYPE = "_adb-tls-pairing._tcp"
    private const val KEY_NAME = "service@helper"

    private const val ST_NOT_PAIRED = "notPaired"
    private const val ST_WAITING = "waiting"
    private const val ST_STARTING = "starting"
    private const val ST_RUNNING = "running"
    private const val ST_STOPPED = "stopped"
    private const val ST_UNSUPPORTED = "unsupported"

    @Volatile private var app: Context? = null
    private lateinit var sp: SharedPreferences
    private lateinit var worker: Handler
    private lateinit var main: Handler
    private var nsd: NsdManager? = null
    private var keeper: AdbConnection? = null
    private var keys: AdbKeys? = null

    @Volatile private var state = ST_NOT_PAIRED
    @Volatile private var title = "Not running"
    @Volatile private var detail = ""
    @Volatile var phase = ""
    @Volatile var phaseTitle = ""
    @Volatile var phaseText = ""
    @Volatile private var pairing = false
    @Volatile private var busy = false
    @Volatile private var queued = false
    @Volatile private var pairPort = 0
    @Volatile private var pairHost = "127.0.0.1"
    @Volatile private var pairName = ""
    @Volatile private var connectPort = 0
    @Volatile private var connectHost = "127.0.0.1"
    @Volatile private var lastReconnect = 0L
    @Volatile private var lastStartAt = 0L
    @Volatile private var lastConnectedAtMs = 0L
    @Volatile private var lastLaunchMode = ""
    @Volatile private var nextStartAt = 0L
    @Volatile private var quickAt = 0L
    @Volatile private var fails = 0
    @Volatile private var notTrusted = 0
    @Volatile private var resolving = false
    @Volatile var onStateChanged: (() -> Unit)? = null

    private val discovering = HashMap<String, NsdManager.DiscoveryListener>()
    private val toResolve = LinkedList<Pair<String, NsdServiceInfo>>()
    private val pairTimeout = Runnable {
        if (pairing && phase != "pairing" && phase != ST_STARTING) {
            endPairing("", stopService = true)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        sp = app!!.getSharedPreferences("tf_helper", Context.MODE_PRIVATE)
        if (!sp.getBoolean("migrated_auto_hide_v14", false)) {
            val e = sp.edit().putBoolean("migrated_auto_hide_v14", true)
            if (!sp.getBoolean("user_manual_auto_hide_set", false)) {
                e.putBoolean("auto_disable_dev_after_pair", true)
            }
            e.apply()
        }
        app!!.getSharedPreferences("turbo_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("hide_dev_options", false).apply()
        val ht = HandlerThread("tf-helper").apply { start() }
        worker = Handler(ht.looper)
        main = Handler(Looper.getMainLooper())
        if (Build.VERSION.SDK_INT < 30) {
            setState(ST_UNSUPPORTED, "Needs Android 11+", "Wireless debugging helper requires Android 11 or newer.")
        } else if (!paired()) {
            setState(ST_NOT_PAIRED, "Not paired", "Pair once with Wireless debugging for hardware-level taps on Ola & Uber.")
        } else if (stopped()) {
            setState(ST_STOPPED, "Stopped", "Helper paused by user.")
        } else {
            setState(ST_WAITING, "Not running yet", "Starting helper...")
        }
        watchWifi()
        kick(app!!, "app")
    }

    fun paired(): Boolean = ::sp.isInitialized && sp.getBoolean("paired", false)
    fun isWifiConnectedNow(context: Context): Boolean = wifi()
    fun isDeveloperOptionsEnabled(context: Context): Boolean = SysSettings.getInt(context, "development_settings_enabled", 0) == 1
    fun isUsbDebuggingEnabled(context: Context): Boolean = SysSettings.getInt(context, "adb_enabled", 0) == 1
    fun isWirelessDebuggingEnabled(context: Context): Boolean = SysSettings.getInt(context, "adb_wifi_enabled", 0) == 1
    fun isAdbAuthTimeoutDisabled(context: Context): Boolean =
        SysSettings.get(context, "adb_allowed_connection_time")?.trim() == "0"

    fun ensureAdbAuthTimeoutDisabledAsync(context: Context, onResult: (Boolean) -> Unit) {
        init(context)
        val ctx = app ?: context.applicationContext
        if (isAdbAuthTimeoutDisabled(ctx)) {
            main.post { onResult(true) }
            return
        }
        worker.post {
            var ok = SysSettings.put(ctx, "adb_allowed_connection_time", "0")
            if (!ok && paired() && wifi() && isWirelessDebuggingEnabled(ctx)) {
                runCatching {
                    val ports = findConnectPorts(3500L)
                    if (ports.isNotEmpty()) {
                        openAdb(ports).use { adb ->
                            adb.exec("settings put global adb_allowed_connection_time 0", 5000)
                        }
                        ok = isAdbAuthTimeoutDisabled(ctx)
                    }
                }
            }
            if (ok) {
                sp.edit().putBoolean("noTimeout", true).apply()
            }
            main.post { onResult(ok || isAdbAuthTimeoutDisabled(ctx)) }
        }
    }

    fun tryAutoEnableUsbAndWirelessAsync(context: Context, onResult: () -> Unit) {
        init(context)
        val ctx = app ?: context.applicationContext
        worker.post {
            if (SysSettings.canWrite(ctx) || HelperTap.available()) {
                if (!isUsbDebuggingEnabled(ctx)) SysSettings.put(ctx, "adb_enabled", "1")
                if (!isWirelessDebuggingEnabled(ctx) && wifi()) SysSettings.put(ctx, "adb_wifi_enabled", "1")
                if (!isAdbAuthTimeoutDisabled(ctx)) SysSettings.put(ctx, "adb_allowed_connection_time", "0")
            }
            main.post { onResult() }
        }
    }

    fun stopped(): Boolean = ::sp.isInitialized && sp.getBoolean(ST_STOPPED, false)
    fun shouldHideSetup(): Boolean = HelperTap.available() || (!pairing && (busy || phase == ST_STARTING))
    fun devHideWanted(): Boolean = false
    /** User-controlled app/system animation preference. Defaults ON (0 scale) for instant Ola countdown & fastest UI. */
    fun animDisabledWanted(): Boolean =
        app?.getSharedPreferences("turbo_settings", Context.MODE_PRIVATE)
            ?.getBoolean("disable_animations", true) != false
    fun autoDisableDeveloperOptionsAfterPairing(): Boolean = ::sp.isInitialized && sp.getBoolean("auto_disable_dev_after_pair", true)

    fun canWriteSecureSettings(context: Context): Boolean = SysSettings.canWrite(context)

    fun setDeveloperOptionsEnabled(context: Context, enabled: Boolean): Boolean {
        init(context)
        return SysSettings.put(context, "development_settings_enabled", if (enabled) "1" else "0")
    }

    fun setAutoDisableDeveloperOptionsAfterPairing(
        context: Context,
        enabled: Boolean,
        userInitiated: Boolean = false
    ) {
        init(context)
        val e = sp.edit().putBoolean("auto_disable_dev_after_pair", enabled)
        if (userInitiated) {
            e.putBoolean("user_manual_auto_hide_set", true)
        }
        e.apply()
    }

    fun autoHideDeveloperOptionsNow(context: Context) {
        init(context)
        val ctx = app ?: return
        worker.post {
            if (!pairing && autoDisableDeveloperOptionsAfterPairing() &&
                (SysSettings.canWrite(ctx) || HelperTap.available())
            ) {
                if (SysSettings.getInt(ctx, "development_settings_enabled", 0) == 1) {
                    disableDeveloperOptionsAfterPairing(ctx)
                    main.post { onStateChanged?.invoke() }
                }
            }
        }
    }

    fun setAnimationsDisabled(context: Context, enabled: Boolean): Boolean {
        init(context)
        val settingsSp = context.getSharedPreferences("turbo_settings", Context.MODE_PRIVATE)
        settingsSp.edit().putBoolean("disable_animations", enabled).apply()
        if (!HelperTap.available() && !SysSettings.canWrite(context)) return false
        worker.post { applyAnimations(context, enabled) }
        return true
    }

    fun syncAnimationsIfWanted(context: Context) {
        if (!animDisabledWanted()) return
        if (!HelperTap.available() && !SysSettings.canWrite(context)) return
        worker.post { applyAnimations(context, true) }
    }

    private fun applyAnimations(context: Context, disable: Boolean) {
        val animKeys = arrayOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
        val settingsSp = context.getSharedPreferences("turbo_settings", Context.MODE_PRIVATE)
        if (disable) {
            animKeys.forEach { key ->
                val cur = SysSettings.get(context, key)
                // Capture the user's value only once. Reconnecting the helper must
                // never replace the original value with an already-disabled value.
                if (!settingsSp.contains("saved_$key") && !cur.isNullOrBlank() &&
                    cur.toFloatOrNull()?.let { it >= 0f && it <= 10f } == true
                ) {
                    settingsSp.edit().putString("saved_$key", cur).apply()
                }
                SysSettings.put(context, key, DeviceTuning.fastScaleValueFor(key))
            }
        } else {
            animKeys.forEach { key ->
                // If the user never enabled this option, leave the phone's current
                // animation preference untouched instead of forcing it to 1.0.
                val saved = settingsSp.getString("saved_$key", null)
                val valid = saved?.toFloatOrNull()?.takeIf { it >= 0f && it <= 10f }?.toString()
                if (valid != null) SysSettings.put(context, key, valid)
            }
        }
        main.post { onStateChanged?.invoke() }
    }

    data class OemSecurityAdvice(
        val settingName: String,
        val settingKey: String,
        val isOplus: Boolean,
        val isXiaomi: Boolean,
        val hasToggleSetting: Boolean,
        val blocked: Boolean,
        val show: Boolean
    )

    @Volatile var adbSecurityGrantFailed: Boolean = false
        private set
    @Volatile private var cachedOplusHasMonitor: Boolean? = null

    /**
     * Checks whether this OPPO/Realme/OnePlus device actually exposes a "Disable permission monitoring"
     * toggle in its Settings package or ColorOS properties (newer/some builds do not have it).
     */
    private fun hasOplusPermissionMonitoringSetting(context: Context): Boolean {
        cachedOplusHasMonitor?.let { return it }
        val detected = runCatching {
            val prop = DeviceTuning.sysProp("persist.sys.permission.check")
            if (prop.isNotBlank()) return@runCatching true
            val settingsCtx = context.createPackageContext("com.android.settings", 0)
            val res = settingsCtx.resources
            val keys = arrayOf(
                "disable_permission_monitoring",
                "permission_monitoring",
                "oplus_disable_permission_monitoring",
                "coloros_permission_monitoring",
                "disallow_permission_monitoring",
                "close_permission_monitoring"
            )
            keys.any { k ->
                res.getIdentifier(k, "string", "com.android.settings") != 0 ||
                    res.getIdentifier(k, "bool", "com.android.settings") != 0
            }
        }.getOrDefault(false)
        cachedOplusHasMonitor = detected
        return detected
    }

    fun oemSecurityAdvice(context: Context): OemSecurityAdvice {
        init(context)
        val rom = DeviceTuning.detectRom()
        val isXiaomi = rom == DeviceTuning.ROM_HYPEROS || rom == DeviceTuning.ROM_MIUI
        val isOplus = rom == DeviceTuning.ROM_OPLUS
        val canWrite = SysSettings.canWrite(context)
        if (canWrite) adbSecurityGrantFailed = false

        val touchBlocked = HelperTap.isTouchBlocked()
        val grantBlocked = adbSecurityGrantFailed && !canWrite
        val startFailOem = phase == "startfail" && (isXiaomi || isOplus)
        val hasToggle = isXiaomi || (isOplus && (hasOplusPermissionMonitoringSetting(context) || grantBlocked || touchBlocked))

        val settingName = when {
            isXiaomi -> "USB debugging (Security settings)"
            hasToggle -> "Disable permission monitoring"
            else -> ""
        }
        val settingKey = when {
            isXiaomi -> "adb_input"
            hasToggle -> "disable_permission_monitoring"
            else -> ""
        }

        val blocked = touchBlocked ||
            (hasToggle && (grantBlocked || startFailOem))
        val prepare = hasToggle && !HelperTap.available() && !canWrite
        val show = blocked || prepare
        return OemSecurityAdvice(
            settingName = settingName,
            settingKey = settingKey,
            isOplus = isOplus,
            isXiaomi = isXiaomi,
            hasToggleSetting = hasToggle,
            blocked = blocked,
            show = show
        )
    }

    fun statusSummary(): String = when {
        HelperTap.available() -> "Running (${HelperTap.injectPath().ifBlank { "ready" }})"
        HelperTap.isConnected() -> {
            val ctx = app
            val advice = ctx?.let { runCatching { oemSecurityAdvice(it) }.getOrNull() }
            if (advice != null && advice.hasToggleSetting && advice.settingName.isNotBlank()) {
                "Accessibility fallback active — enable '${advice.settingName}' in Developer options for Real-Touch"
            } else {
                "Accessibility fallback active — tap Restart Helper for Real-Touch"
            }
        }
        pairing || phase in setOf("wrong", "error", "starting") ->
            if (phaseText.isBlank()) phaseTitle.ifBlank { title } else "$phaseTitle — $phaseText"
        phase == "startfail" ->
            if (detail.isNotBlank()) "$title — $detail" else phaseText.ifBlank { title }
        else -> if (detail.isBlank()) title else "$title — $detail"
    }

    fun reason(): String = if (HelperTap.available()) "ok" else statusSummary()

    fun quickReconnect(): Boolean {
        if (!::sp.isInitialized || stopped()) return HelperTap.available()
        if (HelperTap.available()) {
            if (needsUpgrade() && wifi()) app?.let { kick(it, "upgrade") }
            return true
        }
        val now = SystemClock.elapsedRealtime()
        if (now - quickAt < 1500L) return false
        quickAt = now
        val port = sp.getInt("port", 0)
        val tok = HelperProto.unhex(sp.getString("token", ""))
        if (port > 0 && tok != null && tok.size == 32 && HelperTap.connect(port, tok, 200)) {
            markRunning()
            if (needsUpgrade() && wifi()) app?.let { kick(it, "upgrade") }
            return true
        }
        return false
    }

    private fun needsUpgrade(): Boolean =
        HelperTap.available() && HelperTap.version() < HelperProto.VERSION &&
            Build.VERSION.SDK_INT >= 30 && paired() && !stopped() && !pairing

    fun kick(context: Context, reason: String) {
        init(context)
        val upgrade = needsUpgrade() && wifi()
        if (((HelperTap.available() || HelperTap.isConnected()) && !upgrade) || queued || busy) return
        val now = SystemClock.elapsedRealtime()
        if (upgrade || reason in setOf("app", "wifi", "user", "lost", "upgrade") || now - lastReconnect >= 3000L) {
            queued = true
            worker.post {
                queued = false
                ensure(reason)
            }
        }
    }

    fun lost() {
        syncRuntime()
        if (::sp.isInitialized && lastLaunchMode == "detach" &&
            !autoDisableDeveloperOptionsAfterPairing() &&
            SystemClock.elapsedRealtime() - lastConnectedAtMs < 15_000L
        ) {
            sp.edit().putString("launch", "stream").apply()
        }
        app?.let { ctx ->
            worker.postDelayed({
                if (!HelperTap.available() && !HelperTap.isConnected()) kick(ctx, "lost")
            }, 1500L)
        }
    }

    fun start(context: Context) {
        init(context)
        sp.edit().putBoolean(ST_STOPPED, false).apply()
        nextStartAt = 0L
        lastStartAt = 0L
        setState(ST_STARTING, "Starting", "Connecting to Wireless debugging...")
        worker.post { ensure("user") }
    }

    fun stop(context: Context) {
        init(context)
        sp.edit().putBoolean(ST_STOPPED, true).apply()
        worker.post {
            HelperTap.quit()
            closeKeeper()
            setState(ST_STOPPED, "Stopped", "Helper stopped. Accessibility touch remains active as fallback.")
        }
    }

    enum class SettingsScrollTarget {
        NONE, WIRELESS_DEBUGGING, OEM_SECURITY, ACCESSIBILITY_APP, RESTRICTED_SETTINGS, GENERIC_SETTING
    }

    @Volatile private var autoScrolledWireless = false
    @Volatile private var activeScrollTarget = SettingsScrollTarget.NONE
    @Volatile private var activeScrollKeywords: List<String> = emptyList()
    @Volatile private var activeScrollUntilMs = 0L

    fun isPairingActive(): Boolean = pairing

    fun isAwaitingCodeOrWireless(): Boolean =
        pairing && phase in setOf("waiting_wireless", "code", "wrong", "error")

    fun requestSettingsAutoScroll(
        target: SettingsScrollTarget,
        keywords: List<String>,
        durationMs: Long = 18_000L
    ) {
        activeScrollTarget = target
        activeScrollKeywords = keywords.filter { it.isNotBlank() }
        activeScrollUntilMs = SystemClock.uptimeMillis() + durationMs
    }

    fun peekSettingsAutoScroll(): Pair<SettingsScrollTarget, List<String>>? {
        if (activeScrollTarget == SettingsScrollTarget.NONE) return null
        if (SystemClock.uptimeMillis() > activeScrollUntilMs) {
            clearSettingsAutoScroll()
            return null
        }
        return activeScrollTarget to activeScrollKeywords
    }

    fun clearSettingsAutoScroll() {
        activeScrollTarget = SettingsScrollTarget.NONE
        activeScrollKeywords = emptyList()
        activeScrollUntilMs = 0L
    }

    fun isWaitingWirelessWindow(): Boolean =
        (pairing && phase == "waiting_wireless" && !autoScrolledWireless) ||
            peekSettingsAutoScroll() != null

    fun markWirelessScrolled() {
        autoScrolledWireless = true
        if (activeScrollTarget == SettingsScrollTarget.WIRELESS_DEBUGGING) {
            clearSettingsAutoScroll()
        }
    }

    fun beginPairing(context: Context, onPairingStarted: (() -> Unit)? = null): String {
        init(context)
        val ctx = app!!
        if (Build.VERSION.SDK_INT < 30) return "Pairing requires Android 11 or newer."
        if (!wifi()) return "Connect to Wi-Fi first (Wireless debugging requires Wi-Fi for pairing/start)."
        if (SysSettings.getInt(ctx, "development_settings_enabled", 0) != 1) {
            if (!SysSettings.canWrite(ctx)) {
                return "Turn on Developer options first (Settings → About phone → tap Build number 7 times), then tap Pair again."
            }
            SysSettings.put(ctx, "development_settings_enabled", "1")
        }
        pairing = true
        pairPort = 0
        autoScrolledWireless = false
        HelperService.resetCodePrompt()
        sp.edit().putBoolean(ST_STOPPED, false).apply()
        // Keep setup quiet while the user enables Wireless debugging. Android publishes
        // the pairing mDNS service only after the pairing-code screen is opened.
        setPhase("waiting_wireless", "Wireless debugging setup", "Turn Wireless debugging on, then tap Pair device with pairing code.")
        HelperService.start(ctx)
        startDiscovery(PAIR_TYPE)
        startDiscovery(CONNECT_TYPE)
        worker.post { runCatching { keys() } }
        worker.removeCallbacks(pairTimeout)
        worker.postDelayed(pairTimeout, 600_000L)
        onPairingStarted?.invoke()
        openWirelessDebugging(context)
        return ""
    }

    fun submitCode(context: Context, rawCode: String): String {
        init(context)
        val parsed = HelperProto.parseCode(rawCode) ?: run {
            if (pairing) setPhase("wrong", "Invalid code", "Enter the 6-digit Wi-Fi pairing code (optionally followed by port).")
            return "Enter the 6-digit Wi-Fi pairing code."
        }
        if (phase == "pairing" || phase == ST_STARTING) return "Pairing is already in progress."
        if (!pairing) {
            pairing = true
            HelperService.start(app!!)
            startDiscovery(PAIR_TYPE)
            startDiscovery(CONNECT_TYPE)
            worker.removeCallbacks(pairTimeout)
            worker.postDelayed(pairTimeout, 600_000L)
        }
        setPhase("pairing", "Pairing...", "Pairing with Wireless debugging...")
        worker.post { doPair(parsed[0], parsed[1].toIntOrNull() ?: 0) }
        return ""
    }

    fun cancelPairing(context: Context) {
        init(context)
        endPairing("", stopService = true)
    }

    fun wirelessIntent(): Intent = Intent("android.settings.APPLICATION_DEVELOPMENT_SETTINGS").apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val b = Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") }
        putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        putExtra(":settings:show_fragment_args", b)
    }

    fun openWirelessDebugging(context: Context) {
        requestSettingsAutoScroll(
            SettingsScrollTarget.WIRELESS_DEBUGGING,
            listOf("Wireless debugging", "वायरलेस डिबगिंग", "वायरलेस डीबगिंग")
        )
        val needsNewTask = context !is android.app.Activity
        val isSamsung = Build.MANUFACTURER.orEmpty().lowercase(java.util.Locale.ROOT).contains("samsung")
        val candidates = ArrayList<Intent>(4)
        if (!isSamsung) {
            candidates.add(wirelessIntent())
        }
        candidates.add(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        candidates.add(
            Intent().setComponent(
                android.content.ComponentName(
                    "com.android.settings",
                    "com.android.settings.Settings\$DevelopmentSettingsDashboardActivity"
                )
            )
        )
        if (isSamsung) {
            candidates.add(wirelessIntent())
        }
        candidates.add(Intent(Settings.ACTION_SETTINGS))
        for (intent in candidates) {
            if (needsNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = context.packageManager.resolveActivity(intent, 0)
            if (resolved != null && runCatching { context.startActivity(intent) }.isSuccess) {
                return
            }
        }
    }

    private fun setState(newState: String, newTitle: String, newDetail: String) {
        if (state == newState && title == newTitle && detail == newDetail) return
        state = newState
        title = newTitle
        detail = newDetail
        syncRuntime()
    }

    private fun enableAccessibilityAndListeners(context: Context) {
        if (!SysSettings.canWrite(context)) return
        val cr = context.contentResolver
        if (!TurboForegroundService.isPausedForUpi()) {
            val accComponent = "${context.packageName}/com.core.helper.UiAssistService"
            val existingAcc = runCatching {
                Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            val accParts = existingAcc.split(':').filter { it.isNotBlank() }
            if (accParts.none { it.equals(accComponent, ignoreCase = true) }) {
                val updatedAcc = (accParts + accComponent).joinToString(":")
                runCatching {
                    Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updatedAcc)
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
            }
        }
        val listenerComponent = "${context.packageName}/com.core.helper.NoticeBridgeService"
        val existingListeners = runCatching {
            Settings.Secure.getString(cr, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val listenerParts = existingListeners.split(':').filter { it.isNotBlank() }
        if (listenerParts.none { it.equals(listenerComponent, ignoreCase = true) }) {
            val updatedListeners = (listenerParts + listenerComponent).joinToString(":")
            runCatching {
                Settings.Secure.putString(cr, "enabled_notification_listeners", updatedListeners)
            }
        }
    }

    private fun markRunning() {
        fails = 0
        notTrusted = 0
        setState(ST_RUNNING, "Running", "Real touches ready (${HelperTap.injectPath()})")
        app?.let { ctx ->
            if (!pairing && phase in setOf(ST_STARTING, "pairing", "done", "startfail")) {
                phase = ""
                phaseTitle = ""
                phaseText = ""
                HelperService.stop(ctx)
            }
            worker.post {
                runCatching { enableAccessibilityAndListeners(ctx) }
                if (animDisabledWanted()) {
                    applyAnimations(ctx, true)
                }
                if (!pairing && autoDisableDeveloperOptionsAfterPairing() &&
                    SysSettings.getInt(ctx, "development_settings_enabled", 0) == 1
                ) {
                    if (disableDeveloperOptionsAfterPairing(ctx)) {
                        main.post { onStateChanged?.invoke() }
                    }
                }
            }
        }
    }

    private fun syncRuntime() {
        val running = HelperTap.available()
        TurboRuntime.helperRunning = running
        TurboRuntime.helperStatus = statusSummary()
        main.post { onStateChanged?.invoke() }
    }

    private fun setPhase(p: String, t: String, txt: String) {
        val prev = phase
        phase = p
        phaseTitle = t
        phaseText = txt
        app?.let { HelperService.refresh(it) }
        main.post {
            onStateChanged?.invoke()
            if (p != prev && p in setOf("done", "wrong", "error", "startfail")) {
                app?.let { ctx ->
                    val toastText = if (txt.isBlank()) t else "$t: $txt"
                    android.widget.Toast.makeText(ctx, toastText, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun ensure(reason: String) {
        if (HelperTap.available()) {
            if (state != ST_RUNNING) markRunning()
            if (!needsUpgrade() || !wifi()) return
        } else {
            lastReconnect = SystemClock.elapsedRealtime()
            if (reconnect() && (!needsUpgrade() || !wifi())) return
        }
        if (Build.VERSION.SDK_INT < 30 || !paired() || stopped() || pairing) return
        val now = SystemClock.elapsedRealtime()
        val urgent = reason in setOf("app", "wifi", "user", "upgrade")
        if (urgent || now >= nextStartAt) {
            if (!urgent || now - lastStartAt >= 6000L || reason == "user") {
                val ok = startNow(reason == "user")
                nextStartAt = SystemClock.elapsedRealtime() + if (ok) 8_000L else minOf(120_000L, maxOf(1, fails) * 20_000L)
            }
        }
    }

    private fun reconnect(): Boolean {
        val port = sp.getInt("port", 0)
        val tok = HelperProto.unhex(sp.getString("token", ""))
        if (port <= 0 || tok == null || tok.size != 32 || !HelperTap.connect(port, tok)) return false
        markRunning()
        return true
    }

    private fun startNow(asked: Boolean): Boolean {
        val ctx = app ?: return false
        busy = true
        lastStartAt = SystemClock.elapsedRealtime()
        var temporarilyEnabledDev = false
        try {
            if (!wifi()) {
                fails++
                setState(ST_WAITING, "Waiting for Wi-Fi", "Connect to Wi-Fi briefly so Wireless debugging can start the helper.")
                return false
            }
            if (SysSettings.getInt(ctx, "development_settings_enabled", 0) != 1) {
                if (SysSettings.canWrite(ctx)) {
                    SysSettings.put(ctx, "development_settings_enabled", "1")
                    Thread.sleep(500L)
                }
                if (SysSettings.getInt(ctx, "development_settings_enabled", 0) != 1) {
                    val detailMsg = if (paired()) {
                        "Tap 'Developer options' above to turn it ON, then tap Start helper."
                    } else {
                        "Open About phone and tap Build number 7 times. RideHelper will not change this setting."
                    }
                    setState(ST_WAITING, "Developer options off", detailMsg)
                    return false
                }
                temporarilyEnabledDev = true
            }
            setState(ST_STARTING, "Starting", "Enabling Wireless debugging...")
            if (SysSettings.canWrite(ctx)) {
                if (SysSettings.getInt(ctx, "adb_wifi_enabled", 0) != 1) {
                    SysSettings.put(ctx, "adb_wifi_enabled", "1")
                    val deadline = SystemClock.elapsedRealtime() + 45_000L
                    while (SystemClock.elapsedRealtime() < deadline) {
                        Thread.sleep(400L)
                        if (SysSettings.getInt(ctx, "adb_wifi_enabled", 0) == 1 &&
                            SystemClock.elapsedRealtime() - lastStartAt > 1200L) break
                    }
                    if (SysSettings.getInt(ctx, "adb_wifi_enabled", 0) != 1) {
                        fails++
                        setState(ST_WAITING, "Wireless debugging off", "Allow Wireless debugging on this Wi-Fi and tap Start helper.")
                        return false
                    }
                }
            } else if (SysSettings.getInt(ctx, "adb_wifi_enabled", 0) != 1) {
                fails++
                setState(ST_WAITING, "Turn on Wireless debugging", "Developer options → Wireless debugging → On, then tap Start helper.")
                return false
            }

            val ports = findConnectPorts(if (asked) 9000L else 7000L)
            if (ports.isEmpty()) {
                fails++
                setState(ST_WAITING, "Wireless debugging not found", "Toggle Wireless debugging off/on and tap Start helper.")
                return false
            }
            val conn = openAdb(ports)
            conn.use { adb ->
                notTrusted = 0
                applySelfPermissionsViaAdb(ctx, adb)
                if (SysSettings.get(ctx, "adb_allowed_connection_time")?.trim() != "0" || !sp.getBoolean("noTimeout", false)) {
                    runCatching {
                        adb.exec("settings put global adb_allowed_connection_time 0", 6000)
                        sp.edit().putBoolean("noTimeout", true).apply()
                    }
                }
                if (HelperTap.available()) HelperTap.disconnect()
                val port = helperPort()
                val tok = token()
                val apk = apkPath(ctx)
                val cls = TapDaemon::class.java.name
                val uid = Process.myUid()
                val mfg = android.os.Build.MANUFACTURER.lowercase(java.util.Locale.ROOT)
                val isAggressiveOem = mfg.contains("oppo") || mfg.contains("realme") || mfg.contains("oneplus") ||
                    mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco")
                val savedLaunch = sp.getString("launch", "").orEmpty()
                val preferStream = !autoDisableDeveloperOptionsAfterPairing() &&
                    (savedLaunch == "stream" || (savedLaunch.isEmpty() && isAggressiveOem))
                var started = false
                for (attempt in 0..1) {
                    if (started) break
                    val useStream = (attempt == 0) == preferStream
                    started = if (useStream) {
                        launchStream(ports, apk, cls, port, uid, tok)
                    } else {
                        launchDetached(adb, apk, cls, port, uid, tok)
                    }
                    if (started) {
                        lastConnectedAtMs = SystemClock.elapsedRealtime()
                        lastLaunchMode = if (useStream) "stream" else "detach"
                        sp.edit().putString("launch", lastLaunchMode).apply()
                    }
                }
                if (!started) {
                    fails++
                    setState(ST_WAITING, "Helper did not start", "Enable 'USB debugging (Security settings)' on Xiaomi/POCO or retry.")
                    return false
                }
            }
            markRunning()
            keepAlive(ctx)
            if (autoDisableDeveloperOptionsAfterPairing() || temporarilyEnabledDev) {
                if (disableDeveloperOptionsAfterPairing(ctx)) {
                    setState(ST_RUNNING, "Running", "Helper started; Developer options hidden.")
                }
            }
            return true
        } catch (e: AdbConnection.NotTrusted) {
            notTrusted++
            if (notTrusted >= 2) {
                sp.edit().putBoolean("paired", false).apply()
                setState(ST_NOT_PAIRED, "Pair again", "Phone removed pairing key; pair Wireless debugging again.")
            } else {
                fails++
                setState(ST_WAITING, "Key not trusted", "Retrying Wireless debugging...")
            }
            return false
        } catch (e: Exception) {
            fails++
            setState(ST_WAITING, "Could not start", friendly(e))
            return false
        } finally {
            if (temporarilyEnabledDev && !HelperTap.available() && autoDisableDeveloperOptionsAfterPairing()) {
                runCatching { SysSettings.put(ctx, "development_settings_enabled", "0") }
            }
            busy = false
        }
    }

    private fun applySelfPermissionsViaAdb(ctx: Context, adb: AdbConnection) {
        val pkg = ctx.packageName
        var grantOut = ""
        if (!SysSettings.canWrite(ctx)) {
            grantOut = runCatching { adb.exec("pm grant $pkg ${SysSettings.WRITE_SECURE} 2>&1", 10_000) }.getOrDefault("")
        }
        val canWriteNow = SysSettings.canWrite(ctx)
        adbSecurityGrantFailed = !canWriteNow && (
            grantOut.contains("SecurityException", ignoreCase = true) ||
                grantOut.contains("Neither user", ignoreCase = true) ||
                grantOut.contains("not allowed", ignoreCase = true) ||
                grantOut.contains("GRANT_RUNTIME_PERMISSIONS", ignoreCase = true) ||
                grantOut.contains("permission monitoring", ignoreCase = true)
            )
        val accComponent = "$pkg/com.core.helper.UiAssistService"
        val notifComponent = "$pkg/com.core.helper.NoticeBridgeService"
        val grantCmd = buildString {
            if (Build.VERSION.SDK_INT >= 33) {
                append("pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1; ")
                append("pm grant $pkg android.permission.NEARBY_WIFI_DEVICES >/dev/null 2>&1; ")
            }
            append("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1; ")
            append("appops set $pkg GET_USAGE_STATS allow >/dev/null 2>&1; ")
            append("appops set $pkg WRITE_SETTINGS allow >/dev/null 2>&1; ")
            append("appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
            append("appops set $pkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
            append("appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
            append("appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
            append("appops set $pkg START_FOREGROUND allow >/dev/null 2>&1; ")
            append("appops set $pkg WAKE_LOCK allow >/dev/null 2>&1; ")
            append("cmd notification allow_listener $notifComponent >/dev/null 2>&1; ")
            append("cmd deviceidle whitelist +$pkg >/dev/null 2>&1; ")
            append("dumpsys deviceidle whitelist +$pkg +com.ubercab.driver +com.olacabs.oladriver +com.rapido.rider +in.mobility.bharattaxidriver >/dev/null 2>&1")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                append("; settings put global settings_enable_monitor_phantom_procs false >/dev/null 2>&1; ")
                append("/system/bin/device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1; ")
                append("/system/bin/device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1")
            }
        }
        runCatching { adb.exec(grantCmd, 10_000) }
        if (!TurboForegroundService.isPausedForUpi()) {
            val curAcc = runCatching { adb.exec("settings get secure enabled_accessibility_services", 4_000).trim() }.getOrDefault("")
            val parts = curAcc.split(':').filter { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            if (parts.none { it.equals(accComponent, ignoreCase = true) }) {
                val updated = (parts + accComponent).joinToString(":")
                runCatching {
                    adb.exec("settings put secure enabled_accessibility_services '$updated'; settings put secure accessibility_enabled 1", 5_000)
                }
            } else {
                runCatching { adb.exec("settings put secure accessibility_enabled 1", 4_000) }
            }
        }
        runCatching { enableAccessibilityAndListeners(ctx) }
        AccessibilityAlertManager.markBatteryAcknowledged(ctx)
        if (AccessibilityAlertManager.firstMissingMandatory(ctx) == null) {
            AccessibilityAlertManager.dismiss(ctx)
        }
        main.post { onStateChanged?.invoke() }
    }

    private fun launchDetached(adb: AdbConnection, apk: String, cls: String, port: Int, uid: Int, tok: ByteArray): Boolean {
        closeKeeper()
        val cmd = HelperProto.startCommand(apk, cls, port, uid, HelperProto.hex(tok)) ?: return false
        val reply = runCatching { adb.exec(cmd, 15_000).trim() }.getOrDefault("")
        val tries = if (reply.contains(" gone:")) 3 else 28
        for (i in 0 until tries) {
            Thread.sleep(200L)
            if (HelperTap.connect(port, tok)) return true
        }
        return false
    }

    private fun launchStream(ports: IntArray, apk: String, cls: String, port: Int, uid: Int, tok: ByteArray): Boolean {
        closeKeeper()
        val cmd = HelperProto.foregroundCommand(apk, cls, port, uid, HelperProto.hex(tok)) ?: return false
        return try {
            val conn = openAdb(ports)
            conn.stream(cmd, object : AdbConnection.Lines {
                override fun line(line: String) {
                    if (!line.startsWith("TF_FG_START")) Log.i("TripFilterHelper", line)
                }
                override fun closed(reason: String) {
                    synchronized(Helper::class.java) {
                        if (keeper === conn) keeper = null
                    }
                    conn.close()
                }
            })
            synchronized(Helper::class.java) { keeper = conn }
            for (i in 0 until 40) {
                Thread.sleep(200L)
                if (HelperTap.connect(port, tok)) return true
                synchronized(Helper::class.java) {
                    if (keeper !== conn && i > 3) return false
                }
            }
            closeKeeper()
            false
        } catch (_: Exception) {
            closeKeeper()
            false
        }
    }

    private fun closeKeeper() {
        val conn = synchronized(Helper::class.java) {
            val c = keeper
            keeper = null
            c
        }
        conn?.close()
    }

    private fun keepAlive(ctx: Context) {
        if (SysSettings.canWrite(ctx) && SysSettings.getInt(ctx, "adb_enabled", 0) != 1) {
            SysSettings.put(ctx, "adb_enabled", "1")
        }
    }

    private fun doPair(code: String, explicitPort: Int) {
        val ctx = app ?: return
        try {
            val k = keys()
            val port = if (explicitPort > 0) explicitPort else waitPort(isPair = true, timeoutMs = 20_000L)
            if (port <= 0) {
                Log.w("RideHelper", "Pairing window not found via mDNS; pairHost=$pairHost")
                setPhase("error", "Pairing window not found", "Keep 'Pair device with pairing code' open and enter code in Notification, or enter 'CODE PORT' / 'PORT CODE'.")
                return
            }
            Log.i("RideHelper", "Pairing on port $port (explicit=$explicitPort, pairHost=$pairHost)")
            setPhase("pairing", "Pairing...", "Connecting on port $port...")
            val stepLog = AdbPairing.Log { msg -> Log.i("RideHelper", "AdbPairing: $msg") }
            try {
                AdbPairing.pair("127.0.0.1", port, code, k, KEY_NAME, stepLog)
            } catch (ce: Exception) {
                val h = pairHost
                if ((ce is ConnectException || ce is SocketTimeoutException) && h != "127.0.0.1") {
                    Log.w("RideHelper", "127.0.0.1:$port failed (${ce.javaClass.simpleName}), trying $h:$port")
                    AdbPairing.pair(h, port, code, k, KEY_NAME, stepLog)
                } else {
                    throw ce
                }
            }
            sp.edit().putBoolean("paired", true).putBoolean(ST_STOPPED, false).apply()
            Log.i("RideHelper", "Pairing succeeded on port $port")
            setPhase(ST_STARTING, "Paired ✓ Starting helper...", "Starting real-touch helper...")
            nextStartAt = 0L
            var started = false
            for (i in 0..2) {
                if (i > 0) Thread.sleep(if (i == 1) 1800L else 2500L)
                started = startNow(i > 0)
                if (started) break
            }
            if (started) {
                val autoOffEnabled = autoDisableDeveloperOptionsAfterPairing()
                val developerOptionsOff = autoOffEnabled && disableDeveloperOptionsAfterPairing(ctx)
                when {
                    developerOptionsOff -> setState(ST_RUNNING, "Running", "Helper started; Developer options turned off after pairing.")
                    autoOffEnabled -> setState(ST_RUNNING, "Running", "Helper started, but Android did not turn Developer options off. You can turn it off manually in Settings.")
                }
                setPhase("done", "Connected & Ready", "Wireless debugging connected. RideHelper is ready.")
                endPairing("done", stopService = false)
                HelperService.finish(ctx, 2_500L)
                main.post {
                    runCatching {
                        ctx.startActivity(
                            Intent(ctx, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                .putExtra("open_tab", R.id.nav_home)
                        )
                    }
                }
            } else {
                Log.w("RideHelper", "Paired ok, helper not started yet: ${statusSummary()}")
                setPhase("startfail", "Paired ✓ Helper not started", statusSummary())
                endPairing("startfail", stopService = false)
                nextStartAt = SystemClock.elapsedRealtime() + 5000L
                HelperService.finish(ctx, 20_000L)
            }
        } catch (wc: AdbPairing.WrongCode) {
            Log.w("RideHelper", "Pairing WrongCode: ${wc.message}")
            pairPort = 0
            setPhase("wrong", "Wrong code", "Open 'Pair device with pairing code' again and enter the new 6 digits.")
        } catch (e: Throwable) {
            Log.e("RideHelper", "Pairing failed", e)
            setPhase("error", "Pairing failed", (e as? Exception)?.let { friendly(it) } ?: "Unexpected error while starting helper.")
        }
    }

    private fun endPairing(resultPhase: String, stopService: Boolean) {
        pairing = false
        worker.removeCallbacks(pairTimeout)
        stopDiscovery(PAIR_TYPE)
        stopDiscovery(CONNECT_TYPE)
        if (stopService) {
            setPhase("", "", "")
            app?.let { HelperService.stop(it) }
        } else if (resultPhase.isNotEmpty()) {
            phase = resultPhase
        }
    }

    private fun disableDeveloperOptionsAfterPairing(ctx: Context): Boolean {
        val wasRunning = HelperTap.available()
        val hidden = runCatching {
            if (SysSettings.getInt(ctx, "development_settings_enabled", 0) == 0) return@runCatching true
            if (SysSettings.put(ctx, "development_settings_enabled", "0")) {
                Thread.sleep(250L)
                if (SysSettings.getInt(ctx, "development_settings_enabled", 1) == 0) return@runCatching true
            }
            val ports = findConnectPorts(4_000L)
            if (ports.isNotEmpty()) {
                runCatching {
                    openAdb(ports).use { adb ->
                        adb.exec("settings put global development_settings_enabled 0", 6_000)
                    }
                }
                Thread.sleep(300L)
            }
            SysSettings.getInt(ctx, "development_settings_enabled", 1) == 0
        }.onFailure { Log.w("RideHelper", "Could not turn Developer options off after pairing", it) }
            .getOrDefault(false)
        if (hidden && wasRunning) {
            checkAfterHide(ctx)
        }
        return hidden
    }

    private fun checkAfterHide(ctx: Context) {
        worker.postDelayed({
            if (!HelperTap.available() && !reconnect() && !stopped()) {
                Log.w("RideHelper", "Phone stopped helper after hiding Developer options; turning Auto-hide off and restarting")
                SysSettings.put(ctx, "development_settings_enabled", "1")
                setAutoDisableDeveloperOptionsAfterPairing(ctx, false, userInitiated = false)
                setState(ST_STARTING, "Restarting helper", "This phone stops the helper when Developer options are hidden, so Auto-hide was turned off.")
                nextStartAt = 0L
                kick(ctx, "user")
            }
        }, 3500L)
    }

    private fun startDiscovery(type: String) {
        main.post {
            if (discovering.containsKey(type)) return@post
            runCatching {
                if (nsd == null) nsd = app?.getSystemService(Context.NSD_SERVICE) as? NsdManager
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        Log.w("RideHelper", "NSD discovery failed type=$serviceType err=$errorCode")
                        main.post { discovering.remove(type) }
                    }
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onDiscoveryStarted(serviceType: String) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        main.post {
                            toResolve.add(type to serviceInfo)
                            resolveNext()
                        }
                    }
                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                        if (type == PAIR_TYPE && (serviceInfo.serviceName == pairName || pairName.isEmpty())) {
                            pairPort = 0
                            if (pairing && phase == "code") {
                                setPhase("waiting_wireless", "Wireless debugging setup", "Turn Wireless debugging on, then tap Pair device with pairing code.")
                            } else {
                                HelperService.resetCodePrompt()
                            }
                        }
                    }
                }
                discovering[type] = listener
                nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure {
                discovering.remove(type)
            }
        }
    }

    private fun stopDiscovery(type: String) {
        main.post {
            val l = discovering.remove(type) ?: return@post
            runCatching { nsd?.stopServiceDiscovery(l) }
        }
    }

    private fun resolveNext() {
        if (resolving || toResolve.isEmpty()) return
        val item = toResolve.poll() ?: return
        resolving = true
        try {
            @Suppress("DEPRECATION")
            nsd?.resolveService(item.second, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w("RideHelper", "NSD resolve failed type=${item.first} err=$errorCode")
                    main.post {
                        resolving = false
                        if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                            main.postDelayed({
                                toResolve.add(item)
                                resolveNext()
                            }, 250L)
                        }
                        resolveNext()
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        onResolved(item.first, serviceInfo)
                        resolveNext()
                    }
                }
            })
        } catch (_: Throwable) {
            resolving = false
        }
    }

    private fun onResolved(type: String, info: NsdServiceInfo) {
        val host = info.host ?: return
        if (!isLocal(host)) {
            Log.w("RideHelper", "Ignoring non-local NSD host=${host.hostAddress} type=$type port=${info.port}")
            return
        }
        val addr = host.hostAddress ?: "127.0.0.1"
        Log.i("RideHelper", "NSD resolved type=$type host=$addr port=${info.port}")
        if (type == PAIR_TYPE) {
            pairPort = info.port
            pairHost = addr
            pairName = info.serviceName.orEmpty()
            if (pairing && phase in setOf("waiting_wireless", "search", "code", "wrong", "error")) {
                HelperService.resetCodePrompt()
                HelperService.start(app!!)
                setPhase("code", "Enter pairing code", "Type the 6-digit Wi-Fi pairing code shown on screen.")
            }
        } else {
            connectPort = info.port
            connectHost = addr
        }
    }

    private fun isLocal(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress) return true
        return runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces()).any { iface ->
                Collections.list(iface.inetAddresses).any { it == addr }
            }
        }.getOrDefault(false)
    }

    private fun waitPort(isPair: Boolean, timeoutMs: Long): Int {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val p = if (isPair) pairPort else connectPort
            if (p > 0) return p
            Thread.sleep(100L)
        }
        return if (isPair) pairPort else connectPort
    }

    private fun findConnectPorts(timeoutMs: Long): IntArray {
        connectPort = 0
        stopDiscovery(CONNECT_TYPE)
        Thread.sleep(150L)
        startDiscovery(CONNECT_TYPE)
        val mdnsPort = waitPort(isPair = false, timeoutMs = timeoutMs)
        if (!pairing) stopDiscovery(CONNECT_TYPE)
        val found = ArrayList<Int>()
        if (mdnsPort > 0) found.add(mdnsPort)
        val prop = propPort()
        if (prop > 0 && prop !in found) found.add(prop)
        if (found.isEmpty()) {
            val scanned = scanLocal()
            if (scanned > 0) found.add(scanned)
        }
        return found.toIntArray()
    }

    private fun propPort(): Int = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", "service.adb.tls.port"))
        val line = BufferedReader(InputStreamReader(p.inputStream)).readLine()
        p.waitFor()
        val num = line?.trim()?.toIntOrNull() ?: 0
        if (num in 1..65535) num else 0
    }.getOrDefault(0)

    private fun scanLocal(): Int {
        val candidates = Collections.synchronizedList(ArrayList<Int>())
        val skip = sp.getInt("port", 0)
        val pool = Executors.newFixedThreadPool(24)
        for (base in 30000..65535 step 512) {
            pool.execute {
                for (p in base until minOf(base + 512, 65536)) {
                    if (p == skip) continue
                    val s = Socket()
                    try {
                        s.connect(InetSocketAddress("127.0.0.1", p), 120)
                        candidates.add(p)
                    } catch (_: Exception) {
                    } finally {
                        runCatching { s.close() }
                    }
                }
            }
        }
        pool.shutdown()
        runCatching { pool.awaitTermination(25L, TimeUnit.SECONDS) }
        val copy = synchronized(candidates) { candidates.toList() }
        return copy.firstOrNull { AdbConnection.looksLikeAdb("127.0.0.1", it, 700) } ?: 0
    }

    private fun openAdb(ports: IntArray): AdbConnection {
        val k = keys()
        var lastEx: Exception? = null
        val hosts = if (connectHost == "127.0.0.1") arrayOf("127.0.0.1") else arrayOf("127.0.0.1", connectHost)
        for (attempt in 0..1) {
            if (attempt > 0) runCatching { Thread.sleep(500L) }
            for (p in ports) {
                for (h in hosts) {
                    try {
                        return AdbConnection.open(h, p, k, 8000)
                    } catch (nt: AdbConnection.NotTrusted) {
                        throw nt
                    } catch (e: Exception) {
                        lastEx = e
                    }
                }
            }
        }
        // Fallback: mDNS or prop port can be stale right after pairing; scan localhost for live adbd TLS port.
        val scanned = scanLocal()
        if (scanned > 0 && scanned !in ports) {
            try {
                return AdbConnection.open("127.0.0.1", scanned, k, 8000)
            } catch (nt: AdbConnection.NotTrusted) {
                throw nt
            } catch (e: Exception) {
                lastEx = e
            }
        }
        throw lastEx ?: IllegalStateException("no ADB port")
    }

    fun wifi(): Boolean {
        val cm = app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return runCatching {
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)
    }

    private fun watchWifi() {
        val cm = app?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (!HelperTap.available() || needsUpgrade()) {
                            worker.postDelayed({
                                nextStartAt = 0L
                                app?.let { kick(it, "wifi") }
                            }, 2500L)
                        }
                    }
                }
            )
        }
    }

    @Synchronized
    private fun keys(): AdbKeys {
        keys?.let { return it }
        val dir = app!!.filesDir
        val privFile = File(dir, "tf_adbkey.pk8")
        val certFile = File(dir, "tf_adbkey.der")
        if (privFile.exists()) {
            runCatching {
                val loaded = AdbKeys.load(privFile.readBytes(), if (certFile.exists()) certFile.readBytes() else null)
                keys = loaded
                return loaded
            }
        }
        val gen = AdbKeys.generate()
        privFile.writeBytes(gen.pkcs8())
        certFile.writeBytes(gen.certDer)
        keys = gen
        return gen
    }

    private fun token(): ByteArray {
        val saved = HelperProto.unhex(sp.getString("token", ""))
        if (saved != null && saved.size == 32) return saved
        val fresh = HelperProto.random(32)
        sp.edit().putString("token", HelperProto.hex(fresh)).apply()
        return fresh
    }

    private fun helperPort(): Int {
        val saved = sp.getInt("port", 0)
        if (saved in HelperProto.PORT_MIN..HelperProto.PORT_MAX) return saved
        val port = HelperProto.PORT_MIN + SecureRandom().nextInt(HelperProto.PORT_MAX - HelperProto.PORT_MIN)
        sp.edit().putInt("port", port).apply()
        return port
    }

    private fun apkPath(ctx: Context): String = runCatching { ctx.applicationInfo.sourceDir }.getOrElse { ctx.packageCodePath }

    private fun friendly(e: Exception): String = when (e) {
        is ConnectException -> "Wireless debugging did not respond; verify it is turned on."
        is SocketTimeoutException -> "Wireless debugging timed out."
        else -> (e.message ?: e.javaClass.simpleName).take(140)
    }
}

/** Foreground notification & RemoteInput code-entry box during Wireless Debugging pairing. */
open class HelperService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        val notif = buildStatus(this)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTE_ID, notif)
            }
        }.isSuccess || runCatching {
            @Suppress("DEPRECATION")
            startForeground(NOTE_ID, notif)
        }.isSuccess
        if (!started) {
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        val keep = Helper.phase == "startfail"
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(if (keep) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(!keep)
        }
        val mgr = nm(this)
        if (!keep) {
            mgr.cancel(NOTE_ID)
            mgr.cancel(CODE_NOTE_ID)
        }
        updateCodeBox(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "tf_helper_status"
        // Version the channel so Android applies the requested sound for existing installs too.
        private const val CODE_CHANNEL = "tf_pair_code_v3"
        private const val NOTE_ID = 4711
        private const val CODE_NOTE_ID = 4712
        const val ACTION_CODE = "com.vasant.cab.HELPER_CODE"
        const val ACTION_CANCEL = "com.vasant.cab.HELPER_CANCEL"
        @Volatile private var running = false
        @Volatile private var channelsReady = false
        @Volatile private var codeShownFor = ""
        private val main = Handler(Looper.getMainLooper())

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, com.core.helper.SyncHelperService::class.java)) }
                .onFailure { nm(context).notify(NOTE_ID, buildStatus(context)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, com.core.helper.SyncHelperService::class.java)) }
            nm(context).cancel(NOTE_ID)
            updateCodeBox(context)
        }

        fun refresh(context: Context) {
            if ((running || Helper.phase.isNotEmpty()) && Helper.phase != "waiting_wireless") {
                nm(context).notify(NOTE_ID, buildStatus(context))
            }
            updateCodeBox(context)
        }

        fun finish(context: Context, delayMs: Long) {
            val finishedPhase = Helper.phase
            main.post {
                runCatching { context.stopService(Intent(context, com.core.helper.SyncHelperService::class.java)) }
                val mgr = nm(context)
                if (finishedPhase == "done") {
                    // Remove both foreground and pairing notifications cleanly once connected so nothing stays stuck
                    codeShownFor = ""
                    mgr.cancel(CODE_NOTE_ID)
                    mgr.cancel(NOTE_ID)
                } else {
                    mgr.notify(NOTE_ID, buildStatus(context))
                    updateCodeBox(context)
                }
            }
            main.postDelayed({
                if (!running && Helper.phase == finishedPhase) {
                    nm(context).cancel(NOTE_ID)
                    nm(context).cancel(CODE_NOTE_ID)
                }
            }, if (finishedPhase == "done") minOf(delayMs, 500L) else delayMs)
        }

        private fun loc(context: Context): Context = com.vasant.cab.LocaleHelper.wrapContext(context)

        private fun nm(context: Context): NotificationManager {
            val mgr = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                val l = loc(context)
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL, l.getString(R.string.notif_pair_status_channel), NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                    }
                )
                mgr.createNotificationChannel(
                    NotificationChannel(CODE_CHANNEL, l.getString(R.string.notif_pair_code_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                        description = l.getString(R.string.notif_pair_code_channel_desc)
                        setSound(null, null)
                        enableVibration(true)
                        setShowBadge(false)
                    }
                )
                channelsReady = true
            }
            return mgr
        }

        @Volatile private var codePromptSeq = 0

        fun resetCodePrompt() {
            codeShownFor = ""
            codePromptSeq++
        }

        @Synchronized
        private fun updateCodeBox(context: Context) {
            val phase = Helper.phase
            val promptToken = "$phase#$codePromptSeq"
            if (phase in setOf("code", "wrong", "error", "pairing", "starting")) {
                if (codeShownFor != promptToken) {
                    codeShownFor = promptToken
                    nm(context).notify(CODE_NOTE_ID, buildCode(context, phase))
                }
            } else if (codeShownFor.isNotEmpty() || phase == "done" || phase.isEmpty()) {
                codeShownFor = ""
                nm(context).cancel(CODE_NOTE_ID)
            }
        }

        private fun remoteInputFlags(): Int {
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.FLAG_UPDATE_CURRENT or mutable
        }

        private fun buildStatus(context: Context): Notification {
            nm(context)
            val l = loc(context)
            val p = Helper.phase
            val title = when (p) {
                "done" -> l.getString(R.string.notif_pair_done_title)
                "waiting_wireless" -> l.getString(R.string.notif_pair_waiting_title)
                "starting" -> l.getString(R.string.notif_pair_starting_title)
                "pairing" -> l.getString(R.string.notif_pair_pairing_title)
                else -> Helper.phaseTitle.ifBlank { "RideHelper" }
            }
            val text = when (p) {
                "done" -> l.getString(R.string.notif_pair_done_text)
                "waiting_wireless" -> l.getString(R.string.notif_pair_waiting_text)
                "starting" -> l.getString(R.string.notif_pair_starting_text)
                "pairing" -> l.getString(R.string.notif_pair_pairing_text)
                else -> Helper.phaseText
            }
            val openApp = PendingIntent.getActivity(
                context, 61, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
            b.setSmallIcon(R.drawable.ic_stat_helper)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp)
            val ongoing = p in setOf("waiting_wireless", "search", "code", "wrong", "error", "pairing")
            val clearable = !ongoing
            b.setOngoing(ongoing).setAutoCancel(clearable)
            if (Build.VERSION.SDK_INT >= 26 && p in setOf("done", "startfail", "starting")) {
                b.setTimeoutAfter(when (p) {
                    "startfail" -> 20_000L
                    "starting" -> 6_000L
                    else -> 2_500L
                })
            }
            if (p in setOf("search", "error", "wrong")) {
                val codePi = PendingIntent.getBroadcast(context, 62, Intent(context, com.core.helper.SyncHelperReceiver::class.java).setAction(ACTION_CODE), remoteInputFlags())
                val connectIcon = android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_bolt)
                b.addAction(Notification.Action.Builder(connectIcon, l.getString(R.string.notif_pair_action_connect), codePi)
                    .addRemoteInput(RemoteInput.Builder("code").setLabel(l.getString(R.string.notif_pair_input_label)).build()).build())
            }
            return b.build()
        }

        private fun buildCode(context: Context, phase: String): Notification {
            nm(context)
            val l = loc(context)
            val title = when (phase) {
                "wrong" -> l.getString(R.string.notif_pair_wrong_title)
                "error" -> l.getString(R.string.notif_pair_error_title)
                "pairing" -> l.getString(R.string.notif_pair_pairing_title)
                "starting" -> l.getString(R.string.notif_pair_starting_title)
                else -> l.getString(R.string.notif_pair_code_title)
            }
            val text = when (phase) {
                "wrong" -> l.getString(R.string.notif_pair_wrong_text)
                "error" -> l.getString(R.string.notif_pair_error_text)
                "pairing" -> l.getString(R.string.notif_pair_pairing_text)
                "starting" -> l.getString(R.string.notif_pair_starting_text)
                else -> l.getString(R.string.notif_pair_code_text)
            }
            val codePi = PendingIntent.getBroadcast(context, 65, Intent(context, com.core.helper.SyncHelperReceiver::class.java).setAction(ACTION_CODE), remoteInputFlags())
            val openApp = PendingIntent.getActivity(
                context,
                66,
                Intent(context, MainActivity::class.java)
                    .putExtra("open_pairing_code", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val isConnectedPhase = phase == "starting"
            val ongoing = phase in setOf("code", "wrong", "error", "pairing")
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CODE_CHANNEL) else Notification.Builder(context)
            @Suppress("DEPRECATION")
            return b.setSmallIcon(R.drawable.ic_stat_helper)
                .setContentTitle(title)
                .setContentText(text)
                .setSubText(l.getString(R.string.notif_pair_subtext))
                .setStyle(Notification.BigTextStyle().setBigContentTitle(title).bigText(text))
                .setColor(context.getColor(R.color.turbo_accent))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setOnlyAlertOnce(phase in setOf("pairing", "starting"))
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(if (isConnectedPhase) Notification.PRIORITY_DEFAULT else Notification.PRIORITY_MAX)
                .setOngoing(ongoing)
                .setAutoCancel(isConnectedPhase)
                .apply {
                    if (Build.VERSION.SDK_INT >= 26 && isConnectedPhase) {
                        setTimeoutAfter(4_000L)
                    }
                }
                .setContentIntent(openApp)
                .apply {
                    if (phase !in setOf("pairing", "starting")) {
                        val connectIcon = android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_bolt)
                        addAction(Notification.Action.Builder(connectIcon, l.getString(R.string.notif_pair_action_connect), codePi)
                            .addRemoteInput(RemoteInput.Builder("code").setLabel(l.getString(R.string.notif_pair_input_label)).build()).build())
                    }
                }
                .build()
        }
    }
}

open class HelperReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == HelperService.ACTION_CANCEL) {
            Helper.cancelPairing(context)
            return
        }
        if (action == HelperService.ACTION_CODE) {
            val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("code")?.toString() ?: return
            Helper.submitCode(context, code)
        }
    }
}
