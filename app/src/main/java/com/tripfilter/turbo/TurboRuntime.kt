package com.vasant.cab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import java.util.regex.Pattern

data class SpeedLog(
    val timestamp: String,
    val app: String,
    val fare: Double,
    val status: String,
    val executionMs: Long,
    val reason: String = ""
)

object TurboRuntime {
    const val CLICK_COOLDOWN_MS = 3_000L
    const val DUPLICATE_TRIP_WINDOW_MS = 4_000L
    const val MAX_GOTO_AREAS = 200
    private const val PENDING_ACCEPTANCE_WINDOW_MS = 180_000L
    const val OLA = "com.olacabs.oladriver"
    const val UBER = "com.ubercab.driver"
    const val RAPIDO = "com.rapido.rider"
    const val BHARAT_TAXI = "in.mobility.bharattaxidriver"
    const val BHARAT_TAXI_LEGACY = "in.bharattaxi.driver"
    val targetPackages = setOf(OLA, UBER, RAPIDO, BHARAT_TAXI, BHARAT_TAXI_LEGACY)

    @Volatile var enabled = false
    /** Epoch expiry is checked in the accept decision so stale UI state cannot keep accepting. */
    @Volatile var proUntilAt = Long.MAX_VALUE
    @Volatile var minFare = 400.0
    @Volatile var maxFare = 0.0
    @Volatile var olaMinFare = 400.0
    @Volatile var uberMinFare = 400.0
    @Volatile var rapidoMinFare = 400.0
    @Volatile var bharatTaxiMinFare = 400.0
    @Volatile var perAppFareRulesCustom = false
    @Volatile var clickDelayMs = 0L
    @Volatile var pause = false
    @Volatile var upiSafetyPaused = false
    @Volatile var targetOla = true
    @Volatile var targetUber = true
    @Volatile var targetRapido = true
    @Volatile var targetBharatTaxi = true
    @Volatile var keywords: Array<String> = defaultKeywords()
    @Volatile var olaKeywords: Array<String> = defaultKeywords()
    @Volatile var uberKeywords: Array<String> = defaultKeywords()
    @Volatile var rapidoKeywords: Array<String> = defaultKeywords()
    @Volatile var bharatTaxiKeywords: Array<String> = defaultKeywords()
    @Volatile var perAppKeywordsCustom = false
    @Volatile var minFarePerKm = 0.0
    @Volatile var maxPickupKm = 0.0
    @Volatile var maxDropKm = 0.0
    @Volatile var airportOnly = false
    @Volatile var longTripOnly = false
    @Volatile var surgeRequired = false
    @Volatile var dryRun = false
    @Volatile var manualConfirm = false
    @Volatile var autoDecline = false
    @Volatile var gotoEnabled = false
    @Volatile var gotoAreas: Array<String> = emptyArray()
    @Volatile var dailyLimit = 0
    @Volatile var acceptedToday = 0
    @Volatile var workingStartHour = 0
    @Volatile var workingEndHour = 0
    @Volatile var lastSpeedMs = 0L
    @Volatile var accessibilityConnected = false
    @Volatile var foregroundRunning = false
    @Volatile var helperRunning = false
    @Volatile var helperStatus = "Not paired"
    @Volatile var lastEventAt = 0L
    @Volatile var lastError = ""
    @Volatile var lastAcceptedApp = ""
    @Volatile var lastFare = 0.0
    @Volatile var lastObservedApp = ""
    @Volatile var lastObservedFare = -1.0
    @Volatile var lastAcceptNodeVisible = false
    @Volatile var lastTripDiagnostic = "Waiting for a driver-app offer"
    val lastClickAt = AtomicLong(0L)
    private val lastTripKey = AtomicLong(0L)
    private val lastTripAt = AtomicLong(0L)
    private val pendingAcceptances = ConcurrentHashMap<String, PendingAcceptance>()
    val logs = ArrayDeque<SpeedLog>(100)

