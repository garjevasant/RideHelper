package com.vasant.cab

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

open class TripAccessibilityService : AccessibilityService() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var engThread: HandlerThread? = null
    private val engHandler: Handler by lazy {
        val t = engThread ?: HandlerThread("TurboEngine", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
            start()
        }.also { engThread = it }
        Handler(t.looper)
    }
    private var bgThread: HandlerThread? = null
    private val bgHandler: Handler by lazy {
        val t = bgThread ?: HandlerThread("TurboBg", Process.THREAD_PRIORITY_BACKGROUND).apply {
            start()
        }.also { bgThread = it }
        Handler(t.looper)
    }
    private var rapidoThread: HandlerThread? = null
    private val rapidoHandler: Handler by lazy {
        val t = rapidoThread ?: HandlerThread("TurboRapido", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
            start()
        }.also { rapidoThread = it }
        Handler(t.looper)
    }
    private var olaEventThread: HandlerThread? = null
    private val olaHandler: Handler by lazy {
        val t = olaEventThread ?: HandlerThread("TurboOla", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
            start()
        }.also { olaEventThread = it }
        Handler(t.looper)
    }
    private var uberThread: HandlerThread? = null
    private val uberHandler: Handler by lazy {
        val t = uberThread ?: HandlerThread("TurboUber", Process.THREAD_PRIORITY_BACKGROUND).apply {
            start()
        }.also { uberThread = it }
        Handler(t.looper)
    }
    private var watchThread: HandlerThread? = null
    private val watchHandler: Handler by lazy {
        val t = watchThread ?: HandlerThread("TurboWatch", Process.THREAD_PRIORITY_BACKGROUND).apply {
            start()
        }.also { watchThread = it }
        Handler(t.looper)
    }
    private fun handlerFor(app: String): Handler = when (app) {
        "Uber" -> uberHandler
        "Rapido" -> rapidoHandler
        "Ola" -> olaHandler
        else -> engHandler
    }
    private fun handlerForPkg(pkg: String?): Handler = handlerFor(DriverApps.nameOf(pkg).orEmpty())
    @Volatile private var serviceStopped = false
    private val latestEvents = ConcurrentHashMap<String, AccessibilityEvent>()
    private val eventReceivedAtNs = ConcurrentHashMap<String, Long>()
    private val drainQueued = AtomicBoolean(false)
    private val rapidoEvents = ConcurrentHashMap<String, AccessibilityEvent>()
    private val rapidoReceivedAtNs = ConcurrentHashMap<String, Long>()
    private val rapidoDrainQueued = AtomicBoolean(false)
    private val olaEvents = ConcurrentHashMap<String, AccessibilityEvent>()
    private val olaReceivedAtNs = ConcurrentHashMap<String, Long>()
    private val olaDrainQueued = AtomicBoolean(false)
    private val uberEvents = ConcurrentHashMap<String, AccessibilityEvent>()
    private val uberReceivedAtNs = ConcurrentHashMap<String, Long>()
    private val uberDrainQueued = AtomicBoolean(false)
    @Volatile private var lastScanCompletedMs = 0L
    private val winKickQueued = AtomicBoolean(false)
    private val winChangedAt = HashMap<Int, Long>()
    private val winBounds = ConcurrentHashMap<Int, Rect>()
    private val learnedWord = ConcurrentHashMap<String, String>()
    private val learnedSpots = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val learnedViewIds = ConcurrentHashMap<String, String>()
    private val queuedTabTriedAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastQueuedTabSwitchAt = 0L
    @Volatile private var rapidoTabFallbackUntilMs = 0L

    private class AppState {
        @Volatile var rideId = -1L
        @Volatile var lastTappedRideId = -1L
        @Volatile var lastTappedFare = -1.0
        @Volatile var lastTappedPickupKm = -1.0
        @Volatile var lastTappedTripKm = -1.0
        @Volatile var lastTappedPickupAddr: String? = null
        @Volatile var lastTappedDropAddr: String? = null
        @Volatile var lastTappedSpeedMs = 0L
        @Volatile var lastTappedRecordAt = 0L
        @Volatile var lastTappedX = 0
        @Volatile var lastTappedY = 0
        @Volatile var lastTappedBtn = ""
        @Volatile var lastTappedVia = ""
        @Volatile var lastTappedVid = ""
        @Volatile var lastTappedBounds = ""
        @Volatile var lastTappedCount = 0
        @Volatile var lastTappedDispatchMs = 0L
        @Volatile var key = ""
        @Volatile var pkg = ""
        @Volatile var fare = -1.0
        @Volatile var pickupKm = -1.0
        @Volatile var tripKm = -1.0
        @Volatile var speedMs = 0L
        @Volatile var eventQueueMs = 0L
        @Volatile var scanMs = 0L
        @Volatile var sent = false
        @Volatile var navAtStart = false
        @Volatile var sentAt = 0L
        @Volatile var lastTapAt = 0L
        @Volatile var tapCount = 0
        @Volatile var tapLabel: String? = null
        @Volatile var takenKey = ""
        @Volatile var lostKey = ""
        @Volatile var btn: AccessibilityNodeInfo? = null
        @Volatile var touchSerial = 0
        @Volatile var seenKey = ""
        @Volatile var seenAt = 0L
        @Volatile var lastSkippedKey = ""
        @Volatile var lastSkippedAt = 0L
        @Volatile var lastConfirmedAt = 0L
        @Volatile var lastConfirmedRideId = -1L
        @Volatile var lastTapX = 0
        @Volatile var lastTapY = 0
        @Volatile var lastTapBtn = ""
        @Volatile var lastTapVia = ""
        @Volatile var lastTapVid = ""
        @Volatile var lastTapBounds = ""
        @Volatile var lastDispatchMs = 0L
        @Volatile var lastScanPath = ""
        @Volatile var lastRootsMs = 0L
        @Volatile var lastRootCount = 0
        @Volatile var lastFastMs = 0L
        @Volatile var lastCardMs = 0L
        @Volatile var lastCardClimbs = 0
        @Volatile var lastCardScans = 0
        @Volatile var lastCardNodes = 0
        @Volatile var lastCardDoneNs = 0L
        @Volatile var lastEvalMs = 0L
        @Volatile var pickupAddr: String? = null
        @Volatile var dropAddr: String? = null
        @Volatile var uberMatched = false
        @Volatile var lastTelemetryKey = ""
        @Volatile var pendingOfferKey = ""
        @Volatile var pendingOfferFare = -1.0
        @Volatile var pendingOfferReason = ""
        @Volatile var pendingOfferClues = ""
        @Volatile var pendingOfferAtMs = 0L

        fun rememberTapped(
            rideId: Long,
            fare: Double,
            pickupKm: Double,
            tripKm: Double,
            speedMs: Long,
            pickupAddr: String? = null,
            dropAddr: String? = null
        ) {
            if (rideId <= 0L) return
            lastTappedRideId = rideId
            lastTappedFare = fare
            lastTappedPickupKm = pickupKm
            lastTappedTripKm = tripKm
            if (!pickupAddr.isNullOrBlank()) lastTappedPickupAddr = pickupAddr
            if (!dropAddr.isNullOrBlank()) lastTappedDropAddr = dropAddr
            lastTappedSpeedMs = speedMs
            lastTappedRecordAt = System.currentTimeMillis()
            if (lastTapX > 0 && lastTapY > 0) {
                lastTappedX = lastTapX
                lastTappedY = lastTapY
            }
            if (lastTapBtn.isNotBlank()) lastTappedBtn = lastTapBtn
            if (lastTapVia.isNotBlank()) lastTappedVia = lastTapVia
            if (lastTapVid.isNotBlank()) lastTappedVid = lastTapVid
            if (lastTapBounds.isNotBlank()) lastTappedBounds = lastTapBounds
            if (tapCount > 0) lastTappedCount = tapCount
            if (lastDispatchMs > 0L || lastTapVia.startsWith("HelperTap")) lastTappedDispatchMs = lastDispatchMs
        }

        fun hasRecentTap(): Boolean {
            if (lastTappedRideId <= 0L) return false
            if (System.currentTimeMillis() - lastTappedRecordAt > 180_000L) {
                clearRecentTap()
                return false
            }
            return true
        }

        fun clearRecentTap() {
            lastTappedRideId = -1L
            lastTappedFare = -1.0
            lastTappedPickupKm = -1.0
            lastTappedTripKm = -1.0
            lastTappedPickupAddr = null
            lastTappedDropAddr = null
            lastTappedSpeedMs = 0L
            lastTappedRecordAt = 0L
            lastTappedX = 0
            lastTappedY = 0
            lastTappedBtn = ""
            lastTappedVia = ""
            lastTappedVid = ""
            lastTappedBounds = ""
            lastTappedCount = 0
            lastTappedDispatchMs = 0L
        }

        fun clearActive() {
            rideId = -1L
            key = ""
            pkg = ""
            fare = -1.0
            pickupKm = -1.0
            tripKm = -1.0
            speedMs = 0L
            sent = false
            navAtStart = false
            sentAt = 0L
            lastTapAt = 0L
            tapCount = 0
            btn = null
            lastTapX = 0
            lastTapY = 0
            lastTapBtn = ""
            lastTapVia = ""
            lastTapVid = ""
            lastTapBounds = ""
            lastDispatchMs = 0L
            lastScanPath = ""
            lastRootsMs = 0L
            lastRootCount = 0
            lastFastMs = 0L
            lastCardMs = 0L
            lastCardClimbs = 0
            lastCardScans = 0
            lastCardNodes = 0
            lastCardDoneNs = 0L
            lastEvalMs = 0L
            pickupAddr = null
            dropAddr = null
            uberMatched = false
            pendingOfferKey = ""
            pendingOfferFare = -1.0
            pendingOfferReason = ""
            pendingOfferClues = ""
            pendingOfferAtMs = 0L
        }
    }

    private val appStates = ConcurrentHashMap<String, AppState>()
    private fun stateFor(app: String): AppState = appStates.getOrPut(app) { AppState() }

    @Volatile private var uberWinId = -1
    @Volatile private var uberX = 0
    @Volatile private var uberY = 0
    @Volatile private var lastUberIdleLogAt = 0L
    @Volatile private var lastCrashTelemetryAt = 0L
    @Volatile private var uberBlindKey = ""
    @Volatile private var uberTripAtStart = false
    @Volatile private var olaArmKey = ""
    @Volatile private var olaDoneKey = ""
    @Volatile private var olaThread: Thread? = null
    @Volatile private var olaPolling = false
    @Volatile private var olaSeenNs = 0L
    @Volatile private var lastDeclineKey = ""
    @Volatile private var lastDeclineAt = 0L
    @Volatile private var lastAutoHideDevAtMs = 0L
    private val gestureBusy = AtomicBoolean(false)
    @Volatile private var gestureAtMs = 0L
    private var watchTick = 0
    private var overlayController: FloatingOverlayController? = null
    private val probedAt = ConcurrentHashMap<String, Long>()
    private var acceptedSoundPool: android.media.SoundPool? = null
    @Volatile private var acceptedSoundId = 0
    @Volatile private var acceptedSoundReady = false
    private val uiMainHandler by lazy { Handler(android.os.Looper.getMainLooper()) }
    private val settingsScrollQueued = AtomicBoolean(false)
    @Volatile private var settingsHighlightView: android.view.View? = null
    private val dismissSettingsHighlight = Runnable { removeSettingsHighlightOverlay() }

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            gestureBusy.set(false)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            gestureBusy.set(false)
        }
    }

    private data class Scan(val nodes: ArrayList<AccessibilityNodeInfo>, val texts: ArrayList<String>)

    private fun makeDrainRunnable(
        queue: ConcurrentHashMap<String, AccessibilityEvent>,
        queuedFlag: AtomicBoolean,
        handlerProvider: () -> Handler
    ): Runnable = object : Runnable {
        override fun run() {
            var processed = true
            while (processed) {
                processed = false
                val keys = ArrayList(queue.keys)
                for (pkg in keys) {
                    val ev = queue.remove(pkg) ?: continue
                    try {
                        processEvent(ev)
                    } catch (t: Throwable) {
                        Log.w("TripFilter", "processEvent error: $t")
                    } finally {
                        @Suppress("DEPRECATION")
                        runCatching { ev.recycle() }
                    }
                    processed = true
                }
            }
            queuedFlag.set(false)
            if (queue.isNotEmpty() && queuedFlag.compareAndSet(false, true)) {
                handlerProvider().post(this)
            }
        }
    }

    private val drainEvents: Runnable = makeDrainRunnable(latestEvents, drainQueued) { engHandler }
    private val drainRapidoEvents: Runnable = makeDrainRunnable(rapidoEvents, rapidoDrainQueued) { rapidoHandler }
    private val drainOlaEvents: Runnable = makeDrainRunnable(olaEvents, olaDrainQueued) { olaHandler }
    private val drainUberEvents: Runnable = makeDrainRunnable(uberEvents, uberDrainQueued) { uberHandler }

    private fun isAppQueueBusy(app: String): Boolean = when (app) {
        "Uber" -> uberDrainQueued.get() || uberEvents.isNotEmpty()
        "Rapido" -> rapidoDrainQueued.get() || rapidoEvents.isNotEmpty()
        "Ola" -> olaDrainQueued.get() || olaEvents.isNotEmpty()
        else -> drainQueued.get() || latestEvents.isNotEmpty()
    }

    private fun rapidoTabFallbackActive(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (rapidoTabFallbackUntilMs == 0L) return false
        if (nowMs >= rapidoTabFallbackUntilMs) {
            rapidoTabFallbackUntilMs = 0L
            return false
        }
        return true
    }

    private val winKick: Runnable = Runnable {
        winKickQueued.set(false)
        if (!TurboRuntime.enabled || TurboRuntime.pause) return@Runnable
        val windowList = runCatching { windows }.getOrNull() ?: return@Runnable
        val liveIds = HashSet<Int>(windowList.size)
        val grouped = LinkedHashMap<String, ArrayList<Pair<Int, AccessibilityNodeInfo>>>()
        val changedByPkg = HashMap<String, Boolean>()
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val overlayMaxH = (screenH * 0.85f).toInt()
        val rect = Rect()
        for (win in windowList) {
            val id = win.id
            liveIds.add(id)
            win.getBoundsInScreen(rect)
            val prev = winBounds[id]
            val boundsChanged = prev == null || prev != rect
            if (boundsChanged) {
                winBounds[id] = Rect(rect)
                synchronized(winChangedAt) { winChangedAt[id] = SystemClock.uptimeMillis() }
            }
            if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString() ?: continue
                val app = resolveApp(pkg) ?: continue
                if (TurboRuntime.isTarget(pkg) && (boundsChanged || !stateFor(app).sent)) {
                    val overlayBonus = if (!rect.isEmpty && rect.height() in 120 until overlayMaxH) 15 else 0
                    val score = (if (win.isActive) 20 else 0) + (if (win.isFocused) 10 else 0) + overlayBonus
                    grouped.getOrPut(pkg) { ArrayList(2) }.add(score to root)
                    if (boundsChanged) changedByPkg[pkg] = true
                }
            }
        }
        winBounds.keys.retainAll(liveIds)
        synchronized(winChangedAt) { winChangedAt.keys.retainAll(liveIds) }
        for ((pkg, scoredRoots) in grouped) {
            val app = resolveApp(pkg) ?: continue
            if (app == "Rapido" && rapidoTabFallbackActive()) continue
            if (isAppQueueBusy(app)) continue
            if (scoredRoots.size > 1) scoredRoots.sortByDescending { it.first }
            val roots = scoredRoots.map { it.second }
            val didBoundsChange = changedByPkg[pkg] == true
            handlerFor(app).postAtFrontOfQueue {
                if (!TurboRuntime.enabled || TurboRuntime.pause || isAppQueueBusy(app)) return@postAtFrontOfQueue
                val acted = scanWindowAndAct(app, pkg, roots, System.nanoTime())
                if (!acted && (didBoundsChange || app == "Uber")) {
                    kickAgain(app, pkg)
                }
            }
        }
    }

    private fun kickAgain(app: String, pkg: String) {
        val st = stateFor(app)
        if (st.sent) return
        val h = handlerFor(app)
        for (delayMs in longArrayOf(16L, 24L)) {
            h.postDelayed({
                if (!TurboRuntime.enabled || TurboRuntime.pause || st.sent) return@postDelayed
                val roots = collectRoots(pkg, null)
                if (roots.isNotEmpty()) {
                    scanWindowAndAct(app, pkg, roots, System.nanoTime())
                }
            }, delayMs)
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            try {
                val foregroundPackage = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                if (!foregroundPackage.isNullOrBlank()) lastForegroundPkg = foregroundPackage
                val sensitivePkg = if (isSensitivePaymentOrBankingApp(foregroundPackage)) {
                    foregroundPackage
                } else {
                    runCatching {
                        windows.firstOrNull { win ->
                            win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                                isSensitivePaymentOrBankingApp(win.root?.packageName?.toString())
                        }?.root?.packageName?.toString()
                    }.getOrNull()
                }
                if (sensitivePkg != null) {
                    handleSensitiveAppForeground(sensitivePkg)
                    postWatchdog(250L)
                    return
                }
                if (TurboRuntime.upiSafetyPaused && foregroundPackage != null && foregroundPackage != "com.android.systemui") {
                    clearUpiSafetyPause()
                }
                FloatingOverlayController.setTargetDriverAppForeground(
                    foregroundPackage != null && TurboRuntime.isTarget(foregroundPackage)
                )
                if (TurboRuntime.enabled && !TurboRuntime.pause && !TurboRuntime.upiSafetyPaused) {
                    watchTick++
                    if (watchTick % 25 == 0) bgHandler.post { HelperTap.ping() }
                    if (isSettingsOrInstallerApp(foregroundPackage)) {
                        postWatchdog(250L)
                        return
                    }
                    if (drainQueued.get() || latestEvents.isNotEmpty() ||
                        SystemClock.uptimeMillis() - lastScanCompletedMs < 65L
                    ) {
                        postWatchdog(60L)
                        return
                    }
                    val windowList = runCatching { windows }.getOrNull()
                    if (drainQueued.get() || latestEvents.isNotEmpty()) {
                        postWatchdog(60L)
                        return
                    }
                    if (windowList != null) {
                        val startedNs = System.nanoTime()
                        val byPkg = LinkedHashMap<String, MutableList<AccessibilityNodeInfo>>()
                        for (win in windowList) {
                            if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                                win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                            ) continue
                            val root = runCatching { win.root }.getOrNull() ?: continue
                            val pkg = root.packageName?.toString() ?: continue
                            if (pkg == packageName) continue
                            if (resolveApp(pkg) != null && TurboRuntime.isTarget(pkg)) {
                                byPkg.getOrPut(pkg) { ArrayList() }.add(root)
                            }
                        }
                        if (byPkg.isNotEmpty()) {
                            var actedThisCycle = false
                            for ((pkg, roots) in byPkg) {
                                val app = resolveApp(pkg) ?: continue
                                if (app == "Rapido" && rapidoTabFallbackActive()) continue
                                if (isAppQueueBusy(app)) continue
                                val suppressIdle = actedThisCycle
                                handlerFor(app).post {
                                    if (!TurboRuntime.enabled || TurboRuntime.pause || TurboRuntime.upiSafetyPaused || isAppQueueBusy(app)) {
                                        return@post
                                    }
                                    scanWindowAndAct(app, pkg, roots, System.nanoTime(), suppressIdleObserve = suppressIdle)
                                }
                                actedThisCycle = true
                            }
                        }
                        val nextDelayMs = if (byPkg.isNotEmpty()) 90L else 120L
                        postWatchdog(nextDelayMs)
                        return
                    }
                }
            } catch (_: Throwable) {
            }
            postWatchdog(80L)
        }
    }

    private fun postWatchdog(delayMs: Long) {
        if (serviceStopped) return
        watchHandler.postDelayed(watchdog, delayMs)
    }

    override fun onServiceConnected() {
        if (!AppIntegrity.isTrusted(this)) {
            TurboRuntime.enabled = false
            disableSelf()
            return
        }
        serviceStopped = false
        instance = this
        val resumedFromUpi = TurboForegroundService.consumeResumedFromUpi()
        val firstInit = !heavyInitDone
        if (firstInit) {
            heavyInitDone = true
            runCatching { RemoteSpeedConfig.loadAndApply(this) }
            runCatching { TurboRuntime.load(this) }
            runCatching { HelperTap.init(this) }
            bgHandler.post { warmReader() }
            initAcceptedSound()
        } else {
            runCatching { HelperTap.init(this) }
        }
        if (TurboRuntime.upiSafetyPaused) {
            TurboRuntime.upiSafetyPaused = false
        }
        TurboRuntime.accessibilityConnected = true
        if (TurboRuntime.lastError.contains("UPI", ignoreCase = true) ||
            TurboRuntime.lastError.contains("Accessibility", ignoreCase = true)
        ) {
            TurboRuntime.lastError = ""
        }
        Log.i("ServiceCore", "ServiceConnected enabled=${TurboRuntime.enabled} upiResume=$resumedFromUpi pause=${TurboRuntime.pause} uber=${TurboRuntime.targetUber} minFare=${TurboRuntime.minFare} goto=${TurboRuntime.gotoEnabled}:${TurboRuntime.gotoAreas.joinToString("|")}")
        AccessibilityAlertManager.dismiss(this)
        watchHandler.removeCallbacks(watchdog)
        // Start scanning immediately on UPI return so trips are never missed during resume.
        postWatchdog(if (resumedFromUpi || !firstInit) 0L else 120L)
        val controller = overlayController ?: FloatingOverlayController(this).also { overlayController = it }
        controller.onServiceAttached()
        if (TurboRuntime.enabled) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, com.core.helper.BackgroundKeepService::class.java))
            }.onFailure { err ->
                Log.w("ServiceCore", "Deferred foreground start from Accessibility: ${err.javaClass.simpleName}")
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            val eventPkg = event.packageName?.toString()
            val eventType = event.eventType
            if (!eventPkg.isNullOrBlank() && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lastForegroundPkg = eventPkg
            }
            if (isSensitivePaymentOrBankingApp(eventPkg)) {
                handleSensitiveAppForeground(eventPkg.orEmpty())
                return
            }
            val isSettingsScreen = eventPkg == "com.android.settings" ||
                eventPkg == "com.miui.securitycenter" ||
                eventPkg == "com.coloros.safecenter" ||
                eventPkg == "com.oplus.safecenter"
            if (!isSettingsScreen && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && settingsHighlightView != null) {
                uiMainHandler.post { removeSettingsHighlightOverlay() }
            }
            if (isSettingsScreen && Helper.isWaitingWirelessWindow()) {
                if (settingsScrollQueued.compareAndSet(false, true)) {
                    engHandler.post {
                        settingsScrollQueued.set(false)
                        handleSettingsAutoScroll(step = 0, prevSig = "")
                    }
                }
            }
            if (!TurboRuntime.enabled || TurboRuntime.pause) return
            if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                if (isSensitivePaymentOrBankingApp(activePkg)) {
                    handleSensitiveAppForeground(activePkg.orEmpty())
                    return
                }
                if (winKickQueued.compareAndSet(false, true)) {
                    watchHandler.postAtFrontOfQueue(winKick)
                }
                return
            }
            if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                val pkgName = eventPkg ?: return
                if (DriverApps.nameOf(pkgName) != null || DriverApps.isNavApp(pkgName) ||
                    pkgName == "android" || pkgName == "com.android.systemui"
                ) {
                    val lines = event.text.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    if (lines.isNotEmpty()) {
                        val noticeHandler = if (DriverApps.nameOf(pkgName) != null || DriverApps.isNavApp(pkgName)) {
                            handlerForPkg(pkgName)
                        } else {
                            bgHandler
                        }
                        noticeHandler.post { handleNotice(pkgName, lines) }
                    }
                }
                return
            }
            val pkg = eventPkg ?: return
            if (TurboRuntime.upiSafetyPaused && pkg != "com.android.systemui" &&
                (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || TurboRuntime.isTarget(pkg))
            ) {
                clearUpiSafetyPause()
            }
            if (pkg == packageName) return
            if (DriverApps.isNavApp(pkg)) {
                val pendingPkg = TurboRuntime.mostRecentPendingPackage(35_000L)
                if (pendingPkg != null) {
                    val pendingApp = TurboRuntime.appName(pendingPkg)
                    val pendingSt = stateFor(pendingApp)
                    val sinceTapMs = if (pendingSt.sentAt > 0L) System.currentTimeMillis() - pendingSt.sentAt else 0L
                    if (!pendingSt.navAtStart &&
                        sinceTapMs >= 600L &&
                        !(pendingApp == "Uber" && uberTripAtStart)
                    ) {
                        handlerForPkg(pendingPkg).post { confirmActiveBooking(pendingPkg) }
                    }
                }
                return
            }
            if (DriverApps.nameOf(pkg) == null && TurboRuntime.targetUber &&
                (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)
            ) {
                val nowWall = System.currentTimeMillis()
                val lastProbe = probedAt[pkg]
                if (lastProbe == null || nowWall - lastProbe >= 15_000L) {
                    @Suppress("DEPRECATION")
                    val probeCopy = AccessibilityEvent.obtain(event)
                    bgHandler.post {
                        try {
                            probeUber(pkg, probeCopy)
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { probeCopy.recycle() }
                        }
                    }
                }
            }
            if (!TurboRuntime.isTarget(pkg)) return
            FloatingOverlayController.setTargetDriverAppForeground(true)

            val appName = DriverApps.nameOf(pkg)
            @Suppress("DEPRECATION")
            val copy = AccessibilityEvent.obtain(event)
            when (appName) {
                "Uber" -> {
                    uberReceivedAtNs[pkg] = System.nanoTime()
                    @Suppress("DEPRECATION")
                    uberEvents.put(pkg, copy)?.let { prev -> runCatching { prev.recycle() } }
                    if (uberDrainQueued.compareAndSet(false, true)) {
                        uberHandler.postAtFrontOfQueue(drainUberEvents)
                    }
                }
                "Rapido" -> {
                    rapidoReceivedAtNs[pkg] = System.nanoTime()
                    @Suppress("DEPRECATION")
                    rapidoEvents.put(pkg, copy)?.let { prev -> runCatching { prev.recycle() } }
                    if (rapidoDrainQueued.compareAndSet(false, true)) {
                        rapidoHandler.postAtFrontOfQueue(drainRapidoEvents)
                    }
                }
                "Ola" -> {
                    olaReceivedAtNs[pkg] = System.nanoTime()
                    @Suppress("DEPRECATION")
                    olaEvents.put(pkg, copy)?.let { prev -> runCatching { prev.recycle() } }
                    if (olaDrainQueued.compareAndSet(false, true)) {
                        olaHandler.postAtFrontOfQueue(drainOlaEvents)
                    }
                }
                else -> {
                    eventReceivedAtNs[pkg] = System.nanoTime()
                    @Suppress("DEPRECATION")
                    latestEvents.put(pkg, copy)?.let { prev -> runCatching { prev.recycle() } }
                    if (drainQueued.compareAndSet(false, true)) {
                        engHandler.postAtFrontOfQueue(drainEvents)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w("ServiceCore", "onAccessibilityEvent error: $t")
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastCrashTelemetryAt > 300_000L) {
                lastCrashTelemetryAt = nowMs
                FirebaseUserRepo.recordDiagnosticEvent(
                    this, "Service", 0.0, "Accessibility error: ${t.javaClass.simpleName}: ${t.message.orEmpty().take(60)}"
                )
            }
        }
    }

    private fun resolveApp(pkg: String): String? {
        if (!TurboRuntime.isTarget(pkg)) return null
        return TurboRuntime.appName(pkg)
    }

    private fun processEvent(event: AccessibilityEvent) {
        if (!TurboRuntime.enabled || TurboRuntime.pause) return
        val pkg = event.packageName?.toString() ?: return
        if (!TurboRuntime.isTarget(pkg)) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            winKick.run()
            return
        }
        val app = resolveApp(pkg) ?: return
        TurboRuntime.lastEventAt = SystemClock.elapsedRealtime()
        val startedNs = System.nanoTime()
        val receivedAtNs = when (app) {
            "Uber" -> uberReceivedAtNs.remove(pkg)
            "Rapido" -> rapidoReceivedAtNs.remove(pkg)
            "Ola" -> olaReceivedAtNs.remove(pkg)
            else -> eventReceivedAtNs.remove(pkg)
        } ?: startedNs
        val stApp = stateFor(app)
        if (!stApp.sent) {
            stApp.eventQueueMs = ((startedNs - receivedAtNs).coerceAtLeast(0L)) / 1_000_000L
        }
        val roots = collectRoots(pkg, event)
        if (roots.isEmpty()) return
        scanWindowAndAct(app, pkg, roots, startedNs)
    }

    private fun collectRoots(pkg: String, event: AccessibilityEvent?): List<AccessibilityNodeInfo> {
        val rootsStartedNs = System.nanoTime()
        val eventWinId = runCatching { event?.source?.windowId ?: -1 }.getOrDefault(-1)
        // Fast path: skip the expensive getWindows() snapshot IPC (96-180ms on OPPO/vivo/Samsung/OnePlus)
        // when the incoming event already belongs to the active foreground window of this target app.
        if (event != null) {
            val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
            if (activeRoot != null &&
                activeRoot.packageName?.toString() == pkg &&
                (eventWinId < 0 || activeRoot.windowId == eventWinId)
            ) {
                DriverApps.nameOf(pkg)?.let { appName ->
                    val st = stateFor(appName)
                    if (!st.sent) {
                        st.lastRootsMs = (System.nanoTime() - rootsStartedNs).coerceAtLeast(0L) / 1_000_000L
                        st.lastRootCount = 1
                    }
                }
                return listOf(activeRoot)
            }
        }
        val prioritized = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        val seenIds = HashSet<Int>()
        fun addIfMatch(root: AccessibilityNodeInfo?, allowNullPkg: Boolean = false, baseScore: Int = 0) {
            if (root == null) return
            val rootPkg = root.packageName?.toString()
            if (rootPkg != pkg && !(allowNullPkg && rootPkg.isNullOrBlank())) return
            val winId = root.windowId
            if (winId >= 0 && !seenIds.add(winId)) return
            val score = baseScore + if (eventWinId >= 0 && winId == eventWinId) 100 else 0
            prioritized.add(score to root)
        }
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val rect = Rect()
        runCatching { windows }.getOrNull()?.forEach { win ->
            val wType = win.type
            if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) return@forEach
            win.getBoundsInScreen(rect)
            val overlayBonus = if (!rect.isEmpty && rect.height() in 120 until (screenH * 0.85f).toInt()) 15 else 0
            val bonus = (if (win.isActive) 20 else 0) + (if (win.isFocused) 10 else 0) + overlayBonus
            addIfMatch(runCatching { win.root }.getOrNull(), baseScore = bonus)
        }
        if (prioritized.isEmpty()) {
            addIfMatch(rootInActiveWindow)
            if (prioritized.isEmpty() && event != null) {
                var cur = event.source
                var hops = 0
                while (cur != null && hops < 40) {
                    val p = cur.parent ?: break
                    cur = p
                    hops++
                }
                addIfMatch(cur, allowNullPkg = true)
            }
        }
        if (prioritized.size > 1) {
            prioritized.sortByDescending { it.first }
        }
        val out = prioritized.map { it.second }
        DriverApps.nameOf(pkg)?.let { appName ->
            val st = stateFor(appName)
            if (!st.sent) {
                st.lastRootsMs = (System.nanoTime() - rootsStartedNs).coerceAtLeast(0L) / 1_000_000L
                st.lastRootCount = out.size
            }
        }
        return out
    }

    private fun probeUber(pkg: String, event: AccessibilityEvent?): String? {
        if (pkg.startsWith("com.android.") || pkg == "android" || pkg.startsWith("com.google.android.") ||
            pkg.contains("systemui") || pkg.contains("launcher") || pkg.contains("inputmethod") ||
            pkg.contains("keyboard")
        ) return null
        val now = System.currentTimeMillis()
        val last = probedAt[pkg]
        if (last != null && now - last < 15_000L) return null
        if (probedAt.size > 60) probedAt.clear()
        probedAt[pkg] = now
        val roots = collectRoots(pkg, event)
        for (root in roots) {
            val rupees = runCatching { root.findAccessibilityNodeInfosByText("₹") }.getOrNull().orEmpty()
            if (rupees.isEmpty() || rupees.size > 4) continue
            var kms = runCatching { root.findAccessibilityNodeInfosByText("km") }.getOrNull().orEmpty()
            if (kms.size < 2) {
                kms = runCatching { root.findAccessibilityNodeInfosByText("किमी") }.getOrNull().orEmpty()
            }
            if (kms.size < 2) continue
            for (word in arrayOf("Match", "मॅच", "मैच", "Accept")) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
                for (hit in hits) {
                    val txt = btnLabel(hit).trim()
                    if (txt.length <= 20 && clickableAncestor(hit) != null) {
                        DriverApps.learnUber(pkg)
                        Log.i("ServiceCore", "Uber driver app recognised: $pkg")
                        return "Uber"
                    }
                }
            }
        }
        return null
    }

    private fun scanWindowAndAct(
        app: String,
        pkg: String,
        roots: List<AccessibilityNodeInfo>,
        startedNs: Long,
        suppressIdleObserve: Boolean = false
    ): Boolean {
        try {
        var devDialogSeen = false
        var nonOfferScreenSeen = false
        var bestOffer: Triple<Scan, RideParser.Trip, AccessibilityNodeInfo?>? = null
        var bestOfferRoot: AccessibilityNodeInfo? = null
        var postAcceptSeen = false
        var lostSeen = false
        var unverifiedFareOffer = false
        var disabledAcceptSeen = false
        val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)

        var fastCardHandled = false
        val stMetrics = stateFor(app)
        if (!stMetrics.sent) {
            stMetrics.lastScanPath = ""
            stMetrics.lastFastMs = 0L
            stMetrics.lastCardMs = 0L
            stMetrics.lastCardClimbs = 0
            stMetrics.lastCardScans = 0
            stMetrics.lastCardNodes = 0
            stMetrics.lastCardDoneNs = 0L
            stMetrics.lastEvalMs = 0L
        }
        if (app == "BharatTaxi") {
            val pathStartNs = System.nanoTime()
            if (!stMetrics.sent) stMetrics.lastScanPath = "bt"
            for (root in roots) {
                when (tryFastPathBharat(pkg, root, acceptWords, startedNs)) {
                    true -> {
                        stMetrics.lastFastMs = (((System.nanoTime() - pathStartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                        return true
                    }
                    false -> fastCardHandled = true
                    null -> Unit
                }
            }
        } else if (app == "Ola") {
            val idStartNs = System.nanoTime()
            if (!stMetrics.sent) stMetrics.lastScanPath = "ola-id"
            for (root in roots) {
                when (tryFastPathOla(pkg, root, acceptWords, startedNs, idOnly = true)) {
                    true -> {
                        stMetrics.lastFastMs = (((System.nanoTime() - idStartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                        return true
                    }
                    false -> fastCardHandled = true
                    null -> Unit
                }
            }
            if (!fastCardHandled) {
                val wordStartNs = System.nanoTime()
                if (!stMetrics.sent) stMetrics.lastScanPath = "ola-word"
                for (root in roots) {
                    when (tryFastPathOla(pkg, root, acceptWords, startedNs, idOnly = false)) {
                        true -> {
                            stMetrics.lastFastMs = (((System.nanoTime() - wordStartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                            return true
                        }
                        false -> fastCardHandled = true
                        null -> Unit
                    }
                }
            }
        } else if (app == "Uber") {
            if (!stateFor(app).sent && !TurboRuntime.hasPendingAcceptance(pkg) && !hasSubstantialRootWindow(roots)) {
                return false
            }
            val pathStartNs = System.nanoTime()
            if (!stMetrics.sent) stMetrics.lastScanPath = "uber"
            for (root in roots) {
                when (tryFastPathUberRapido(app, pkg, root, acceptWords, startedNs)) {
                    true -> {
                        stMetrics.lastFastMs = (((System.nanoTime() - pathStartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                        return true
                    }
                    false -> fastCardHandled = true
                    null -> Unit
                }
            }
        } else if (app == "Rapido") {
            val w1StartNs = System.nanoTime()
            if (!stMetrics.sent) stMetrics.lastScanPath = "rap-w1"
            for (root in roots) {
                when (tryFastRapido(pkg, root, acceptWords, startedNs, primaryWordOnly = true)) {
                    true -> {
                        stMetrics.lastFastMs = (((System.nanoTime() - w1StartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                        return true
                    }
                    false -> fastCardHandled = true
                    null -> Unit
                }
            }
            if (!fastCardHandled) {
                val w2StartNs = System.nanoTime()
                if (!stMetrics.sent) stMetrics.lastScanPath = "rap-w2"
                for (root in roots) {
                    when (tryFastRapido(pkg, root, acceptWords, startedNs, primaryWordOnly = false)) {
                        true -> {
                            stMetrics.lastFastMs = (((System.nanoTime() - w2StartNs).coerceAtLeast(0L) / 1_000_000L) - stMetrics.lastCardMs - stMetrics.lastEvalMs).coerceAtLeast(0L)
                            return true
                        }
                        false -> fastCardHandled = true
                        null -> Unit
                    }
                }
            }
        }
        if (fastCardHandled) return false
        if (!stMetrics.sent) stMetrics.lastScanPath = "full"

        if (app == "Ola" && !stateFor(app).sent && !TurboRuntime.hasPendingAcceptance(pkg) &&
            isOlaIdleUi(pkg, roots)
        ) {
            TurboRuntime.observeTrip(pkg, status = "Scanning driver-app window")
            return false
        }

        val fallbackScanCap = if (app == "Ola" || app == "Rapido") 140 else 320
        for (root in roots) {
            val scan = scanRoot(root, maxNodes = fallbackScanCap, skipRapidoLeftTabs = (app == "Rapido"))
            if (scan.texts.isEmpty()) continue

            if (app == "Ola" && isOlaDevOptionsDialog(scan.texts)) {
                devDialogSeen = true
                val nowDevMs = SystemClock.uptimeMillis()
                if (nowDevMs - lastAutoHideDevAtMs >= 10_000L &&
                    Helper.autoDisableDeveloperOptionsAfterPairing() &&
                    (HelperTap.available() || Helper.canWriteSecureSettings(this))
                ) {
                    lastAutoHideDevAtMs = nowDevMs
                    Helper.autoHideDeveloperOptionsNow(this)
                }
                // Skip only this dialog window so offer windows on top still process.
                continue
            }

            if (scan.texts.any { OutcomeText.isLost(it) }) lostSeen = true
            val isOfferWin = OutcomeText.looksLikeOffer(scan.texts, acceptWords)
            val rootPostAccept = !isOfferWin && (
                scan.texts.any { OutcomeText.isPostAccept(it) } ||
                    OutcomeText.hasStrongPostAccept(scan.texts)
                )
            if (rootPostAccept) {
                postAcceptSeen = true
            }

            if (app == "Ola") {
                val hasOlaAdNode = scan.nodes.any {
                    val vid = it.viewIdResourceName.orEmpty()
                    vid.contains("ola_ad_", ignoreCase = true) ||
                        (vid.contains("template_1_header", ignoreCase = true) && RideParser.isNonTripPromo(scan.texts.joinToString(" ")))
                }
                val hasDlButton = scan.nodes.any {
                    val v = it.viewIdResourceName.orEmpty()
                    v.endsWith("btn_accept") || v.endsWith("dl_button_positive")
                }
                if (hasOlaAdNode && !hasDlButton && !OutcomeText.looksLikeOffer(scan.texts, acceptWords)) {
                    continue
                }
            }

            var trip = RideParser.parse(scan.texts, acceptWords)
            // BharatTaxi & split-currency fallback using fast native node search
            if (trip.fare < 0.0) {
                val fastFare = fastExtractFare(root)
                if (fastFare >= 0.0) trip = trip.copy(fare = fastFare)
            }
            val nonOfferDialog = OutcomeText.isNonOfferScreen(scan.texts) || scan.texts.any { OutcomeText.isPending(it) }
            if (nonOfferDialog && !OutcomeText.looksLikeOffer(scan.texts, acceptWords)) {
                nonOfferScreenSeen = true
                continue
            }
            if (trip.fare < 0.0 && nonOfferDialog) {
                nonOfferScreenSeen = true
                continue
            }
            val acceptNode = findAccept(root, scan, app, pkg, trip.hasDistances && !rootPostAccept && trip.fare >= 0.0)
            var cardFareVerified = acceptNode == null
            var unverifiedOfferSnippet = ""
            if (acceptNode != null) {
                val skipRedundantOlaScope = app == "Ola" &&
                    trip.fare >= 0.0 &&
                    (trip.hasDistances || (trip.pickupKm >= 0.0 && trip.tripKm >= 0.0)) &&
                    !RideParser.isHardAdPromo(scan.texts.joinToString(" ")) &&
                    scan.texts.count { it.contains('₹') } <= 2
                val scoped = if (skipRedundantOlaScope) null else scopedCardScan(acceptNode, root, acceptWords)
                if (skipRedundantOlaScope) {
                    cardFareVerified = true
                } else if (scoped != null) {
                    trip = scoped.second
                    cardFareVerified = true
                } else if (app == "Rapido") {
                    val bandTexts = collectBandTextsAboveButton(scan, acceptNode, acceptWords)
                    if (bandTexts.isNotEmpty() && !RideParser.hasMultipleDistinctFares(bandTexts)) {
                        val bandTrip = RideParser.parse(bandTexts, acceptWords)
                        val bandDistOrAddr = bandTrip.hasDistances || bandTrip.pickupKm >= 0.0 ||
                            bandTrip.tripKm >= 0.0 || !bandTrip.pickupAddr.isNullOrBlank() || !bandTrip.dropAddr.isNullOrBlank()
                        if (bandTrip.fare >= 0.0 && bandDistOrAddr) {
                            trip = bandTrip
                            cardFareVerified = true
                        }
                    }
                }
                if (!cardFareVerified && trip.fare >= 0.0 &&
                    (trip.hasDistances || trip.pickupKm >= 0.0 || trip.tripKm >= 0.0 || !trip.pickupAddr.isNullOrBlank()) &&
                    !RideParser.isHardAdPromo(scan.texts.joinToString(" ")) &&
                    scan.texts.count { it.contains('₹') } <= 3 &&
                    !(app == "Rapido" && RideParser.hasMultipleDistinctFares(scan.texts))
                ) {
                    cardFareVerified = true
                } else if (!cardFareVerified && !nonOfferDialog && !scan.texts.any { OutcomeText.isPending(it) }) {
                    val hasAnyFareOrOfferSignal = trip.fare >= 0.0 ||
                        scan.texts.any { it.contains('₹') || it.contains("Rs", ignoreCase = true) }
                    if (hasAnyFareOrOfferSignal) {
                        unverifiedFareOffer = true
                        unverifiedOfferSnippet = scan.texts.take(3).joinToString(" / ").take(75)
                    }
                }
            } else if (trip.hasDistances && hasDisabledAccept(scan, app, acceptWords)) {
                disabledAcceptSeen = true
            }
            val hasOfferSignal = acceptNode != null || OutcomeText.looksLikeOffer(scan.texts, acceptWords)
            val promoScreen = (RideParser.isNonTripPromo(scan.texts.joinToString(" ")) && !hasOfferSignal) ||
                (trip.fare >= 5000.0 && !trip.hasDistances)
            if (unverifiedFareOffer && unverifiedOfferSnippet.isNotBlank()) {
                val stUnverified = stateFor(app)
                if (!stUnverified.sent) {
                    stUnverified.scanMs = ((System.nanoTime() - startedNs).coerceAtLeast(0L)) / 1_000_000L
                }
                notePendingUnacceptedOffer(
                    app,
                    "unverified:${pkg}:${unverifiedOfferSnippet.hashCode()}",
                    trip.fare,
                    "Logic: Fare unverified ($unverifiedOfferSnippet)",
                    cluesFromScan(scan)
                )
            }
            if (!promoScreen && cardFareVerified && trip.fare >= 0.0 && (acceptNode != null || trip.hasDistances)) {
                if (bestOffer == null || (bestOffer.third == null && acceptNode != null)) {
                    bestOffer = Triple(scan, trip, acceptNode)
                    bestOfferRoot = root
                }
                if (acceptNode != null) break
            } else if (app == "Uber" && acceptNode != null && trip.fare < 0.0) {
                TurboRuntime.observeTrip(pkg, -1.0, true, "Uber offer button visible; reading fare")
            }
        }

        val st = stateFor(app)
        if (postAcceptSeen && !(app == "Uber" && uberTripAtStart) &&
            (TurboRuntime.hasPendingAcceptance(pkg) || st.hasRecentTap())
        ) {
            confirmActiveBooking(pkg)
            return true
        }
        if (!postAcceptSeen && !(app == "Uber" && uberTripAtStart)) {
            FloatingOverlayController.setActiveRide(false)
        }

        if (app == "Uber" && st.sent && !uberTripAtStart && bestOffer?.third == null &&
            uberTripShowing(pkg)
        ) {
            confirmActiveBooking(pkg)
            return true
        }

        if (lostSeen && st.sent) {
            markLost(app, "Driver app reported ride unavailable")
            return true
        }
        if (lostSeen && !st.sent) {
            flushPendingUnacceptedOffer(app, "Driver app reported ride unavailable")
        }

        if (postAcceptSeen && bestOffer?.third == null) {
            st.pendingOfferKey = ""
            if (!suppressIdleObserve) {
                TurboRuntime.observeTrip(pkg, status = "Active trip screen detected")
            }
            return false
        }

        val offer = bestOffer ?: run {
            if (unverifiedFareOffer) {
                if (st.pendingOfferKey.isBlank()) {
                    notePendingUnacceptedOffer(app, "unverified:${pkg}", -1.0, "Logic: Fare unverified on $app offer")
                }
                TurboRuntime.observeTrip(pkg, acceptVisible = true, status = "Offer found; fare could not be verified safely")
                return false
            }
            if (devDialogSeen) {
                notePendingUnacceptedOffer(app, "devopt:${pkg}", -1.0, "Ola Developer Options dialog blocked offer")
                if (TurboRuntime.lastError != "Ola requires Developer Options off") {
                    TurboRuntime.lastError = "Ola requires Developer Options off"
                    TurboForegroundService.refreshEnhanced(this)
                }
                TurboRuntime.observeTrip(pkg, status = "Blocked by Ola Developer Options dialog")
            } else if (!suppressIdleObserve) {
                TurboRuntime.observeTrip(pkg, status = "Scanning driver-app window")
            }
            if (disabledAcceptSeen) {
                val belowMinOrSkipped = st.fare >= 0.0 && !TurboRuntime.meetsFareBounds(pkg, st.fare)
                if (!belowMinOrSkipped) {
                    notePendingUnacceptedOffer(app, "disabled:${pkg}", st.fare, "Accept button remained disabled/timer")
                } else {
                    st.pendingOfferKey = ""
                }
                TurboRuntime.observeTrip(pkg, acceptVisible = true, status = "Offer waiting for its accept timer")
            } else if (!devDialogSeen && !st.sent && !lostSeen) {
                flushPendingUnacceptedOffer(app, "Screen left offer before Accept enabled")
                if (app == "Uber") {
                    val nowLog = SystemClock.uptimeMillis()
                    if (nowLog - lastUberIdleLogAt > 2_000L) {
                        lastUberIdleLogAt = nowLog
                        Log.i("ServiceCore", "Uber scan roots=${roots.size} bestOffer=null sent=${st.sent}")
                    }
                }
                val skipRapidoTabSwitch = app == "Rapido" && (nonOfferScreenSeen || postAcceptSeen || roots.any { r ->
                    runCatching {
                        r.findAccessibilityNodeInfosByText("Order is no longer available").isNotEmpty() ||
                            r.findAccessibilityNodeInfosByText("Missed").isNotEmpty() ||
                            r.findAccessibilityNodeInfosByText("Offline").isNotEmpty()
                    }.getOrDefault(false)
                })
                if (!skipRapidoTabSwitch && app == "Rapido" && !disabledAcceptSeen && !devDialogSeen) {
                    for (r in roots) {
                        if (trySwitchEligibleQueuedTab("Rapido", pkg, r, requireMultipleTabs = true)) {
                            kickAgain("Rapido", pkg)
                            return true
                        }
                    }
                }
            }
            return false
        }

        if (TurboRuntime.lastError == "Ola requires Developer Options off") {
            TurboRuntime.lastError = ""
        }

        val (scan, trip, acceptNode) = offer
        if (acceptNode == null) {
            if (!st.sent) {
                st.scanMs = ((System.nanoTime() - startedNs).coerceAtLeast(0L)) / 1_000_000L
            }
            val pendingKey = offerTripKey(app, trip)
            val alreadyIneligible = st.lastSkippedKey == pendingKey ||
                (trip.fare >= 0.0 && (!TurboRuntime.meetsFareBounds(pkg, trip.fare) || !TurboRuntime.meetsDistanceBounds(trip.pickupKm, trip.tripKm)))
            if (unverifiedFareOffer) {
                if (!alreadyIneligible) {
                    notePendingUnacceptedOffer(app, pendingKey, trip.fare, "Logic: Unverified fare on $app offer")
                }
                TurboRuntime.observeTrip(pkg, trip.fare, false, "Offer found; fare could not be verified safely")
                return false
            }
            val recentlyLostSameOffer = (st.lostKey.isNotBlank() && pendingKey == st.lostKey) ||
                (System.currentTimeMillis() - st.lastConfirmedAt < 12_000L)
            val hasOfferBtnClue = !disabledAcceptSeen && !recentlyLostSameOffer && (
                OutcomeText.looksLikeOffer(scan.texts, acceptWords) ||
                    scan.texts.any {
                        it.equals("decline", ignoreCase = true) ||
                            it.equals("reject", ignoreCase = true) ||
                            it.equals("ignore", ignoreCase = true)
                    }
                )
            if (!alreadyIneligible && hasOfferBtnClue) {
                val btnClues = scan.nodes.asSequence()
                    .filter { it.isVisibleToUser && (it.isClickable || OutcomeText.looksLikeOffer(listOf(nodeText(it)), acceptWords)) }
                    .map { "${nodeText(it).trim().take(24)}(${if (it.isEnabled) "e" else "d"})" }
                    .filter { it.length > 3 && !it.startsWith("(") }
                    .distinct()
                    .take(3)
                    .joinToString(",")
                val unmatchedSuffix = if (btnClues.isNotBlank()) " [$btnClues]" else ""
                notePendingUnacceptedOffer(
                    app,
                    pendingKey,
                    trip.fare,
                    "Logic: Offer parsed (₹${trip.fare.toInt()}) but Accept unmatched$unmatchedSuffix",
                    cluesFromScan(scan)
                )
            } else {
                st.pendingOfferKey = ""
            }
            if (app == "Uber") {
                Log.i("ServiceCore", "Uber fare=${trip.fare} detected; waiting for Accept button")
            }
            if (OutcomeText.looksLikeOffer(scan.texts, acceptWords) || trip.fare < 3000.0) {
                TurboRuntime.observeTrip(pkg, trip.fare, false, "Fare ₹${trip.fare.toInt()} detected; waiting for Accept button")
            }
            if (app == "Ola") {
                olaPoll(pkg, startedNs)
            } else if (disabledAcceptSeen) {
                TurboRuntime.observeTrip(pkg, trip.fare, true, "Offer waiting for its accept timer")
            }
            return false
        }

        return evaluateAndActOnOffer(app, pkg, scan, trip, acceptNode, acceptWords, startedNs, bestOfferRoot)
        } finally {
            if (app != "Uber") {
                lastScanCompletedMs = SystemClock.uptimeMillis()
            }
        }
    }

    private fun evaluateAndActOnOffer(
        app: String,
        pkg: String,
        scan: Scan,
        trip: RideParser.Trip,
        acceptNode: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long,
        windowRoot: AccessibilityNodeInfo? = null,
        nodeAlreadyFresh: Boolean = false
    ): Boolean {
        if (app == "Rapido") rapidoTabFallbackUntilMs = 0L
        val st = stateFor(app)
        if (!st.sent) {
            st.scanMs = ((System.nanoTime() - startedNs).coerceAtLeast(0L)) / 1_000_000L
        }
        val tripKey = offerTripKey(app, trip)
        if (tripKey != st.seenKey || (!st.sent && System.currentTimeMillis() - st.seenAt > 3_000L) || System.currentTimeMillis() - st.seenAt > 20_000L) {
            st.seenKey = tripKey
            st.seenAt = System.currentTimeMillis()
        }

        if (st.sent && tripKey == st.key) {
            noteAcceptingOrTaken(app, scan.texts, acceptNode)
            if (tripKey != st.takenKey) {
                retryIfNeeded(acceptNode, app, pkg)
            }
            return true
        }

        val fareEligible = TurboRuntime.shouldAccept(
            pkg, trip.fare, trip.pickupKm, trip.airport, trip.longTrip, trip.surge, trip.displayedFarePerKm, trip.tripKm
        )
        val gotoEligible = !TurboRuntime.gotoEnabled || TurboRuntime.gotoAreas.isEmpty() ||
            PlaceMatch.matchesTrip(trip.pickupAddr, trip.dropAddr, scan.texts, TurboRuntime.gotoAreas)
        if (!fareEligible || !gotoEligible) {
            val reason = if (!fareEligible) {
                TurboRuntime.skipReason(
                    pkg, trip.fare, trip.pickupKm, trip.tripKm, trip.displayedFarePerKm,
                    trip.airport, trip.longTrip, trip.surge
                )
            } else {
                "Outside Go-To areas (${TurboRuntime.gotoAreas.joinToString(", ")})"
            }
            if (app == "Rapido") {
                markQueuedTabFareTried(pkg, trip.fare)
                if (!st.sent) {
                    st.clearRecentTap()
                    TurboRuntime.clearPendingAcceptance(pkg)
                    RideStore.get(this).expirePendingOffers("Rapido", "Superseded by skipped/declined offer ₹${trip.fare.toInt()}")
                }
            }
            if (TurboRuntime.autoDecline && !RideParser.fareLooksWrong(trip.fare, trip.tripKm)) {
                st.pendingOfferKey = ""
                tryAutoDecline(app, pkg, scan, acceptNode, tripKey, trip, acceptWords, reason)
                Log.i("ServiceCore", "$app fare=${trip.fare} SKIPPED: $reason")
            } else {
                val nowSkipMs = SystemClock.uptimeMillis()
                if (tripKey != st.lastSkippedKey || nowSkipMs - st.lastSkippedAt > 5_000L) {
                    st.lastSkippedKey = tripKey
                    st.lastSkippedAt = nowSkipMs
                    st.pendingOfferKey = ""
                    TurboRuntime.observeTrip(pkg, trip.fare, true, "Offer ₹${trip.fare.toInt()} skipped ($reason)")
                    RideStore.get(this).recordOffer(app, trip, "SKIPPED", reason)
                    Log.i("ServiceCore", "$app fare=${trip.fare} SKIPPED: $reason")
                }
            }
            return false
        }

        FloatingOverlayController.noteCardSeen()
        if (app == "Ola") {
            val label = nodeText(acceptNode).ifBlank { btnLabel(acceptNode) }
            if (OlaCountdown.counting(label)) {
                TurboRuntime.observeTrip(pkg, trip.fare, true, "Ola ₹${trip.fare.toInt()}: waiting for countdown ($label)")
                olaArm(pkg, tripKey, acceptNode, trip, startedNs)
                return true
            }
        }

        var actNode = acceptNode
        var nodeReady = if (nodeAlreadyFresh) {
            runCatching { actNode.isVisibleToUser && actNode.isEnabled }.getOrDefault(false) ||
                runCatching { actNode.refresh() && actNode.isVisibleToUser && actNode.isEnabled }.getOrDefault(false)
        } else {
            runCatching { actNode.refresh() && actNode.isVisibleToUser && actNode.isEnabled }.getOrDefault(false)
        }
        if (!nodeReady) {
            val enabledAncestor = clickableAncestor(actNode)?.takeIf { anc ->
                val ancRect = Rect()
                runCatching { anc.refresh() && anc.isVisibleToUser && anc.isEnabled }.getOrDefault(false) &&
                    run {
                        anc.getBoundsInScreen(ancRect)
                        !ancRect.isEmpty && ancRect.top >= 0 && ancRect.bottom <= resources.displayMetrics.heightPixels &&
                            ancRect.width() >= 80 && ancRect.height() >= 36
                    }
            }
            if (enabledAncestor != null) {
                actNode = enabledAncestor
                nodeReady = true
            }
        }
        if (!nodeReady && windowRoot != null) {
            val freshAccept = findFreshEnabledAccept(windowRoot, pkg, acceptWords, actNode.viewIdResourceName)
            if (freshAccept != null) {
                actNode = freshAccept
                nodeReady = true
            }
        }
        if (!nodeReady) {
            notePendingUnacceptedOffer(app, tripKey, trip.fare, "Accept button disabled/invisible")
            TurboRuntime.observeTrip(pkg, trip.fare, true, "$app accept button is not enabled yet")
            kickAgain(app, pkg)
            return false
        }

        if (!TurboRuntime.tryClaimTrip(pkg, trip)) {
            return true
        }

        st.pendingOfferKey = ""
        executeAccept(actNode, app, pkg, tripKey, trip, startedNs, alreadyVerified = true)
        return true
    }

    private fun findFreshEnabledAccept(
        root: AccessibilityNodeInfo,
        pkg: String,
        acceptWords: Array<String>,
        preferredViewId: String?
    ): AccessibilityNodeInfo? {
        runCatching { root.refresh() }
        val candidates = ArrayList<AccessibilityNodeInfo>()
        if (!preferredViewId.isNullOrBlank()) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(preferredViewId) }.getOrNull().orEmpty()
            candidates.addAll(byId)
        }
        if (candidates.none { it.isVisibleToUser && it.isEnabled }) {
            candidates.addAll(
                findFastAcceptByWords(pkg, root, acceptWords, FAST_ACCEPT_WORDS)
            )
        }
        return bestButton(candidates, allowDisabled = false)?.takeIf { node ->
            val rect = Rect()
            node.isVisibleToUser && node.isEnabled && run {
                node.getBoundsInScreen(rect)
                !rect.isEmpty && rect.top >= 0 && rect.bottom <= resources.displayMetrics.heightPixels &&
                    rect.width() >= 80 && rect.height() >= 36
            }
        }
    }

    private fun fastExtractFare(
        root: AccessibilityNodeInfo,
        skipRupeeLookup: Boolean = false,
        prefetchedRupees: List<AccessibilityNodeInfo>? = null
    ): Double {
        val rupees = when {
            prefetchedRupees != null -> prefetchedRupees
            skipRupeeLookup -> emptyList()
            else -> runCatching { root.findAccessibilityNodeInfosByText("₹") }.getOrNull().orEmpty()
        }
        val candidates = if (rupees.isNotEmpty()) rupees else {
            runCatching { root.findAccessibilityNodeInfosByText("Rs") }.getOrNull().orEmpty()
        }
        if (candidates.isEmpty() || candidates.size > 12) return -1.0
        for (node in candidates) {
            val txt = nodeText(node).trim()
            val parent = node.parent
            if (parent != null) {
                val sibBuilder = StringBuilder()
                for (i in 0 until parent.childCount) {
                    val s = nodeText(parent.getChild(i)).trim()
                    if (s.isNotEmpty()) sibBuilder.append(s).append(' ')
                }
                val sibCtx = sibBuilder.toString()
                if (RideParser.isNonTripPromo(sibCtx) || RideParser.isHeaderNonFare(sibCtx)) continue
            }
            if (txt.equals("₹")) {
                if (parent == null) continue
                var foundCurrency = false
                for (i in 0 until parent.childCount) {
                    val child = parent.getChild(i) ?: continue
                    if (!foundCurrency) {
                        if (child == node) foundCurrency = true
                    } else {
                        val nextTxt = nodeText(child).trim()
                        if (nextTxt.matches(Regex("^[0-9]+(?:\\.[0-9]+)?$"))) {
                            val after = if (i + 1 < parent.childCount) nodeText(parent.getChild(i + 1)).trim() else ""
                            if (!after.startsWith("/")) {
                                val v = nextTxt.toDoubleOrNull()
                                if (v != null && v in 10.0..4999.99) return v
                            }
                        } else if (nextTxt.isNotEmpty()) {
                            break
                        }
                    }
                }
            } else {
                val parsed = RideParser.parse(listOf(txt))
                if (parsed.fare in 10.0..4999.99) return parsed.fare
            }
        }
        return -1.0
    }

    private fun isOlaDevOptionsDialog(texts: List<String>): Boolean {
        return texts.any {
            it.contains("Developer Option Enabled", ignoreCase = true) ||
                it.contains("disable developer options", ignoreCase = true)
        }
    }

    private fun scanRoot(
        root: AccessibilityNodeInfo,
        maxNodes: Int = 320,
        skipRapidoLeftTabs: Boolean = false
    ): Scan {
        val nodes = ArrayList<AccessibilityNodeInfo>(128)
        val texts = ArrayList<String>(128)
        val tabRect = if (skipRapidoLeftTabs) Rect() else null
        val dm = if (skipRapidoLeftTabs) resources.displayMetrics else null
        val screenW = dm?.widthPixels?.coerceAtLeast(1) ?: 0
        val screenH = dm?.heightPixels?.coerceAtLeast(1) ?: 0
        collectScan(root, maxNodes, 0, nodes, texts, skipRapidoLeftTabs, tabRect, screenW, screenH)
        return Scan(nodes, texts)
    }

    private fun collectScan(
        node: AccessibilityNodeInfo,
        maxNodes: Int,
        depth: Int,
        nodes: ArrayList<AccessibilityNodeInfo>,
        texts: ArrayList<String>,
        skipRapidoLeftTabs: Boolean = false,
        tabRect: Rect? = null,
        screenW: Int = 0,
        screenH: Int = 0
    ) {
        if (nodes.size >= maxNodes || depth > 48) return
        if (skipRapidoLeftTabs && depth > 0 && node.isClickable && tabRect != null && screenW > 0) {
            node.getBoundsInScreen(tabRect)
            if (!tabRect.isEmpty &&
                tabRect.left <= (screenW * 0.08f).toInt() &&
                tabRect.right <= (screenW * 0.25f).toInt() &&
                tabRect.top >= (screenH * 0.09f).toInt() &&
                tabRect.bottom <= (screenH * 0.85f).toInt() &&
                tabRect.width() >= 24 &&
                tabRect.height() >= 24
            ) {
                val tabFareOk = if (node.childCount == 0) {
                    val leaf = nodeText(node).trim()
                    leaf.isNotEmpty() && RapidoTabRanker.tabFare(listOf(leaf)) >= 10.0
                } else {
                    RapidoTabRanker.tabFare(collectSmallTexts(node, maxNodes = 8)) >= 10.0
                }
                if (tabFareOk) {
                    return
                }
            }
        }
        nodes.add(node)
        val t = node.text?.toString()
        val d = if (t.isNullOrEmpty()) node.contentDescription?.toString() else null
        val childTextStart = texts.size
        if (!t.isNullOrEmpty()) {
            texts.add(t)
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (nodes.size >= maxNodes) break
            node.getChild(i)?.let { child ->
                collectScan(child, maxNodes, depth + 1, nodes, texts, skipRapidoLeftTabs, tabRect, screenW, screenH)
            }
        }
        // Only emit contentDescription when node.text is absent and child nodes did not already emit overlapping text
        // (avoids TalkBack wrapper duplication on Uber cards).
        if (t.isNullOrEmpty() && !d.isNullOrEmpty()) {
            val childrenSlice = if (childCount > 0 && texts.size > childTextStart) {
                texts.subList(childTextStart, texts.size)
            } else emptyList()
            if (!shouldSkipParentDescription(d, childrenSlice)) {
                texts.add(childTextStart, d)
            }
        }
    }

    private fun findAccept(
        root: AccessibilityNodeInfo,
        scan: Scan,
        app: String,
        pkg: String,
        hasDistances: Boolean
    ): AccessibilityNodeInfo? {
        if (app == "Uber") {
            var bestScore = 0
            var bestUber: AccessibilityNodeInfo? = null
            for (node in scan.nodes) {
                val id = node.viewIdResourceName ?: continue
                val score = UberIds.score(
                    id,
                    node.text?.toString(),
                    node.contentDescription?.toString(),
                    node.isEnabled,
                    node.isVisibleToUser,
                    node.isClickable
                )
                if (score > bestScore) {
                    bestScore = score
                    bestUber = node
                }
            }
            if (bestUber != null) {
                learnedWord[pkg] = "id:${bestUber.viewIdResourceName}"
                return bestUber
            }
        }

        if (app == "Ola") {
            for (node in olaAcceptNodesById(pkg, root, requireVisible = false)) {
                val label = btnLabel(node).trim()
                if (!ButtonText.isDialogAck(label) && !ButtonText.isDecline(label)) {
                    return node
                }
            }
        }

        val keywords = TurboRuntime.effectiveKeywordsFor(pkg)
        val combined = LinkedHashSet<String>()
        learnedWord[pkg]?.takeIf { !it.startsWith("id:") }?.let { combined.add(it) }
        keywords.forEach { if (it.isNotBlank()) combined.add(it.trim()) }
        FAST_ACCEPT_WORDS.forEach { combined.add(it) }

        // Read node labels once; avoid rebuilding and rechecking each label for every keyword.
        val labels = scan.nodes.asSequence()
            .filter { it.isVisibleToUser }
            .map { node -> node to "${node.text?.toString().orEmpty()} ${node.contentDescription?.toString().orEmpty()}" }
            .filter { (_, label) -> label.isNotBlank() && !ButtonText.isDecline(label) && !ButtonText.isNonButtonLabel(label) }
            .toList()
        for (word in combined) {
            val picked = bestButton(labels.asSequence()
                .filter { (_, label) -> ButtonText.matches(label, word) }
                .map { it.first }
                .toList())
            if (picked != null) {
                learnedWord[pkg] = word
                return picked
            }
        }
        // Ola/Rapido can expose the accept control through the native text
        // index while the small speed scan misses that node. Search that
        // index before using any geometric fallback, and only accept a
        // visible/enabled accept-labelled control.
        if (app == "Ola" || app == "Rapido") {
            val nativeFallback = findFastAcceptByWords(
                pkg,
                root,
                keywords,
                FAST_ACCEPT_WORDS
            )
            val picked = bestButton(nativeFallback)
            if (picked != null) {
                learnedWord[pkg] = btnLabel(picked).trim()
                return picked
            }
        }

        // Native text lookup only if scanRoot hit its 140-node cap; otherwise scan.nodes already holds the full tree.
        if (scan.nodes.size >= 140) {
            val fallbackWords = listOfNotNull(learnedWord[pkg]?.takeIf { !it.startsWith("id:") }) + FAST_ACCEPT_WORDS
            for (word in fallbackWords) {
                val nativeHits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
                val picked = bestButton(nativeHits.filter { it.isVisibleToUser && !ButtonText.isDecline(btnLabel(it)) && !ButtonText.isNonButtonLabel(btnLabel(it)) })
                if (picked != null) {
                    learnedWord[pkg] = word
                    return picked
                }
            }
        }

        if (hasDistances) {
            return wideButton(scan)
        }
        return null
    }

    private fun hasDisabledAccept(scan: Scan, app: String, acceptWords: Array<String>): Boolean {
        return scan.nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val vid = node.viewIdResourceName.orEmpty()
            val label = "${node.text?.toString().orEmpty()} ${node.contentDescription?.toString().orEmpty()}"
            if (ButtonText.isDecline(label) || OutcomeText.isPending(label)) return@any false
            val isAcceptCandidate = ButtonText.isAccept(label, acceptWords) ||
                (app == "Uber" && vid.contains("accept", ignoreCase = true)) ||
                (app == "Ola" && (vid.endsWith("btn_accept") || vid.endsWith("dl_button_positive")) && !ButtonText.isDialogAck(label))
            if (!isAcceptCandidate) return@any false
            !node.isEnabled || clickableAncestor(node)?.isEnabled == false
        }
    }

    private fun wideButton(scan: Scan): AccessibilityNodeInfo? {
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val minCenterY = (screenH * 0.35f).toInt()
        val lowerHalfY = (screenH * 0.50f).toInt()
        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        for (node in scan.nodes) {
            if (!node.isClickable || !node.isVisibleToUser || !node.isEnabled ||
                node.packageName?.toString() == packageName
            ) continue
            node.getBoundsInScreen(rect)
            if (rect.centerY() < minCenterY) continue
            if (rect.width() >= screenW * 0.30 && rect.height() in 24..(screenH * 0.16).toInt()) {
                val lbl = btnLabel(node).lowercase(Locale.ROOT)
                if (ButtonText.isDecline(lbl) || ButtonText.isNonButtonLabel(lbl) ||
                    ButtonText.isDialogAck(lbl) ||
                    OutcomeText.isPostAccept(lbl) || OutcomeText.isPending(lbl) ||
                    lbl.contains("view all") || lbl.contains('₹') ||
                    lbl.contains("google") || lbl.contains("map") || lbl.contains("navi") ||
                    lbl.contains("setting") || lbl.contains("more option") ||
                    lbl.contains("plan") || lbl.contains("recharge") ||
                    lbl.contains("choose") || lbl.contains("select")
                ) {
                    continue
                }
                if (rect.left < 0 || rect.right > screenW || rect.bottom > screenH - 24) {
                    continue
                }
                var score = (minOf(rect.width(), (screenW * 0.65f).toInt()) * 40) / screenW
                if (rect.centerY() >= lowerHalfY) score += 200
                score += (rect.centerY() * 60) / screenH
                if (rect.left >= (screenW * 0.35f).toInt() && rect.centerX() >= (screenW * 0.52f).toInt()) {
                    score += 180
                }
                if (lbl.isNotBlank()) score += 100 else if (rect.centerY() < lowerHalfY) score -= 150
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
        }
        return best
    }

    private fun bestButton(candidates: List<AccessibilityNodeInfo>, allowDisabled: Boolean = false): AccessibilityNodeInfo? {
        return rankedButtons(candidates, allowDisabled).firstOrNull()
    }

    private fun rankedButtons(candidates: List<AccessibilityNodeInfo>, allowDisabled: Boolean = false): List<AccessibilityNodeInfo> {
        if (candidates.isEmpty()) return emptyList()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val minBtnW = (dm.density * 48).toInt().coerceAtLeast(80)
        val minTopY = (screenH * 0.25f).toInt()
        val minLowerY = (screenH * 0.45f).toInt()
        val ranked = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        val seen = HashSet<String>()
        val rect = Rect()
        val ancRect = Rect()
        for (node in candidates) {
            if (!node.isVisibleToUser || (!allowDisabled && !node.isEnabled)) continue
            val label = btnLabel(node).lowercase(Locale.ROOT)
            if (ButtonText.isDecline(label) || ButtonText.isNonButtonLabel(label) || OutcomeText.isPending(label) || node.packageName?.toString() == packageName
            ) {
                continue
            }
            val anc = if (node.isClickable) node else clickableAncestor(node)
            var target = node
            node.getBoundsInScreen(rect)
            if (anc != null && anc !== node && anc.isVisibleToUser && (allowDisabled || anc.isEnabled)) {
                anc.getBoundsInScreen(ancRect)
                if (!ancRect.isEmpty && (rect.isEmpty || ancRect.width() > rect.width())) {
                    rect.set(ancRect)
                    target = anc
                }
            }
            if (!rect.isEmpty) {
                if (rect.centerY() < minTopY) continue
                // Skip off-edge/peeking carousel fragments or tiny icons (e.g. x >= screenW - 40),
                // after resolving clickable button ancestor bounds so narrow inner "Accept" TextViews still pass.
                if (rect.width() < minBtnW || rect.centerX() <= 40 || rect.centerX() >= screenW - 40 ||
                    rect.right <= 80 || rect.left >= screenW - 80
                ) {
                    continue
                }
            }
            val key = "${target.viewIdResourceName}|$label|${rect.left},${rect.top},${rect.right},${rect.bottom}"
            if (!seen.add(key)) continue
            var score = 0
            if (anc != null) score += 100
            if (label.length <= 28) score += 50
            if (!rect.isEmpty && rect.centerY() >= minLowerY) score += 80
            if (!rect.isEmpty && rect.width() >= (screenW * 0.25f).toInt() && rect.left >= 0 && rect.right <= screenW) score += 60
            ranked.add(score to target)
        }
        return ranked.sortedByDescending { it.first }.map { it.second }
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun executeAccept(
        node: AccessibilityNodeInfo,
        app: String,
        pkg: String,
        tripKey: String,
        trip: RideParser.Trip,
        startedNs: Long,
        alreadyVerified: Boolean = false
    ) {
        executeAcceptNow(node, app, pkg, tripKey, trip, startedNs, alreadyVerified)
    }

    private fun executeAcceptNow(
        node: AccessibilityNodeInfo,
        app: String,
        pkg: String,
        tripKey: String,
        trip: RideParser.Trip,
        startedNs: Long,
        alreadyVerified: Boolean = false
    ) {
        if (!alreadyVerified) {
            val buttonReady = runCatching {
                node.refresh() && node.isVisibleToUser && node.isEnabled
            }.getOrDefault(false)
            if (!buttonReady) {
                TurboRuntime.clearTripClaim()
                TurboRuntime.observeTrip(pkg, trip.fare, true, "$app accept button is not enabled yet")
                return
            }
        }
        val st = stateFor(app)
        val waitMs = maxOf(0L, TapPolicy.UBER_ONE_WAIT_MS - ((System.nanoTime() - startedNs) / 1_000_000L))
        val via = if (HelperTap.available()) "Helper touch" else "Accessibility tap"
        st.key = tripKey
        st.pkg = pkg
        st.fare = trip.fare
        st.pickupKm = trip.pickupKm
        st.tripKm = trip.tripKm
        st.pickupAddr = trip.pickupAddr
        st.dropAddr = trip.dropAddr
        st.uberMatched = false
        st.sent = true
        st.sentAt = System.currentTimeMillis()
        st.lastTapAt = st.sentAt
        st.takenKey = ""
        st.lostKey = ""
        st.btn = node
        st.touchSerial++
        val serial = st.touchSerial

        if (app == "Uber") {
            st.tapCount = 0
            noteUberSpot(node, tripKey)
            TurboRuntime.armPendingAcceptance(
                pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm, 0L,
                pickupAddr = trip.pickupAddr, dropAddr = trip.dropAddr
            )
            uberOneFirstTap(serial, tripKey, pkg, node, startedNs, waitMs, alreadyVerified = alreadyVerified)
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            st.speedMs = elapsedMs
            st.tapLabel = btnLabel(node)
        st.lastTapBtn = st.tapLabel.orEmpty().take(18)
            val fgAtStart = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            st.navAtStart = DriverApps.isNavApp(fgAtStart)
            uberTripAtStart = uberTripShowing(pkg)
            TurboRuntime.lastSpeedMs = elapsedMs
            TurboRuntime.lastFare = trip.fare
            st.rideId = RideStore.get(this).recordOffer(
                app = app,
                trip = trip,
                state = "TAPPED",
                reason = if (waitMs > 0L) "Uber settle wait (${waitMs}ms)" else "$via sent (${elapsedMs}ms)",
                speedMs = elapsedMs
            )
            st.rememberTapped(st.rideId, trip.fare, trip.pickupKm, trip.tripKm, elapsedMs, trip.pickupAddr, trip.dropAddr)
            scheduleCompleteDetails(app, pkg, st.rideId, trip)
            Log.i("ServiceCore", "Uber fare=${trip.fare} queue=${st.eventQueueMs}ms scan=${st.scanMs}ms wait=${waitMs}ms btn=${st.tapLabel.orEmpty().take(24)} id=${node.viewIdResourceName.orEmpty()}")
            if (waitMs > 0L) {
                TurboRuntime.observeTrip(pkg, trip.fare, true, "Uber card detected; waiting ${waitMs}ms to settle")
            }
            pollCard(serial, app, pkg, 0)
            uberHandler.postDelayed({ resolveCheck(serial, app, pkg, tripKey) }, 5500L)
            refreshPill(this)
            return
        }

        val preBtnLabel = btnLabel(node)
        val dispatchStartedNs = System.nanoTime()
        if (st.lastCardDoneNs > 0L) {
            st.lastEvalMs = (dispatchStartedNs - st.lastCardDoneNs).coerceAtLeast(0L) / 1_000_000L
        }
        // Instant 0ms H-tap for Ola (backed immediately by olaRapid timed retries); timed press elsewhere.
        val useZeroHold = app == "Ola" && HelperTap.available()
        val sent = performClickOrTouch(node, app, tapIdx = 0, zeroHold = useZeroHold, skipRefresh = alreadyVerified)
        val dispatchMs = (System.nanoTime() - dispatchStartedNs) / 1_000_000L
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        st.speedMs = elapsedMs
        st.lastDispatchMs = dispatchMs
        st.tapCount = 1
        if (app == "Ola") {
            olaRapid(pkg, tripKey, node)
        }
        st.tapLabel = btnLabel(node).ifBlank { preBtnLabel }
        st.lastTapBtn = st.tapLabel.orEmpty().take(18)
        st.lastTapVid = node.viewIdResourceName.orEmpty().substringAfter(":id/", node.viewIdResourceName.orEmpty()).take(40)
        val resolvedVia = st.lastTapVia.ifBlank { via }
        val fgAtStart = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        st.navAtStart = DriverApps.isNavApp(fgAtStart)
        TurboRuntime.lastSpeedMs = elapsedMs
        TurboRuntime.lastFare = trip.fare
        st.rideId = RideStore.get(this).recordOffer(
            app = app,
            trip = trip,
            state = if (sent) "TAPPED" else "MISSED",
            reason = if (sent) "q ${st.eventQueueMs}ms; s ${st.scanMs}ms; $resolvedVia d ${dispatchMs}ms" else "Tap dispatch failed ($resolvedVia; q ${st.eventQueueMs}ms; s ${st.scanMs}ms)",
            speedMs = elapsedMs
        )
        if (sent) {
            st.rememberTapped(st.rideId, trip.fare, trip.pickupKm, trip.tripKm, elapsedMs, trip.pickupAddr, trip.dropAddr)
            scheduleCompleteDetails(app, pkg, st.rideId, trip)
            TurboRuntime.armPendingAcceptance(
                pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm, elapsedMs,
                rideId = st.rideId, pickupAddr = trip.pickupAddr, dropAddr = trip.dropAddr
            )
            val e2eMs = st.eventQueueMs + elapsedMs
            TurboRuntime.observeTrip(pkg, trip.fare, true, "q ${st.eventQueueMs}ms; s ${st.scanMs}ms; $resolvedVia d ${dispatchMs}ms; confirmation pending")
            logTripConsole("TAP", app, st, "d=${dispatchMs}ms proc=${elapsedMs}ms e2e=${e2eMs}ms")
            if (e2eMs > 80L) {
                emitTelemetryOnce(
                    app,
                    "slow:$tripKey",
                    trip.fare,
                    "Slow ${e2eMs}ms e2e (>80ms target; q ${st.eventQueueMs}ms + s ${st.scanMs}ms + d ${dispatchMs}ms) via $resolvedVia",
                    dispatchMs
                )
            }
        } else {
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Tap dispatch failed ($resolvedVia)")
            recordMissedTelemetry(app, trip.fare, "Tap dispatch failed ($resolvedVia)", dispatchMs)
        }

        pollCard(serial, app, pkg, 0)
        engHandler.postDelayed({ resolveCheck(serial, app, pkg, tripKey) }, 4500L)
        refreshPill(this)
    }

    private fun performClickOrTouch(
        node: AccessibilityNodeInfo,
        app: String,
        tapIdx: Int,
        zeroHold: Boolean = false,
        skipRefresh: Boolean = false
    ): Boolean {
        val st = stateFor(app)
        if (!isSafeFastInMemory()) {
            st.lastTapVia = "UnsafePause"
            return false
        }
        val rect = Rect()
        val rectBefore = Rect()
        node.getBoundsInScreen(rectBefore)
        if (!skipRefresh && (!zeroHold || app != "Ola" || tapIdx > 0)) {
            runCatching { node.refresh() }
            node.getBoundsInScreen(rect)
        } else {
            rect.set(rectBefore)
            if (rect.isEmpty || rect.left < 0 || rect.top < 0) {
                runCatching { node.refresh() }
                node.getBoundsInScreen(rect)
            }
        }
        if ((rect.isEmpty || rect.left < 0 || rect.top < 0) &&
            !rectBefore.isEmpty && rectBefore.left >= 0 && rectBefore.top >= 0
        ) {
            rect.set(rectBefore)
        }
        val dm = resources.displayMetrics
        val validBounds = !rect.isEmpty && rect.left >= 0 && rect.top >= 0
        var x = if (validBounds) rect.centerX() else 0
        var y = if (validBounds) rect.centerY() else 0
        val onScreenBounds = validBounds && isSafeTapPoint(x, y, dm.widthPixels, dm.heightPixels)
        val canTapCoords = onScreenBounds
        st.lastTapBounds = if (validBounds) "${rect.left},${rect.top},${rect.right},${rect.bottom}" else ""
        var safeYResolved = !validBounds
        fun resolvedY(): Int {
            if (!safeYResolved) {
                y = safeY(rect, x)
                safeYResolved = true
            }
            return y
        }
        if (validBounds && app != "Ola" && tapIdx > 0 && rect.width() > 12 && rect.height() > 12) {
            val offset = TapPolicy.RAPIDO_SPOTS[tapIdx % TapPolicy.RAPIDO_SPOTS.size]
            x = (x + offset[0]).coerceIn(rect.left + 4, rect.right - 4)
            y = (resolvedY() + offset[1]).coerceIn(rect.top + 4, rect.bottom - 4)
        }

        val holdMs = if (app == "Rapido") {
            TapPolicy.RAPIDO_HOLDS[tapIdx % TapPolicy.RAPIDO_HOLDS.size]
        } else {
            TapPolicy.holdFor(app)
        }
        stateFor(app).apply {
            lastTapX = x
            lastTapY = y
        }

        fun recordLearnedTapSpot() {
            if (validBounds && tapIdx == 0) {
                val tapPkg = node.packageName?.toString().orEmpty().ifBlank { stateFor(app).pkg }
                val tapVid = node.viewIdResourceName
                val spotX = x
                val spotY = y
                bgHandler.post {
                    saveLearnedSpot(tapPkg, spotX, spotY)
                    saveLearnedViewId(tapPkg, tapVid)
                }
            }
        }

        if (!TapPolicy.touchApp(app)) {
            val clickable = findSaneClickable(node, rect)
            if (clickable != null && runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                st.lastTapVia = "ACTION_CLICK"
                recordLearnedTapSpot()
                return true
            }
        }

        if (canTapCoords && HelperTap.available()) {
            val tapY = resolvedY()
            st.lastTapY = tapY
            if (HelperTap.tapStyled(x, tapY, holdMs, zeroHold)) {
                st.lastTapVia = "HelperTap(${if (zeroHold) 0L else holdMs}ms)"
                recordLearnedTapSpot()
                return true
            }
        }

        val tapY = resolvedY()
        st.lastTapY = tapY
        var gestureSent = false
        val nowMs = SystemClock.uptimeMillis()
        if (gestureBusy.get() && nowMs - gestureAtMs > 90L) {
            gestureBusy.set(false)
        }
        if (canTapCoords && !gestureBusy.get()) {
            TurboForegroundService.clearForTap(x, tapY)
            val path = Path().apply { moveTo(x.toFloat(), tapY.toFloat()) }
            val minStroke = if (app == "Ola" || !TapPolicy.touchApp(app)) 22 else 40
            val strokeMs = maxOf(holdMs, minStroke).toLong()
            val stroke = GestureDescription.StrokeDescription(path, 0L, strokeMs)
            gestureBusy.set(true)
            gestureAtMs = nowMs
            gestureSent = runCatching {
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
            }.getOrDefault(false)
            if (!gestureSent) gestureBusy.set(false)
            if (gestureSent) {
                st.lastTapVia = "Gesture(${strokeMs}ms)"
                recordLearnedTapSpot()
                return true
            }
        }
        val clickable = findSaneClickable(node, rect)
        if (clickable == null) {
            st.lastTapVia = when {
                !canTapCoords -> "NoCoords"
                gestureBusy.get() -> "GestureBusy"
                else -> "NoClickable"
            }
            return false
        }
        val clicked = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (clicked) {
            st.lastTapVia = "ACTION_CLICK(fallback)"
            recordLearnedTapSpot()
        } else {
            st.lastTapVia = "ClickRejected"
        }
        return clicked
    }

    private fun saveLearnedSpot(pkg: String, x: Int, y: Int) {
        if (pkg.isBlank() || x <= 0) return
        val minLowerY = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        if (y < minLowerY) return
        val spot = x to y
        if (learnedSpots[pkg] == spot) return
        learnedSpots[pkg] = spot
        runCatching {
            getSharedPreferences("rf_learned_spots", MODE_PRIVATE).edit()
                .putString(pkg, "$x,$y")
                .apply()
        }
    }

    private fun loadLearnedSpot(pkg: String): Pair<Int, Int>? {
        if (pkg.isBlank()) return null
        learnedSpots[pkg]?.let { return it }
        val raw = runCatching {
            getSharedPreferences("rf_learned_spots", MODE_PRIVATE).getString(pkg, null)
        }.getOrNull() ?: return null
        val parts = raw.split(',')
        if (parts.size != 2) return null
        val x = parts[0].toIntOrNull() ?: return null
        val y = parts[1].toIntOrNull() ?: return null
        if (x <= 0 || y <= 0) return null
        val spot = x to y
        learnedSpots[pkg] = spot
        return spot
    }

    private fun saveLearnedViewId(pkg: String, viewId: String?) {
        val vid = viewId?.trim().orEmpty()
        if (pkg.isBlank() || vid.isBlank() || !vid.contains(":id/")) return
        val lower = vid.lowercase(Locale.ROOT)
        if (lower.contains("ad_") || lower.contains("promo") || lower.contains("cancel") ||
            lower.contains("decline") || lower.contains("reject") || lower.contains("close")
        ) return
        if (learnedViewIds[pkg] == vid) return
        learnedViewIds[pkg] = vid
        runCatching {
            getSharedPreferences("rf_learned_spots", MODE_PRIVATE).edit()
                .putString("vid:$pkg", vid)
                .apply()
        }
    }

    private fun loadLearnedViewId(pkg: String): String? {
        if (pkg.isBlank()) return null
        learnedViewIds[pkg]?.let { return it }
        val vid = runCatching {
            getSharedPreferences("rf_learned_spots", MODE_PRIVATE).getString("vid:$pkg", null)
        }.getOrNull()?.takeIf { it.contains(":id/") } ?: return null
        learnedViewIds[pkg] = vid
        return vid
    }

    private fun findSaneClickable(node: AccessibilityNodeInfo, childRect: Rect): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && !cur.isClickable && hops < 5) {
            cur = cur.parent
            hops++
        }
        if (cur == null || !cur.isClickable) return null
        if (cur !== node && !childRect.isEmpty) {
            val pRect = Rect()
            cur.getBoundsInScreen(pRect)
            val screenH = resources.displayMetrics.heightPixels
            // Allow full-width button wrappers (like Ola ACCEPT bar), only reject huge outer screen containers.
            if (pRect.height() > (screenH * 0.45f).toInt()) {
                return null
            }
        }
        return cur
    }

    private fun safeY(rect: Rect, x: Int): Int {
        var y = rect.centerY()
        val screenH = resources.displayMetrics.heightPixels
        if (rect.bottom <= screenH - 140) return y
        var maxBottom = minOf(rect.bottom, screenH)
        runCatching { windows }.getOrNull()?.forEach { win ->
            if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                val r = Rect()
                win.getBoundsInScreen(r)
                if (r.contains(x, y) && r.top > rect.top + 6 && r.top < maxBottom) {
                    maxBottom = r.top
                }
            }
        }
        y = rect.top + (maxBottom - rect.top) / 2
        return maxOf(y, rect.top + 3)
    }

    private fun retryIfNeeded(node: AccessibilityNodeInfo, app: String, pkg: String) {
        if (app == "Uber") return
        if (app == "Ola" && olaArmKey.isNotEmpty() && olaThread?.isAlive == true) return
        val st = stateFor(app)
        if (!TurboRuntime.meetsFareBounds(pkg, st.fare)) return
        val now = System.currentTimeMillis()
        if (app == "Uber" && now - st.sentAt < TapPolicy.UBER_BLIND_MS) return
        if (now - st.sentAt > TapPolicy.GIVE_UP_MS) {
            st.sent = false
            return
        }
        val gap = TapPolicy.gapFor(app)
        val maxTaps = TapPolicy.maxTaps(app)
        if (st.tapCount >= maxTaps || now - st.lastTapAt < gap) return
        if (app == "Ola" && OlaCountdown.counting(btnLabel(node))) return
        if (!runCatching { node.refresh() && node.isVisibleToUser && node.isEnabled }.getOrDefault(false)) return
        if (performClickOrTouch(node, app, st.tapCount)) {
            st.tapCount++
            st.lastTapAt = now
            logTripConsole("RETRY_TAP", app, st, "age=${now - st.sentAt}ms")
        }
    }

    private fun olaArm(pkg: String, tripKey: String, node: AccessibilityNodeInfo, trip: RideParser.Trip, startedNs: Long) {
        val st = stateFor("Ola")
        val armId = "$tripKey@${st.seenAt}"
        if (armId == olaDoneKey) return
        val existing = olaThread
        if (armId == olaArmKey && existing != null && existing.isAlive) return
        olaArmKey = armId
        st.key = tripKey
        st.pkg = pkg
        st.fare = trip.fare
        st.pickupKm = trip.pickupKm
        st.tripKm = trip.tripKm
        st.pickupAddr = trip.pickupAddr
        st.dropAddr = trip.dropAddr
        if (!st.sent) {
            st.scanMs = ((System.nanoTime() - startedNs).coerceAtLeast(0L)) / 1_000_000L
        }
        st.lastTapBtn = nodeText(node).ifBlank { btnLabel(node) }.take(18)
        st.lastTapVid = node.viewIdResourceName.orEmpty().substringAfter(":id/", node.viewIdResourceName.orEmpty()).take(40)
        val initRect = Rect()
        runCatching { node.getBoundsInScreen(initRect) }
        if (!initRect.isEmpty && initRect.left >= 0 && initRect.top >= 0) {
            st.lastTapBounds = "${initRect.left},${initRect.top},${initRect.right},${initRect.bottom}"
            st.lastTapX = initRect.centerX()
            st.lastTapY = safeY(initRect, st.lastTapX)
        }
        Thread({
            olaWatchLoop(pkg, tripKey, armId, node, trip, startedNs, rapidOnly = false)
        }, "OlaFire").also {
            olaThread = it
            it.start()
        }
    }

    private fun olaRapid(pkg: String, tripKey: String, node: AccessibilityNodeInfo) {
        val st = stateFor("Ola")
        val armId = "$tripKey@${st.seenAt}"
        if (armId == olaDoneKey) return
        olaDoneKey = armId
        olaArmKey = armId
        Thread({
            olaWatchLoop(pkg, tripKey, armId, node, null, System.nanoTime(), rapidOnly = true)
        }, "OlaFire").also {
            olaThread = it
            it.start()
        }
    }

    private fun olaBurst(armId: String, predictedLiveNs: Long, x: Int, y: Int) {
        Thread({
            runCatching { Process.setThreadPriority(-8) }
            val startAt = predictedLiveNs - OlaCountdown.BURST_BEFORE_NS
            while (System.nanoTime() < startAt) {
                if (armId != olaArmKey || armId == olaDoneKey) return@Thread
                LockSupport.parkNanos(minOf(startAt - System.nanoTime(), OlaCountdown.ONE_AFTER_NAP_NS))
            }
            while (true) {
                val now = System.nanoTime()
                if (!OlaCountdown.inBurst(now, predictedLiveNs) || armId != olaArmKey || armId == olaDoneKey ||
                    now - olaSeenNs > OlaCountdown.ONE_CALM_NS || !isSafeFastInMemory() ||
                    !HelperTap.fastReady() || !HelperTap.tapStyled(x, y, 25, true)
                ) break
                LockSupport.parkNanos(1_000_000L)
            }
        }, "OlaBurst").start()
    }

    private fun olaWatchLoop(
        pkg: String,
        tripKey: String,
        armId: String,
        initialNode: AccessibilityNodeInfo,
        trip: RideParser.Trip?,
        startedNs: Long,
        rapidOnly: Boolean
    ) {
        runCatching { Process.setThreadPriority(-8) }
        val startElapsed = SystemClock.elapsedRealtime()
        val words = TurboRuntime.effectiveKeywordsFor(pkg)
        var currentNode = initialNode
        var misses = 0
        var staleNonLive = 0
        var prevSeconds = -1
        var oneSeenNs = 0L
        var predictedLiveNs = 0L
        var lastCountingSeenNs = 0L
        var tapped = rapidOnly
        var firedAtNs = if (rapidOnly) System.nanoTime() else 0L
        var lastTapNs = firedAtNs
        var preTaps = 0
        var burstStarted = false
        var backupIdx = 0
        val tmpRect = Rect()
        val lastBoundsRect = Rect()
        runCatching { initialNode.getBoundsInScreen(tmpRect) }
        var tapX = if (!tmpRect.isEmpty && tmpRect.left >= 0 && tmpRect.top >= 0) tmpRect.centerX() else 0
        var tapY = if (tapX > 0) safeY(tmpRect, tapX) else 0
        if (tapX > 0 && tapY > 0) lastBoundsRect.set(tmpRect)

        try {
            while (armId == olaArmKey && TurboRuntime.enabled && !TurboRuntime.pause &&
                SystemClock.elapsedRealtime() - startElapsed < 25_000L
            ) {
            val refreshed = runCatching { currentNode.refresh() }.getOrDefault(false)
            if (!refreshed) {
                val replacement = findOlaButton(pkg)
                if (replacement == null) {
                    if (++misses > if (tapped) 4 else 25) {
                        if (!tapped) {
                            val missedFare = trip?.fare ?: stateFor("Ola").fare
                            recordMissedTelemetry("Ola", missedFare, "Ola countdown offer disappeared before tap (s=$prevSeconds)")
                        }
                        return
                    }
                    LockSupport.parkNanos(2_000_000L)
                    continue
                }
                currentNode = replacement
            }
            misses = 0
            val nowNs = System.nanoTime()
            olaSeenNs = nowNs
            val label = nodeText(currentNode).ifBlank { btnLabel(currentNode) }
            val isLive = OlaCountdown.live(label, words)
            val isCounting = OlaCountdown.counting(label)
            val seconds = OlaCountdown.secondsLeft(label)

            if (tapped && !isLive && !isCounting) {
                val refreshedBtn = findOlaButton(pkg)
                if (refreshedBtn != null && refreshedBtn != currentNode) {
                    val altLabel = nodeText(refreshedBtn).ifBlank { btnLabel(refreshedBtn) }
                    if (OlaCountdown.live(altLabel, words) || OlaCountdown.counting(altLabel)) {
                        currentNode = refreshedBtn
                        staleNonLive = 0
                        LockSupport.parkNanos(1_000_000L)
                        continue
                    }
                }
                val minStaleExit = if (rapidOnly && backupIdx < 2) 10 else 3
                if (++staleNonLive > minStaleExit || olaAccepting(pkg)) return
                LockSupport.parkNanos(5_000_000L)
                continue
            }
            staleNonLive = 0
            val st = stateFor("Ola")
            if (tapped && (tripKey == st.takenKey || System.nanoTime() - firedAtNs > OlaCountdown.ONE_WATCH_AFTER_NS)) return

            if (isCounting && seconds >= 0) {
                lastCountingSeenNs = nowNs
                if (predictedLiveNs == 0L) predictedLiveNs = OlaCountdown.predictedLiveNs(prevSeconds, seconds, nowNs)
                if (seconds == 1 && oneSeenNs == 0L) {
                    oneSeenNs = nowNs
                    // Some Ola builds expose the card first at "ACCEPT IN 1".
                    // Seed the same conservative final-window prediction used by
                    // oneTapNap instead of waiting for an impossible 2 -> 1 event.
                    if (predictedLiveNs == 0L) {
                        predictedLiveNs = OlaCountdown.predictedLiveFromFirstOneNs(nowNs)
                    }
                }
                prevSeconds = seconds
            }

            currentNode.getBoundsInScreen(tmpRect)
            if (!tmpRect.isEmpty && tmpRect.left >= 0 && tmpRect.top >= 0 && tmpRect != lastBoundsRect) {
                lastBoundsRect.set(tmpRect)
                tapX = tmpRect.centerX()
                tapY = safeY(tmpRect, tapX)
            }

            // LTS fast path: when the countdown is in its final second, fire as
            // soon as the same visible node is enabled. This avoids waiting for
            // one more accessibility frame where Ola may remove the offer. The
            // readiness check keeps the old pre-tap safe: disabled/stale nodes
            // are never tapped.
            // currentNode was already refreshed at the top of this loop iteration
            // (or freshly returned by findOlaButton). Only inspect visibility and
            // view ID when we are actually inside the final countdown window.
            val inFinalCountdownWindow = isCounting && seconds == 1 &&
                predictedLiveNs != 0L && nowNs >= predictedLiveNs - OlaCountdown.ONE_CLOSE_BEFORE_NS
            val countdownNodeCandidate = inFinalCountdownWindow && runCatching {
                currentNode.isVisibleToUser &&
                    !ButtonText.isDialogAck(label) &&
                    !ButtonText.isDecline(label) &&
                    OLA_ACCEPT_VIEW_IDS.any { id ->
                        currentNode.viewIdResourceName.orEmpty().substringAfter(":id/", "") == id
                    }
            }.getOrDefault(false)
            val finalCountdownReady = countdownNodeCandidate
            if ((isLive || finalCountdownReady) && tapX > 0 && tapY > 0) {
                // The label can become "Accept" one frame before the old node is
                // actually enabled. Never tap a stale/disabled countdown node:
                // resolve the live Ola ID again at the transition.
                val liveNode = if (olaNodeReady(pkg, currentNode) ||
                    (finalCountdownReady && countdownNodeCandidate)
                ) {
                    currentNode
                } else {
                    findFreshEnabledOlaButton(pkg)
                }
                if (liveNode == null) {
                    LockSupport.parkNanos(OlaCountdown.ONE_CLOSE_NS)
                    continue
                }
                if (liveNode !== currentNode) {
                    currentNode = liveNode
                    currentNode.getBoundsInScreen(tmpRect)
                    if (!tmpRect.isEmpty && tmpRect.left >= 0 && tmpRect.top >= 0) {
                        lastBoundsRect.set(tmpRect)
                        tapX = tmpRect.centerX()
                        tapY = safeY(tmpRect, tapX)
                    }
                }
                val fareForTap = trip?.fare ?: stateFor("Ola").fare
                if (!TurboRuntime.meetsFareBounds(pkg, fareForTap)) return
                if (trip != null && !TurboRuntime.meetsDistanceBounds(trip.pickupKm, trip.tripKm)) return
                if (!tapped) {
                    if (trip != null && !TurboRuntime.tryClaimTrip(pkg, trip)) {
                        return
                    }
                    olaDoneKey = armId
                    firedAtNs = nowNs
                    lastTapNs = nowNs
                    tapped = true
                    val nodeRef = currentNode
                    val st = stateFor("Ola")
                    val fareVal = trip?.fare ?: st.fare
                    val usedHelper = isSafeFastInMemory() &&
                        HelperTap.available() && HelperTap.tapStyled(tapX, tapY, 25, true)
                    olaHandler.postAtFrontOfQueue {
                        // Keep the countdown transition independent from the
                        // general engine/watchdog queue.
                        val dispatchStartedNs = System.nanoTime()
                        if (!usedHelper) {
                            performClickOrTouch(nodeRef, "Ola", 0, zeroHold = false)
                        }
                        val dispatchMs = if (usedHelper) 1L else ((System.nanoTime() - dispatchStartedNs) / 1_000_000L)
                        val doneNs = System.nanoTime()
                        val cdWaitMs = (doneNs - startedNs).coerceAtLeast(0L) / 1_000_000L
                        val elapsedMs = if (lastCountingSeenNs > 0L) {
                            ((doneNs - lastCountingSeenNs).coerceAtLeast(0L) / 1_000_000L).coerceAtLeast(dispatchMs)
                        } else {
                            cdWaitMs
                        }
                        st.key = tripKey
                        st.pkg = pkg
                        st.fare = fareVal
                        st.pickupKm = trip?.pickupKm ?: st.pickupKm
                        st.tripKm = trip?.tripKm ?: st.tripKm
                        st.pickupAddr = trip?.pickupAddr ?: st.pickupAddr
                        st.dropAddr = trip?.dropAddr ?: st.dropAddr
                        st.speedMs = elapsedMs
                        st.lastDispatchMs = dispatchMs
                        st.sent = true
                        st.sentAt = System.currentTimeMillis()
                        st.lastTapAt = st.sentAt
                        st.tapCount = 1 + preTaps
                        st.lastTapX = tapX
                        st.lastTapY = tapY
                        st.lastTapBtn = label.take(18)
                        st.lastTapVid = nodeRef.viewIdResourceName.orEmpty().substringAfter(":id/", nodeRef.viewIdResourceName.orEmpty()).take(40)
                        if (!lastBoundsRect.isEmpty) {
                            st.lastTapBounds = "${lastBoundsRect.left},${lastBoundsRect.top},${lastBoundsRect.right},${lastBoundsRect.bottom}"
                        }
                        if (usedHelper) st.lastTapVia = "HelperTap(0ms)"
                        st.tapLabel = label
                        st.takenKey = ""
                        st.lostKey = ""
                        st.btn = nodeRef
                        st.touchSerial++
                        val serial = st.touchSerial
                        val fgAtStart = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                        st.navAtStart = DriverApps.isNavApp(fgAtStart)
                        if (trip != null) {
                            val via = st.lastTapVia.ifBlank { if (usedHelper) "HelperTap(0ms)" else "Accessibility tap" }
                            st.rideId = RideStore.get(this).recordOffer("Ola", trip, "TAPPED", "$via after countdown (${elapsedMs}ms; cdWait=${cdWaitMs}ms)", elapsedMs)
                            st.rememberTapped(st.rideId, fareVal, trip.pickupKm, trip.tripKm, elapsedMs, trip.pickupAddr, trip.dropAddr)
                            scheduleCompleteDetails("Ola", pkg, st.rideId, trip)
                        }
                        logTripConsole("TAP", "Ola", st, "cdWait=${cdWaitMs}ms")
                        TurboRuntime.lastSpeedMs = elapsedMs
                        if (fareVal >= 0) TurboRuntime.lastFare = fareVal
                        TurboRuntime.armPendingAcceptance(
                            pkg, fareVal, trip?.pickupKm ?: -1.0, trip?.displayedFarePerKm ?: -1.0, elapsedMs,
                            rideId = st.rideId, pickupAddr = trip?.pickupAddr, dropAddr = trip?.dropAddr
                        )
                        TurboRuntime.observeTrip(pkg, fareVal, true, "Countdown ended; tap fired (${elapsedMs}ms)")
                        refreshPill(this)
                        pollCard(serial, "Ola", pkg, 0)
                        engHandler.postDelayed({ resolveCheck(serial, "Ola", pkg, tripKey) }, 4500L)
                    }
                } else {
                    val scheduledDue = OlaCountdown.oneTapBackupDue(backupIdx, nowNs, lastTapNs)
                    val extraDue = backupIdx >= OlaCountdown.ONE_BACKUP_GAP_NS.size &&
                        backupIdx < 8 && nowNs - lastTapNs >= 500_000_000L
                    if (scheduledDue || extraDue) {
                        if (olaAccepting(pkg)) return
                        backupIdx++
                        lastTapNs = nowNs
                        st.tapCount++
                        st.lastTapAt = System.currentTimeMillis()
                        if (HelperTap.available()) {
                            HelperTap.tapStyled(tapX, tapY, TapPolicy.holdFor("Ola"), false)
                        } else {
                            val nodeRef = currentNode
                            olaHandler.postAtFrontOfQueue { performClickOrTouch(nodeRef, "Ola", backupIdx, zeroHold = false) }
                        }
                    }
                }
            }

            val napNs = if (tapped) {
                OlaCountdown.ONE_AFTER_NAP_NS
            } else if (isLive) {
                OlaCountdown.ONE_CLOSE_NS
            } else if (seconds >= 2) {
                OlaCountdown.napNanos(seconds, SystemClock.elapsedRealtime() - startElapsed)
            } else {
                OlaCountdown.oneTapNap(seconds, System.nanoTime(), oneSeenNs, predictedLiveNs)
            }
            LockSupport.parkNanos(napNs)
            }
        } finally {
            if (olaArmKey == armId) olaArmKey = ""
        }
    }

    private fun olaAcceptNodesById(
        pkg: String,
        root: AccessibilityNodeInfo,
        requireVisible: Boolean = true
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>(2)
        for (suffix in OLA_ACCEPT_VIEW_IDS) {
            val hits = runCatching {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/$suffix")
            }.getOrNull().orEmpty()
            for (node in hits) {
                if (!requireVisible || node.isVisibleToUser) {
                    out.add(node)
                }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun findOlaButton(pkg: String): AccessibilityNodeInfo? {
        for (root in collectRoots(pkg, null)) {
            for (btn in olaAcceptNodesById(pkg, root, requireVisible = false)) {
                val lbl = btnLabel(btn).trim()
                if (!ButtonText.isDialogAck(lbl) && !ButtonText.isDecline(lbl)) return btn
            }
            for (word in FAST_ACCEPT_WORDS + TurboRuntime.effectiveKeywordsFor(pkg)) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull() ?: continue
                val best = bestButton(hits, allowDisabled = true)
                if (best != null && btnLabel(best).trim().length <= 24) return best
            }
        }
        return null
    }

    private fun olaNodeReady(pkg: String, node: AccessibilityNodeInfo): Boolean {
        return runCatching {
            node.refresh() && node.isVisibleToUser && node.isEnabled &&
                !ButtonText.isDialogAck(btnLabel(node)) && !ButtonText.isDecline(btnLabel(node))
        }.getOrDefault(false)
    }

    private fun findFreshEnabledOlaButton(pkg: String): AccessibilityNodeInfo? {
        // The active window is the freshest and cheapest source at the
        // countdown -> Accept transition. Only fall back to other windows if
        // the active root has no live enabled Ola button.
        val active = runCatching { rootInActiveWindow }.getOrNull()
        val roots = ArrayList<AccessibilityNodeInfo>(3)
        if (active != null && active.packageName?.toString() == pkg) roots.add(active)
        for (root in collectRoots(pkg, null)) {
            if (roots.none { it === root }) roots.add(root)
        }
        for (root in roots) {
            val node = olaAcceptNodesById(pkg, root, requireVisible = true)
                .firstOrNull { candidate ->
                    runCatching {
                        candidate.refresh() && candidate.isVisibleToUser && candidate.isEnabled &&
                            !ButtonText.isDialogAck(btnLabel(candidate)) &&
                            !ButtonText.isDecline(btnLabel(candidate))
                    }.getOrDefault(false)
                }
            if (node != null) return node
        }
        return null
    }

    private fun olaAccepting(pkg: String): Boolean {
        val markers = arrayOf(
            "Accepting", "Confirming",
            "स्वीकारत", "स्वीकार करत", "स्वीकार होत", "स्वीकार हो", "स्वीकार किया जा रहा",
            "पुष्टी करत", "पुष्टि हो", "कन्फर्म होत"
        )
        for (root in collectRoots(pkg, null)) {
            for (m in markers) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(m) }.getOrNull()
                if (!hits.isNullOrEmpty()) return true
            }
        }
        return false
    }

    private fun noteUberSpot(node: AccessibilityNodeInfo, tripKey: String) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return
        uberX = rect.centerX()
        uberY = safeY(rect, uberX)
        uberWinId = node.windowId
        uberBlindKey = tripKey
    }

    private fun uberWindowPresent(): Boolean {
        if (uberWinId < 0) return false
        val list = runCatching { windows }.getOrNull() ?: return false
        for (win in list) {
            if (win.id == uberWinId) {
                val rect = Rect()
                win.getBoundsInScreen(rect)
                return if (uberX <= 0 || uberY <= 0) !rect.isEmpty else rect.contains(uberX, uberY)
            }
        }
        return false
    }

    private fun uberOneFirstTap(
        serial: Int,
        tripKey: String,
        pkg: String,
        node: AccessibilityNodeInfo,
        startedNs: Long,
        waitMs: Long,
        alreadyVerified: Boolean = false
    ) {
        val st = stateFor("Uber")
        val action = Runnable {
            if (serial != st.touchSerial || !st.sent || tripKey != st.key || tripKey == st.takenKey) {
                return@Runnable
            }
            var targetNode: AccessibilityNodeInfo? = node
            // When waitMs == 0 and the caller already verified this node moments ago,
            // skip the redundant refresh() IPC round-trip to fire the first tap immediately.
            var visible = if (waitMs <= 0L && alreadyVerified) {
                true
            } else {
                runCatching { node.refresh() && node.isVisibleToUser && node.isEnabled }.getOrDefault(false)
            }
            if (!visible) {
                for (root in collectRoots(pkg, null)) {
                    val scan = scanRoot(root)
                    val fresh = findAccept(root, scan, "Uber", pkg, hasDistances = true)
                    if (fresh != null) {
                        targetNode = fresh
                        st.btn = fresh
                        visible = true
                        break
                    }
                }
            }
            if (visible && targetNode != null) {
                noteUberSpot(targetNode, tripKey)
            }
            if (!visible) {
                if (uberWindowPresent()) {
                    TurboRuntime.observeTrip(pkg, st.fare, true, "Uber accept button is not enabled yet")
                } else {
                    Log.i("ServiceCore", "Uber card disappeared before first tap")
                }
                return@Runnable
            }
            val ageMs = (System.nanoTime() - startedNs) / 1_000_000L
            val sent = uberOneTouch(targetNode, visible, backupIdx = 0, ageMs = ageMs)
            st.lastTapAt = System.currentTimeMillis()
            st.sentAt = st.lastTapAt
            if (sent || visible || uberWindowPresent()) {
                uberOneBackup(serial, tripKey, pkg, 0, startedNs, visible)
                uberNavWatch(tripKey, serial)
            }
            if (!sent) {
                RideStore.get(this).updateState(st.rideId, "MISSED", "Uber tap dispatch failed", ageMs)
                TurboRuntime.observeTrip(pkg, st.fare, true, "Uber tap dispatch failed")
                recordMissedTelemetry("Uber", st.fare, "Uber tap dispatch failed (${st.lastTapVia.ifBlank { "no_coords" }})", ageMs)
            }
        }
        if (waitMs <= 0L) {
            action.run()
        } else {
            uberHandler.postDelayed(action, waitMs)
        }
    }

    private fun uberOneTouch(
        node: AccessibilityNodeInfo?,
        nodeVisible: Boolean,
        backupIdx: Int,
        ageMs: Long
    ): Boolean {
        val st = stateFor("Uber")
        if (!isSafeToTap(st.pkg, requireSameForeground = false)) return false
        st.tapCount++
        val tapX = uberX
        val tapY = uberY
        st.lastTapX = tapX
        st.lastTapY = tapY
        if (node != null) {
            st.lastTapBtn = btnLabel(node).take(18)
            st.lastTapVid = node.viewIdResourceName.orEmpty().substringAfter(":id/", node.viewIdResourceName.orEmpty()).take(40)
            val b = Rect()
            node.getBoundsInScreen(b)
            if (!b.isEmpty) st.lastTapBounds = "${b.left},${b.top},${b.right},${b.bottom}"
        }
        val holdMs = TapPolicy.holdFor("Uber")
        val viaHelper = tapX > 0 && tapY > 0 &&
            HelperTap.available() && HelperTap.tap(tapX, tapY, holdMs)
        var sent = viaHelper
        if (viaHelper) st.lastTapVia = "HelperTap(${holdMs}ms)"
        if (!sent && tapX > 0 && tapY > 0) {
            val nowMs = SystemClock.uptimeMillis()
            if (gestureBusy.get() && nowMs - gestureAtMs > 90L) {
                gestureBusy.set(false)
            }
            if (!gestureBusy.get()) {
                TurboForegroundService.clearForTap(tapX, tapY)
                val path = Path().apply { moveTo(tapX.toFloat(), tapY.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, maxOf(holdMs, 40).toLong())
                gestureBusy.set(true)
                gestureAtMs = nowMs
                sent = runCatching {
                    dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
                }.getOrDefault(false)
                if (!sent) gestureBusy.set(false)
                if (sent) st.lastTapVia = "Gesture(${maxOf(holdMs, 40)}ms)"
            }
        }
        if (!sent && nodeVisible && node != null) {
            sent = performClickOrTouch(node, "Uber", backupIdx)
        }
        if (!sent && st.lastTapVia.isBlank()) st.lastTapVia = if (tapX <= 0) "NoCoords" else "GestureBusy"
        logTripConsole(if (sent) "TAP" else "TAP_FAIL", "Uber", st, "idx=$backupIdx age=${ageMs}ms")
        val mode = if (viaHelper) "Helper touch" else "Accessibility tap"
        TurboRuntime.observeTrip(st.pkg, st.fare, true, "Uber $mode sent (${ageMs}ms); waiting confirmation")
        return sent
    }

    private fun uberButtonNow(pkg: String): AccessibilityNodeInfo? {
        val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)
        val searchWords = arrayOf("Match", "मॅच", "मैच", "Accept", "Confirm")
        for (root in collectRoots(pkg, null)) {
            for (word in searchWords) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
                for (hit in hits) {
                    val label = btnLabel(hit).trim()
                    val lower = label.lowercase(Locale.ROOT)
                    if (label.isNotEmpty() && label.length < 40 &&
                        !lower.startsWith("matching") &&
                        hit.isVisibleToUser &&
                        ButtonText.isAccept(label, acceptWords)
                    ) {
                        return hit
                    }
                }
            }
        }
        return null
    }

    private fun uberOneBackup(
        serial: Int,
        tripKey: String,
        pkg: String,
        backupIdx: Int,
        startedNs: Long,
        hadVisibleNode: Boolean,
        overrideDelayMs: Long = -1L
    ) {
        if (backupIdx >= TapPolicy.UBER_ONE_BACKUPS) return
        val delayMs = if (overrideDelayMs >= 0L) overrideDelayMs else TapPolicy.UBER_ONE_GAPS_MS[backupIdx]
        val st = stateFor("Uber")
        uberHandler.postDelayed({
            if (serial != st.touchSerial || !st.sent || tripKey != st.key ||
                tripKey == st.takenKey || !uberWindowPresent()
            ) {
                return@postDelayed
            }
            if (!TurboRuntime.meetsFareBounds(pkg, st.fare)) return@postDelayed
            var btn = st.btn
            var btnVisible = btn != null && runCatching { btn.refresh() && btn.isVisibleToUser }.getOrDefault(false)
            if (!btnVisible && hadVisibleNode) {
                Log.i("ServiceCore", "Uber Match button gone after tap; skipping backup")
                return@postDelayed
            }
            if (!btnVisible) {
                val found = uberButtonNow(pkg)
                if (found != null) {
                    st.btn = found
                    btn = found
                    btnVisible = true
                }
            }
            if (btnVisible && btn != null) {
                val txt = btnLabel(btn).trim().lowercase(Locale.ROOT)
                if (ButtonText.isDecline(txt) || OutcomeText.isPending(txt) || !btn.isEnabled) {
                    return@postDelayed
                }
                noteUberSpot(btn, tripKey)
            }
            if (uberMatchingShown()) {
                return@postDelayed
            }
            val elapsedSinceTap = System.currentTimeMillis() - st.lastTapAt
            val minGap = TapPolicy.gapFor("Uber")
            if (backupIdx > 0 && elapsedSinceTap < minGap && overrideDelayMs < 0L) {
                val remMs = (minGap - elapsedSinceTap).coerceAtLeast(1L)
                uberOneBackup(serial, tripKey, pkg, backupIdx, startedNs, hadVisibleNode && btnVisible, overrideDelayMs = remMs)
                return@postDelayed
            }
            val ageMs = (System.nanoTime() - startedNs) / 1_000_000L
            uberOneTouch(btn, btnVisible, backupIdx + 1, ageMs)
            st.lastTapAt = System.currentTimeMillis()
            uberOneBackup(serial, tripKey, pkg, backupIdx + 1, startedNs, hadVisibleNode && btnVisible)
        }, delayMs)
    }

    private fun uberMatchingShown(): Boolean {
        val list = runCatching { windows }.getOrNull() ?: return false
        for (win in list) {
            if (win.id == uberWinId) {
                val root = runCatching { win.root }.getOrNull() ?: return false
                val hits = runCatching { root.findAccessibilityNodeInfosByText("Matching") }.getOrNull()
                return !hits.isNullOrEmpty()
            }
        }
        return false
    }

    private fun uberBurst(serial: Int, tripKey: String, pkg: String) {
        val gap = maxOf(TapPolicy.gapFor("Uber"), TapPolicy.holdFor("Uber") + 26L)
        val st = stateFor("Uber")
        uberHandler.postDelayed({
            if (serial != st.touchSerial || !st.sent || tripKey != st.key || tripKey != uberBlindKey ||
                tripKey == st.takenKey || st.tapCount >= TapPolicy.maxTaps("Uber") ||
                System.currentTimeMillis() - st.sentAt > TapPolicy.UBER_BLIND_MS || !uberWindowPresent()
            ) return@postDelayed
            if (!TurboRuntime.meetsFareBounds(pkg, st.fare)) return@postDelayed
            if (!isSafeToTap(pkg, requireSameForeground = false)) return@postDelayed
            if (HelperTap.available()) {
                HelperTap.tap(uberX, uberY, TapPolicy.holdFor("Uber"))
            } else {
                val liveBtn = st.btn?.takeIf { runCatching { it.refresh() && it.isVisibleToUser }.getOrDefault(false) }
                if (liveBtn != null) {
                    performClickOrTouch(liveBtn, "Uber", st.tapCount)
                } else {
                    TurboForegroundService.clearForTap(uberX, uberY)
                    val path = Path().apply { moveTo(uberX.toFloat(), uberY.toFloat()) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, TapPolicy.holdFor("Uber").toLong())
                    runCatching { dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null) }
                }
            }
            st.tapCount++
            st.lastTapAt = System.currentTimeMillis()
            uberBurst(serial, tripKey, pkg)
        }, gap)
    }

    private fun uberTripShowing(pkg: String): Boolean {
        val markers = arrayOf("Picking up", "PIN required", "Start Auto", "Start trip", "Dropping off")
        for (root in collectRoots(pkg, null)) {
            if (root.windowId == uberWinId) continue
            for (m in markers) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(m) }.getOrNull().orEmpty()
                if (hits.any { it.isVisibleToUser }) return true
            }
        }
        return false
    }

    private fun uberNavWatch(tripKey: String, serial: Int) {
        val startMs = System.currentTimeMillis()
        val st = stateFor("Uber")
        uberHandler.postDelayed(object : Runnable {
            override fun run() {
                if (serial != st.touchSerial || !st.sent || tripKey != st.key) return
                val elapsedMs = System.currentTimeMillis() - startMs
                if (elapsedMs > 60_000L) return
                val list = runCatching { windows }.getOrNull().orEmpty()
                for (win in list) {
                    if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = runCatching { win.root }.getOrNull() ?: continue
                    val wPkg = root.packageName?.toString()
                    if (DriverApps.isNavApp(wPkg)) {
                        if (!uberTripAtStart) confirmActiveBooking(st.pkg)
                        return
                    }
                    if (DriverApps.nameOf(wPkg) == "Uber") {
                        val scan = scanRoot(root, 400)
                        val acceptWords = TurboRuntime.effectiveKeywordsFor(st.pkg)
                        if (!OutcomeText.looksLikeOffer(scan.texts, acceptWords) &&
                            OutcomeText.hasStrongPostAccept(scan.texts)
                        ) {
                            if (!uberTripAtStart) confirmActiveBooking(st.pkg)
                            return
                        }
                    }
                }
                engHandler.postDelayed(this, if (elapsedMs < 18_000L) 450L else 1_200L)
            }
        }, 450L)
    }

    private fun scheduleCompleteDetails(
        app: String,
        pkg: String,
        rideId: Long,
        initialTrip: RideParser.Trip
    ) {
        if (rideId <= 0L) return
        if (!initialTrip.pickupAddr.isNullOrBlank() && !initialTrip.dropAddr.isNullOrBlank()) return
        val delays = longArrayOf(180L, 450L)
        for (delay in delays) {
            bgHandler.postDelayed({
                val roots = collectRoots(pkg, null)
                if (roots.isEmpty()) return@postDelayed
                val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)
                var bestPickup: String? = null
                var bestDrop: String? = null
                var bestTrip: RideParser.Trip? = null
                for (root in roots) {
                    val scan = scanRoot(root, 600)
                    if (scan.texts.isEmpty()) continue
                    if (scan.texts.any { OutcomeText.isLost(it) } || OutcomeText.isNonOfferScreen(scan.texts)) continue
                    val parsed = RideParser.parse(scan.texts, acceptWords)
                    val hasAnyDistance = parsed.hasDistances || parsed.pickupKm >= 0.0 || parsed.tripKm >= 0.0
                    val validOfferOrTrip = (parsed.fare >= 10.0 && hasAnyDistance) ||
                        (!OutcomeText.looksLikeOffer(scan.texts, acceptWords) && OutcomeText.hasStrongPostAccept(scan.texts))
                    if (!validOfferOrTrip) continue
                    if (bestPickup.isNullOrBlank() && !parsed.pickupAddr.isNullOrBlank()) {
                        bestPickup = parsed.pickupAddr
                    }
                    if (bestDrop.isNullOrBlank() && !parsed.dropAddr.isNullOrBlank()) {
                        bestDrop = parsed.dropAddr
                    }
                    if (bestTrip == null && (!bestPickup.isNullOrBlank() || !bestDrop.isNullOrBlank())) {
                        bestTrip = parsed
                    }
                    if (!bestPickup.isNullOrBlank() && !bestDrop.isNullOrBlank()) break
                }
                if (!bestPickup.isNullOrBlank() || !bestDrop.isNullOrBlank()) {
                    val merged = (bestTrip ?: initialTrip).copy(
                        pickupAddr = bestPickup ?: initialTrip.pickupAddr,
                        dropAddr = bestDrop ?: initialTrip.dropAddr
                    )
                    val st = stateFor(app)
                    if (st.rideId == rideId || st.lastTappedRideId == rideId) {
                        if (st.pickupAddr.isNullOrBlank() && !merged.pickupAddr.isNullOrBlank()) st.pickupAddr = merged.pickupAddr
                        if (st.dropAddr.isNullOrBlank() && !merged.dropAddr.isNullOrBlank()) st.dropAddr = merged.dropAddr
                        if (st.lastTappedPickupAddr.isNullOrBlank() && !merged.pickupAddr.isNullOrBlank()) st.lastTappedPickupAddr = merged.pickupAddr
                        if (st.lastTappedDropAddr.isNullOrBlank() && !merged.dropAddr.isNullOrBlank()) st.lastTappedDropAddr = merged.dropAddr
                    }
                    RideStore.get(this).updateDetails(rideId, merged)
                }
            }, delay)
        }
    }

    private fun handleNotice(pkg: String, lines: List<String>) {
        val uberSt = stateFor("Uber")
        if (DriverApps.isNavApp(pkg) && uberSt.sent && System.currentTimeMillis() - uberSt.sentAt < 15_000L) {
            if (lines.any { OutcomeText.isRouteLine(it) } && !uberTripAtStart) {
                confirmActiveBooking(uberSt.pkg)
                return
            }
        }
        val noticeApp = DriverApps.nameOf(pkg)
        if (noticeApp != null) {
            val st = stateFor(noticeApp)
            if (!st.sent && !TurboRuntime.hasPendingAcceptance(pkg) && !st.hasRecentTap()) return
            if (lines.any { OutcomeText.isPostAccept(it) }) {
                confirmActiveBooking(pkg)
                return
            }
            if (st.sent && lines.any { OutcomeText.isLost(it) }) {
                markLost(noticeApp, "Driver app notification: ride unavailable")
            }
            return
        }
        if (pkg == "android" || pkg == "com.android.systemui") {
            val activeEntry = appStates.entries.filter { it.value.sent && it.value.key.isNotEmpty() }
                .maxByOrNull { it.value.sentAt } ?: return
            if (lines.any { OutcomeText.isLost(it) }) {
                markLost(activeEntry.key, "Driver app notification: ride unavailable")
            }
        }
    }

    private fun noteAcceptingOrTaken(app: String, texts: List<String>, btn: AccessibilityNodeInfo) {
        val st = stateFor(app)
        if (st.key == st.takenKey || st.tapCount <= 0) return
        val currentLabel = btnLabel(btn)
        if (app != "Uber" && System.currentTimeMillis() - st.sentAt > 200L &&
            (OutcomeText.isPending(currentLabel) || OutcomeText.isPostAccept(currentLabel))
        ) {
            st.takenKey = st.key
            return
        }
        if (texts.any { OutcomeText.isPending(it) }) {
            st.takenKey = st.key
            if (app == "Uber") st.uberMatched = true
            TurboRuntime.observeTrip(st.pkg, st.fare, true, "$app processing booking...")
        }
    }

    private fun confirmActiveBooking(pkg: String) {
        val appLabel = TurboRuntime.appName(pkg)
        val st = stateFor(appLabel)
        val prePendingInfo = TurboRuntime.peekPendingAcceptance(pkg)
        val prePendingAddrs = TurboRuntime.peekPendingAddresses(pkg)
        if (st.pickupAddr.isNullOrBlank()) {
            st.pickupAddr = st.lastTappedPickupAddr?.takeIf { it.isNotBlank() }
                ?: prePendingAddrs?.first?.takeIf { it.isNotBlank() }
        }
        if (st.dropAddr.isNullOrBlank()) {
            st.dropAddr = st.lastTappedDropAddr?.takeIf { it.isNotBlank() }
                ?: prePendingAddrs?.second?.takeIf { it.isNotBlank() }
        }
        if (st.pickupKm < 0.0 && st.lastTappedPickupKm >= 0.0) st.pickupKm = st.lastTappedPickupKm
        if (st.tripKm < 0.0 && st.lastTappedTripKm >= 0.0) st.tripKm = st.lastTappedTripKm
        if (st.lastTapX <= 0 && st.lastTappedX > 0) {
            st.lastTapX = st.lastTappedX
            st.lastTapY = st.lastTappedY
        }
        if (st.lastTapBtn.isBlank() && st.lastTappedBtn.isNotBlank()) st.lastTapBtn = st.lastTappedBtn
        if (st.lastTapVia.isBlank() && st.lastTappedVia.isNotBlank()) st.lastTapVia = st.lastTappedVia
        if (st.lastTapVid.isBlank() && st.lastTappedVid.isNotBlank()) st.lastTapVid = st.lastTappedVid
        if (st.lastTapBounds.isBlank() && st.lastTappedBounds.isNotBlank()) st.lastTapBounds = st.lastTappedBounds
        if (st.tapCount <= 0 && st.lastTappedCount > 0) st.tapCount = st.lastTappedCount
        if (st.lastDispatchMs <= 0L && st.lastTappedDispatchMs > 0L) st.lastDispatchMs = st.lastTappedDispatchMs
        if (st.pickupAddr.isNullOrBlank() || st.dropAddr.isNullOrBlank()) {
            captureConfirmationDetails(pkg, appLabel, st)
        }
        val pendingInfo = prePendingInfo
        val pendingAddrs = prePendingAddrs
        val candidateRideId = when {
            st.rideId > 0L -> st.rideId
            st.hasRecentTap() -> st.lastTappedRideId
            pendingInfo != null && pendingInfo.third.second > 0L -> pendingInfo.third.second
            else -> RideStore.get(this).latestPendingRideId(appLabel, 180_000L)
        }
        val fare = when {
            st.rideId > 0L && st.fare > 0.0 -> st.fare
            st.lastTappedFare > 0.0 -> st.lastTappedFare
            pendingInfo != null && pendingInfo.first > 0.0 -> pendingInfo.first
            else -> st.fare.coerceAtLeast(0.0)
        }
        val pickupKm = when {
            st.rideId > 0L && st.pickupKm >= 0.0 -> st.pickupKm
            st.lastTappedPickupKm >= 0.0 -> st.lastTappedPickupKm
            pendingInfo != null -> pendingInfo.second
            else -> -1.0
        }
        val tripKm = if (st.rideId > 0L) st.tripKm else st.lastTappedTripKm
        val pickupAddr = st.pickupAddr?.takeIf { it.isNotBlank() }
            ?: st.lastTappedPickupAddr?.takeIf { it.isNotBlank() }
            ?: pendingAddrs?.first?.takeIf { it.isNotBlank() }
        val dropAddr = st.dropAddr?.takeIf { it.isNotBlank() }
            ?: st.lastTappedDropAddr?.takeIf { it.isNotBlank() }
            ?: pendingAddrs?.second?.takeIf { it.isNotBlank() }
        val speedMs = when {
            st.rideId > 0L && st.speedMs > 0L -> st.speedMs
            st.lastTappedSpeedMs > 0L -> st.lastTappedSpeedMs
            pendingInfo != null -> pendingInfo.third.first
            else -> 0L
        }
        val nowConfirmMs = System.currentTimeMillis()
        val rideId = if (candidateRideId > 0L || pendingInfo != null || st.sent) {
            RideStore.get(this).confirmOrInsertAccepted(
                appLabel, candidateRideId, fare, pickupKm, tripKm, speedMs, pickupAddr, dropAddr
            )
        } else {
            -1L
        }
        if (rideId > 0L) {
            if (rideId == st.lastConfirmedRideId) {
                TurboRuntime.clearPendingAcceptance(pkg)
                clearAppActive(appLabel, st)
                return
            }
            st.lastConfirmedAt = nowConfirmMs
            st.lastConfirmedRideId = rideId
            playAcceptedSound()
            VoiceAnnouncer.get(this).announceAccepted(appLabel, fare)
            FloatingOverlayController.showRideAcceptedPopup(
                appLabel, fare, pickupKm, tripKm, speedMs, pickupAddr, dropAddr, rideId
            )
            val confirmedAt = TrustedClock.nowMs(this)
            FirebaseUserRepo.publishConfirmedBooking(
                this,
                rideId,
                appLabel,
                fare,
                confirmedAt,
                pickupAddr,
                dropAddr,
                pickupKm,
                tripKm,
                speedMs
            )
            val resolvedDispatch = resolvedDispatchMs(st, speedMs)
            st.rideId = rideId
            if (st.fare <= 0.0 && fare > 0.0) st.fare = fare
            if (st.pickupKm < 0.0 && pickupKm >= 0.0) st.pickupKm = pickupKm
            if (st.tripKm < 0.0 && tripKm >= 0.0) st.tripKm = tripKm
            if (st.pickupAddr.isNullOrBlank() && !pickupAddr.isNullOrBlank()) st.pickupAddr = pickupAddr
            if (st.dropAddr.isNullOrBlank() && !dropAddr.isNullOrBlank()) st.dropAddr = dropAddr
            if (st.speedMs <= 0L && speedMs > 0L) st.speedMs = speedMs
            val confirmationDetail = diagnosticContext(st, "total=${speedMs}ms; conf=VISIBLE")
            logTripConsole("ACCEPTED", appLabel, st, "total=${speedMs}ms; conf=VISIBLE")
            FirebaseUserRepo.recordDiagnosticEvent(
                this,
                appLabel,
                fare.coerceAtLeast(0.0),
                "Accepted: $confirmationDetail",
                st.eventQueueMs,
                st.scanMs,
                resolvedDispatch,
                HelperTap.available()
            )
            queueTrainingSample(
                appLabel, "ACCEPTED", "Confirmed by driver app",
                fare, pickupKm, tripKm, resolvedDispatch, st
            )
        }
        TurboRuntime.confirmPendingAcceptance(pkg, this)
        FloatingOverlayController.setActiveRide(true)
        FloatingOverlayController.notifyRideAccepted()
        st.clearRecentTap()
        clearAppActive(appLabel, st)
        for ((otherApp, otherSt) in appStates) {
            if (otherApp != appLabel) {
                otherSt.touchSerial++
                otherSt.clearRecentTap()
                TurboRuntime.clearPendingAcceptance(otherSt.pkg.ifEmpty { otherApp })
                clearAppActive(otherApp, otherSt)
            }
        }
        TurboForegroundService.refreshEnhanced(this)
    }

    private fun resolvedDispatchMs(st: AppState, fallbackMs: Long = 0L): Long =
        if (st.lastDispatchMs > 0L || st.lastTapVia.startsWith("HelperTap")) st.lastDispatchMs else fallbackMs

    private fun emitTelemetryOnce(app: String, key: String, fare: Double, reason: String, dispatchMs: Long = -1L) {
        val st = stateFor(app)
        if (key.isNotBlank() && key == st.lastTelemetryKey) return
        if (key.isNotBlank()) st.lastTelemetryKey = key
        val resolvedDispatch = if (dispatchMs >= 0L) dispatchMs else resolvedDispatchMs(st)
        FirebaseUserRepo.recordDiagnosticEvent(
            this,
            app,
            fare.coerceAtLeast(0.0),
            "$reason | ${diagnosticContext(st)}",
            st.eventQueueMs,
            st.scanMs,
            resolvedDispatch,
            HelperTap.available()
        )
    }

    private fun notePendingUnacceptedOffer(app: String, key: String, fare: Double, reason: String, clues: String = "") {
        val st = stateFor(app)
        if (st.sent) return
        if (key.isNotBlank() && st.pendingOfferKey != key) {
            st.pendingOfferKey = key
            st.pendingOfferFare = fare
            st.pendingOfferReason = reason
            st.pendingOfferClues = clues
            st.pendingOfferAtMs = SystemClock.uptimeMillis()
        } else {
            if (fare > 0.0 && st.pendingOfferFare <= 0.0) st.pendingOfferFare = fare
            if (clues.isNotBlank() && st.pendingOfferClues.isBlank()) st.pendingOfferClues = clues
        }
    }

    private fun flushPendingUnacceptedOffer(app: String, finalContext: String) {
        val st = stateFor(app)
        val key = st.pendingOfferKey
        if (key.isBlank() || st.sent) {
            st.pendingOfferKey = ""
            st.pendingOfferClues = ""
            return
        }
        val ageMs = SystemClock.uptimeMillis() - st.pendingOfferAtMs
        if (ageMs < 350L) return
        val fare = st.pendingOfferFare
        val detail = st.pendingOfferReason.ifBlank { finalContext }
        val clues = st.pendingOfferClues
        st.pendingOfferKey = ""
        st.pendingOfferFare = -1.0
        st.pendingOfferReason = ""
        st.pendingOfferClues = ""
        st.pendingOfferAtMs = 0L
        if (ageMs <= 25_000L) {
            val cluePart = if (clues.isNotBlank()) " clues=[$clues]" else ""
            val msg = "Offer vanished before Accept enabled ($detail)$cluePart"
            logTripConsole("VANISH", app, st, "$msg ageMs=$ageMs")
            val missedTrip = RideParser.Trip(
                fare = fare.coerceAtLeast(0.0),
                pickupKm = st.pickupKm,
                tripKm = st.tripKm,
                pickupAddr = st.pickupAddr,
                dropAddr = st.dropAddr
            )
            RideStore.get(this).recordOffer(app, missedTrip, "MISSED", msg, st.scanMs)
        }
    }

    private fun recordMissedTelemetry(app: String, fare: Double, reason: String, dispatchMs: Long = -1L) {
        val st = stateFor(app)
        val detail = diagnosticContext(st, "fare=${fare.toInt()}")
        val resolvedDispatch = if (dispatchMs >= 0L) dispatchMs else resolvedDispatchMs(st)
        logTripConsole("MISSED", app, st, "$reason | $detail")
        queueTrainingSample(
            app, "MISSED", reason, fare, st.pickupKm, st.tripKm, resolvedDispatch, st
        )
        FirebaseUserRepo.recordDiagnosticEvent(
            this,
            app,
            fare.coerceAtLeast(0.0),
            "$reason | $detail",
            st.eventQueueMs,
            st.scanMs,
            resolvedDispatch,
            HelperTap.available()
        )
    }

    private fun queueTrainingSample(
        app: String,
        outcome: String,
        reason: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        dispatchMs: Long,
        st: AppState
    ) {
        val pkg = st.pkg
        val queueMs = st.eventQueueMs
        val scanMs = st.scanMs
        val tapVia = st.lastTapVia
        val buttonId = st.lastTapVid
        val buttonText = st.lastTapBtn.ifBlank { st.tapLabel.orEmpty() }
        val bounds = st.lastTapBounds
        val helper = HelperTap.available()
        bgHandler.post {
            val sample = TrainingDataCollector.sample(
                app, pkg, fare, pickupKm, tripKm, outcome, reason,
                queueMs, scanMs, dispatchMs, tapVia, buttonId, buttonText, bounds, helper
            )
            TrainingDataCollector.append(
                this, app, pkg, fare, pickupKm, tripKm, outcome, reason,
                queueMs, scanMs, dispatchMs, tapVia, buttonId, buttonText, bounds, helper
            )
            FirebaseUserRepo.uploadTrainingSample(this, sample)
        }
    }

    private fun logTripConsole(phase: String, app: String, st: AppState, extra: String = "") {
        val ctx = diagnosticContext(st, extra)
        Log.i("ServiceCore", "[$phase] app=$app fare=${st.fare.toInt()} $ctx")
    }

    private fun cluesFromScan(scan: Scan): String {
        return scan.texts.asSequence()
            .map { it.trim().replace('\n', ' ') }
            .filter { it.isNotEmpty() && !it.startsWith("₹") }
            .distinct()
            .take(5)
            .joinToString("|") { it.take(28) }
            .take(140)
    }

    private fun collectScreenClues(roots: List<AccessibilityNodeInfo>): String {
        val items = LinkedHashSet<String>()
        for (root in roots) {
            val scan = scanRoot(root, 120)
            for (raw in scan.texts) {
                val t = raw.trim().replace('\n', ' ')
                if (t.isNotEmpty()) items.add(t.take(28))
                if (items.size >= 5) break
            }
            if (items.size >= 5) break
        }
        return items.joinToString("|").take(140)
    }

    /**
     * Capture route data from the first post-tap screen before the green popup is rendered.
     * This is deliberately one bounded scan; it must never delay or repeat a tap.
     */
    private fun captureConfirmationDetails(pkg: String, app: String, st: AppState) {
        if (!st.pickupAddr.isNullOrBlank() && !st.dropAddr.isNullOrBlank()) return
        for (root in collectRoots(pkg, null)) {
            val scan = scanRoot(root, 600)
            if (scan.texts.isEmpty()) continue
            val parsed = RideParser.parse(scan.texts, TurboRuntime.effectiveKeywordsFor(pkg))
            if (st.pickupAddr.isNullOrBlank() && !parsed.pickupAddr.isNullOrBlank()) st.pickupAddr = parsed.pickupAddr
            if (st.dropAddr.isNullOrBlank() && !parsed.dropAddr.isNullOrBlank()) st.dropAddr = parsed.dropAddr
            if (st.pickupKm < 0.0 && parsed.pickupKm >= 0.0) st.pickupKm = parsed.pickupKm
            if (st.tripKm < 0.0 && parsed.tripKm >= 0.0) st.tripKm = parsed.tripKm
            if (!st.pickupAddr.isNullOrBlank() && !st.dropAddr.isNullOrBlank()) break
        }
        if (st.rideId > 0L) {
            val trip = RideParser.Trip(
                fare = st.fare,
                pickupKm = st.pickupKm,
                tripKm = st.tripKm,
                pickupAddr = st.pickupAddr,
                dropAddr = st.dropAddr
            )
            RideStore.get(this).updateDetails(st.rideId, trip)
        }
    }

    private fun diagnosticContext(st: AppState, extra: String = ""): String {
        val fg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull().orEmpty()
        val age = if (st.sentAt > 0L) (System.currentTimeMillis() - st.sentAt).coerceAtLeast(0L) else 0L
        val dm = resources.displayMetrics
        val axis = formatTapAxis(st.lastTapX, st.lastTapY, dm.widthPixels, dm.heightPixels)
        return buildString {
            append("rideId=${st.rideId}; via=${st.lastTapVia.ifBlank { "unknown" }}; taps=${st.tapCount}; ")
            append("xy=${st.lastTapX},${st.lastTapY}; ")
            if (axis.isNotEmpty()) append("axis=$axis; ")
            append("btn=${st.lastTapBtn.take(24)}; ")
            if (st.lastTapVid.isNotBlank()) append("vid=${st.lastTapVid.take(36)}; ")
            if (st.lastTapBounds.isNotBlank()) append("rect=[${st.lastTapBounds}]; ")
            append("q=${st.eventQueueMs}ms; s=${st.scanMs}ms; d=${st.lastDispatchMs}ms; total=${st.speedMs}ms; e2e=${st.eventQueueMs + st.speedMs}ms; age=${age}ms; ")
            if (st.lastScanPath.isNotBlank() || st.lastCardMs > 0L || st.lastRootsMs > 0L) {
                append("path=${st.lastScanPath.ifBlank { "?" }}; rt=${st.lastRootsMs}ms/${st.lastRootCount}w; ")
                append("fk=${st.lastFastMs}ms; cs=${st.lastCardMs}ms/${st.lastCardScans}x/${st.lastCardNodes}n/c${st.lastCardClimbs}; ev=${st.lastEvalMs}ms; ")
            }
            append("helper=${HelperTap.available()}; fg=${fg.ifBlank { "?" }}; ")
            append("pkKm=${st.pickupKm}; trKm=${st.tripKm}; ")
            append("pk=${st.pickupAddr.orEmpty().take(64)}; dr=${st.dropAddr.orEmpty().take(64)}")
            if (extra.isNotBlank()) append("; $extra")
        }
    }

    private fun markLost(app: String, reason: String) {
        val st = stateFor(app)
        logTripConsole("MISSED", app, st, "reason=$reason")
        if (st.key.isEmpty() || st.key == st.lostKey) return
        if (System.currentTimeMillis() - st.lastConfirmedAt < 15_000L) return
        st.lostKey = st.key
        if (st.rideId > 0L) {
            RideStore.get(this).updateState(st.rideId, "MISSED", reason, st.speedMs)
        }
        FirebaseUserRepo.recordDiagnosticEvent(
            this, app, st.fare, "$reason | ${diagnosticContext(st)}",
            st.eventQueueMs, st.scanMs, resolvedDispatchMs(st), HelperTap.available()
        )
        st.clearRecentTap()
        TurboRuntime.clearPendingAcceptance(st.pkg.ifEmpty { app })
        TurboRuntime.clearTripClaim()
        TurboRuntime.observeTrip(st.pkg.ifEmpty { app }, st.fare, false, reason)
        clearAppActive(app, st)
        TurboForegroundService.refreshEnhanced(this)
    }

    private fun tryAutoDecline(
        app: String,
        pkg: String,
        scan: Scan,
        acceptNode: AccessibilityNodeInfo,
        tripKey: String,
        trip: RideParser.Trip,
        acceptWords: Array<String>,
        reason: String
    ) {
        val now = System.currentTimeMillis()
        if (tripKey == lastDeclineKey && now - lastDeclineAt < 1200L) return
        val density = resources.displayMetrics.density
        val r = Rect()
        acceptNode.getBoundsInScreen(r)
        if (r.isEmpty) return
        val acceptDeclineNode = DeclinePick.Node(
            text = acceptNode.text?.toString().orEmpty(),
            desc = acceptNode.contentDescription?.toString().orEmpty(),
            id = acceptNode.viewIdResourceName.orEmpty(),
            left = r.left, top = r.top, right = r.right, bottom = r.bottom,
            clickable = acceptNode.isClickable, visible = acceptNode.isVisibleToUser
        )
        val mapped = ArrayList<DeclinePick.Node>(scan.nodes.size)
        val nr = Rect()
        for (n in scan.nodes) {
            n.getBoundsInScreen(nr)
            mapped.add(
                DeclinePick.Node(
                    text = n.text?.toString().orEmpty(),
                    desc = n.contentDescription?.toString().orEmpty(),
                    id = n.viewIdResourceName.orEmpty(),
                    left = nr.left, top = nr.top, right = nr.right, bottom = nr.bottom,
                    clickable = n.isClickable, visible = n.isVisibleToUser
                )
            )
        }
        val pickedIdx = DeclinePick.pick(mapped, acceptDeclineNode, density, acceptWords)
        var cx = 0
        var cy = 0
        var rawTarget: AccessibilityNodeInfo? = null
        if (pickedIdx in scan.nodes.indices) {
            rawTarget = scan.nodes[pickedIdx]
            val dn = mapped[pickedIdx]
            cx = dn.cx
            cy = dn.cy
        } else if (app == "Rapido") {
            val hasRejectWord = scan.texts.any {
                val l = it.trim().lowercase(Locale.ROOT)
                l == "reject" || l == "decline" || l == "नाकारा" || l == "नाकार" || l == "अस्वीकार"
            }
            if (hasRejectWord) {
                val bx = r.left - maxOf((24f * density).toInt(), (r.height() * 6) / 10)
                if (bx >= (8f * density).toInt() && (r.left - bx) <= (90f * density).toInt()) {
                    cx = bx
                    cy = r.centerY()
                }
            }
        }
        if (cx <= 0 || cy <= 0) {
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Offer ₹${trip.fare.toInt()} skipped ($reason)")
            RideStore.get(this).recordOffer(app, trip, "SKIPPED", reason)
            return
        }
        lastDeclineKey = tripKey
        lastDeclineAt = now
        var sent = HelperTap.available() && HelperTap.tap(cx, cy, 25)
        if (!sent && rawTarget != null) {
            val clickable = findSaneClickable(rawTarget, Rect(cx - 10, cy - 10, cx + 10, cy + 10))
            if (clickable != null) {
                sent = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            }
        }
        if (!sent) {
            TurboForegroundService.clearForTap(cx, cy)
            val path = Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 40L)
            sent = runCatching {
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
            }.getOrDefault(false)
        }
        if (sent) {
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Auto-declined ₹${trip.fare.toInt()} ($reason)")
            RideStore.get(this).recordOffer(app, trip, "DECLINED", "Auto-declined ($reason)")
            Log.i("ServiceCore", "Auto-declined $app ₹${trip.fare.toInt()} ($reason) at $cx,$cy")
        } else {
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Offer ₹${trip.fare.toInt()} skipped ($reason)")
            RideStore.get(this).recordOffer(app, trip, "SKIPPED", reason)
        }
    }

    private fun pollCard(serial: Int, app: String, pkg: String, idleSteps: Int) {
        val stepMs = if (app == "BharatTaxi") 50L else 30L
        val st = stateFor(app)
        handlerFor(app).postDelayed({
            if (serial != st.touchSerial || !st.sent || !TurboRuntime.enabled || TurboRuntime.pause ||
                System.currentTimeMillis() - st.sentAt > 20_000L
            ) return@postDelayed
            val roots = collectRoots(pkg, null)
            var matched = false
            if (roots.isNotEmpty()) {
                matched = scanWindowAndAct(app, pkg, roots, System.nanoTime())
            }
            if (serial != st.touchSerial || !st.sent) return@postDelayed
            if (matched) {
                pollCard(serial, app, pkg, 0)
            } else if (idleSteps < 20) {
                pollCard(serial, app, pkg, idleSteps + 1)
            }
        }, stepMs)
    }

    private fun resolveCheck(serial: Int, app: String, pkg: String, tripKey: String, waits: Int = 0) {
        val st = stateFor(app)
        if (serial != st.touchSerial || tripKey != st.key) return
        val roots = collectRoots(pkg, null)
        var stillPending = false
        var offerStillShowing = false
        var lostSeen = false
        var matchingFareOnScreen = false
        var addressMatched = false
        val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)
        for (root in roots) {
            val scan = scanRoot(root)
            if ((!OutcomeText.looksLikeOffer(scan.texts, acceptWords) &&
                    scan.texts.any { OutcomeText.isPostAccept(it) }) ||
                OutcomeText.hasStrongPostAccept(scan.texts)
            ) {
                confirmActiveBooking(pkg)
                return
            }
            if (scan.texts.any { OutcomeText.isLost(it) }) {
                lostSeen = true
            }
            if (scan.texts.any { OutcomeText.isPending(it) }) {
                stillPending = true
                if (app == "Uber") st.uberMatched = true
            }
            if (AddressEvidence.found(st.pickupAddr, st.dropAddr, scan.texts)) {
                addressMatched = true
            }
            val parsed = RideParser.parse(scan.texts, acceptWords)
            val allowAddrBackfill = app != "Uber" || (
                scan.texts.none { OutcomeText.isLost(it) } &&
                    ((parsed.fare >= 10.0 && parsed.hasDistances) ||
                        (!OutcomeText.looksLikeOffer(scan.texts, acceptWords) && OutcomeText.hasStrongPostAccept(scan.texts)))
                )
            if (allowAddrBackfill) {
                if (st.pickupAddr.isNullOrBlank() && !parsed.pickupAddr.isNullOrBlank()) {
                    st.pickupAddr = parsed.pickupAddr
                }
                if (st.dropAddr.isNullOrBlank() && !parsed.dropAddr.isNullOrBlank()) {
                    st.dropAddr = parsed.dropAddr
                }
            }
            if (parsed.fare > 0 && st.fare > 0 && parsed.fare.toInt() == st.fare.toInt() &&
                (parsed.hasDistances || st.pickupKm < 0.0)
            ) {
                matchingFareOnScreen = true
            }
            if (parsed.fare >= 0.0 && findAccept(root, scan, app, pkg, parsed.hasDistances) != null) {
                offerStillShowing = true
            }
        }
        val fgPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        val ageMs = System.currentTimeMillis() - st.sentAt
        if ((app == "Uber" && !uberTripAtStart && uberTripShowing(pkg)) ||
            (!st.navAtStart && DriverApps.isNavApp(fgPkg)) ||
            (!offerStillShowing && !lostSeen && (
                OutcomeText.buttonChangeIsProof(app, st.takenKey, st.key) ||
                ((app == "Rapido" || app == "BharatTaxi") && matchingFareOnScreen && ageMs >= 600L) ||
                (addressMatched && OutcomeText.placesAreProof(app, ageMs))
            ))
        ) {
            confirmActiveBooking(pkg)
            return
        }
        if (lostSeen) {
            markLost(app, "Offer expired or taken by another driver")
            return
        }
        if (waits < 6 && (stillPending || (app == "Ola" && olaAccepting(pkg)))) {
            handlerFor(app).postDelayed({ resolveCheck(serial, app, pkg, tripKey, waits + 1) }, 1000L)
            return
        }
        if (offerStillShowing) {
            val missedReason = if (HelperTap.available()) {
                "Offer card remained on screen"
            } else {
                "Offer card stayed up (enable Real-Touch Helper for Ola/Uber)"
            }
            VoiceAnnouncer.get(this).announceManualAccept(app)
            if (st.rideId > 0L) {
                RideStore.get(this).updateState(st.rideId, "MISSED", missedReason, st.speedMs)
            }
            val clues = collectScreenClues(roots)
            val diagDetail = if (clues.isNotBlank()) "$missedReason clues=[$clues]" else missedReason
            recordMissedTelemetry(app, st.fare, diagDetail)
            clearAppActive(app, st)
            return
        }
        if (waits < 4 && (st.takenKey == st.key || app == "Ola" || app == "Uber")) {
            handlerFor(app).postDelayed({ resolveCheck(serial, app, pkg, tripKey, waits + 1) }, 1000L)
            return
        }
        if (st.rideId > 0L) {
            RideStore.get(this).updateState(st.rideId, "TAPPED", "Offer closed (check driver app)", st.speedMs)
        }
        if (app == "Ola" || app == "Uber") {
            val clues = collectScreenClues(roots)
            val cluePart = if (clues.isNotBlank()) " clues=[$clues]" else ""
            recordMissedTelemetry(
                app,
                st.fare,
                "Offer closed without confirmation screen$cluePart"
            )
        }
        TurboRuntime.clearTripClaim()
        clearAppActive(app, st)
    }

    private fun clearAppActive(app: String, st: AppState = stateFor(app)) {
        st.clearActive()
        if (app == "Uber") {
            uberWinId = -1
            uberBlindKey = ""
        } else if (app == "Ola") {
            olaArmKey = ""
            olaDoneKey = ""
        }
    }

    private fun nodeText(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val t = node.text?.toString()
        if (!t.isNullOrEmpty()) return t
        return node.contentDescription?.toString().orEmpty()
    }

    private fun btnLabel(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val direct = nodeText(node)
        if (direct.isNotEmpty()) return direct
        val q = ArrayDeque<AccessibilityNodeInfo>(12)
        q.addLast(node)
        var seen = 0
        while (q.isNotEmpty() && seen < 12) {
            val cur = q.removeFirst()
            seen++
            val t = nodeText(cur)
            if (t.isNotEmpty()) return t
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let(q::addLast)
            }
        }
        return ""
    }

    override fun onInterrupt() {
        TurboRuntime.accessibilityConnected = false
        TurboRuntime.lastError = "Accessibility service interrupted"
        FloatingOverlayController.setTargetDriverAppForeground(false)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        overlayController?.onServiceDetached()
        FloatingOverlayController.setTargetDriverAppForeground(false)
        if (shouldShowDetachAlert()) {
            AccessibilityAlertManager.showAlert(applicationContext, forceNow = false)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        serviceStopped = true
        if (instance === this) instance = null
        overlayController?.onServiceDetached()
        uiMainHandler.post { removeSettingsHighlightOverlay() }
        FloatingOverlayController.setTargetDriverAppForeground(false)
        engThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        engThread = null
        rapidoThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        rapidoThread = null
        olaEventThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        olaEventThread = null
        bgThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        bgThread = null
        uberThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        uberThread = null
        watchThread?.let { t ->
            Handler(t.looper).removeCallbacksAndMessages(null)
            t.quitSafely()
        }
        watchThread = null
        rapidoEvents.clear()
        olaEvents.clear()
        uberEvents.clear()
        runCatching { acceptedSoundPool?.release() }
        acceptedSoundPool = null
        acceptedSoundId = 0
        acceptedSoundReady = false
        TurboRuntime.accessibilityConnected = false
        TurboRuntime.lastError = "Accessibility service disconnected"
        TurboRuntime.save(this)
        if (shouldShowDetachAlert()) {
            AccessibilityAlertManager.showAlert(applicationContext, forceNow = false)
        }
        super.onDestroy()
    }

    private fun shouldShowDetachAlert(): Boolean = shouldAlertFromServiceDetach(
        turboEnabled = TurboRuntime.enabled,
        pausedForUpi = TurboForegroundService.isPausedForUpi(),
        upiSafetyPaused = TurboRuntime.upiSafetyPaused,
        accessibilityEnabledInOs = AccessibilityAlertManager.isAccessibilityEnabled(applicationContext),
        foregroundWatchdogActive = TurboRuntime.foregroundRunning
    )

    private fun initAcceptedSound() {
        runCatching {
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val pool = android.media.SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(attrs)
                .build()
            pool.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0 && sampleId == acceptedSoundId) {
                    acceptedSoundReady = true
                }
            }
            acceptedSoundPool = pool
            acceptedSoundId = pool.load(this, R.raw.rideaccepted, 1)
        }
    }

    private fun playAcceptedSound() {
        val pool = acceptedSoundPool
        val sid = acceptedSoundId
        if (pool != null && acceptedSoundReady && sid > 0) {
            runCatching {
                if (pool.play(sid, 1f, 1f, 1, 0, 1f) != 0) return
            }
        }
        engHandler.post {
            runCatching {
                val mp = android.media.MediaPlayer.create(applicationContext, R.raw.rideaccepted) ?: return@runCatching
                mp.setOnCompletionListener { runCatching { it.release() } }
                mp.setOnErrorListener { player, _, _ -> runCatching { player.release() }; true }
                mp.start()
            }
        }
    }

    private fun scopedCardScan(
        btn: AccessibilityNodeInfo,
        windowRoot: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        allowFareOnly: Boolean = false
    ): Pair<Scan, RideParser.Trip>? {
        if (ButtonText.isDialogAck(btnLabel(btn))) return null
        var container: AccessibilityNodeInfo = btn
        var best: Pair<Scan, RideParser.Trip>? = null
        var climbAfterMatch = 0
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val minCardHeightPx = (screenH * 0.12f).toInt().coerceAtLeast(140)
        val leftRailCutoffPx = (screenW * 0.08f).toInt()
        val bounds = Rect()
        val isUberPkg = btn.packageName?.toString()?.let { DriverApps.nameOf(it) == "Uber" } == true
        val isRapidoPkg = btn.packageName?.toString()?.let { DriverApps.nameOf(it) == "Rapido" } == true
        val isOlaPkg = btn.packageName?.toString()?.let { DriverApps.nameOf(it) == "Ola" } == true
        val cardMetricsApp = btn.packageName?.toString()?.let { DriverApps.nameOf(it) }
        val cardStartedNs = System.nanoTime()
        var cardClimbs = 0
        var cardScans = 0
        var cardNodes = 0
        fun finishCard(res: Pair<Scan, RideParser.Trip>?): Pair<Scan, RideParser.Trip>? {
            if (cardMetricsApp != null) {
                val stCard = stateFor(cardMetricsApp)
                if (!stCard.sent) {
                    val nowNs = System.nanoTime()
                    stCard.lastCardMs = (nowNs - cardStartedNs).coerceAtLeast(0L) / 1_000_000L
                    stCard.lastCardClimbs = cardClimbs
                    stCard.lastCardScans = cardScans
                    stCard.lastCardNodes = cardNodes
                    stCard.lastCardDoneNs = nowNs
                }
            }
            return res
        }
        for (depth in 0 until 10) {
            cardClimbs = depth
            if (depth == 0 && container.childCount == 0) {
                val parent = runCatching { container.parent }.getOrNull() ?: break
                container = parent
                continue
            }
            container.getBoundsInScreen(bounds)
            if (isUberPkg && depth > 0 && best != null) {
                if (!bounds.isEmpty && bounds.top < (screenH * 0.14f).toInt() && bounds.height() > (screenH * 0.72f).toInt()) {
                    // Stop before pulling in Uber's top earnings/status pill along with the bottom offer card.
                    break
                }
            }
            // Skip tiny button-only/single-child wrappers during climb so we avoid wasted IPC rescans.
            if (best == null && (container.childCount <= 1 || (!bounds.isEmpty && bounds.height() in 1 until minCardHeightPx))) {
                val parent = runCatching { container.parent }.getOrNull() ?: break
                if (parent.childCount > 40) break
                container = parent
                continue
            }
            val maxScanNodes = when {
                isRapidoPkg -> if (!TurboRuntime.gotoEnabled || TurboRuntime.gotoAreas.isEmpty()) 65 else 85
                isOlaPkg -> 120
                else -> 250
            }
            val needLeftTabGuard = isRapidoPkg && (bounds.isEmpty || bounds.left <= leftRailCutoffPx)
            val scan = scanRoot(container, maxNodes = maxScanNodes, skipRapidoLeftTabs = needLeftTabGuard)
            cardScans++
            cardNodes += scan.nodes.size
            val mightHaveMultiFares = isRapidoPkg && depth > 0 &&
                scan.texts.count { it.contains('₹') || it.contains("Rs", ignoreCase = true) } >= 2
            val mixedMultiOrder = mightHaveMultiFares && RideParser.hasMultipleDistinctFares(scan.texts)
            if (mixedMultiOrder && best != null) {
                // Stop before climbing into Rapido's outer multi-order wrapper where queued sidebar tabs sit.
                return finishCard(best)
            }
            val hasDigits = scan.texts.any { t -> t.any { it.isDigit() } }
            val joinedTexts = if (hasDigits) scan.texts.joinToString(" ") else ""
            val nonTripPromoWithoutDist = hasDigits &&
                RideParser.isNonTripPromo(joinedTexts) &&
                !OutcomeText.looksLikeOffer(scan.texts, acceptWords)
            if (hasDigits && !RideParser.isHardAdPromo(joinedTexts)) {
                var trip = RideParser.parse(scan.texts, acceptWords)
                if (trip.fare < 0.0 && (scan.nodes.size >= 250 || scan.texts.any { it.contains('₹') || it.contains("Rs", ignoreCase = true) })) {
                    val fastFare = fastExtractFare(container)
                    if (fastFare >= 0.0) trip = trip.copy(fare = fastFare)
                }
                val hasAnyDist = trip.hasDistances || trip.pickupKm >= 0.0 || trip.tripKm >= 0.0
                val looksLikeRealOffer = OutcomeText.looksLikeOffer(scan.texts, acceptWords)
                val blockedNonOffer = (!hasAnyDist && nonTripPromoWithoutDist) ||
                    (!hasAnyDist && !looksLikeRealOffer && (OutcomeText.isNonOfferScreen(scan.texts) || !allowFareOnly))
                val hasDistanceOrAddr = hasAnyDist ||
                    !trip.pickupAddr.isNullOrBlank() ||
                    !trip.dropAddr.isNullOrBlank()
                val valid = !blockedNonOffer && trip.fare >= 0.0 && (allowFareOnly || hasDistanceOrAddr)
                if (valid && !mixedMultiOrder) {
                    val gotoActive = TurboRuntime.gotoEnabled && TurboRuntime.gotoAreas.isNotEmpty()
                    val gotoSatisfied = !gotoActive ||
                        PlaceMatch.matchesTrip(trip.pickupAddr, trip.dropAddr, scan.texts, TurboRuntime.gotoAreas)
                    if (best == null) {
                        best = scan to trip
                        // Fire immediately once a real distance-verified card passes Go-To without climbing parents.
                        if (((isRapidoPkg && (hasAnyDist || allowFareOnly)) || (isOlaPkg && hasAnyDist)) && gotoSatisfied) {
                            return finishCard(best)
                        }
                    } else {
                        val sameFare = kotlin.math.abs(trip.fare - best.second.fare) < 1.0
                        if (!sameFare) {
                            if (!best.second.hasDistances && trip.hasDistances && trip.fare > best.second.fare) {
                                best = scan to trip
                            } else {
                                break
                            }
                        } else {
                            val prevAddrScore = (if (best.second.pickupAddr.isNullOrBlank()) 0 else 1) +
                                (if (best.second.dropAddr.isNullOrBlank()) 0 else 1)
                            val newAddrScore = (if (trip.pickupAddr.isNullOrBlank()) 0 else 1) +
                                (if (trip.dropAddr.isNullOrBlank()) 0 else 1)
                            if (newAddrScore > prevAddrScore) {
                                best = scan to trip
                            }
                        }
                    }
                    val bestTrip = best.second
                    val bestHasDist = bestTrip.hasDistances || bestTrip.pickupKm >= 0.0 || bestTrip.tripKm >= 0.0
                    val bestGotoOk = !gotoActive ||
                        PlaceMatch.matchesTrip(bestTrip.pickupAddr, bestTrip.dropAddr, best.first.texts, TurboRuntime.gotoAreas)
                    if (allowFareOnly || (bestHasDist && bestGotoOk) ||
                        (!bestTrip.pickupAddr.isNullOrBlank() && !bestTrip.dropAddr.isNullOrBlank())
                    ) {
                        return finishCard(best)
                    }
                    val maxClimb = if ((isOlaPkg || isRapidoPkg) && bestHasDist) 1 else 2
                    if (++climbAfterMatch > maxClimb) return finishCard(best)
                } else if (isRapidoPkg && mixedMultiOrder && best == null) {
                    // Two stacked cards may share the same parent container without an inner card wrapper;
                    // isolate only the texts sitting in this Accept button's vertical card band without re-scanning first.
                    fun parseBandFrom(sourceScan: Scan): Pair<Scan, RideParser.Trip>? {
                        val bandTexts = collectBandTextsAboveButton(sourceScan, btn, acceptWords)
                        if (bandTexts.isEmpty() || RideParser.hasMultipleDistinctFares(bandTexts)) return null
                        val bandTrip = RideParser.parse(bandTexts, acceptWords)
                        val bandHasDistOrAddr = bandTrip.hasDistances || bandTrip.pickupKm >= 0.0 ||
                            bandTrip.tripKm >= 0.0 || !bandTrip.pickupAddr.isNullOrBlank() || !bandTrip.dropAddr.isNullOrBlank()
                        return if (bandTrip.fare >= 0.0 && (allowFareOnly || bandHasDistOrAddr)) {
                            Scan(sourceScan.nodes, ArrayList(bandTexts)) to bandTrip
                        } else {
                            null
                        }
                    }
                    parseBandFrom(scan)?.let { return finishCard(it) }
                    if (scan.nodes.size >= maxScanNodes) {
                        val expandedScan = scanRoot(container, maxNodes = 170, skipRapidoLeftTabs = true)
                        cardScans++
                        cardNodes += expandedScan.nodes.size
                        parseBandFrom(expandedScan)?.let { return finishCard(it) }
                    }
                }
            } else if (best != null) {
                return finishCard(best)
            }
            val parent = runCatching { container.parent }.getOrNull() ?: break
            if ((parent == windowRoot && best != null) || parent.childCount > 40) break
            container = parent
        }
        return finishCard(best)
    }

    private fun collectBandTextsAboveButton(
        scan: Scan,
        btn: AccessibilityNodeInfo,
        acceptWords: Array<String>
    ): List<String> {
        val btnRect = Rect()
        btn.getBoundsInScreen(btnRect)
        if (btnRect.isEmpty) return emptyList()

        val nr = Rect()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val leftRailMaxX = (screenW * 0.28f).toInt()
        val skipLeftRail = btnRect.left >= (screenW * 0.22f).toInt()
        val marginBottom = (24 * dm.density).toInt()
        var prevCardBottom = -1
        for (node in scan.nodes) {
            if (node == btn) continue
            val lbl = btnLabel(node)
            if (lbl.isNotBlank() && ButtonText.isAccept(lbl, acceptWords)) {
                node.getBoundsInScreen(nr)
                if (!nr.isEmpty && nr.bottom < btnRect.top - 20 && nr.bottom > prevCardBottom) {
                    prevCardBottom = nr.bottom
                }
            }
        }
        val bandBottom = btnRect.bottom + marginBottom
        fun sliceBand(bandTop: Int): ArrayList<String> {
            val out = ArrayList<String>(24)
            for (node in scan.nodes) {
                node.getBoundsInScreen(nr)
                if (nr.isEmpty || nr.top < bandTop || nr.bottom > bandBottom) continue
                if (skipLeftRail && nr.right <= leftRailMaxX) continue
                val t = node.text?.toString()?.trim().orEmpty()
                val d = if (t.isEmpty() && node.childCount == 0) node.contentDescription?.toString()?.trim().orEmpty() else ""
                val txt = t.ifEmpty { d }
                if (txt.isNotEmpty() &&
                    !txt.contains("more order", ignoreCase = true) &&
                    !txt.matches(Regex("^\\d+\\s+orders?$", RegexOption.IGNORE_CASE)) &&
                    out.lastOrNull() != txt
                ) {
                    out.add(txt)
                }
            }
            return out
        }

        val bandTop = if (prevCardBottom > 0) prevCardBottom else (btnRect.top - (screenH * 0.44f).toInt()).coerceAtLeast(0)
        val firstSlice = sliceBand(bandTop)
        if (firstSlice.isNotEmpty() && RideParser.hasMultipleDistinctFares(firstSlice)) {
            val tightTop = (btnRect.top - (screenH * 0.30f).toInt()).coerceAtLeast(0)
            if (tightTop > bandTop) {
                val tightSlice = sliceBand(tightTop)
                if (tightSlice.isNotEmpty()) {
                    if (!RideParser.hasMultipleDistinctFares(tightSlice)) return tightSlice
                    val microTop = (btnRect.top - (screenH * 0.21f).toInt()).coerceAtLeast(0)
                    if (microTop > tightTop) {
                        val microSlice = sliceBand(microTop)
                        if (microSlice.isNotEmpty()) return microSlice
                    }
                    return tightSlice
                }
            }
        }
        return firstSlice
    }

    private fun offerTripKey(app: String, trip: RideParser.Trip): String {
        fun distanceKey(value: Double): Long =
            if (value.isFinite() && value >= 0.0) java.lang.Math.round(value * 10.0) else -1L

        fun addressKey(value: String?): String =
            value.orEmpty().trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

        val fareCents = if (trip.fare.isFinite()) java.lang.Math.round(trip.fare * 100.0) else -1L
        return listOf(
            app,
            fareCents.toString(),
            distanceKey(trip.pickupKm).toString(),
            distanceKey(trip.tripKm).toString(),
            addressKey(trip.pickupAddr),
            addressKey(trip.dropAddr)
        ).joinToString(":")
    }

    private fun warmReader() {
        runCatching {
            val words = TurboRuntime.effectiveKeywordsFor("com.olacabs.oladriver")
            val samples = arrayOf(
                listOf("₹186", "1.2 km", "3 mins away", "8.4 km trip", "Kharadi, Pune", "Accept"),
                listOf("₹ 245.50", "२.१ किमी", "१२ किमी", "खराडी", "स्वीकारा"),
                listOf("Cash", "₹ 92", "0.8 km away", "5.6 km", "ACCEPT IN 3")
            )
            for (sample in samples) {
                RideParser.parse(sample, words)
                for (line in sample) {
                    ButtonText.isAccept(line, words)
                    OutcomeText.isPostAccept(line)
                    OutcomeText.isLost(line)
                    OlaCountdown.counting(line)
                }
                PlaceMatch.matchesTrip("Kharadi, Pune", null, sample, arrayOf("Kharadi", "वाघोली"))
            }
        }
    }

    private fun tryFastRapido(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long,
        primaryWordOnly: Boolean = false
    ): Boolean? {
        if (root.childCount == 0) return null
        val winRect = Rect()
        root.getBoundsInScreen(winRect)
        val dm = resources.displayMetrics
        if (!isSubstantialWindowBounds(winRect.isEmpty, winRect.width(), winRect.height(), dm.widthPixels, dm.heightPixels)) {
            return null
        }
        val candidates = ArrayList<AccessibilityNodeInfo>()
        val vid = loadLearnedViewId(pkg)
        if (vid != null) {
            val idHits = runCatching { root.findAccessibilityNodeInfosByViewId(vid) }.getOrNull().orEmpty()
            for (hit in idHits) {
                if (hit.isVisibleToUser && hit.isEnabled && ButtonText.isAccept(btnLabel(hit), acceptWords)) {
                    candidates.add(hit)
                }
            }
        }
        if (candidates.isEmpty()) {
            val words = if (primaryWordOnly) arrayOf("Accept") else FAST_ACCEPT_WORDS
            candidates.addAll(
                findFastAcceptByWords(
                    pkg, root, acceptWords,
                    words,
                    singlePass = primaryWordOnly
                )
            )
        }
        val fastResult = tryFastCandidates("Rapido", pkg, root, candidates, acceptWords, startedNs)
        if (fastResult == true) {
            rapidoTabFallbackUntilMs = 0L
            return true
        }
        // Only switch queued tabs right here if an active visible card was explicitly skipped (e.g. below min fare).
        // When fastResult == null, let scanWindowAndAct run the full tree scan first before attempting any tab switch.
        if (!primaryWordOnly && fastResult == false && trySwitchEligibleQueuedTab("Rapido", pkg, root, requireMultipleTabs = false)) {
            kickAgain("Rapido", pkg)
            return true
        }
        return fastResult
    }

    private fun trySwitchEligibleQueuedTab(
        app: String,
        pkg: String,
        root: AccessibilityNodeInfo,
        requireMultipleTabs: Boolean,
        minExclusiveFare: Double = -1.0
    ): Boolean {
        val nowMs = SystemClock.uptimeMillis()
        if (rapidoTabFallbackActive(nowMs)) return false
        if (nowMs - lastQueuedTabSwitchAt < 180L) return false
        if (TurboRuntime.dryRun || TurboRuntime.manualConfirm || !TurboRuntime.isWithinWorkingHours()) return false
        if (TurboRuntime.dailyLimit > 0 && TurboRuntime.acceptedToday >= TurboRuntime.dailyLimit) return false
        if (queuedTabTriedAt.size > 24) {
            queuedTabTriedAt.entries.removeIf { nowMs - it.value > 10_000L }
        }
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val maxLeftX = (screenW * 0.08f).toInt()
        val maxRightX = (screenW * 0.25f).toInt()
        val minTopY = (screenH * 0.09f).toInt()
        val maxBottomY = (screenH * 0.85f).toInt()

        val scan = scanRoot(root, maxNodes = 250)
        val rect = Rect()
        val nodes = ArrayList<AccessibilityNodeInfo>(6)
        val candidates = ArrayList<RapidoTabRanker.TabCandidate>(6)
        for (node in scan.nodes) {
            if (!node.isVisibleToUser || !node.isEnabled || !node.isClickable) continue
            node.getBoundsInScreen(rect)
            if (rect.isEmpty || rect.left > maxLeftX || rect.right > maxRightX) continue
            if (rect.top < minTopY || rect.bottom > maxBottomY || rect.width() < 24 || rect.height() < 24) continue
            val texts = collectSmallTexts(node, maxNodes = 12)
            val fare = RapidoTabRanker.tabFare(texts)
            if (fare < 10.0) continue
            val fareCooldownAt = queuedTabTriedAt["$pkg:fare:${fare.toInt()}"] ?: 0L
            if (fareCooldownAt > 0L && nowMs - fareCooldownAt <= 1_200L) continue
            val key = "$pkg:${rect.top}:${fare.toInt()}"
            val idx = nodes.size
            nodes.add(node)
            candidates.add(RapidoTabRanker.TabCandidate(idx, key, fare))
        }
        if (candidates.isEmpty()) return false
        if (requireMultipleTabs && candidates.size < 2) return false
        val picked = RapidoTabRanker.pickNext(
            tabs = candidates,
            triedAtMs = queuedTabTriedAt,
            nowMs = nowMs,
            minFareOk = { fare -> TurboRuntime.meetsFareBounds(pkg, fare) },
            minExclusiveFare = minExclusiveFare
        ) ?: return false

        val targetNode = nodes[picked.index]
        targetNode.getBoundsInScreen(rect)
        var clicked = runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (!clicked && HelperTap.available() && !rect.isEmpty) {
            clicked = HelperTap.tap(rect.centerX(), rect.centerY(), 12)
        }
        if (clicked) {
            lastQueuedTabSwitchAt = nowMs
            // Let the event-driven fast path handle the newly selected tab;
            // keep watchdog/full rescans out of the way briefly.
            rapidoTabFallbackUntilMs = nowMs + 1_200L
            queuedTabTriedAt[picked.key] = nowMs
            Log.i("ServiceCore", "$app switched to queued order tab fare=₹${picked.fare.toInt()}")
        }
        return clicked
    }

    private fun markQueuedTabFareTried(pkg: String, fare: Double) {
        if (fare < 10.0) return
        queuedTabTriedAt["$pkg:fare:${fare.toInt()}"] = SystemClock.uptimeMillis()
    }

    private fun collectSmallTexts(node: AccessibilityNodeInfo, maxNodes: Int = 12): List<String> {
        val out = ArrayList<String>(4)
        val q = ArrayDeque<AccessibilityNodeInfo>(maxNodes)
        q.addLast(node)
        var seen = 0
        while (q.isNotEmpty() && seen < maxNodes) {
            val cur = q.removeFirst()
            seen++
            val t = nodeText(cur).trim()
            if (t.isNotEmpty()) out.add(t)
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let(q::addLast)
            }
        }
        return out
    }

    private fun tryFastPathUberRapido(
        app: String,
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long
    ): Boolean? {
        if (root.childCount == 0) return null
        val candidates = ArrayList<AccessibilityNodeInfo>()
        val vid = loadLearnedViewId(pkg)
        if (vid != null) {
            val idHits = runCatching { root.findAccessibilityNodeInfosByViewId(vid) }.getOrNull().orEmpty()
            for (hit in idHits) {
                if (hit.isVisibleToUser && hit.isEnabled && ButtonText.isAccept(btnLabel(hit), acceptWords)) {
                    candidates.add(hit)
                }
            }
        }
        if (app == "Uber" && candidates.isEmpty()) {
            for (suffix in UBER_ACCEPT_VIEW_IDS) {
                val fullId = "$pkg:id/$suffix"
                if (fullId == vid) continue
                val idHits = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull().orEmpty()
                for (hit in idHits) {
                    val lbl = btnLabel(hit)
                    if (hit.isVisibleToUser && hit.isEnabled &&
                        !UberIds.isReject(hit.viewIdResourceName, hit.text?.toString(), hit.contentDescription?.toString()) &&
                        ButtonText.isAccept(lbl, acceptWords)
                    ) {
                        candidates.add(hit)
                    }
                }
                if (candidates.isNotEmpty()) break
            }
        }
        if (candidates.isEmpty()) {
            if (!hasFastFareSignal(root, acceptWords)) return null
            val defaultWords = if (app == "Uber") {
                UBER_FAST_ACCEPT_WORDS
            } else {
                FAST_ACCEPT_WORDS
            }
            candidates.addAll(findFastAcceptByWords(pkg, root, acceptWords, defaultWords))
        }
        return tryFastCandidates(app, pkg, root, candidates, acceptWords, startedNs)
    }

    private fun hasFastFareSignal(root: AccessibilityNodeInfo, acceptWords: Array<String>): Boolean {
        val rupees = runCatching { root.findAccessibilityNodeInfosByText("₹") }.getOrNull().orEmpty()
        if (rupees.size > 24) return false
        if (rupees.isNotEmpty()) {
            val fareTexts = rupees.mapNotNull {
                nodeText(it).trim().takeIf { s -> s.isNotEmpty() && !RideParser.isNonTripPromo(s) }
            }
            if (fareTexts.any { RideParser.parse(listOf(it), acceptWords).fare in 10.0..4999.99 }) {
                return true
            }
            // Merge split "₹" + amount sibling nodes without re-querying "₹" over Binder.
            return fastExtractFare(root, prefetchedRupees = rupees) >= 10.0
        }
        return fastExtractFare(root, skipRupeeLookup = true) >= 10.0
    }

    private fun findFastAcceptByWords(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        defaultWords: Array<String>,
        singlePass: Boolean = false
    ): List<AccessibilityNodeInfo> {
        val searchWords = LinkedHashSet<String>()
        learnedWord[pkg]?.takeIf { !it.startsWith("id:") && it.isNotBlank() }?.let { searchWords.add(it) }
        if (!singlePass || searchWords.isEmpty()) {
            defaultWords.forEach(searchWords::add)
        }
        for (word in searchWords) {
            val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
            val accepted = hits.filter { it.isVisibleToUser && ButtonText.isAccept(btnLabel(it), acceptWords) }
            if (accepted.isNotEmpty()) {
                learnedWord[pkg] = word
                return accepted
            }
            if (singlePass) break
        }
        return emptyList()
    }

    private fun hasSubstantialRootWindow(roots: List<AccessibilityNodeInfo>): Boolean {
        val dm = resources.displayMetrics
        val rect = Rect()
        for (root in roots) {
            root.getBoundsInScreen(rect)
            if (isSubstantialWindowBounds(rect.isEmpty, rect.width(), rect.height(), dm.widthPixels, dm.heightPixels)) {
                return true
            }
        }
        return false
    }

    private fun isOlaIdleUi(pkg: String, roots: List<AccessibilityNodeInfo>): Boolean {
        if (pkg != "com.olacabs.oladriver") return false
        var sawIdleShell = false
        for (root in roots) {
            // btn_accept, dl_button_positive, and Accept/स्वीकार were already checked by tryFastPathOla across every root.
            val offerClue = runCatching {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/rv_detail").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByText("km").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByText("किमी").isNotEmpty()
            }.getOrDefault(false)
            if (offerClue) return false
            if (!sawIdleShell) {
                sawIdleShell = runCatching {
                    root.findAccessibilityNodeInfosByViewId("$pkg:id/duty_mode_layout").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByViewId("$pkg:id/feeds_recycler_view").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByViewId("$pkg:id/empty_state").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("ON DUTY").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("OFF DUTY").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("ऑन ड्यूटी").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("ऑफ ड्यूटी").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("ऑन ड्युटी").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("ऑफ ड्युटी").isNotEmpty() ||
                        root.findAccessibilityNodeInfosByText("OTP").isNotEmpty()
                }.getOrDefault(false)
            }
        }
        return sawIdleShell
    }

    private fun readOlaCardByIds(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>
    ): Pair<Scan, RideParser.Trip>? {
        val startedNs = System.nanoTime()
        val gotoActive = TurboRuntime.gotoEnabled && TurboRuntime.gotoAreas.isNotEmpty()
        fun readIds(ids: Array<String>): Pair<ArrayList<String>, Int> {
            val out = ArrayList<String>(8)
            var count = 0
            for (suffix in ids) {
                val hits = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$suffix") }.getOrNull().orEmpty()
                for (node in hits) {
                    if (!node.isVisibleToUser) continue
                    val t = nodeText(node).trim()
                    if (t.isNotEmpty()) {
                        out.add(t)
                        count++
                    }
                }
            }
            return out to count
        }

        // Primary: Ola Partner's live motivator_card.xml (booking_overlay_details / item_incoming_booking_detail)
        val primaryIds = if (gotoActive) OLA_MOTIVATOR_ALL_FIELD_IDS else OLA_MOTIVATOR_CORE_FIELD_IDS
        var (texts, readCount) = readIds(primaryIds)
        var trip = if (texts.isNotEmpty()) RideParser.parse(texts, acceptWords) else null
        var hasDist = trip != null && (trip.hasDistances || trip.pickupKm >= 0.0 || trip.tripKm >= 0.0)

        // Secondary: legacy citytaxi_broadcast_item_updated.xml
        // Go-To must have a verifiable destination before this fast path can
        // return. If the direct IDs expose only fare/distance, let the legacy
        // and scoped scanners try to recover the address instead of handing an
        // address-less trip to the Go-To matcher.
        val gotoAddressMissing = gotoActive && trip?.dropAddr.isNullOrBlank()
        if (trip == null || trip.fare < 0.0 || !hasDist || gotoAddressMissing) {
            val legacyIds = if (gotoActive) OLA_CARD_ALL_FIELD_IDS else OLA_CARD_CORE_FIELD_IDS
            val (legacyTexts, legacyCount) = readIds(legacyIds)
            if (legacyTexts.isNotEmpty()) {
                texts = legacyTexts
                readCount += legacyCount
                trip = RideParser.parse(texts, acceptWords)
                hasDist = trip.hasDistances || trip.pickupKm >= 0.0 || trip.tripKm >= 0.0
            }
        }
        if (trip == null || trip.fare < 0.0 || !hasDist ||
            (gotoActive && trip.dropAddr.isNullOrBlank())
        ) return null
        val st = stateFor("Ola")
        if (!st.sent) {
            val nowNs = System.nanoTime()
            st.lastCardMs = (nowNs - startedNs).coerceAtLeast(0L) / 1_000_000L
            st.lastCardClimbs = 0
            st.lastCardScans = 1
            st.lastCardNodes = readCount
            st.lastCardDoneNs = nowNs
        }
        return Scan(ArrayList(), texts) to trip
    }

    private fun tryFastCandidates(
        app: String,
        pkg: String,
        root: AccessibilityNodeInfo,
        candidates: List<AccessibilityNodeInfo>,
        acceptWords: Array<String>,
        startedNs: Long
    ): Boolean? {
        val buttons = rankedButtons(candidates)
        if (buttons.isEmpty()) return null
        var scopedCardSeen = false
        val seenTrips = HashSet<String>()
        for (button in buttons) {
            // Proven faster in live Firestore telemetry (Dec 25 v1.0.24: med 228ms / 81.2% accept
            // vs Dec 26 v1.0.25: med 312ms / 53.8% accept when readOlaCardByIds ran up to 12 extra IPCs before fallback).
            val scoped = scopedCardScan(button, root, acceptWords)
                ?: (if (app == "Ola") readOlaCardByIds(pkg, root, acceptWords) else null)
                ?: continue
            scopedCardSeen = true
            if (!seenTrips.add(offerTripKey(app, scoped.second))) continue
            if (evaluateAndActOnOffer(app, pkg, scoped.first, scoped.second, button, acceptWords, startedNs, root, nodeAlreadyFresh = true)) {
                return true
            }
        }
        return if (scopedCardSeen) false else null
    }

    private fun tryFastPathOla(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long,
        idOnly: Boolean = false
    ): Boolean? {
        if (root.childCount == 0) return null
        val candidates = ArrayList<AccessibilityNodeInfo>()
        if (idOnly) {
            for (node in olaAcceptNodesById(pkg, root, requireVisible = true)) {
                val label = btnLabel(node).trim()
                if (!ButtonText.isDialogAck(label) && !ButtonText.isDecline(label)) {
                    candidates.add(node)
                }
            }
            if (candidates.isEmpty()) {
                val learnedId = loadLearnedViewId(pkg)?.takeIf { vid ->
                    OLA_ACCEPT_VIEW_IDS.none { suffix -> vid == "$pkg:id/$suffix" }
                }
                if (learnedId != null) {
                    val learnedHits = runCatching { root.findAccessibilityNodeInfosByViewId(learnedId) }.getOrNull().orEmpty()
                    for (node in learnedHits) {
                        val label = btnLabel(node).trim()
                        if (!ButtonText.isDialogAck(label) && !ButtonText.isDecline(label) && node.isVisibleToUser) {
                            candidates.add(node)
                        }
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            if (idOnly) return null
            val winRect = Rect()
            root.getBoundsInScreen(winRect)
            val dm = resources.displayMetrics
            if (!isSubstantialWindowBounds(winRect.isEmpty, winRect.width(), winRect.height(), dm.widthPixels, dm.heightPixels)) {
                return null
            }
            if (!hasFastFareSignal(root, acceptWords)) return null
            candidates.addAll(
                findFastAcceptByWords(
                    pkg, root, acceptWords,
                    OLA_FAST_ACCEPT_WORDS
                )
            )
        }
        if (candidates.isEmpty()) return null
        val hasExplicitAccept = candidates.any {
            val lbl = btnLabel(it).trim()
            ButtonText.isAccept(lbl, acceptWords) || OlaCountdown.counting(lbl)
        }
        if (!hasExplicitAccept) {
            val devWarning = runCatching {
                root.findAccessibilityNodeInfosByText("Developer Option Enabled")
            }.getOrNull().orEmpty()
            if (devWarning.isNotEmpty()) return null
        }
        return tryFastCandidates("Ola", pkg, root, candidates, acceptWords, startedNs)
    }

    private fun readBharatCardByIds(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>
    ): Pair<Scan, RideParser.Trip>? {
        val startedNs = System.nanoTime()
        val gotoActive = TurboRuntime.gotoEnabled && TurboRuntime.gotoAreas.isNotEmpty()
        val ids = if (gotoActive) BHARAT_CARD_ALL_FIELD_IDS else BHARAT_CARD_CORE_FIELD_IDS
        val texts = ArrayList<String>(6)
        var readCount = 0
        for (suffix in ids) {
            val hits = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$suffix") }.getOrNull().orEmpty()
            for (node in hits) {
                if (!node.isVisibleToUser) continue
                val t = nodeText(node).trim()
                if (t.isNotEmpty()) {
                    texts.add(t)
                    readCount++
                }
            }
        }
        if (texts.isEmpty()) return null
        val trip = RideParser.parse(texts, acceptWords)
        if (trip.fare < 0.0 || (gotoActive && trip.dropAddr.isNullOrBlank())) return null
        val st = stateFor("BharatTaxi")
        if (!st.sent) {
            val nowNs = System.nanoTime()
            st.lastCardMs = (nowNs - startedNs).coerceAtLeast(0L) / 1_000_000L
            st.lastCardClimbs = 0
            st.lastCardScans = 1
            st.lastCardNodes = readCount
            st.lastCardDoneNs = nowNs
        }
        return Scan(ArrayList(), texts) to trip
    }

    private fun tryFastPathBharat(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long
    ): Boolean? {
        var btn: AccessibilityNodeInfo? = null
        // Primary: direct view-ID lookup from BharatTaxi's native RideRequest overlay (fragment_ride_request_item.xml)
        for (suffix in BHARAT_ACCEPT_VIEW_IDS) {
            val hits = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$suffix") }.getOrNull().orEmpty()
            val picked = hits.firstOrNull { it.isVisibleToUser && it.isEnabled }
            if (picked != null) {
                btn = picked
                break
            }
        }
        if (btn == null) {
            val searchWords = LinkedHashSet<String>()
            learnedWord[pkg]?.takeIf { !it.startsWith("id:") }?.let { searchWords.add(it) }
            FAST_ACCEPT_WORDS.forEach(searchWords::add)
            acceptWords.forEach { if (it.isNotBlank()) searchWords.add(it.trim()) }
            for (word in searchWords) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
                val picked = bestButton(hits)
                if (picked != null) {
                    btn = picked
                    learnedWord[pkg] = word
                    break
                }
            }
        }
        if (btn == null) return null

        val scoped = readBharatCardByIds(pkg, root, acceptWords)
            ?: scopedCardScan(btn, root, acceptWords, allowFareOnly = true)
            ?: return null
        return evaluateAndActOnOffer("BharatTaxi", pkg, scoped.first, scoped.second, btn, acceptWords, startedNs, nodeAlreadyFresh = true)
    }

    private fun olaPoll(pkg: String, startedNs: Long, startedMs: Long = SystemClock.uptimeMillis()) {
        if (olaPolling) return
        olaPolling = true
        olaHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!TurboRuntime.enabled || TurboRuntime.pause || SystemClock.uptimeMillis() - startedMs > 4_000L) {
                    olaPolling = false
                    return
                }
                val btn = findOlaButton(pkg)
                if (btn != null && !OlaCountdown.counting(btnLabel(btn))) {
                    olaPolling = false
                    val roots = collectRoots(pkg, null)
                    if (roots.isNotEmpty()) {
                        scanWindowAndAct("Ola", pkg, roots, System.nanoTime())
                    }
                    return
                }
                olaHandler.postDelayed(this, 25L)
            }
        }, 0L)
    }

    private fun handleSettingsAutoScroll(step: Int = 0, prevSig: String = "") {
        if (!Helper.isWaitingWirelessWindow() || serviceStopped) return
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return
        val pkg = root.packageName?.toString().orEmpty()
        val isSettings = pkg == "com.android.settings" ||
            pkg == "com.miui.securitycenter" ||
            pkg == "com.coloros.safecenter" ||
            pkg == "com.oplus.safecenter"
        if (!isSettings) return

        val pending = Helper.peekSettingsAutoScroll()
        val keywords = pending?.second?.takeIf { it.isNotEmpty() }
            ?: listOf("Wireless debugging", "वायरलेस डिबगिंग", "वायरलेस डीबगिंग")

        var matchedNode: AccessibilityNodeInfo? = null
        var matchedLabel = ""
        for (kw in keywords) {
            val hits = runCatching { root.findAccessibilityNodeInfosByText(kw) }.getOrNull().orEmpty()
            val vis = hits.firstOrNull { it.isVisibleToUser }
            if (vis != null) {
                matchedNode = vis
                matchedLabel = kw
                break
            }
        }
        if (matchedNode == null) {
            matchedNode = findVisibleSettingsRowByKeywords(root, keywords)
            if (matchedNode != null) {
                matchedLabel = matchedNode.text?.toString()?.take(36).orEmpty().ifBlank { keywords.first() }
            }
        }

        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        if (matchedNode != null) {
            val rowNode = climbToSettingsRow(matchedNode)
            val rect = Rect()
            rowNode.getBoundsInScreen(rect)
            if (rect.isEmpty) matchedNode.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.centerY() > (screenH * 0.72f).toInt() && step < 12) {
                val scrollable = findSettingsScrollable(rowNode, root)
                if (scrollable != null && runCatching { scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)) {
                    engHandler.postDelayed({ handleSettingsAutoScroll(step + 1, "") }, 130L)
                    return
                }
            }
            Helper.markWirelessScrolled()
            Helper.clearSettingsAutoScroll()
            if (!rect.isEmpty) {
                uiMainHandler.post { showSettingsRowHighlight(rect, matchedLabel) }
            }
            return
        }

        if (step >= 12) {
            Helper.clearSettingsAutoScroll()
            return
        }
        val scrollable = findSettingsScrollable(root, root) ?: return
        val sig = settingsScrollSignature(scrollable)
        if (sig.isNotBlank() && sig == prevSig) {
            Helper.clearSettingsAutoScroll()
            return
        }
        if (runCatching { scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)) {
            engHandler.postDelayed({ handleSettingsAutoScroll(step + 1, sig) }, 130L)
        }
    }

    private fun findVisibleSettingsRowByKeywords(
        root: AccessibilityNodeInfo,
        keywords: List<String>
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 220) {
            val cur = queue.removeFirst()
            visited++
            val t = cur.text?.toString().orEmpty()
            val d = cur.contentDescription?.toString().orEmpty()
            val combined = "$t $d".trim()
            if (combined.isNotEmpty() && cur.isVisibleToUser &&
                keywords.any { kw -> combined.contains(kw, ignoreCase = true) }
            ) {
                return cur
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun climbToSettingsRow(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var cur: AccessibilityNodeInfo = node
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val tmp = Rect()
        for (hop in 0 until 4) {
            val p = runCatching { cur.parent }.getOrNull() ?: break
            p.getBoundsInScreen(tmp)
            if (tmp.isEmpty || tmp.height() > (screenH * 0.25f).toInt()) break
            cur = p
            if (p.isClickable) return p
        }
        return cur
    }

    private fun findSettingsScrollable(
        near: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = near
        for (hop in 0 until 8) {
            if (cur == null) break
            if (cur.isScrollable) return cur
            cur = runCatching { cur.parent }.getOrNull()
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val node = queue.removeFirst()
            visited++
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun settingsScrollSignature(scrollable: AccessibilityNodeInfo): String {
        val count = scrollable.childCount
        if (count <= 0) return ""
        val first = scrollable.getChild(0)?.let { collectSmallTexts(it, 4).joinToString("|") }.orEmpty()
        val last = scrollable.getChild(count - 1)?.let { collectSmallTexts(it, 4).joinToString("|") }.orEmpty()
        return "$count:$first:$last"
    }

    private fun showSettingsRowHighlight(targetRect: Rect, hintText: String) {
        removeSettingsHighlightOverlay()
        val wm = getSystemService(android.view.WindowManager::class.java) ?: return
        val density = resources.displayMetrics.density
        val pad = (6 * density).toInt()
        val left = (targetRect.left - pad).coerceAtLeast(0)
        val top = (targetRect.top - pad).coerceAtLeast(0)
        val right = targetRect.right + pad
        val bottom = targetRect.bottom + pad
        val width = (right - left).coerceAtLeast((120 * density).toInt())
        val height = (bottom - top).coerceAtLeast((44 * density).toInt())

        val container = android.widget.FrameLayout(this)
        val frameBox = android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.argb(38, 56, 189, 248))
                setStroke((3 * density).toInt().coerceAtLeast(4), android.graphics.Color.parseColor("#38BDF8"))
                cornerRadius = 14f * density
            }
        }
        val frameLp = android.widget.FrameLayout.LayoutParams(width, height).apply {
            topMargin = (34 * density).toInt()
        }
        container.addView(frameBox, frameLp)

        val pill = android.widget.TextView(this).apply {
            text = "Tap ${hintText.ifBlank { "here" }} 👇"
            setTextColor(android.graphics.Color.parseColor("#041128"))
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#FFD21C"))
                cornerRadius = 12f * density
            }
        }
        val pillLp = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.END
            rightMargin = (8 * density).toInt()
        }
        container.addView(pill, pillLp)

        val lp = android.view.WindowManager.LayoutParams(
            width,
            height + (38 * density).toInt(),
            android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = left
            y = (top - (34 * density).toInt()).coerceAtLeast(0)
        }
        runCatching {
            wm.addView(container, lp)
            settingsHighlightView = container
            container.alpha = 0f
            container.animate().alpha(1f).setDuration(180L).start()
            uiMainHandler.removeCallbacks(dismissSettingsHighlight)
            uiMainHandler.postDelayed(dismissSettingsHighlight, 3_200L)
        }
    }

    private fun removeSettingsHighlightOverlay() {
        uiMainHandler.removeCallbacks(dismissSettingsHighlight)
        val view = settingsHighlightView ?: return
        settingsHighlightView = null
        runCatching {
            getSystemService(android.view.WindowManager::class.java)?.removeViewImmediate(view)
        }.onFailure {
            runCatching { getSystemService(android.view.WindowManager::class.java)?.removeView(view) }
        }
    }

    private fun handleSensitiveAppForeground(sensitivePkg: String = "") {
        val nowMs = SystemClock.uptimeMillis()
        if (TurboRuntime.upiSafetyPaused && nowMs - lastUpiPauseTriggerAtMs < 2_500L) return
        synchronized(this) {
            if (TurboRuntime.upiSafetyPaused && SystemClock.uptimeMillis() - lastUpiPauseTriggerAtMs < 2_500L) return
            lastUpiPauseTriggerAtMs = SystemClock.uptimeMillis()
            TurboRuntime.upiSafetyPaused = true
        }
        if (sensitivePkg.isNotBlank()) lastForegroundPkg = sensitivePkg
        olaArmKey = ""
        olaDoneKey = ""
        uberBlindKey = ""
        engHandler.removeCallbacksAndMessages(null)
        uberHandler.removeCallbacksAndMessages(null)
        uberEvents.clear()
        FloatingOverlayController.pauseForUpi()
        FloatingOverlayController.setTargetDriverAppForeground(false)
        AccessibilityAlertManager.dismiss(this)

        val canToggleOs = checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasUsageStats = TurboForegroundService.hasUsageStatsPermission(this)
        if (canToggleOs && hasUsageStats && TurboForegroundService.notifyUpiPaused(this, sensitivePkg)) {
            TurboRuntime.lastError = "Accessibility paused for UPI/Banking safety"
            disableSelf()
        } else {
            TurboRuntime.lastError = "Paused for UPI/Banking safety (auto-resumes on exit)"
            // Keep watchdog alive in soft-pause mode so leaving the UPI app clears pause immediately.
            postWatchdog(120L)
            TurboForegroundService.refreshEnhanced(this)
        }
    }

    private fun hasWindowForPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return runCatching {
            windows.any { win ->
                win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    win.root?.packageName?.toString() == pkg
            }
        }.getOrDefault(false)
    }

    private fun isSafeFastInMemory(): Boolean =
        TurboRuntime.enabled &&
            !TurboRuntime.pause &&
            !TurboRuntime.upiSafetyPaused &&
            !isSettingsOrInstallerApp(lastForegroundPkg) &&
            !isSensitivePaymentOrBankingApp(lastForegroundPkg)

    private fun isSafeToTap(expectedPkg: String, requireSameForeground: Boolean): Boolean {
        if (!TurboRuntime.enabled || TurboRuntime.pause || TurboRuntime.upiSafetyPaused) return false
        val activePkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        return isSafeForegroundForTap(
            activePkg = activePkg,
            fallbackLastFg = lastForegroundPkg,
            expectedPkg = expectedPkg,
            ownPkg = packageName,
            requireSameForeground = requireSameForeground
        )
    }

    private fun clearUpiSafetyPause() {
        if (!TurboRuntime.upiSafetyPaused) return
        TurboRuntime.upiSafetyPaused = false
        lastUpiPauseTriggerAtMs = 0L
        if (TurboRuntime.lastError.startsWith("Paused for UPI")) {
            TurboRuntime.lastError = ""
        }
        postWatchdog(0L)
        FloatingOverlayController.refreshNow()
        TurboForegroundService.refreshEnhanced(this)
    }

    companion object {
        private val OLA_ACCEPT_VIEW_IDS = arrayOf(
            "btn_accept",
            "btn_accept_lyt",
            "rlytBtnAccept",
            "booking_detail_accept",
            "accept_layout",
            "accept_delivery",
            "dl_button_positive"
        )
        private val OLA_MOTIVATOR_CORE_FIELD_IDS = arrayOf(
            "m3",
            "m4",
            "tv_pickup_distance_time",
            "tv_drop_distance_time"
        )
        private val OLA_MOTIVATOR_ALL_FIELD_IDS = arrayOf(
            "m3",
            "m4",
            "tv_pickup_distance_time",
            "tv_drop_distance_time",
            "tv_detail_pickup_address",
            "tv_detail_drop_address"
        )
        private val OLA_CARD_CORE_FIELD_IDS = arrayOf(
            "motivator_line_1_a",
            "motivator_line_1_b",
            "motivator_line_2",
            "motivator_line_3"
        )
        private val OLA_CARD_ALL_FIELD_IDS = arrayOf(
            "motivator_line_1_a",
            "motivator_line_1_b",
            "motivator_line_2",
            "motivator_line_3",
            "pickup_address",
            "drop_address"
        )
        private val OLA_FAST_ACCEPT_WORDS = arrayOf("Accept", "स्वीकार", "स्वीकारा")
        private val FAST_ACCEPT_WORDS = arrayOf(
            "Accept", "स्वीकार", "Confirm", "पुष्ट", "कन्फर्म"
        )
        private val BHARAT_ACCEPT_VIEW_IDS = arrayOf(
            "ride_accept",
            "ride_accept_text"
        )
        private val BHARAT_CARD_CORE_FIELD_IDS = arrayOf(
            "fare",
            "per_km_fare",
            "pickupDistance",
            "tripDistance"
        )
        private val BHARAT_CARD_ALL_FIELD_IDS = arrayOf(
            "fare",
            "per_km_fare",
            "pickupDistance",
            "tripDistance",
            "source_address",
            "destination_address"
        )
        private val UBER_ACCEPT_VIEW_IDS = arrayOf(
            "dispatch_accept_tap",
            "job_board_offer_accept_tap",
            "offer_button",
            "upfront_offer_configurable_details_accept_button",
            "upfront_offer_configurable_details_auditable_accept_button",
            "upfront_offer_view_holder_button",
            "uda_details_accept_button"
        )
        private val UBER_FAST_ACCEPT_WORDS = arrayOf(
            "Match", "Accept", "Confirm", "मैच", "मॅच", "स्वीकार", "एक्सेप्ट"
        )
        @Volatile private var instance: TripAccessibilityService? = null
        @Volatile private var lastForegroundPkg: String = ""
        @Volatile private var heavyInitDone: Boolean = false
        @Volatile private var lastUpiPauseTriggerAtMs: Long = 0L

        /** Avoids flashing an alert during brief OS unbind/rebind while the foreground watchdog is monitoring recovery. */
        internal fun shouldAlertFromServiceDetach(
            turboEnabled: Boolean,
            pausedForUpi: Boolean,
            upiSafetyPaused: Boolean,
            accessibilityEnabledInOs: Boolean,
            foregroundWatchdogActive: Boolean
        ): Boolean {
            if (!turboEnabled || pausedForUpi || upiSafetyPaused) return false
            if (accessibilityEnabledInOs && foregroundWatchdogActive) return false
            return true
        }

        internal fun formatTapAxis(x: Int, y: Int, screenW: Int, screenH: Int): String {
            if (x <= 0 || y <= 0 || screenW <= 0 || screenH <= 0) return ""
            val pctX = ((x.toLong() * 100L) / screenW).toInt().coerceIn(0, 100)
            val pctY = ((y.toLong() * 100L) / screenH).toInt().coerceIn(0, 100)
            return "$pctX%,$pctY%@${screenW}x${screenH}"
        }

        internal fun isSafeTapPoint(x: Int, y: Int, screenW: Int, screenH: Int): Boolean {
            if (screenW <= 16 || screenH <= 64) return x > 0 && y > 0
            return x in 8 until (screenW - 8) && y in 40 until (screenH - 24)
        }

        /** Returns true when a window is empty-bounds (unmeasured) or large enough to hold a real offer card. */
        internal fun isSubstantialWindowBounds(
            isEmpty: Boolean,
            width: Int,
            height: Int,
            screenW: Int,
            screenH: Int
        ): Boolean {
            if (isEmpty) return true
            val minW = (screenW.coerceAtLeast(1) * 0.45f).toInt().coerceAtLeast(1)
            val minH = (screenH.coerceAtLeast(1) * 0.20f).toInt().coerceAtLeast(1)
            return width >= minW && height >= minH
        }

        internal fun isSafeForegroundForTap(
            activePkg: String?,
            fallbackLastFg: String,
            expectedPkg: String,
            ownPkg: String,
            requireSameForeground: Boolean
        ): Boolean {
            val live = activePkg?.takeIf { it.isNotBlank() }
            if (live != null) {
                if (isSettingsOrInstallerApp(live) || isSensitivePaymentOrBankingApp(live)) return false
                if (requireSameForeground && live == ownPkg) return false
                if (requireSameForeground && expectedPkg.isNotBlank() && live != expectedPkg) return false
                return true
            }
            if (isSettingsOrInstallerApp(fallbackLastFg) || isSensitivePaymentOrBankingApp(fallbackLastFg)) {
                return false
            }
            if (requireSameForeground && fallbackLastFg == ownPkg) {
                return false
            }
            if (requireSameForeground && expectedPkg.isNotBlank() &&
                fallbackLastFg.isNotBlank() && fallbackLastFg != expectedPkg
            ) {
                return false
            }
            return true
        }

        internal fun shouldSkipParentDescription(parentDesc: String, childTexts: List<String>): Boolean {
            val dClean = parentDesc.trim()
            if (dClean.isEmpty() || childTexts.isEmpty()) return false
            val dHasFare = dClean.contains('₹') || dClean.contains("Rs", ignoreCase = true)
            if (dHasFare && childTexts.none { it.contains('₹') || it.contains("Rs", ignoreCase = true) }) {
                return false
            }
            var coveredChars = 0
            for (raw in childTexts) {
                val c = raw.trim()
                if (c.equals(dClean, ignoreCase = true)) return true
                if (c.length >= 3 && dClean.contains(c, ignoreCase = true)) {
                    coveredChars += c.length
                }
            }
            return coveredChars * 10 >= dClean.length * 7
        }

        private val SETTINGS_AND_INSTALLER_PACKAGES = setOf(
            "com.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.securitycenter",
            "com.vivo.permissionmanager",
            "com.coloros.safecenter",
            "com.oplus.safecenter"
        )

        fun currentWindowPkg(): String = lastForegroundPkg

        fun isSettingsOrInstallerApp(pkg: String?): Boolean =
            !pkg.isNullOrBlank() && pkg in SETTINGS_AND_INSTALLER_PACKAGES

        internal val UPI_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "com.phonepe.app.business",
            "net.one97.paytm",
            "com.paytm.business",
            "in.org.npci.upiapp",
            "com.dreamplug.androidapp",
            "com.csam.icici.bank.imobile",
            "com.sbi.lotusintouch",
            "com.sbi.SBIFreedomPlus",
            "com.axis.mobile",
            "com.snapwork.hdfc",
            "com.hdfc.payzapp",
            "com.msf.kbank.mobile",
            "com.kotak811mobilebankingapp.instan",
            "com.bankofbaroda.mconnect",
            "com.fss.pnbpsp",
            "com.canarabank.mobility",
            "com.uboi.vyom",
            "com.indusind.indie",
            "com.idfcfirstbank.optimus",
            "com.fedmobile",
            "com.yesbank",
            "com.rblbank.mobank",
            "com.mobikwik_new",
            "com.freecharge.android",
            "in.amazon.mShop.android.shopping",
            "com.jio.myjio",
            "indwin.c3.shareapp",
            "com.fampay.in",
            "money.jupiter",
            "com.epifi.paisa",
            "com.naviapp",
            "money.super.payments",
            "com.myairtelapp",
            "org.altruist.BajajExperia",
            "com.nextbillion.groww",
            "com.bajajfinserv.app",
            "com.jio.jiofinance",
            "com.sbi.upi",
            "com.popclub.app",
            "com.olacabs.olamoney"
        )

        private val SENSITIVE_EXACT_TOKENS = setOf(
            "upi", "bank", "banking", "yono", "imobile", "payzapp", "kotak",
            "bhim", "phonepe", "paytm", "cred", "fampay", "jupiter", "epifi",
            "vyom", "fedmobile", "mobikwik", "freecharge", "paisa", "gpay",
            "groww", "slice", "bajajfin", "jiofinance", "popclub", "hdfc",
            "icici", "sbi", "axis", "idfc", "indusind", "canara", "rblbank",
            "yesbank", "mahabank", "unionbank", "pnbpsp"
        )
        private val SENSITIVE_PREFIX_TOKENS = arrayOf(
            "bank", "hdfc", "icici", "kotak", "phonepe", "paytm", "payzapp",
            "mobikwik", "freecharge", "bajajfin", "jiofin", "idfc", "canara",
            "indusind", "yesbank", "mahabank", "unionbank", "rblbank"
        )

        fun isSensitivePaymentOrBankingApp(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            if (pkg in UPI_PACKAGES) return true
            val lower = pkg.lowercase(Locale.ROOT)
            if (lower == "com.android.systemui" || lower == "android" || lower == "com.android.settings" ||
                lower == "com.google.android.gms" || lower.contains("inputmethod") ||
                lower.contains("keyboard") || lower.contains("launcher") ||
                DriverApps.nameOf(lower) != null || lower.contains("ridehelper")
            ) {
                return false
            }
            val segments = lower.split('.', '_', '-')
            return segments.any { tok ->
                tok.isNotEmpty() && (
                    tok in SENSITIVE_EXACT_TOKENS ||
                        SENSITIVE_PREFIX_TOKENS.any { tok.startsWith(it) } ||
                        (tok.endsWith("bank") && !tok.contains("power"))
                    )
            }
        }

        fun isRunning(): Boolean = instance != null

        fun disableNow() {
            runCatching { instance?.disableSelf() }
        }

        fun refreshPill(context: Context) {
            FloatingOverlayController.refreshNow()
        }

        /** Replaces the temporary OFF/standalone icon with the service-owned RT icon. */
        fun reclaimOverlay(context: Context) {
            val svc = instance ?: return
            if (!TurboRuntime.accessibilityConnected) return
            val controller = svc.overlayController
                ?: FloatingOverlayController(svc).also { svc.overlayController = it }
            controller.onServiceAttached()
        }

        fun clearOverlayForTap(x: Int, y: Int) {
            FloatingOverlayController.clearForTap(x, y)
        }

        fun requestImmediateScan(pkg: String) {
            val svc = instance ?: return
            if (!TurboRuntime.enabled || TurboRuntime.pause || !TurboRuntime.isTarget(pkg)) return
            val delays = longArrayOf(0L, 70L, 160L)
            val appName = svc.resolveApp(pkg) ?: return
            val h = svc.handlerFor(appName)
            for (delay in delays) {
                h.postDelayed({
                    if (!TurboRuntime.enabled || TurboRuntime.pause) return@postDelayed
                    val app = svc.resolveApp(pkg) ?: return@postDelayed
                    if (svc.stateFor(app).sent) return@postDelayed
                    val roots = svc.collectRoots(pkg, null)
                    if (roots.isNotEmpty()) {
                        svc.scanWindowAndAct(app, pkg, roots, System.nanoTime(), suppressIdleObserve = delay > 0L)
                    }
                }, delay)
            }
        }

        fun confirmFromNotification(context: Context, pkg: String) {
            val svc = instance ?: return
            if (!TurboRuntime.isTarget(pkg)) return
            svc.handlerForPkg(pkg).post { svc.confirmActiveBooking(pkg) }
        }
    }
}
