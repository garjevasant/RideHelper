package com.vasant.cab.update

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.Window
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.vasant.cab.R
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class UpdateInfo(
    val tagName: String,
    val versionName: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val releaseNotes: String,
    val updatedAt: String,
    val isNewer: Boolean
)

object AppUpdater {
    private const val DEFAULT_REPO_SLUG = "garjevasant/RideHelper"
    private const val ASSISTANT_REPO_SLUG = "garjevasant/RideHelpers"
    private fun repoSlugFor(packageName: String): String =
        if (packageName == "com.google.service.assistant") ASSISTANT_REPO_SLUG else DEFAULT_REPO_SLUG
    private fun latestReleaseApi(repoSlug: String): String = "https://api.github.com/repos/$repoSlug/releases/latest"
    private fun webLatestReleaseUrl(repoSlug: String): String = "https://github.com/$repoSlug/releases/latest"
    private fun webExpandedAssetsPrefix(repoSlug: String): String = "https://github.com/$repoSlug/releases/expanded_assets/"
    private const val CACHE_TTL_MS = 120_000L
    private const val PREF_UPDATER = "rf_updater"
    private const val KEY_SKIPPED_TAG = "skipped_tag"
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var activeDialog: Dialog? = null
    @Volatile private var activeDialogMandatory: Boolean = false
    @Volatile private var downloadInFlight: Boolean = false
    @Volatile private var installInFlightUntilMs: Long = 0L
    @Volatile private var pendingInstallFile: File? = null
    @Volatile private var cachedInfo: UpdateInfo? = null
    @Volatile private var cachedLocalVersion: String = ""
    @Volatile private var cachedAtMs: Long = 0L

    fun isSkipped(context: Context, tagName: String): Boolean {
        val skipped = context.getSharedPreferences(PREF_UPDATER, Context.MODE_PRIVATE)
            .getString(KEY_SKIPPED_TAG, "")
            .orEmpty()
        return skipped.isNotBlank() && skipped.equals(tagName.trim(), ignoreCase = true)
    }

    fun skipVersion(context: Context, tagName: String) {
        context.getSharedPreferences(PREF_UPDATER, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SKIPPED_TAG, tagName.trim())
            .apply()
    }

    fun clearSkipped(context: Context) {
        context.getSharedPreferences(PREF_UPDATER, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SKIPPED_TAG)
            .apply()
    }

    fun currentVersionName(context: Context): String {
        return runCatching {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0"
        }.getOrDefault("1.0")
    }

    fun isNewerVersion(remoteVersionRaw: String, localVersionRaw: String): Boolean {
        val remoteParts = parseVersionParts(remoteVersionRaw)
        val localParts = parseVersionParts(localVersionRaw)
        // Legacy 4-part builds (e.g. 4.2.0.76 - 4.2.0.78) are superseded by the new Ver. 1.0.1+ release track.
        val localIsLegacy4Part = localParts.size >= 4 && localParts[0] == 4
        val remoteIsNewTrack = remoteParts.isNotEmpty() && remoteParts[0] in 1..3
        if (localIsLegacy4Part && remoteIsNewTrack) return true

        val remoteIsLegacy4Part = remoteParts.size >= 4 && remoteParts[0] == 4
        val localIsNewTrack = localParts.isNotEmpty() && localParts[0] in 1..3
        if (localIsNewTrack && remoteIsLegacy4Part) return false

        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return listOf(0)
        return Regex("\\d+").findAll(cleaned).mapNotNull { it.value.toIntOrNull() }.toList().ifEmpty { listOf(0) }
    }

    /** Returns true only when an announcement text is clearly an app-install/version update prompt. */
    fun isUpdateAnnouncementText(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val lower = raw.lowercase(java.util.Locale.ROOT)
        return lower.contains("new version of the app") ||
            lower.contains("update available") ||
            lower.contains("please update") ||
            lower.contains("install the update") ||
            lower.contains("download update") ||
            lower.contains("install update") ||
            lower.contains("mandatory update") ||
            lower.contains("update for the best") ||
            lower.contains("new update v") ||
            lower.contains("नया वर्जन") ||
            lower.contains("नवीन आवृत्ती") ||
            lower.contains("नवीन व्हर्जन")
    }

