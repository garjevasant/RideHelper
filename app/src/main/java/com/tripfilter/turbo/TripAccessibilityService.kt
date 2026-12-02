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
    private val latestEvents = ConcurrentHashMap<String, AccessibilityEvent>()
    private val drainQueued = AtomicBoolean(false)
    private val winKickQueued = AtomicBoolean(false)
    private val winChangedAt = HashMap<Int, Long>()
    private val winBounds = HashMap<Int, Rect>()
    private val learnedWord = HashMap<String, String>()

    @Volatile private var activeRideId = -1L
    @Volatile private var lastTappedRideId = -1L
    @Volatile private var lastTappedApp = ""
    @Volatile private var lastTappedFare = -1.0
    @Volatile private var lastTappedPickupKm = -1.0
    @Volatile private var lastTappedTripKm = -1.0
    @Volatile private var lastTappedSpeedMs = 0L
    @Volatile private var lastTappedRecordAt = 0L
    @Volatile private var activeKey = ""
    @Volatile private var activeApp = ""
    @Volatile private var activePkg = ""
    @Volatile private var activeFare = -1.0
    @Volatile private var activePickupKm = -1.0
    @Volatile private var activeTripKm = -1.0
    @Volatile private var activeSpeedMs = 0L
    @Volatile private var activeSent = false
    @Volatile private var sentAt = 0L
    @Volatile private var lastTapAt = 0L
    @Volatile private var tapCount = 0
    @Volatile private var tapLabel: String? = null
    @Volatile private var takenKey = ""
    @Volatile private var lostKey = ""
    @Volatile private var activeBtn: AccessibilityNodeInfo? = null
    @Volatile private var uberWinId = -1
    @Volatile private var uberX = 0
    @Volatile private var uberY = 0
    @Volatile private var uberBlindKey = ""
    @Volatile private var uberTripAtStart = false
    @Volatile private var touchSerial = 0
    @Volatile private var olaArmKey = ""
    @Volatile private var olaDoneKey = ""
    @Volatile private var olaThread: Thread? = null
    @Volatile private var olaPolling = false
    @Volatile private var olaSeenNs = 0L
    @Volatile private var seenKey = ""
    @Volatile private var seenAt = 0L
    @Volatile private var lastDeclineKey = ""
    @Volatile private var lastDeclineAt = 0L
    private val gestureBusy = AtomicBoolean(false)
    @Volatile private var gestureAtMs = 0L
    private var watchTick = 0
    private var overlayController: FloatingOverlayController? = null
    private val probedAt = ConcurrentHashMap<String, Long>()
    private var acceptedSoundPool: android.media.SoundPool? = null
    @Volatile private var acceptedSoundId = 0
    @Volatile private var acceptedSoundReady = false

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            gestureBusy.set(false)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            gestureBusy.set(false)
        }
    }

    private data class Scan(val nodes: ArrayList<AccessibilityNodeInfo>, val texts: ArrayList<String>)

    private val drainEvents: Runnable = object : Runnable {
        override fun run() {
            var processed = true
            while (processed) {
                processed = false
                val keys = ArrayList(latestEvents.keys)
                for (pkg in keys) {
                    val ev = latestEvents.remove(pkg) ?: continue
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
            drainQueued.set(false)
            if (latestEvents.isNotEmpty() && drainQueued.compareAndSet(false, true)) {
                engHandler.post(this)
            }
        }
    }

    private val winKick: Runnable = Runnable {
        winKickQueued.set(false)
        if (!TurboRuntime.enabled || TurboRuntime.pause) return@Runnable
        val windowList = runCatching { windows }.getOrNull() ?: return@Runnable
        val startedNs = System.nanoTime()
        val liveIds = HashSet<Int>(windowList.size)
        for (win in windowList) {
            val id = win.id
            liveIds.add(id)
            val rect = Rect()
            win.getBoundsInScreen(rect)
            val prev = winBounds[id]
            if (prev == null || prev != rect) {
                winBounds[id] = rect
                synchronized(winChangedAt) { winChangedAt[id] = SystemClock.uptimeMillis() }
                if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    win.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                ) {
                    val root = runCatching { win.root }.getOrNull() ?: continue
                    val pkg = root.packageName?.toString() ?: continue
                    val app = resolveApp(pkg) ?: continue
                    if (TurboRuntime.isTarget(pkg) && (activeKey.isEmpty() || app != activeApp)) {
                        if (scanWindowAndAct(app, pkg, listOf(root), startedNs)) break
                    }
                }
            }
        }
        winBounds.keys.retainAll(liveIds)
        synchronized(winChangedAt) { winChangedAt.keys.retainAll(liveIds) }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            try {
                val foregroundPackage = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                if (isSensitivePaymentOrBankingApp(foregroundPackage)) {
                    handleSensitiveAppForeground()
                    engHandler.postDelayed(this, 250L)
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
                    if (watchTick % 25 == 0) HelperTap.ping()
                    val windowList = runCatching { windows }.getOrNull()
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
                            for ((pkg, roots) in byPkg) {
                                val app = resolveApp(pkg) ?: continue
                                roots.forEach { runCatching { it.refresh() } }
                                if (scanWindowAndAct(app, pkg, roots, startedNs)) break
                            }
                        }
                        val nextDelayMs = if (byPkg.isNotEmpty()) 60L else 120L
                        engHandler.postDelayed(this, nextDelayMs)
                        return
                    }
                }
            } catch (_: Throwable) {
            }
            engHandler.postDelayed(this, 120L)
        }
    }

    override fun onServiceConnected() {
        if (!AppIntegrity.isTrusted(this)) {
            TurboRuntime.enabled = false
            disableSelf()
            return
        }
        instance = this
        instance = this
        runCatching { TurboRuntime.load(this) }
        runCatching { HelperTap.init(this) }
        TurboRuntime.accessibilityConnected = true
        TurboRuntime.lastError = ""
        engHandler.removeCallbacks(watchdog)
        engHandler.postDelayed(watchdog, 120L)
        val controller = overlayController ?: FloatingOverlayController(this).also { overlayController = it }
        controller.onServiceAttached()
        initAcceptedSound()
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
            if (event == null || !TurboRuntime.enabled || TurboRuntime.pause) return
            val eventType = event.eventType
            if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                if (winKickQueued.compareAndSet(false, true)) {
                    engHandler.post(winKick)
                }
                return
            }
            val pkg = event.packageName?.toString() ?: return
            if (isSensitivePaymentOrBankingApp(pkg)) {
                handleSensitiveAppForeground()
                return
            }
            if (TurboRuntime.upiSafetyPaused && pkg != "com.android.systemui") {
                clearUpiSafetyPause()
            }
            if (pkg == packageName) return
            if (DriverApps.nameOf(pkg) == null && TurboRuntime.targetUber) {
                probeUber(pkg, event)
            }
            if (!TurboRuntime.isTarget(pkg)) return
            FloatingOverlayController.setTargetDriverAppForeground(true)
            if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return

            @Suppress("DEPRECATION")
            val copy = AccessibilityEvent.obtain(event)
            @Suppress("DEPRECATION")
            latestEvents.put(pkg, copy)?.let { prev -> runCatching { prev.recycle() } }
            if (drainQueued.compareAndSet(false, true)) {
                engHandler.post(drainEvents)
            }
        } catch (t: Throwable) {
            Log.w("ServiceCore", "onAccessibilityEvent error: $t")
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
        val roots = collectRoots(pkg, event)
        if (roots.isEmpty()) return
        scanWindowAndAct(app, pkg, roots, startedNs)
    }

    private fun collectRoots(pkg: String, event: AccessibilityEvent?): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val seenIds = HashSet<Int>()
        fun addIfMatch(root: AccessibilityNodeInfo?, allowNullPkg: Boolean = false) {
            if (root == null) return
            val rootPkg = root.packageName?.toString()
            if (rootPkg != pkg && !(allowNullPkg && rootPkg.isNullOrBlank())) return
            val winId = root.windowId
            if (winId >= 0 && !seenIds.add(winId)) return
            result.add(root)
        }
        runCatching { windows }.getOrNull()?.forEach { win ->
            addIfMatch(runCatching { win.root }.getOrNull())
        }
        addIfMatch(rootInActiveWindow)
        if (event != null) {
            var cur = event.source
            var hops = 0
            while (cur != null && hops < 40) {
                val p = cur.parent ?: break
                cur = p
                hops++
            }
            addIfMatch(cur, allowNullPkg = true)
        }
        return result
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
        startedNs: Long
    ): Boolean {
        var devDialogSeen = false
        var bestOffer: Triple<Scan, RideParser.Trip, AccessibilityNodeInfo?>? = null
        var postAcceptSeen = false
        var lostSeen = false
        val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)

        if (app == "BharatTaxi") {
            for (root in roots) {
                val fastResult = tryFastPathBharat(pkg, root, acceptWords, startedNs)
                if (fastResult != null) return fastResult
            }
        }

        for (root in roots) {
            val scan = scanRoot(root)
            if (scan.texts.isEmpty()) continue

            if (app == "Ola" && isOlaDevOptionsDialog(scan.texts)) {
                devDialogSeen = true
                // Skip only this dialog window so offer windows on top still process.
                continue
            }

            if (scan.texts.any { OutcomeText.isLost(it) }) lostSeen = true
            val isOfferWin = OutcomeText.looksLikeOffer(scan.texts, acceptWords)
            if ((!isOfferWin && scan.texts.any { OutcomeText.isPostAccept(it) }) ||
                OutcomeText.hasStrongPostAccept(scan.texts)
            ) {
                postAcceptSeen = true
            }

            if (app == "Ola") {
                val hasOlaAdNode = scan.nodes.any {
                    val vid = it.viewIdResourceName.orEmpty()
                    vid.contains("ola_ad_", ignoreCase = true) ||
                        (vid.contains("template_1_header", ignoreCase = true) && RideParser.isNonTripPromo(scan.texts.joinToString(" ")))
                }
                val hasDlButton = scan.nodes.any {
                    it.viewIdResourceName?.endsWith("dl_button_positive") == true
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
            val acceptNode = findAccept(root, scan, app, pkg, trip.hasDistances)
            val hasOfferSignal = acceptNode != null || OutcomeText.looksLikeOffer(scan.texts, acceptWords)
            val promoScreen = RideParser.isNonTripPromo(scan.texts.joinToString(" ")) && !hasOfferSignal
            if (!promoScreen && trip.fare >= 0.0 && (acceptNode != null || trip.hasDistances)) {
                if (bestOffer == null || (bestOffer.third == null && acceptNode != null)) {
                    bestOffer = Triple(scan, trip, acceptNode)
                }
            } else if (app == "Uber" && acceptNode != null && trip.fare < 0.0) {
                TurboRuntime.observeTrip(pkg, -1.0, true, "Uber offer button visible; reading fare")
            }
        }

        if (lostSeen && activeSent && app == activeApp) {
            markLost("Driver app reported ride unavailable")
            return true
        }

        if (postAcceptSeen && (TurboRuntime.hasPendingAcceptance(pkg) || hasRecentTap(pkg))) {
            confirmActiveBooking(pkg)
            return true
        }

        if (app == "Uber" && activeSent && activeApp == "Uber" && bestOffer?.third == null &&
            (postAcceptSeen || uberTripShowing(pkg))
        ) {
            confirmActiveBooking(pkg)
            return true
        }

        val offer = bestOffer ?: run {
            if (devDialogSeen) {
                if (TurboRuntime.lastError != "Ola requires Developer Options off") {
                    TurboRuntime.lastError = "Ola requires Developer Options off"
                    TurboForegroundService.refreshEnhanced(this)
                }
                TurboRuntime.observeTrip(pkg, status = "Blocked by Ola Developer Options dialog")
            } else {
                TurboRuntime.observeTrip(pkg, status = "Scanning driver-app window")
            }
            return false
        }

        if (TurboRuntime.lastError == "Ola requires Developer Options off") {
            TurboRuntime.lastError = ""
        }

        val (scan, trip, acceptNode) = offer
        if (acceptNode == null) {
            if (OutcomeText.looksLikeOffer(scan.texts, acceptWords) || trip.fare < 3000.0) {
                TurboRuntime.observeTrip(pkg, trip.fare, false, "Fare ₹${trip.fare.toInt()} detected; waiting for Accept button")
            }
            if (app == "Ola") olaPoll(pkg, startedNs)
            return false
        }

        return evaluateAndActOnOffer(app, pkg, scan, trip, acceptNode, acceptWords, startedNs)
    }

    private fun evaluateAndActOnOffer(
        app: String,
        pkg: String,
        scan: Scan,
        trip: RideParser.Trip,
        acceptNode: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long
    ): Boolean {
        val tripKey = if (app == "Ola" || app == "Uber") {
            "$app:${trip.fare.toInt()}"
        } else {
            "$app:${trip.fare.toInt()}:${trip.pickupKm}:${trip.tripKm}"
        }
        if (tripKey != seenKey || System.currentTimeMillis() - seenAt > 20_000L) {
            seenKey = tripKey
            seenAt = System.currentTimeMillis()
        }

        if (activeSent && tripKey == activeKey) {
            noteAcceptingOrTaken(app, scan.texts, acceptNode)
            if (tripKey != takenKey) {
                retryIfNeeded(acceptNode, app, pkg)
            }
            return true
        }

        val fareEligible = TurboRuntime.shouldAccept(
            pkg, trip.fare, trip.pickupKm, trip.airport, trip.longTrip, trip.surge, trip.displayedFarePerKm
        )
        val gotoEligible = !TurboRuntime.gotoEnabled || TurboRuntime.gotoAreas.isEmpty() ||
            PlaceMatch.matchesTrip(trip.pickupAddr, trip.dropAddr, scan.texts, TurboRuntime.gotoAreas)
        if (!fareEligible || !gotoEligible) {
            val minRequired = TurboRuntime.minFareFor(pkg).toInt()
            val reason = if (!fareEligible) {
                "Below minimum fare (₹${trip.fare.toInt()} < ₹$minRequired)"
            } else {
                "Outside Go-To areas (${TurboRuntime.gotoAreas.joinToString(", ")})"
            }
            if (TurboRuntime.autoDecline) {
                tryAutoDecline(app, pkg, scan, acceptNode, tripKey, trip, acceptWords, reason)
            } else {
                TurboRuntime.observeTrip(pkg, trip.fare, true, "Offer ₹${trip.fare.toInt()} skipped ($reason)")
                RideStore.get(this).recordOffer(app, trip, "SKIPPED", reason)
            }
            return false
        }

        val label = nodeText(acceptNode).ifBlank { btnLabel(acceptNode) }
        if (app == "Ola" && OlaCountdown.counting(label)) {
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Ola ₹${trip.fare.toInt()}: waiting for countdown ($label)")
            olaArm(pkg, tripKey, acceptNode, trip, startedNs)
            return true
        }

        if (!TurboRuntime.tryClaimTrip(pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm)) {
            return true
        }

        executeAccept(acceptNode, app, pkg, tripKey, trip, startedNs)
        return true
    }

    private fun fastExtractFare(root: AccessibilityNodeInfo): Double {
        val rupees = runCatching { root.findAccessibilityNodeInfosByText("₹") }.getOrNull().orEmpty()
        val candidates = if (rupees.isNotEmpty()) rupees else {
            runCatching { root.findAccessibilityNodeInfosByText("Rs") }.getOrNull().orEmpty()
        }
        if (candidates.isEmpty() || candidates.size > 12) return -1.0
        for (node in candidates) {
            val txt = nodeText(node).trim()
            if (txt.equals("₹")) {
                val parent = node.parent ?: continue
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
                                if (v != null && v in 10.0..50000.0) return v
                            }
                        } else if (nextTxt.isNotEmpty()) {
                            break
                        }
                    }
                }
            } else {
                val parsed = RideParser.parse(listOf(txt))
                if (parsed.fare >= 10.0) return parsed.fare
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

    private fun scanRoot(root: AccessibilityNodeInfo): Scan {
        val nodes = ArrayList<AccessibilityNodeInfo>(128)
        val texts = ArrayList<String>(128)
        val stack = ArrayDeque<AccessibilityNodeInfo>(128)
        stack.addLast(root)
        var count = 0
        while (stack.isNotEmpty() && count < 2500) {
            val node = stack.removeLast()
            count++
            val t = node.text?.toString()
            val d = node.contentDescription?.toString()
            if (!t.isNullOrEmpty()) texts.add(t)
            if (!d.isNullOrEmpty() && d != t) texts.add(d)
            nodes.add(node)
            for (i in node.childCount - 1 downTo 0) {
                node.getChild(i)?.let(stack::addLast)
            }
        }
        return Scan(nodes, texts)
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
            val byViewId = runCatching {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/dl_button_positive")
            }.getOrNull().orEmpty()
            for (node in byViewId) {
                val label = btnLabel(node).trim()
                if (!label.equals("ok", ignoreCase = true) && !ButtonText.isDecline(label)) {
                    return node
                }
            }
        }

        val keywords = TurboRuntime.effectiveKeywordsFor(pkg)
        val extraWords = arrayOf(
            "accept", "accept ride", "match", "confirm", "कन्फर्म", "पुष्टी करा",
            "स्वीकार", "स्वीकारा", "स्वीकार करा",
            "स्वीकार करें", "स्वीकरणे", "मॅच", "मैच", "मॅच करा", "मैच करें",
            "एक्सेप्ट", "मेच", "मॉच", "पुष्टी"
        )
        val combined = LinkedHashSet<String>()
        learnedWord[pkg]?.takeIf { !it.startsWith("id:") }?.let { combined.add(it) }
        keywords.forEach { if (it.isNotBlank()) combined.add(it.trim()) }
        extraWords.forEach { combined.add(it) }

        for (word in combined) {
            val matches = ArrayList<AccessibilityNodeInfo>()
            for (node in scan.nodes) {
                if (!node.isVisibleToUser) continue
                val txt = "${node.text?.toString().orEmpty()} ${node.contentDescription?.toString().orEmpty()}"
                if (ButtonText.matches(txt, word) && !ButtonText.isDecline(txt)) {
                    matches.add(node)
                }
            }
            if (matches.isEmpty()) {
                val nativeHits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
                nativeHits.filterTo(matches) { it.isVisibleToUser }
            }
            val picked = bestButton(matches)
            if (picked != null) {
                learnedWord[pkg] = word
                return picked
            }
        }

        if (hasDistances) {
            return wideButton(scan)
        }
        return null
    }

    private fun wideButton(scan: Scan): AccessibilityNodeInfo? {
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val rect = Rect()
        var widest: AccessibilityNodeInfo? = null
        var maxW = 0
        for (node in scan.nodes) {
            if (!node.isClickable || !node.isVisibleToUser || node.packageName?.toString() == packageName) continue
            node.getBoundsInScreen(rect)
            if (rect.width() >= screenW * 0.30 && rect.height() in 24..(screenH * 0.16).toInt()) {
                val lbl = btnLabel(node).lowercase(Locale.ROOT)
                if (!ButtonText.isDecline(lbl) && !lbl.contains("view all") && rect.width() > maxW) {
                    maxW = rect.width()
                    widest = node
                }
            }
        }
        return widest
    }

    private fun bestButton(candidates: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        if (candidates.isEmpty()) return null
        var shortNode: AccessibilityNodeInfo? = null
        var firstValid: AccessibilityNodeInfo? = null
        for (node in candidates) {
            val label = btnLabel(node).lowercase(Locale.ROOT)
            if (label.contains("terms") || label.contains("policy") || label.contains("conditions") ||
                ButtonText.isDecline(label) || node.packageName?.toString() == packageName
            ) {
                continue
            }
            if (firstValid == null) firstValid = node
            if (label.length <= 28) {
                if (shortNode == null) shortNode = node
                if (clickableAncestor(node) != null) return node
            }
        }
        return shortNode ?: firstValid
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
        startedNs: Long
    ) {
        if (TurboRuntime.clickDelayMs > 0L) SystemClock.sleep(TurboRuntime.clickDelayMs)

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        activeKey = tripKey
        activeApp = app
        activePkg = pkg
        activeFare = trip.fare
        activePickupKm = trip.pickupKm
        activeTripKm = trip.tripKm
        activeSpeedMs = elapsedMs
        activeSent = true
        sentAt = System.currentTimeMillis()
        lastTapAt = sentAt
        tapCount = 1
        tapLabel = btnLabel(node)
        takenKey = ""
        lostKey = ""
        activeBtn = node
        touchSerial++

        val via = if (HelperTap.available()) "Helper touch" else "Accessibility tap"
        activeRideId = RideStore.get(this).recordOffer(
            app = app,
            trip = trip,
            state = "TAPPED",
            reason = if (app == "Uber") "Uber settle wait (${TapPolicy.UBER_ONE_WAIT_MS}ms)" else "$via sent (${elapsedMs}ms)",
            speedMs = elapsedMs
        )

        val serial = touchSerial
        TurboRuntime.lastSpeedMs = elapsedMs
        TurboRuntime.lastFare = trip.fare

        if (app == "Uber") {
            tapCount = 0
            noteUberSpot(node, tripKey)
            uberTripAtStart = uberTripShowing(pkg)
            rememberTappedRide(activeRideId, app, trip.fare, trip.pickupKm, trip.tripKm, elapsedMs)
            TurboRuntime.armPendingAcceptance(pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm, elapsedMs)
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Uber card detected; waiting ${TapPolicy.UBER_ONE_WAIT_MS}ms to settle")
            val waitMs = maxOf(0L, TapPolicy.UBER_ONE_WAIT_MS - elapsedMs)
            uberOneFirstTap(serial, tripKey, pkg, node, startedNs, waitMs)
            pollCard(serial, app, pkg, 0)
            engHandler.postDelayed({ resolveCheck(serial, pkg, tripKey) }, 5500L)
            refreshPill(this)
            return
        }

        val sent = performClickOrTouch(node, app, tapIdx = 0)
        if (app == "Ola") {
            olaRapid(pkg, tripKey, node)
        }
        if (sent) {
            rememberTappedRide(activeRideId, app, trip.fare, trip.pickupKm, trip.tripKm, elapsedMs)
            TurboRuntime.armPendingAcceptance(pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm, elapsedMs)
            TurboRuntime.observeTrip(pkg, trip.fare, true, "$via sent (${elapsedMs}ms); waiting confirmation")
            Log.i("ServiceCore", "$app fare=${trip.fare} via=$via elapsed=${elapsedMs}ms")
        } else {
            RideStore.get(this).updateState(activeRideId, "MISSED", "Tap dispatch failed", elapsedMs)
            TurboRuntime.observeTrip(pkg, trip.fare, true, "Tap dispatch failed")
        }

        pollCard(serial, app, pkg, 0)
        engHandler.postDelayed({ resolveCheck(serial, pkg, tripKey) }, 4500L)
        refreshPill(this)
    }

    private fun performClickOrTouch(node: AccessibilityNodeInfo, app: String, tapIdx: Int, zeroHold: Boolean = false): Boolean {
        val rect = Rect()
        val rectBefore = Rect()
        node.getBoundsInScreen(rectBefore)
        if (!zeroHold || app != "Ola" || tapIdx > 0) {
            runCatching { node.refresh() }
        }
        node.getBoundsInScreen(rect)
        // Wait for Uber's sliding card animation to settle on the initial touch (up to 8 x 20ms).
        if (app == "Uber" && tapIdx == 0 && !rect.isEmpty && rect != rectBefore) {
            val prev = Rect(rect)
            for (i in 0 until 8) {
                runCatching {
                    Thread.sleep(20L)
                    node.refresh()
                    node.getBoundsInScreen(rect)
                }
                if (rect == prev) break
                prev.set(rect)
            }
        }
        val validBounds = !rect.isEmpty && rect.left >= 0 && rect.top >= 0

        var x = if (validBounds) rect.centerX() else 0
        var y = if (validBounds) safeY(rect, x) else 0
        if (validBounds && app != "Ola" && tapIdx > 0 && rect.width() > 12 && rect.height() > 12) {
            val offset = TapPolicy.RAPIDO_SPOTS[tapIdx % TapPolicy.RAPIDO_SPOTS.size]
            x = (x + offset[0]).coerceIn(rect.left + 4, rect.right - 4)
            y = (y + offset[1]).coerceIn(rect.top + 4, rect.bottom - 4)
        }

        val holdMs = if (app == "Rapido") {
            TapPolicy.RAPIDO_HOLDS[tapIdx % TapPolicy.RAPIDO_HOLDS.size]
        } else {
            TapPolicy.holdFor(app)
        }

        if (validBounds && HelperTap.available()) {
            if (HelperTap.tapStyled(x, y, holdMs, zeroHold)) {
                return true
            }
        }

        var gestureSent = false
        val nowMs = SystemClock.uptimeMillis()
        if (gestureBusy.get() && nowMs - gestureAtMs > 220L) {
            gestureBusy.set(false)
        }
        if (validBounds && !gestureBusy.get()) {
            TurboForegroundService.clearForTap(x, y)
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val strokeMs = maxOf(holdMs, 40).toLong()
            val stroke = GestureDescription.StrokeDescription(path, 0L, strokeMs)
            gestureBusy.set(true)
            gestureAtMs = nowMs
            gestureSent = runCatching {
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
            }.getOrDefault(false)
            if (!gestureSent) gestureBusy.set(false)
        }
        var actionSent = false
        if (app != "Uber" || !gestureSent) {
            val clickable = findSaneClickable(node, rect)
            if (clickable != null) {
                actionSent = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            }
        }
        return actionSent || gestureSent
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
        if (app == "Ola" && olaArmKey.isNotEmpty()) return
        val now = System.currentTimeMillis()
        if (app == "Uber" && now - sentAt < TapPolicy.UBER_BLIND_MS) return
        if (now - sentAt > TapPolicy.GIVE_UP_MS) {
            activeSent = false
            return
        }
        val gap = TapPolicy.gapFor(app)
        val maxTaps = TapPolicy.maxTaps(app)
        if (tapCount >= maxTaps || now - lastTapAt < gap) return
        if (app == "Ola" && OlaCountdown.counting(btnLabel(node))) return
        if (performClickOrTouch(node, app, tapCount)) {
            tapCount++
            lastTapAt = now
        }
    }

    private fun olaArm(pkg: String, tripKey: String, node: AccessibilityNodeInfo, trip: RideParser.Trip, startedNs: Long) {
        val armId = "$tripKey@$seenAt"
        if (armId == olaDoneKey) return
        val existing = olaThread
        if (armId == olaArmKey && existing != null && existing.isAlive) return
        olaArmKey = armId
        Thread({
            olaWatchLoop(pkg, tripKey, armId, node, trip, startedNs, rapidOnly = false)
        }, "OlaFire").also {
            olaThread = it
            it.start()
        }
    }

    private fun olaRapid(pkg: String, tripKey: String, node: AccessibilityNodeInfo) {
        val armId = "$tripKey@$seenAt"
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
                    now - olaSeenNs > OlaCountdown.ONE_CALM_NS || !HelperTap.fastReady() ||
                    !HelperTap.tapStyled(x, y, 25, true)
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
        var tapped = rapidOnly
        var firedAtNs = if (rapidOnly) System.nanoTime() else 0L
        var lastTapNs = firedAtNs
        var preTaps = 0
        var burstStarted = false
        var backupIdx = 0
        val tmpRect = Rect()
        var tapX = 0
        var tapY = 0

        while (armId == olaArmKey && TurboRuntime.enabled && !TurboRuntime.pause &&
            SystemClock.elapsedRealtime() - startElapsed < 25_000L
        ) {
            val refreshed = runCatching { currentNode.refresh() }.getOrDefault(false)
            if (!refreshed) {
                val replacement = findOlaButton(pkg)
                if (replacement == null) {
                    if (++misses > if (tapped) 4 else 25) return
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
                if (++staleNonLive > 3 || olaAccepting(pkg)) return
                LockSupport.parkNanos(5_000_000L)
                continue
            }
            staleNonLive = 0
            if (tapped && (tripKey == takenKey || System.nanoTime() - firedAtNs > OlaCountdown.ONE_WATCH_AFTER_NS)) return

            if (isCounting && seconds >= 0) {
                if (predictedLiveNs == 0L) predictedLiveNs = OlaCountdown.predictedLiveNs(prevSeconds, seconds, nowNs)
                if (seconds == 1 && oneSeenNs == 0L) oneSeenNs = nowNs
                prevSeconds = seconds
            }

            currentNode.getBoundsInScreen(tmpRect)
            if (!tmpRect.isEmpty && tmpRect.left >= 0 && tmpRect.top >= 0) {
                tapX = tmpRect.centerX()
                tapY = safeY(tmpRect, tapX)
            }

            // Pre-tap & 1ms burst in the final ~150ms of countdown "1" when Real-Touch Helper is ready.
            if (!tapped && isCounting && seconds in 0..1 && tapX > 0 && tapY > 0 && HelperTap.fastReady()) {
                val preWindowAt = if (predictedLiveNs != 0L) predictedLiveNs - OlaCountdown.ONE_CLOSE_BEFORE_NS else 0L
                if (preWindowAt != 0L && nowNs >= preWindowAt && nowNs - lastTapNs >= 1_000_000L) {
                    if (HelperTap.tapStyled(tapX, tapY, 25, true)) {
                        preTaps++
                        lastTapNs = System.nanoTime()
                    }
                }
                if (!burstStarted && predictedLiveNs != 0L) {
                    burstStarted = true
                    olaBurst(armId, predictedLiveNs, tapX, tapY)
                }
            }

            if (isLive && tapX > 0 && tapY > 0) {
                if (!tapped) {
                    if (trip != null && !TurboRuntime.tryClaimTrip(pkg, trip.fare, trip.pickupKm, trip.displayedFarePerKm)) {
                        return
                    }
                    olaDoneKey = armId
                    firedAtNs = nowNs
                    lastTapNs = nowNs
                    tapped = true
                    val nodeRef = currentNode
                    val fareVal = trip?.fare ?: activeFare
                    val usedHelper = HelperTap.available() && HelperTap.tapStyled(tapX, tapY, 25, true)
                    engHandler.post {
                        if (!usedHelper) performClickOrTouch(nodeRef, "Ola", 0, zeroHold = false)
                        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                        activeKey = tripKey
                        activeApp = "Ola"
                        activePkg = pkg
                        activeFare = fareVal
                        activeSpeedMs = elapsedMs
                        activeSent = true
                        sentAt = System.currentTimeMillis()
                        lastTapAt = sentAt
                        tapCount = 1 + preTaps
                        tapLabel = label
                        takenKey = ""
                        lostKey = ""
                        activeBtn = nodeRef
                        touchSerial++
                        val serial = touchSerial
                        if (trip != null) {
                            val via = if (usedHelper) "Helper touch" else "Accessibility tap"
                            activeRideId = RideStore.get(this).recordOffer("Ola", trip, "TAPPED", "$via after countdown (${elapsedMs}ms)", elapsedMs)
                            rememberTappedRide(activeRideId, "Ola", fareVal, trip.pickupKm, trip.tripKm, elapsedMs)
                        }
                        TurboRuntime.lastSpeedMs = elapsedMs
                        if (fareVal >= 0) TurboRuntime.lastFare = fareVal
                        TurboRuntime.armPendingAcceptance(pkg, fareVal, trip?.pickupKm ?: -1.0, trip?.displayedFarePerKm ?: -1.0, elapsedMs)
                        TurboRuntime.observeTrip(pkg, fareVal, true, "Countdown ended; tap fired (${elapsedMs}ms)")
                        refreshPill(this)
                        pollCard(serial, "Ola", pkg, 0)
                        engHandler.postDelayed({ resolveCheck(serial, pkg, tripKey) }, 4500L)
                    }
                } else {
                    val scheduledDue = OlaCountdown.oneTapBackupDue(backupIdx, nowNs, lastTapNs)
                    val extraDue = backupIdx >= OlaCountdown.ONE_BACKUP_GAP_NS.size &&
                        backupIdx < 8 && nowNs - lastTapNs >= 500_000_000L
                    if (scheduledDue || extraDue) {
                        if (olaAccepting(pkg)) return
                        backupIdx++
                        lastTapNs = nowNs
                        if (HelperTap.available()) {
                            HelperTap.tapStyled(tapX, tapY, TapPolicy.holdFor("Ola"), false)
                        } else {
                            val nodeRef = currentNode
                            engHandler.post { performClickOrTouch(nodeRef, "Ola", backupIdx, zeroHold = false) }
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
    }

    private fun findOlaButton(pkg: String): AccessibilityNodeInfo? {
        for (root in collectRoots(pkg, null)) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/dl_button_positive") }.getOrNull()
            if (!byId.isNullOrEmpty()) {
                val btn = byId[0]
                val lbl = btnLabel(btn).trim()
                if (!lbl.equals("ok", ignoreCase = true) && !ButtonText.isDecline(lbl)) return btn
            }
            for (word in TurboRuntime.effectiveKeywordsFor(pkg) + arrayOf("Accept", "Confirm", "स्वीकार", "स्वीकारा", "स्वीकार करा", "स्वीकार करें")) {
                val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull() ?: continue
                val best = bestButton(hits)
                if (best != null && btnLabel(best).trim().length <= 24) return best
            }
        }
        return null
    }

    private fun olaAccepting(pkg: String): Boolean {
        val markers = arrayOf("Accepting", "स्वीकारत", "स्वीकार करत", "स्वीकार हो", "स्वीकार किया जा रहा")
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
                return rect.contains(uberX, uberY)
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
        waitMs: Long
    ) {
        engHandler.postDelayed({
            if (serial != touchSerial || !activeSent || tripKey != activeKey || tripKey == takenKey) {
                return@postDelayed
            }
            var targetNode: AccessibilityNodeInfo? = node
            var visible = runCatching { node.refresh() && node.isVisibleToUser }.getOrDefault(false)
            if (!visible) {
                for (root in collectRoots(pkg, null)) {
                    val scan = scanRoot(root)
                    val fresh = findAccept(root, scan, "Uber", pkg, hasDistances = true)
                    if (fresh != null) {
                        targetNode = fresh
                        activeBtn = fresh
                        visible = true
                        break
                    }
                }
            }
            if (visible && targetNode != null) {
                noteUberSpot(targetNode, tripKey)
            }
            if (!visible && !uberWindowPresent()) {
                Log.i("ServiceCore", "Uber card disappeared before first tap")
                return@postDelayed
            }
            val ageMs = (System.nanoTime() - startedNs) / 1_000_000L
            val sent = uberOneTouch(targetNode, visible, backupIdx = 0, ageMs = ageMs)
            lastTapAt = System.currentTimeMillis()
            sentAt = lastTapAt
            if (sent) {
                uberOneBackup(serial, tripKey, pkg, 0, startedNs, visible)
                uberNavWatch(tripKey, serial)
            } else {
                RideStore.get(this).updateState(activeRideId, "MISSED", "Uber tap dispatch failed", ageMs)
                TurboRuntime.observeTrip(pkg, activeFare, true, "Uber tap dispatch failed")
            }
        }, maxOf(1L, waitMs))
    }

    private fun uberOneTouch(
        node: AccessibilityNodeInfo?,
        nodeVisible: Boolean,
        backupIdx: Int,
        ageMs: Long
    ): Boolean {
        tapCount++
        val holdMs = TapPolicy.holdFor("Uber")
        val viaHelper = uberX > 0 && uberY > 0 && HelperTap.available() && HelperTap.tap(uberX, uberY, holdMs)
        var sent = viaHelper
        if (!sent && uberX > 0 && uberY > 0) {
            val nowMs = SystemClock.uptimeMillis()
            if (gestureBusy.get() && nowMs - gestureAtMs > 220L) {
                gestureBusy.set(false)
            }
            if (!gestureBusy.get()) {
                TurboForegroundService.clearForTap(uberX, uberY)
                val path = Path().apply { moveTo(uberX.toFloat(), uberY.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, maxOf(holdMs, 40).toLong())
                gestureBusy.set(true)
                gestureAtMs = nowMs
                sent = runCatching {
                    dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
                }.getOrDefault(false)
                if (!sent) gestureBusy.set(false)
            }
        }
        if (!sent && nodeVisible && node != null) {
            sent = performClickOrTouch(node, "Uber", backupIdx)
        } else if (!viaHelper && nodeVisible && node != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            findSaneClickable(node, rect)?.let { clickable ->
                runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
        }
        val mode = if (viaHelper) "Helper touch" else "Accessibility tap"
        Log.i("ServiceCore", "Uber tap #$backupIdx ($mode) at $uberX,$uberY age=${ageMs}ms sent=$sent")
        TurboRuntime.observeTrip(activePkg, activeFare, true, "Uber $mode sent (${ageMs}ms); waiting confirmation")
        return sent
    }

    private fun uberOneBackup(
        serial: Int,
        tripKey: String,
        pkg: String,
        backupIdx: Int,
        startedNs: Long,
        hadVisibleNode: Boolean
    ) {
        if (backupIdx >= TapPolicy.UBER_ONE_BACKUPS) return
        val delayMs = TapPolicy.UBER_ONE_GAPS_MS[backupIdx]
        engHandler.postDelayed({
            if (serial != touchSerial || !activeSent || tripKey != activeKey ||
                tripKey == takenKey || !uberWindowPresent()
            ) {
                return@postDelayed
            }
            val btn = activeBtn
            val btnVisible = btn != null && runCatching { btn.refresh() && btn.isVisibleToUser }.getOrDefault(false)
            if (!btnVisible && hadVisibleNode) {
                Log.i("ServiceCore", "Uber Match button gone after tap; skipping backup")
                return@postDelayed
            }
            if (btnVisible && btn != null) {
                val txt = nodeText(btn).trim().lowercase(Locale.ROOT)
                val looksLikeAccept = txt.isEmpty() || txt.startsWith("match") || txt.startsWith("accept") ||
                    txt.startsWith("confirm") || txt.contains("मॅच") || txt.contains("मैच") || txt.contains("स्वीकार")
                if (!looksLikeAccept || !btn.isEnabled) {
                    return@postDelayed
                }
                noteUberSpot(btn, tripKey)
            }
            if (uberMatchingShown()) {
                return@postDelayed
            }
            val ageMs = (System.nanoTime() - startedNs) / 1_000_000L
            uberOneTouch(btn, btnVisible, backupIdx + 1, ageMs)
            lastTapAt = System.currentTimeMillis()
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
        engHandler.postDelayed({
            if (serial != touchSerial || !activeSent || tripKey != activeKey || tripKey != uberBlindKey ||
                tripKey == takenKey || tapCount >= TapPolicy.maxTaps("Uber") ||
                System.currentTimeMillis() - sentAt > TapPolicy.UBER_BLIND_MS || !uberWindowPresent()
            ) return@postDelayed
            if (HelperTap.available()) {
                HelperTap.tap(uberX, uberY, TapPolicy.holdFor("Uber"))
            } else {
                val liveBtn = activeBtn?.takeIf { runCatching { it.refresh() && it.isVisibleToUser }.getOrDefault(false) }
                if (liveBtn != null) {
                    performClickOrTouch(liveBtn, "Uber", tapCount)
                } else {
                    TurboForegroundService.clearForTap(uberX, uberY)
                    val path = Path().apply { moveTo(uberX.toFloat(), uberY.toFloat()) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, TapPolicy.holdFor("Uber").toLong())
                    runCatching { dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null) }
                }
            }
            tapCount++
            lastTapAt = System.currentTimeMillis()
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
        engHandler.postDelayed(object : Runnable {
            override fun run() {
                if (serial != touchSerial || !activeSent || tripKey != activeKey || activeApp != "Uber") return
                if (System.currentTimeMillis() - startMs > 18_000L) return
                val list = runCatching { windows }.getOrNull().orEmpty()
                for (win in list) {
                    if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = runCatching { win.root }.getOrNull() ?: continue
                    val wPkg = root.packageName?.toString()
                    if (DriverApps.isNavApp(wPkg)) {
                        if (!uberTripAtStart) confirmActiveBooking(activePkg)
                        return
                    }
                }
                engHandler.postDelayed(this, 450L)
            }
        }, 450L)
    }

    private fun handleNotice(pkg: String, lines: List<String>) {
        if (!activeSent || activeKey.isEmpty()) return
        if (DriverApps.isNavApp(pkg) && activeApp == "Uber" && System.currentTimeMillis() - sentAt < 15_000L) {
            if (lines.any { OutcomeText.isRouteLine(it) } && !uberTripAtStart) {
                confirmActiveBooking(activePkg)
                return
            }
        }
        if (pkg == activePkg || pkg == "android" || pkg == "com.android.systemui") {
            if (lines.any { OutcomeText.isLost(it) }) {
                markLost("Driver app notification: ride unavailable")
                return
            }
            if (pkg == activePkg && lines.any { OutcomeText.isPostAccept(it) }) {
                confirmActiveBooking(activePkg)
            }
        }
    }

    private fun noteAcceptingOrTaken(app: String, texts: List<String>, btn: AccessibilityNodeInfo) {
        if (activeKey == takenKey || tapCount <= 0) return
        val currentLabel = btnLabel(btn)
        if (app != "Uber" && System.currentTimeMillis() - sentAt > 200L && TapPolicy.buttonChanged(tapLabel, currentLabel)) {
            takenKey = activeKey
            return
        }
        if (texts.any { OutcomeText.isPending(it) }) {
            takenKey = activeKey
            TurboRuntime.observeTrip(activePkg, activeFare, true, "$app processing booking...")
        }
    }

    private fun rememberTappedRide(
        rideId: Long,
        app: String,
        fare: Double,
        pickupKm: Double = -1.0,
        tripKm: Double = -1.0,
        speedMs: Long
    ) {
        if (rideId <= 0L) return
        lastTappedRideId = rideId
        lastTappedApp = app
        lastTappedFare = fare
        lastTappedPickupKm = pickupKm
        lastTappedTripKm = tripKm
        lastTappedSpeedMs = speedMs
        lastTappedRecordAt = System.currentTimeMillis()
    }

    private fun hasRecentTap(pkg: String): Boolean {
        if (lastTappedRideId <= 0L) return false
        if (System.currentTimeMillis() - lastTappedRecordAt > 45_000L) {
            clearRecentTap()
            return false
        }
        return TurboRuntime.appName(pkg) == lastTappedApp
    }

    private fun clearRecentTap() {
        lastTappedRideId = -1L
        lastTappedApp = ""
        lastTappedFare = -1.0
        lastTappedPickupKm = -1.0
        lastTappedTripKm = -1.0
        lastTappedSpeedMs = 0L
        lastTappedRecordAt = 0L
    }

    private fun confirmActiveBooking(pkg: String) {
        val rideId = when {
            activeRideId > 0L -> activeRideId
            hasRecentTap(pkg) -> lastTappedRideId
            else -> -1L
        }
        val fare = if (activeRideId > 0L) activeFare else lastTappedFare
        val pickupKm = if (activeRideId > 0L) activePickupKm else lastTappedPickupKm
        val tripKm = if (activeRideId > 0L) activeTripKm else lastTappedTripKm
        val speedMs = if (activeRideId > 0L) activeSpeedMs else lastTappedSpeedMs
        val appLabel = TurboRuntime.appName(pkg)
        if (rideId > 0L) {
            playAcceptedSound()
            VoiceAnnouncer.get(this).announceAccepted(appLabel, fare)
            FloatingOverlayController.showRideAcceptedPopup(appLabel, fare, pickupKm, tripKm, speedMs)
            val confirmedAt = TrustedClock.nowMs(this)
            RideStore.get(this).updateState(rideId, "ACCEPTED", "Confirmed by driver app", speedMs)
            FirebaseUserRepo.publishConfirmedBooking(
                this,
                rideId,
                appLabel,
                fare,
                confirmedAt
            )
            val detail = buildString {
                append(appLabel)
                if (fare > 0.0) append(" ₹").append(fare.toInt())
                if (pickupKm >= 0.0) append(" · ").append(String.format(Locale.US, "%.1f", pickupKm)).append(" km pickup")
                if (tripKm > 0.0) append(" · ").append(String.format(Locale.US, "%.1f", tripKm)).append(" km trip")
            }
            AppNotifier.showHeadsUpNotification(
                this,
                7101,
                "✅ Accepted - confirmed on screen",
                detail
            )
        }
        TurboRuntime.confirmPendingAcceptance(pkg, this)
        FloatingOverlayController.notifyRideAccepted()
        clearRecentTap()
        clearActive()
        TurboForegroundService.refreshEnhanced(this)
    }

    private fun markLost(reason: String) {
        if (activeKey.isEmpty() || activeKey == lostKey) return
        lostKey = activeKey
        if (activeRideId > 0L) {
            RideStore.get(this).updateState(activeRideId, "MISSED", reason, activeSpeedMs)
        }
        clearRecentTap()
        TurboRuntime.clearPendingAcceptance(activePkg)
        TurboRuntime.clearTripClaim()
        TurboRuntime.observeTrip(activePkg, activeFare, false, reason)
        clearActive()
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
        engHandler.postDelayed({
            if (serial != touchSerial || !activeSent || !TurboRuntime.enabled || TurboRuntime.pause ||
                System.currentTimeMillis() - sentAt > 20_000L
            ) return@postDelayed
            val roots = collectRoots(pkg, null)
            var matched = false
            if (roots.isNotEmpty()) {
                matched = scanWindowAndAct(app, pkg, roots, System.nanoTime())
            }
            if (serial != touchSerial || !activeSent) return@postDelayed
            if (matched) {
                pollCard(serial, app, pkg, 0)
            } else if (idleSteps < 6) {
                pollCard(serial, app, pkg, idleSteps + 1)
            }
        }, stepMs)
    }

    private fun resolveCheck(serial: Int, pkg: String, tripKey: String, waits: Int = 0) {
        if (serial != touchSerial || tripKey != activeKey) return
        val roots = collectRoots(pkg, null)
        var stillPending = false
        var offerStillShowing = false
        val acceptWords = TurboRuntime.effectiveKeywordsFor(pkg)
        for (root in roots) {
            val scan = scanRoot(root)
            if (scan.texts.any { OutcomeText.isLost(it) }) {
                markLost("Offer expired or taken by another driver")
                return
            }
            if (scan.texts.any { OutcomeText.isPending(it) }) {
                stillPending = true
            }
            if ((!OutcomeText.looksLikeOffer(scan.texts, acceptWords) &&
                    scan.texts.any { OutcomeText.isPostAccept(it) }) ||
                OutcomeText.hasStrongPostAccept(scan.texts)
            ) {
                confirmActiveBooking(pkg)
                return
            }
            val parsed = RideParser.parse(scan.texts, acceptWords)
            if (parsed.fare >= 0.0 && findAccept(root, scan, activeApp, pkg, parsed.hasDistances) != null) {
                offerStillShowing = true
            }
        }
        val fgPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if ((activeApp == "Uber" && uberTripShowing(pkg)) || DriverApps.isNavApp(fgPkg)) {
            confirmActiveBooking(pkg)
            return
        }
        if (waits < 6 && (stillPending || (activeApp == "Ola" && olaAccepting(pkg)))) {
            engHandler.postDelayed({ resolveCheck(serial, pkg, tripKey, waits + 1) }, 1000L)
            return
        }
        if (offerStillShowing) {
            if (activeRideId > 0L) {
                RideStore.get(this).updateState(
                    activeRideId,
                    "MISSED",
                    if (HelperTap.available()) "Offer card remained on screen" else "Offer card stayed up (enable Real-Touch Helper for Ola/Uber)",
                    activeSpeedMs
                )
            }
            clearActive()
            return
        }
        if (waits < 4 && (takenKey == activeKey || activeApp == "Ola" || activeApp == "Uber")) {
            engHandler.postDelayed({ resolveCheck(serial, pkg, tripKey, waits + 1) }, 1000L)
            return
        }
        if (takenKey == activeKey) {
            confirmActiveBooking(pkg)
            return
        }
        if (activeRideId > 0L) {
            RideStore.get(this).updateState(activeRideId, "TAPPED", "Offer closed (check driver app)", activeSpeedMs)
        }
        clearActive()
    }

    private fun clearActive() {
        activeRideId = -1L
        activeKey = ""
        activeApp = ""
        activePkg = ""
        activeFare = -1.0
        activeSpeedMs = 0L
        activeSent = false
        activeBtn = null
        uberWinId = -1
        uberBlindKey = ""
        olaArmKey = ""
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
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        overlayController?.onServiceDetached()
        FloatingOverlayController.setTargetDriverAppForeground(false)
        engHandler.removeCallbacksAndMessages(null)
        engThread?.quitSafely()
        engThread = null
        runCatching { acceptedSoundPool?.release() }
        acceptedSoundPool = null
        acceptedSoundId = 0
        acceptedSoundReady = false
        TurboRuntime.accessibilityConnected = false
        TurboRuntime.lastError = "Accessibility service disconnected"
        TurboRuntime.save(this)
        super.onDestroy()
    }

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

    private fun tryFastPathBharat(
        pkg: String,
        root: AccessibilityNodeInfo,
        acceptWords: Array<String>,
        startedNs: Long
    ): Boolean? {
        val searchWords = LinkedHashSet<String>()
        learnedWord[pkg]?.let { searchWords.add(it) }
        searchWords.add("Accept")
        searchWords.add("Accept Ride")
        searchWords.add("Confirm")
        searchWords.add("Match")
        searchWords.add("स्वीकार")
        searchWords.add("स्वीकारा")
        searchWords.add("स्वीकार करें")
        acceptWords.forEach { if (it.isNotBlank()) searchWords.add(it.trim()) }

        var btn: AccessibilityNodeInfo? = null
        for (word in searchWords) {
            val hits = runCatching { root.findAccessibilityNodeInfosByText(word) }.getOrNull().orEmpty()
            val picked = bestButton(hits)
            if (picked != null) {
                btn = picked
                learnedWord[pkg] = word
                break
            }
        }
        if (btn == null) return null

        val scan = scanRoot(root)
        var trip = RideParser.parse(scan.texts, acceptWords)
        if (trip.fare < 0.0) {
            val fastFare = fastExtractFare(root)
            if (fastFare >= 0.0) trip = trip.copy(fare = fastFare)
        }
        if (trip.fare < 0.0) return null
        return evaluateAndActOnOffer("BharatTaxi", pkg, scan, trip, btn, acceptWords, startedNs)
    }

    private fun olaPoll(pkg: String, startedNs: Long, startedMs: Long = SystemClock.uptimeMillis()) {
        if (olaPolling) return
        olaPolling = true
        engHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!TurboRuntime.enabled || TurboRuntime.pause || SystemClock.uptimeMillis() - startedMs > 4000L) {
                    olaPolling = false
                    return
                }
                val btn = findOlaButton(pkg)
                if (btn != null && !OlaCountdown.counting(btnLabel(btn))) {
                    olaPolling = false
                    val roots = collectRoots(pkg, null)
                    if (roots.isNotEmpty()) {
                        scanWindowAndAct("Ola", pkg, roots, startedNs)
                    }
                    return
                }
                engHandler.postDelayed(this, 8L)
            }
        }, 8L)
    }

    private fun handleSensitiveAppForeground() {
        val canToggleOs = checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (canToggleOs) {
            TurboRuntime.lastError = "Accessibility paused for UPI/Banking safety"
            TurboForegroundService.notifyUpiPaused(this)
            disableSelf()
        } else if (!TurboRuntime.upiSafetyPaused) {
            TurboRuntime.upiSafetyPaused = true
            TurboRuntime.lastError = "Paused for UPI/Banking safety (auto-resumes on exit)"
            FloatingOverlayController.setTargetDriverAppForeground(false)
            TurboForegroundService.refreshEnhanced(this)
        }
    }

    private fun clearUpiSafetyPause() {
        if (!TurboRuntime.upiSafetyPaused) return
        TurboRuntime.upiSafetyPaused = false
        if (TurboRuntime.lastError.startsWith("Paused for UPI")) {
            TurboRuntime.lastError = ""
        }
        TurboForegroundService.refreshEnhanced(this)
    }

    companion object {
        @Volatile private var instance: TripAccessibilityService? = null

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
            "org.altruist.BajajExperia"
        )

        private val SENSITIVE_KEYWORDS = arrayOf(
            "upi", "bank", "banking", "yono", "imobile", "payzapp", "kotak",
            "bhim", "phonepe", "paytm", "cred", "fampay", "jupiter", "epifi",
            "vyom", "fedmobile", "mobikwik", "freecharge"
        )

        fun isSensitivePaymentOrBankingApp(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            if (pkg in UPI_PACKAGES) return true
            val lower = pkg.lowercase(Locale.ROOT)
            if (lower == "com.android.systemui" || DriverApps.nameOf(lower) != null || lower.contains("ridehelper")) {
                return false
            }
            return SENSITIVE_KEYWORDS.any { lower.contains(it) }
        }

        fun refreshPill(context: Context) {
            FloatingOverlayController.refreshNow()
        }

        fun clearOverlayForTap(x: Int, y: Int) {
            FloatingOverlayController.clearForTap(x, y)
        }

        fun requestImmediateScan(pkg: String) {
            val svc = instance ?: return
            if (!TurboRuntime.enabled || TurboRuntime.pause || !TurboRuntime.isTarget(pkg)) return
            svc.engHandler.post {
                val app = svc.resolveApp(pkg) ?: return@post
                val roots = svc.collectRoots(pkg, null)
                if (roots.isNotEmpty()) {
                    svc.scanWindowAndAct(app, pkg, roots, System.nanoTime())
                }
            }
        }
    }
}