    private data class PendingAcceptance(
        val packageName: String,
        val fare: Double,
        val pickupKm: Double,
        val farePerKm: Double,
        val clickedAt: Long,
        val clickMs: Long,
        val rideId: Long = -1L,
        val pickupAddr: String? = null,
        val dropAddr: String? = null
    )

    fun observeTrip(packageName: String, fare: Double = -1.0, acceptVisible: Boolean = false, status: String) {
        lastObservedApp = appName(packageName)
        if (fare >= 0.0) lastObservedFare = fare
        lastAcceptNodeVisible = acceptVisible
        lastTripDiagnostic = status
    }

    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TripFilter-LogWriter").apply { isDaemon = true }
    }

    fun isTarget(packageName: String): Boolean {
        return when (DriverApps.nameOf(packageName)) {
            "Ola" -> targetOla
            "Uber" -> targetUber
            "Rapido" -> targetRapido
            "BharatTaxi" -> targetBharatTaxi
            else -> false
        }
    }

    fun appName(packageName: String): String = DriverApps.nameOf(packageName) ?: when (packageName) {
        OLA -> "Ola"
        UBER -> "Uber"
        RAPIDO -> "Rapido"
        BHARAT_TAXI, BHARAT_TAXI_LEGACY -> "BharatTaxi"
        else -> packageName.substringAfterLast('.')
    }

    fun minFareFor(packageName: String): Double = when (DriverApps.nameOf(packageName) ?: packageName) {
        "Ola", OLA -> if (perAppFareRulesCustom) olaMinFare else minFare
        "Uber", UBER -> if (perAppFareRulesCustom) uberMinFare else minFare
        "Rapido", RAPIDO -> if (perAppFareRulesCustom) rapidoMinFare else minFare
        "BharatTaxi", BHARAT_TAXI -> if (perAppFareRulesCustom) bharatTaxiMinFare else minFare
        else -> minFare
    }

    fun keywordsFor(packageName: String): Array<String> {
        if (!perAppKeywordsCustom) return keywords
        return when (DriverApps.nameOf(packageName) ?: packageName) {
            "Ola", OLA -> olaKeywords
            "Uber", UBER -> uberKeywords
            "Rapido", RAPIDO -> rapidoKeywords
            "BharatTaxi", BHARAT_TAXI -> bharatTaxiKeywords
            else -> keywords
        }
    }

    /** Always includes Marathi, Hindi, and English accept words alongside user-saved keywords. */
    fun effectiveKeywordsFor(packageName: String): Array<String> {
        val merged = LinkedHashSet<String>()
        keywordsFor(packageName).forEach { if (it.isNotBlank()) merged.add(it.trim()) }
        defaultKeywords().forEach { merged.add(it) }
        return merged.toTypedArray()
    }

    fun tryClaimClick(now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        while (true) {
            val previous = lastClickAt.get()
            if (now - previous < CLICK_COOLDOWN_MS) return false
            if (lastClickAt.compareAndSet(previous, now)) return true
        }
    }

    /** Claims the same visible offer only once during its short UI re-emission window. */
    @Synchronized
    fun tryClaimTrip(packageName: String, fare: Double, pickupKm: Double, displayedFarePerKm: Double,
                     now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        return claimTrip(packageName, fare, pickupKm, -1.0, displayedFarePerKm, "", "", now)
    }

    @Synchronized
    fun tryClaimTrip(
        packageName: String,
        trip: RideParser.Trip,
        now: Long = android.os.SystemClock.elapsedRealtime()
    ): Boolean {
        return claimTrip(
            packageName,
            trip.fare,
            trip.pickupKm,
            trip.tripKm,
            trip.displayedFarePerKm,
            trip.pickupAddr.orEmpty(),
            trip.dropAddr.orEmpty(),
            now
        )
    }

    private fun claimTrip(
        packageName: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        displayedFarePerKm: Double,
        pickupAddress: String,
        dropAddress: String,
        now: Long
    ): Boolean {
        var key = 17L
        key = key * 31L + packageName.hashCode().toLong()
        key = key * 31L + java.lang.Double.doubleToLongBits(fare)
        key = key * 31L + java.lang.Double.doubleToLongBits(pickupKm)
        key = key * 31L + java.lang.Double.doubleToLongBits(tripKm)
        key = key * 31L + java.lang.Double.doubleToLongBits(displayedFarePerKm)
        key = key * 31L + pickupAddress.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").hashCode().toLong()
        key = key * 31L + dropAddress.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").hashCode().toLong()
        val dupKey = DuplicateDetector.key(
            appName(packageName),
            fare,
            pickupKm,
            tripKm,
            pickupAddress.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " "),
            dropAddress.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        )
        if (DuplicateDetector.isDuplicate(dupKey, now, (DUPLICATE_TRIP_WINDOW_MS / 1000L).toInt())) {
            return false
        }
        while (true) {
            val previousAt = lastTripAt.get()
            if (lastTripKey.get() == key && now - previousAt < DUPLICATE_TRIP_WINDOW_MS) return false
            lastTripAt.set(now)
            lastTripKey.set(key)
            return true
        }
    }

    /** Clears the recent trip claim lock when an offer is lost so back-to-back same-fare trips are not blocked. */
    @Synchronized
    fun clearTripClaim() {
        lastTripKey.set(0L)
        lastTripAt.set(0L)
        DuplicateDetector.clear()
    }

    fun armPendingAcceptance(packageName: String, fare: Double, pickupKm: Double, farePerKm: Double, clickMs: Long,
                             now: Long = android.os.SystemClock.elapsedRealtime(), rideId: Long = -1L,
                             pickupAddr: String? = null, dropAddr: String? = null) {
        pendingAcceptances[appName(packageName)] = PendingAcceptance(
            packageName, fare, pickupKm, farePerKm, now, clickMs, rideId, pickupAddr, dropAddr
        )
    }

    fun peekPendingAcceptance(packageName: String, now: Long = android.os.SystemClock.elapsedRealtime()): Triple<Double, Double, Pair<Long, Long>>? {
        val key = appName(packageName)
        val pending = pendingAcceptances[key] ?: return null
        if (now - pending.clickedAt > PENDING_ACCEPTANCE_WINDOW_MS) {
            pendingAcceptances.remove(key, pending)
            return null
        }
        return Triple(pending.fare, pending.pickupKm, pending.clickMs to pending.rideId)
    }

    fun peekPendingAddresses(packageName: String, now: Long = android.os.SystemClock.elapsedRealtime()): Pair<String?, String?>? {
        val key = appName(packageName)
        val pending = pendingAcceptances[key] ?: return null
        if (now - pending.clickedAt > PENDING_ACCEPTANCE_WINDOW_MS) {
            pendingAcceptances.remove(key, pending)
            return null
        }
        return pending.pickupAddr to pending.dropAddr
    }

    fun mostRecentPendingPackage(withinMs: Long = 35_000L): String? {
        val now = android.os.SystemClock.elapsedRealtime()
        return pendingAcceptances.values
            .filter { now - it.clickedAt <= withinMs }
            .maxByOrNull { it.clickedAt }
            ?.packageName
    }

    fun hasPendingAcceptance(packageName: String, now: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        val key = appName(packageName)
        val pending = pendingAcceptances[key] ?: return false
        if (now - pending.clickedAt > PENDING_ACCEPTANCE_WINDOW_MS) {
            pendingAcceptances.remove(key, pending)
            return false
        }
        return true
    }

    fun isSamePendingAcceptance(packageName: String, fare: Double, pickupKm: Double, farePerKm: Double): Boolean {
        val key = appName(packageName)
        val pending = pendingAcceptances[key] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - pending.clickedAt > DUPLICATE_TRIP_WINDOW_MS) {
            pendingAcceptances.remove(key, pending)
            return false
        }
        if (pending.packageName != packageName || kotlin.math.abs(pending.fare - fare) > 0.001) return false
        if (pending.farePerKm > 0.0 && farePerKm > 0.0 && kotlin.math.abs(pending.farePerKm - farePerKm) > 0.001) return false
        return pending.pickupKm <= 0.0 || pickupKm <= 0.0 || kotlin.math.abs(pending.pickupKm - pickupKm) <= 0.1
    }

    fun confirmPendingAcceptance(packageName: String, context: Context): Boolean {
        val key = appName(packageName)
        val pending = pendingAcceptances[key] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - pending.clickedAt > PENDING_ACCEPTANCE_WINDOW_MS) {
            pendingAcceptances.remove(key, pending)
            return false
        }
        pendingAcceptances.remove(key, pending)
        lastSpeedMs = pending.clickMs
        lastFare = pending.fare
        observeTrip(pending.packageName, pending.fare, true, "Booking confirmation detected")
        recordAccepted(pending.packageName)
        addLog(SpeedLog(SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date()), appName(pending.packageName), pending.fare, "ACCEPTED", pending.clickMs, "Driver-app confirmation UI observed"), context)
        return true
    }

    fun clearPendingAcceptance(packageName: String? = null) {
        if (packageName == null) {
            pendingAcceptances.clear()
        } else {
            pendingAcceptances.remove(appName(packageName))
        }
    }

    fun isWithinWorkingHours(nowHour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)): Boolean {
        if (workingStartHour == workingEndHour) return true
        return if (workingStartHour < workingEndHour) nowHour in workingStartHour until workingEndHour
        else nowHour >= workingStartHour || nowHour < workingEndHour
    }

    fun meetsMinFare(packageName: String, fare: Double): Boolean {
        val minimum = minFareFor(packageName)
        return fare.isFinite() && minimum.isFinite() && minimum >= 0.0 && fare >= minimum
    }

    fun meetsMaxFare(fare: Double): Boolean {
        val maximum = maxFare
        return !maximum.isFinite() || maximum <= 0.0 || (fare.isFinite() && fare <= maximum)
    }

    fun meetsFareBounds(packageName: String, fare: Double): Boolean =
        meetsMinFare(packageName, fare) && meetsMaxFare(fare)

    fun meetsDistanceBounds(pickupKm: Double, tripKm: Double): Boolean {
        if (maxPickupKm.isFinite() && maxPickupKm > 0.0 && pickupKm.isFinite() && pickupKm >= 0.0 && pickupKm > maxPickupKm) {
            return false
        }
        if (maxDropKm.isFinite() && maxDropKm > 0.0 && tripKm.isFinite() && tripKm >= 0.0 && tripKm > maxDropKm) {
            return false
        }
        return true
    }

    private fun formatKm(value: Double): String {
        val rounded = kotlin.math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else String.format(Locale.US, "%.1f", rounded)
    }

    fun fareSkipReason(packageName: String, fare: Double): String {
        val maximum = maxFare
        return if (maximum.isFinite() && maximum > 0.0 && fare.isFinite() && fare > maximum) {
            "Above maximum fare (₹${fare.toInt()} > ₹${maximum.toInt()})"
        } else {
            val minRequired = minFareFor(packageName).toInt()
            "Below minimum fare (₹${fare.toInt()} < ₹$minRequired)"
        }
    }

    fun skipReason(
        packageName: String,
        fare: Double,
        pickupKm: Double = -1.0,
        tripKm: Double = -1.0,
        displayedFarePerKm: Double = -1.0,
        airport: Boolean = false,
        longTrip: Boolean = false,
        surge: Boolean = false
    ): String {
        if (!enabled) return "Auto-mode disabled"
        if (pause) return "Engine paused"
        if (trustedNowMs() >= proUntilAt) return "Pro plan expired"
        if (dryRun) return "Dry run mode active"
        if (manualConfirm) return "Manual confirm mode active"
        if (RideParser.fareLooksWrong(fare, tripKm)) return "Fare looks misread (₹${fare.toInt()})"
        if (!meetsFareBounds(packageName, fare)) {
            return fareSkipReason(packageName, fare)
        }
        if (!isWithinWorkingHours()) return "Outside working hours"
        if (dailyLimit > 0 && acceptedToday >= dailyLimit) return "Daily trip limit reached ($acceptedToday/$dailyLimit)"
        if (maxPickupKm.isFinite() && maxPickupKm > 0.0 && pickupKm.isFinite() && pickupKm >= 0.0 && pickupKm > maxPickupKm) {
            return "Pickup ${formatKm(pickupKm)} km > max ${formatKm(maxPickupKm)} km"
        }
        if (maxDropKm.isFinite() && maxDropKm > 0.0 && tripKm.isFinite() && tripKm >= 0.0 && tripKm > maxDropKm) {
            return "Drop ${formatKm(tripKm)} km > max ${formatKm(maxDropKm)} km"
        }
        if (longTripOnly && !longTrip) return "Long trips only filter"
        if (airportOnly && !airport) return "Airport trips only filter"
        if (surgeRequired && !surge) return "Surge trips only filter"
        if (minFarePerKm > 0.0) {
            val eff = if (displayedFarePerKm > 0.0) displayedFarePerKm else if (pickupKm > 0.0) fare / pickupKm else -1.0
            if (eff < minFarePerKm) return "Below min ₹/km"
        }
        return "Filtered out by rule"
    }

    fun shouldAccept(packageName: String, fare: Double, pickupKm: Double, text: String): Boolean {
        return shouldAccept(packageName, fare, pickupKm, text, -1.0)
    }

    fun shouldAccept(packageName: String, fare: Double, pickupKm: Double, text: String, displayedFarePerKm: Double): Boolean {
        return shouldAccept(
            packageName,
            fare,
            pickupKm,
            text.contains("airport", true) || RULE_AIRPORT.matcher(text).find(),
            RULE_LONG_TRIP.matcher(text).find(),
            RULE_SURGE.matcher(text).find(),
            displayedFarePerKm,
            -1.0
        )
    }

    fun shouldAccept(packageName: String, fare: Double, pickupKm: Double, airport: Boolean, longTrip: Boolean, surge: Boolean): Boolean {
        return shouldAccept(packageName, fare, pickupKm, airport, longTrip, surge, -1.0, -1.0)
    }

    fun trustedNowMs(): Long = TrustedClock.nowMs(lastContext)

    fun shouldAccept(
        packageName: String,
        fare: Double,
        pickupKm: Double,
        airport: Boolean,
        longTrip: Boolean,
        surge: Boolean,
        displayedFarePerKm: Double,
        tripKm: Double = -1.0
    ): Boolean {
        if (!enabled || pause || trustedNowMs() >= proUntilAt || !isTarget(packageName) || dryRun || manualConfirm) return false
        if (RideParser.fareLooksWrong(fare, tripKm)) return false
        if (!meetsFareBounds(packageName, fare) || !isWithinWorkingHours()) return false
        if (dailyLimit > 0 && acceptedToday >= dailyLimit) return false
        if (!meetsDistanceBounds(pickupKm, tripKm)) return false
        if (longTripOnly && !longTrip) return false
        if (airportOnly && !airport) return false
        if (surgeRequired && !surge) return false
        if (minFarePerKm <= 0.0) return true
        val effectiveFarePerKm = if (displayedFarePerKm > 0.0) displayedFarePerKm else if (pickupKm > 0.0) fare / pickupKm else -1.0
        return effectiveFarePerKm >= minFarePerKm
    }

    fun recordAccepted(packageName: String) {
        val today = todayKey()
        val prefs = lastContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (dayKey != today) { dayKey = today; acceptedToday = 0 }
        acceptedToday++
        lastAcceptedApp = appName(packageName)
        prefs?.edit()?.putString("day_key", dayKey)?.putInt("accepted_today", acceptedToday)?.apply()
    }

    fun load(context: Context) {
        lastContext = context.applicationContext
        TrustedClock.init(lastContext)
        proUntilAt = if (AuthSession.isSuperAdmin(context)) Long.MAX_VALUE else AuthSession.renewalAt(context)
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = p.getBoolean("enabled", false)
        minFare = readDouble(p, "min_fare", 400.0)
        maxFare = readDouble(p, "max_fare", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        olaMinFare = readDouble(p, "ola_min_fare", minFare)
        uberMinFare = readDouble(p, "uber_min_fare", minFare)
        rapidoMinFare = readDouble(p, "rapido_min_fare", minFare)
        bharatTaxiMinFare = readDouble(p, "bharattaxi_min_fare", minFare)
        perAppFareRulesCustom = false
        perAppKeywordsCustom = false
        clickDelayMs = 0L
        if (!p.getBoolean("all_apps_default_on_v1", false)) {
            targetOla = true
            targetUber = true
            targetRapido = true
            targetBharatTaxi = true
            p.edit()
                .putBoolean("all_apps_default_on_v1", true)
                .putBoolean("ola", true)
                .putBoolean("uber", true)
                .putBoolean("rapido", true)
                .putBoolean("bharattaxi", true)
                .apply()
        } else {
            targetOla = p.getBoolean("ola", true)
            targetRapido = p.getBoolean("rapido", true)
            targetUber = p.getBoolean("uber", true)
            targetBharatTaxi = p.getBoolean("bharattaxi", true)
        }
        keywords = defaultKeywords()
        olaKeywords = keywords
        uberKeywords = keywords
        rapidoKeywords = keywords
        bharatTaxiKeywords = keywords
        minFarePerKm = 0.0
        maxPickupKm = readDouble(p, "max_pickup_km", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        maxDropKm = readDouble(p, "max_drop_km", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        airportOnly = false; longTripOnly = false; surgeRequired = false
        dryRun = false; manualConfirm = false; dailyLimit = 0
        autoDecline = p.getBoolean("auto_decline", false)
        gotoEnabled = p.getBoolean("goto_enabled", false)
        gotoAreas = parseAreas(p.getString("goto_areas", ""))
        workingStartHour = 0; workingEndHour = 0
        if (!perAppFareRulesCustom) { olaMinFare = minFare; uberMinFare = minFare; rapidoMinFare = minFare; bharatTaxiMinFare = minFare }
        lastError = p.getString("last_error", "").orEmpty()
        dayKey = p.getString("day_key", todayKey()).orEmpty(); acceptedToday = if (dayKey == todayKey()) p.getInt("accepted_today", 0) else 0
        synchronized(logs) {
            logs.clear()
            runCatching { JSONArray(p.getString("logs_json", "[]")).let { array -> for (i in 0 until array.length()) { val item = array.getJSONObject(i); val legacy = item.optString("status") == "ACCEPTED"; logs.addLast(SpeedLog(item.optString("time"), item.optString("app"), item.optDouble("fare"), if (legacy) "CLICK_SENT" else item.optString("status"), item.optLong("ms"), if (legacy) "Legacy log: click dispatch was recorded before booking confirmation was verified" else item.optString("reason"))) } } }
        }
    }

    fun save(context: Context) {
        lastContext = context.applicationContext
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putString("min_fare", minFare.toString()).putString("max_fare", maxFare.toString()).putString("ola_min_fare", olaMinFare.toString()).putString("uber_min_fare", uberMinFare.toString()).putString("rapido_min_fare", rapidoMinFare.toString()).putString("bharattaxi_min_fare", bharatTaxiMinFare.toString())
            .putLong("delay", clickDelayMs).putBoolean("ola", targetOla).putBoolean("uber", targetUber).putBoolean("rapido", targetRapido).putBoolean("bharattaxi", targetBharatTaxi)
            .putString("keywords", keywords.joinToString(",")).putString("ola_keywords", olaKeywords.joinToString(",")).putString("uber_keywords", uberKeywords.joinToString(",")).putString("rapido_keywords", rapidoKeywords.joinToString(",")).putString("bharattaxi_keywords", bharatTaxiKeywords.joinToString(","))
            .putString("min_fare_per_km", minFarePerKm.toString()).putString("max_pickup_km", maxPickupKm.toString()).putString("max_drop_km", maxDropKm.toString()).putBoolean("airport_only", airportOnly).putBoolean("long_trip_only", longTripOnly).putBoolean("surge_required", surgeRequired)
            .putBoolean("dry_run", dryRun).putBoolean("manual_confirm", manualConfirm)
            .putBoolean("auto_decline", autoDecline).putBoolean("goto_enabled", gotoEnabled).putString("goto_areas", gotoAreas.joinToString(","))
            .putInt("daily_limit", dailyLimit).putInt("working_start", workingStartHour).putInt("working_end", workingEndHour).putBoolean("per_app_fares_custom", perAppFareRulesCustom).putBoolean("per_app_keywords_custom", perAppKeywordsCustom)
            .putString("day_key", dayKey).putInt("accepted_today", acceptedToday).putString("last_error", lastError).apply()
    }

    fun parseAreas(value: String?): Array<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>(MAX_GOTO_AREAS)
        for (raw in value.orEmpty().split(',')) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            if (seen.add(clean.lowercase(Locale.ROOT))) {
                out.add(clean)
                if (out.size >= MAX_GOTO_AREAS) break
            }
        }
        return out.toTypedArray()
    }

    fun parseKeywords(value: String?): Array<String> = value.orEmpty().ifBlank { defaultKeywords().joinToString(",") }.split(',').asSequence().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toList().toTypedArray().ifEmpty { arrayOf("accept") }
    fun defaultKeywords() = arrayOf(
        "accept", "confirm", "accept ride", "accept order", "accept trip", "tap to accept", "match",
        "स्वीकार", "स्वीकारा", "स्वीकार करा", "स्वीकार करें", "स्वीकरणे",
        "मंज़ूर", "मंजूर", "मान्य", "मान्य करा",
        "पुष्टि", "पुष्टि करें", "पुष्टी", "पुष्टी करा",
        "मॅच", "मैच", "मॅच करा", "मैच करें",
        "एक्सेप्ट", "एक्सेप्ट करा", "एक्सेप्ट करें", "मेच", "मॉच",
        "कन्फर्म", "कंफर्म", "कन्फर्म करा", "कन्फर्म करें", "होकार"
    )

    fun addLog(log: SpeedLog, context: Context? = lastContext) {
        synchronized(logs) { logs.addFirst(log); while (logs.size > 100) logs.removeLast() }
        context?.let { appContext -> persistExecutor.execute { persistLogs(appContext) } }
    }

    fun clearLogs(context: Context) { synchronized(logs) { logs.clear() }; context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("logs_json").apply() }

    fun exportConfig(context: Context): String {
        val json = JSONObject(); json.put("version", 2); json.put("minFare", minFare); json.put("maxFare", maxFare); json.put("olaMinFare", olaMinFare); json.put("uberMinFare", uberMinFare); json.put("rapidoMinFare", rapidoMinFare); json.put("delay", clickDelayMs); json.put("targetOla", targetOla); json.put("targetUber", targetUber); json.put("targetRapido", targetRapido); json.put("keywords", keywords.joinToString(",")); json.put("olaKeywords", olaKeywords.joinToString(",")); json.put("uberKeywords", uberKeywords.joinToString(",")); json.put("rapidoKeywords", rapidoKeywords.joinToString(",")); json.put("minFarePerKm", minFarePerKm); json.put("maxPickupKm", maxPickupKm); json.put("maxDropKm", maxDropKm); json.put("gotoEnabled", gotoEnabled); json.put("gotoAreas", gotoAreas.joinToString(",")); json.put("airportOnly", airportOnly); json.put("longTripOnly", longTripOnly); json.put("surgeRequired", surgeRequired); json.put("dryRun", dryRun); json.put("manualConfirm", manualConfirm); json.put("dailyLimit", dailyLimit); json.put("workingStart", workingStartHour); json.put("workingEnd", workingEndHour); return json.toString(2)
    }

    fun importConfig(context: Context, value: String) { val json = JSONObject(value); minFare = json.optDouble("minFare", minFare); maxFare = json.optDouble("maxFare", maxFare).takeIf { it.isFinite() && it > 0.0 } ?: 0.0; olaMinFare = json.optDouble("olaMinFare", minFare); uberMinFare = json.optDouble("uberMinFare", minFare); rapidoMinFare = json.optDouble("rapidoMinFare", minFare); clickDelayMs = json.optLong("delay", clickDelayMs); targetOla = json.optBoolean("targetOla", targetOla); targetUber = json.optBoolean("targetUber", targetUber); targetRapido = json.optBoolean("targetRapido", targetRapido); keywords = parseKeywords(json.optString("keywords", "")); olaKeywords = parseKeywords(json.optString("olaKeywords", "")); uberKeywords = parseKeywords(json.optString("uberKeywords", "")); rapidoKeywords = parseKeywords(json.optString("rapidoKeywords", "")); minFarePerKm = json.optDouble("minFarePerKm", minFarePerKm); maxPickupKm = json.optDouble("maxPickupKm", maxPickupKm).takeIf { it.isFinite() && it > 0.0 } ?: 0.0; maxDropKm = json.optDouble("maxDropKm", maxDropKm).takeIf { it.isFinite() && it > 0.0 } ?: 0.0; gotoEnabled = json.optBoolean("gotoEnabled", gotoEnabled); if (json.has("gotoAreas")) gotoAreas = parseAreas(json.optString("gotoAreas", "")); airportOnly = json.optBoolean("airportOnly", airportOnly); longTripOnly = json.optBoolean("longTripOnly", longTripOnly); surgeRequired = json.optBoolean("surgeRequired", surgeRequired); dryRun = json.optBoolean("dryRun", dryRun); manualConfirm = json.optBoolean("manualConfirm", manualConfirm); dailyLimit = json.optInt("dailyLimit", dailyLimit); workingStartHour = json.optInt("workingStart", workingStartHour); workingEndHour = json.optInt("workingEnd", workingEndHour); save(context) }

    private fun persistLogs(context: Context) { val array = JSONArray(); synchronized(logs) { logs.forEach { item -> array.put(JSONObject().put("time", item.timestamp).put("app", item.app).put("fare", item.fare).put("status", item.status).put("ms", item.executionMs).put("reason", item.reason)) } }; context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("logs_json", array.toString()).apply() }
    private fun todayKey() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    private fun readDouble(p: android.content.SharedPreferences, key: String, fallback: Double): Double {
        return try { p.getString(key, null)?.toDoubleOrNull() ?: fallback } catch (_: ClassCastException) {
            try { p.getFloat(key, fallback.toFloat()).toDouble() } catch (_: ClassCastException) {
                try { p.getLong(key, fallback.toLong()).toDouble() } catch (_: ClassCastException) {
                    try { p.getInt(key, fallback.toInt()).toDouble() } catch (_: ClassCastException) { fallback }
                }
            }
        }
    }

    private fun readLong(p: android.content.SharedPreferences, key: String, fallback: Long): Long {
        return try { p.getLong(key, fallback) } catch (_: ClassCastException) {
            try { p.getInt(key, fallback.toInt()).toLong() } catch (_: ClassCastException) {
                try { p.getFloat(key, fallback.toFloat()).toLong() } catch (_: ClassCastException) { fallback }
            }
        }
    }
    private var dayKey = ""
    private var lastContext: Context? = null
    private const val PREFS = "turbo_settings"
    private val RULE_AIRPORT = Pattern.compile("\\bt[1-3]\\b", Pattern.CASE_INSENSITIVE)
    private val RULE_LONG_TRIP = Pattern.compile("\\b([2-9][0-9]|[1-9][0-9]{2,})\\s*(?:km|kilometer)", Pattern.CASE_INSENSITIVE)
    private val RULE_SURGE = Pattern.compile("surge|bonus|boost|peak", Pattern.CASE_INSENSITIVE)
}