    /** Returns true when an announcement targets outdated app versions rather than all drivers. */
    fun isUpdateAnnouncement(message: String, mandatoryUpdate: Boolean = false, minAppVersion: String = ""): Boolean {
        return mandatoryUpdate || minAppVersion.isNotBlank() || isUpdateAnnouncementText(message)
    }

    /**
     * Decides whether an announcement should be shown on [localVersionRaw].
     * Returns null only when an update-type announcement has no minAppVersion and [latestRemoteVersionRaw]
     * must be resolved from GitHub first.
     */
    fun shouldShowAnnouncement(
        announcement: com.vasant.cab.FirebaseUserRepo.Announcement,
        localVersionRaw: String,
        latestRemoteVersionRaw: String? = null
    ): Boolean? {
        if (!announcement.active || announcement.message.isBlank()) return false
        if (!isUpdateAnnouncement(announcement.message, announcement.mandatoryUpdate, announcement.minAppVersion)) {
            return true
        }
        val targetVersion = announcement.minAppVersion.trim().ifBlank { latestRemoteVersionRaw?.trim().orEmpty() }
        if (targetVersion.isBlank()) return null
        return isNewerVersion(targetVersion, localVersionRaw)
    }

    internal fun extractTagFromReleaseUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val marker = "/releases/tag/"
        val idx = url.indexOf(marker, ignoreCase = true)
        if (idx < 0) return null
        val raw = url.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .trim()
        return raw.takeIf { it.isNotEmpty() }
    }

    internal fun parseApkAssetPathFromExpandedHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val match = Regex("""href\s*=\s*["']([^"']*/releases/download/[^"']+\.apk)["']""", RegexOption.IGNORE_CASE)
            .find(html) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    fun checkLatest(context: Context, force: Boolean = false, onResult: (Result<UpdateInfo>) -> Unit) {
        val localVersion = currentVersionName(context)
        val cached = cachedInfo
        if (!force && cached != null && cachedLocalVersion == localVersion &&
            System.currentTimeMillis() - cachedAtMs < CACHE_TTL_MS
        ) {
            mainHandler.post { onResult(Result.success(cached)) }
            return
        }
        val repoSlug = repoSlugFor(context.packageName)
        io.execute {
            val res = runCatching {
                val info = runCatching { fetchLatestFromApi(localVersion, repoSlug) }
                    .getOrElse { apiErr ->
                        runCatching { fetchLatestFromWeb(localVersion, repoSlug) }
                            .getOrElse { webErr ->
                                throw IllegalStateException(
                                    com.vasant.cab.ConnectivityMonitor.friendlyNetworkError(
                                        context,
                                        webErr,
                                        apiErr.message
                                    )
                                )
                            }
                    }
                cachedInfo = info
                cachedLocalVersion = localVersion
                cachedAtMs = System.currentTimeMillis()
                info
            }
            mainHandler.post { onResult(res) }
        }
    }

    private fun fetchLatestFromWeb(localVersion: String, repoSlug: String): UpdateInfo {
        var currentUrl = webLatestReleaseUrl(repoSlug)
        var resolvedTag: String? = null
        for (hop in 0 until 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "RideHelper-Android")
            }
            val code = conn.responseCode
            val loc = conn.getHeaderField("Location")
            conn.disconnect()
            val candidateUrl = if (!loc.isNullOrBlank()) URL(URL(currentUrl), loc).toString() else currentUrl
            resolvedTag = extractTagFromReleaseUrl(candidateUrl)
            if (resolvedTag != null) break
            if (code in 301..308 && !loc.isNullOrBlank()) {
                currentUrl = candidateUrl
            } else {
                break
            }
        }
        val tag = resolvedTag ?: error("Could not resolve latest release tag.")
        val encodedTag = java.net.URLEncoder.encode(tag, "UTF-8")
        val assetsConn = (URL("${webExpandedAssetsPrefix(repoSlug)}$encodedTag").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "RideHelper-Android")
        }
        val assetsCode = assetsConn.responseCode
        if (assetsCode !in 200..299) {
            assetsConn.disconnect()
            error("Update server returned HTTP $assetsCode")
        }
        val html = assetsConn.inputStream.bufferedReader().use { it.readText() }
        assetsConn.disconnect()
        val assetHref = parseApkAssetPathFromExpandedHtml(html)
            ?: error("No APK asset found in release $tag")
        val apkUrl = URL(URL("https://github.com"), assetHref).toString()
        val normalizedRemote = tag.removePrefix("v").removePrefix("V")
        return UpdateInfo(
            tagName = tag,
            versionName = normalizedRemote,
            apkUrl = apkUrl,
            apkSizeBytes = 0L,
            releaseNotes = "A new version of Ride Helper ($tag) is ready.\nTap Download & Install to update.",
            updatedAt = "",
            isNewer = isNewerVersion(normalizedRemote, localVersion)
        )
    }

    private fun fetchLatestFromApi(localVersion: String, repoSlug: String): UpdateInfo {
        val conn = (URL(latestReleaseApi(repoSlug)).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "RideHelper-Android")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            error("Update server returned HTTP $code")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val json = JSONObject(body)
        val tag = json.optString("tag_name", "v$localVersion").ifBlank { "v$localVersion" }
        val rawBody = json.optString("body", "").trim()
        val notes = if (rawBody.isBlank() ||
            rawBody.contains("github", ignoreCase = true) ||
            rawBody.contains("clay", ignoreCase = true)
        ) {
            "A new version of Ride Helper is ready.\nTap Download & Install to update."
        } else {
            rawBody
        }
        val assets = json.optJSONArray("assets")
        var apkUrl = ""
        var apkSize = 0L
        var updatedAt = json.optString("published_at", "")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "")
                    apkSize = a.optLong("size", 0L)
                    updatedAt = a.optString("updated_at", updatedAt)
                    break
                }
            }
        }
        if (apkUrl.isBlank()) error("No APK asset found in release $tag")
        val normalizedRemote = tag.removePrefix("v").removePrefix("V")
        return UpdateInfo(
            tagName = tag,
            versionName = normalizedRemote,
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            releaseNotes = notes,
            updatedAt = updatedAt,
            isNewer = isNewerVersion(normalizedRemote, localVersion)
        )
    }

    fun downloadAndInstall(
        url: String,
        expectedBytes: Long,
        cacheDir: File,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit,
        onDone: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        io.execute {
            runCatching {
                val outDir = File(cacheDir, "updates").apply { mkdirs() }
                val outFile = File(outDir, "RideHelper-update.apk")
                if (outFile.exists()) outFile.delete()

                var conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 12000
                    readTimeout = 20000
                    setRequestProperty("User-Agent", "RideHelper-Android")
                }
                var redirects = 0
                while (conn.responseCode in 301..308 && redirects < 5) {
                    val next = conn.getHeaderField("Location") ?: break
                    val resolvedUrl = URL(conn.url, next)
                    conn.disconnect()
                    conn = (resolvedUrl.openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 12000
                        readTimeout = 20000
                        setRequestProperty("User-Agent", "RideHelper-Android")
                    }
                    redirects++
                }
                if (conn.responseCode !in 200..299) {
                    val code = conn.responseCode
                    conn.disconnect()
                    error("Download failed (HTTP $code)")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedBytes
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastEmit = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 80L || (total > 0 && downloaded >= total)) {
                                lastEmit = now
                                val pct = if (total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                                mainHandler.post { onProgress(pct, downloaded, total) }
                            }
                        }
                        output.flush()
                    }
                }
                conn.disconnect()
                outFile
            }.onSuccess { file ->
                mainHandler.post { onDone(file) }
            }.onFailure { err ->
                mainHandler.post { onError(err.localizedMessage ?: "Download failed.") }
            }
        }
    }

    private fun verifyApk(context: Context, apkFile: File): String? {
        val pm = context.packageManager
        val archiveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        }.getOrNull() ?: return "Downloaded file is not a valid APK."
        if (archiveInfo.packageName != context.packageName) {
            return "APK package mismatch (${archiveInfo.packageName})."
        }
        val installedInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val installedCode = if (installedInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installedInfo.longVersionCode
            else @Suppress("DEPRECATION") installedInfo.versionCode.toLong()
        } else 0L
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION") archiveInfo.versionCode.toLong()
        }
        if (installedCode > 0L && archiveCode < installedCode) {
            return "APK build ($archiveCode) is older than installed ($installedCode)."
        }
        return null
    }

    fun resumePendingInstallIfAllowed(activity: ComponentActivity) {
        val file = pendingInstallFile ?: return
        if (!file.exists()) {
            pendingInstallFile = null
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            return
        }
        pendingInstallFile = null
        installInFlightUntilMs = 0L
        installApk(activity, file)
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs < installInFlightUntilMs) {
            return true
        }
        val err = verifyApk(context, apkFile)
        if (err != null) {
            pendingInstallFile = null
            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            pendingInstallFile = apkFile
            installInFlightUntilMs = nowMs + 1500L
            Toast.makeText(context, context.getString(R.string.update_allow_install_toast), Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            return false
        }
        pendingInstallFile = null
        installInFlightUntilMs = nowMs + 1800L
        val appCtx = context.applicationContext

        // Primary path: launch the system package installer directly from foreground Activity
        // via FileProvider ACTION_VIEW to avoid Android 12-15 / OEM BroadcastReceiver BAL blocks.
        val directLaunched = runCatching {
            val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
        if (directLaunched) {
            return true
        }

        // Fallback path: PackageInstaller session if ACTION_VIEW fails on a device ROM.
        io.execute {
            runCatching {
                val installer = appCtx.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(appCtx.packageName)
                    setSize(apkFile.length())
                }
                val sessionId = installer.createSession(params)
                val session = installer.openSession(sessionId)
                try {
                    session.openWrite("ridehelper.apk", 0L, apkFile.length()).use { out ->
                        apkFile.inputStream().use { input ->
                            input.copyTo(out, 64 * 1024)
                        }
                        session.fsync(out)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                    val callbackIntent = Intent(appCtx, UpdateReceiver::class.java)
                        .setAction("${appCtx.packageName}.UPDATE_STATUS")
                    val pi = PendingIntent.getBroadcast(appCtx, 7401, callbackIntent, flags)
                    session.commit(pi.intentSender)
                    session.close()
                } catch (t: Throwable) {
                    runCatching { session.abandon() }
                    throw t
                }
            }.onFailure { err2 ->
                installInFlightUntilMs = 0L
                mainHandler.post {
                    Toast.makeText(appCtx, "Install failed: ${err2.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
        return true
    }

    fun isMandatoryShowing(): Boolean = activeDialog?.isShowing == true && activeDialogMandatory

    fun isBusyWithUpdate(): Boolean =
        isMandatoryShowing() || downloadInFlight || SystemClock.elapsedRealtime() < installInFlightUntilMs

    fun showUpdateDialog(activity: ComponentActivity, info: UpdateInfo, mandatory: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (isMandatoryShowing()) return
        runCatching { activeDialog?.dismiss() }
        val dialog = Dialog(activity)
        activeDialog = dialog
        activeDialogMandatory = mandatory
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_clay_update)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCancelable(!mandatory)
        dialog.setCanceledOnTouchOutside(!mandatory)

        val localVersion = currentVersionName(activity)
        val halo = dialog.findViewById<FrameLayout>(R.id.updateIconHalo)
        val title = dialog.findViewById<TextView>(R.id.updateTitle)
        val versionPill = dialog.findViewById<TextView>(R.id.updateVersionPill)
        val notesText = dialog.findViewById<TextView>(R.id.updateNotesText)
        val progressGroup = dialog.findViewById<View>(R.id.updateProgressGroup)
        val progressStatus = dialog.findViewById<TextView>(R.id.updateProgressStatus)
        val progressPercent = dialog.findViewById<TextView>(R.id.updateProgressPercent)
        val progressBar = dialog.findViewById<ProgressBar>(R.id.updateProgressBar)
        val sizeText = dialog.findViewById<TextView>(R.id.updateSizeText)
        val actionBtn = dialog.findViewById<MaterialButton>(R.id.updateActionButton)
        val skipBtn = dialog.findViewById<MaterialButton>(R.id.updateSkipButton)
        val laterBtn = dialog.findViewById<MaterialButton>(R.id.updateLaterButton)
        if (mandatory) {
            title.text = activity.getString(R.string.dialog_mandatory_update_title)
            skipBtn.visibility = View.GONE
            laterBtn.visibility = View.GONE
            (skipBtn.parent as? View)?.visibility = View.GONE
        }

        versionPill.text = "v$localVersion  →  Ver. ${info.versionName.ifBlank { info.tagName.removePrefix("v").removePrefix("V") }}"
        notesText.text = if (mandatory && !info.releaseNotes.contains("mandatory", ignoreCase = true)) {
            "${info.releaseNotes}\n\nThis update is mandatory to continue using Ride Helper."
        } else {
            info.releaseNotes
        }

        val pulseAnim = ObjectAnimator.ofFloat(halo, View.SCALE_X, 1f, 1.08f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val pulseAnimY = ObjectAnimator.ofFloat(halo, View.SCALE_Y, 1f, 1.08f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        pulseAnim.start()
        pulseAnimY.start()

        val preDownloaded = File(activity.cacheDir, "updates/RideHelper-update.apk").takeIf {
            it.exists() && it.length() > 100_000L && verifyApk(activity, it) == null &&
                run {
                    val pInfo = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            activity.packageManager.getPackageArchiveInfo(it.absolutePath, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            activity.packageManager.getPackageArchiveInfo(it.absolutePath, 0)
                        }
                    }.getOrNull()
                    val pkgVer = pInfo?.versionName.orEmpty().removePrefix("v").removePrefix("V")
                    val targetVer = info.versionName.ifBlank { info.tagName }.removePrefix("v").removePrefix("V")
                    pkgVer.isNotBlank() && pkgVer.equals(targetVer, ignoreCase = true)
                }
        }
        var downloadedFile: File? = preDownloaded
        if (preDownloaded != null) {
            progressGroup.visibility = View.VISIBLE
            progressBar.progress = 100
            progressPercent.text = "100%"
            progressStatus.text = activity.getString(R.string.update_download_complete)
            title.text = activity.getString(R.string.dialog_update_ready_title)
            actionBtn.text = activity.getString(R.string.btn_install_now)
        }
        actionBtn.setOnClickListener {
            if (downloadInFlight) return@setOnClickListener
            val readyFile = downloadedFile
            if (readyFile != null && readyFile.exists()) {
                actionBtn.isEnabled = false
                installApk(activity, readyFile)
                mainHandler.postDelayed({
                    if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                        actionBtn.isEnabled = true
                    }
                }, 2500L)
                return@setOnClickListener
            }
            clearSkipped(activity)
            downloadInFlight = true
            actionBtn.isEnabled = false
            actionBtn.text = activity.getString(R.string.btn_downloading)
            skipBtn.isEnabled = false
            laterBtn.isEnabled = false
            progressGroup.visibility = View.VISIBLE
            progressGroup.alpha = 0f
            progressGroup.animate().alpha(1f).setDuration(250).start()

            downloadAndInstall(
                url = info.apkUrl,
                expectedBytes = info.apkSizeBytes,
                cacheDir = activity.cacheDir,
                onProgress = { pct, downloaded, total ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        progressBar.setProgress(pct, true)
                    } else {
                        progressBar.progress = pct
                    }
                    progressPercent.text = "$pct%"
                    val dlMb = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                    val totMb = if (total > 0) String.format("%.1f", total / (1024.0 * 1024.0)) else "?"
                    sizeText.text = "$dlMb MB / $totMb MB"
                },
                onDone = { apkFile ->
                    downloadInFlight = false
                    downloadedFile = apkFile
                    progressBar.progress = 100
                    progressPercent.text = "100%"
                    progressStatus.text = activity.getString(R.string.update_download_complete)
                    title.text = activity.getString(R.string.dialog_update_ready_title)
                    actionBtn.isEnabled = false
                    actionBtn.text = activity.getString(R.string.btn_install_now)
                    if (!mandatory) {
                        skipBtn.isEnabled = true
                        laterBtn.isEnabled = true
                    }
                    installApk(activity, apkFile)
                    mainHandler.postDelayed({
                        if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                            actionBtn.isEnabled = true
                        }
                    }, 2500L)
                },
                onError = { errMsg ->
                    downloadInFlight = false
                    progressStatus.text = activity.getString(R.string.update_download_failed)
                    sizeText.text = errMsg
                    actionBtn.isEnabled = true
                    actionBtn.text = activity.getString(R.string.btn_retry_download)
                    if (!mandatory) {
                        skipBtn.isEnabled = true
                        laterBtn.isEnabled = true
                    }
                }
            )
        }

        skipBtn.setOnClickListener {
            skipVersion(activity, info.tagName)
            Toast.makeText(activity, activity.getString(R.string.update_skipped_toast_fmt, info.tagName), Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        laterBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            pulseAnim.cancel()
            pulseAnimY.cancel()
            if (activeDialog === dialog) {
                activeDialog = null
                activeDialogMandatory = false
            }
        }
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (mandatory) {
            clearSkipped(activity)
        }
    }
}
