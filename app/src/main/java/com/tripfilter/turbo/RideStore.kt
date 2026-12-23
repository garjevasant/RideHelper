package com.vasant.cab

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar
import java.security.MessageDigest

data class RideEntry(
    val id: Long,
    val ts: Long,
    val app: String,
    val fare: Double,
    val farePerKm: Double,
    val pickupKm: Double,
    val tripKm: Double,
    val pickupMin: Int,
    val tripMin: Int,
    val pickupAddr: String?,
    val dropAddr: String?,
    val state: String,
    val reason: String,
    val speedMs: Long
) {
    val effectivePerKm: Double
        get() = when {
            farePerKm > 0.0 -> farePerKm
            tripKm > 0.0 && fare > 0.0 -> fare / tripKm
            else -> -1.0
        }
}

data class RideSummary(
    val todayEarned: Double,
    val yesterdayEarned: Double = 0.0,
    val weekEarned: Double,
    val monthEarned: Double,
    val todayConfirmedCount: Int,
    val yesterdayConfirmedCount: Int = 0,
    val weekConfirmedCount: Int = 0,
    val totalConfirmedKm: Double,
    val totalDetected: Int,
    val allTimeRides: Int = 0,
    val allTimeEarned: Double = 0.0
)

/** SQLite persistence for all detected, tapped, accepted, missed, and skipped ride offers. */
class RideStore private constructor(context: Context) :
    SQLiteOpenHelper(context, databaseName(context), null, 1) {

    @Volatile private var lastSig = ""
    @Volatile private var lastSigId = -1L
    @Volatile private var lastSigTs = 0L

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE rides(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                app TEXT NOT NULL,
                fare REAL NOT NULL,
                fpk REAL NOT NULL DEFAULT -1,
                pkm REAL NOT NULL DEFAULT -1,
                tkm REAL NOT NULL DEFAULT -1,
                pmin INTEGER NOT NULL DEFAULT -1,
                tmin INTEGER NOT NULL DEFAULT -1,
                paddr TEXT,
                daddr TEXT,
                state TEXT NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                speed_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        ensureArchiveTable(db)
    }

    private fun ensureArchiveTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ride_archive_totals(
                id INTEGER PRIMARY KEY,
                local_rides INTEGER NOT NULL DEFAULT 0,
                local_earned REAL NOT NULL DEFAULT 0,
                cloud_rides INTEGER NOT NULL DEFAULT 0,
                cloud_earned REAL NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT OR IGNORE INTO ride_archive_totals(id, local_rides, local_earned, cloud_rides, cloud_earned) VALUES (1, 0, 0, 0, 0)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS rides")
        onCreate(db)
    }

    @Synchronized
    fun recordOffer(
        app: String,
        trip: RideParser.Trip,
        state: String,
        reason: String,
        speedMs: Long = 0L
    ): Long {
        val now = System.currentTimeMillis()
        val sig = "$app|${trip.fare.toInt()}|${trip.pickupKm}|${trip.tripKm}"
        if (sig == lastSig && lastSigId > 0L && now - lastSigTs < 15_000L && stateOf(lastSigId) != "ACCEPTED") {
            updateExisting(lastSigId, trip, state, reason, speedMs)
            lastSigTs = now
            return lastSigId
        }
        val cv = ContentValues().apply {
            put("ts", now)
            put("app", app)
            put("fare", trip.fare)
            put("fpk", trip.displayedFarePerKm)
            put("pkm", trip.pickupKm)
            put("tkm", trip.tripKm)
            put("pmin", trip.pickupMin)
            put("tmin", trip.tripMin)
            put("paddr", trip.pickupAddr)
            put("daddr", trip.dropAddr)
            put("state", state)
            put("reason", reason)
            put("speed_ms", speedMs)
        }
        val id = writableDatabase.insert("rides", null, cv)
        writableDatabase.execSQL("DELETE FROM rides WHERE state!='ACCEPTED' AND id <= (SELECT MAX(id) - 500 FROM rides)")
        lastSig = sig
        lastSigId = id
        lastSigTs = now
        return id
    }

    @Synchronized
    private fun updateExisting(
        id: Long,
        trip: RideParser.Trip,
        state: String,
        reason: String,
        speedMs: Long
    ) {
        val cv = ContentValues()
        // Never downgrade ACCEPTED back to TAPPED/SKIPPED
        val currentState = stateOf(id)
        if (currentState != "ACCEPTED") {
            cv.put("state", state)
            cv.put("reason", reason)
        }
        if (speedMs > 0L) cv.put("speed_ms", speedMs)
        if (!trip.pickupAddr.isNullOrBlank()) cv.put("paddr", trip.pickupAddr)
        if (!trip.dropAddr.isNullOrBlank()) cv.put("daddr", trip.dropAddr)
        if (trip.pickupKm >= 0.0) cv.put("pkm", trip.pickupKm)
        if (trip.tripKm >= 0.0) cv.put("tkm", trip.tripKm)
        if (trip.pickupMin >= 0) cv.put("pmin", trip.pickupMin)
        if (trip.tripMin >= 0) cv.put("tmin", trip.tripMin)
        if (cv.size() > 0) {
            writableDatabase.update("rides", cv, "id=?", arrayOf(id.toString()))
        }
    }

    @Synchronized
    fun updateDetails(id: Long, trip: RideParser.Trip) {
        if (id <= 0L) return
        val cv = ContentValues()
        if (!trip.pickupAddr.isNullOrBlank()) cv.put("paddr", trip.pickupAddr)
        if (!trip.dropAddr.isNullOrBlank()) cv.put("daddr", trip.dropAddr)
        if (trip.pickupKm >= 0.0) cv.put("pkm", trip.pickupKm)
        if (trip.tripKm >= 0.0) cv.put("tkm", trip.tripKm)
        if (trip.pickupMin >= 0) cv.put("pmin", trip.pickupMin)
        if (trip.tripMin >= 0) cv.put("tmin", trip.tripMin)
        if (cv.size() > 0) {
            writableDatabase.update("rides", cv, "id=?", arrayOf(id.toString()))
        }
    }

    @Synchronized
    fun updateState(id: Long, state: String, reason: String, speedMs: Long? = null) {
        if (id <= 0L) return
        val currentState = stateOf(id)
        if (currentState == "ACCEPTED" && state != "ACCEPTED") return
        val cv = ContentValues().apply {
            put("state", state)
            put("reason", reason)
            if (speedMs != null && speedMs > 0L) put("speed_ms", speedMs)
        }
        writableDatabase.update("rides", cv, "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun stateOf(id: Long): String? {
        readableDatabase.rawQuery("SELECT state FROM rides WHERE id=?", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun latestPendingRideId(app: String, withinMs: Long = 180_000L): Long {
        val since = System.currentTimeMillis() - withinMs
        readableDatabase.rawQuery(
            "SELECT id FROM rides WHERE app=? AND state IN ('TAPPED','ALERT') AND ts>=? ORDER BY id DESC LIMIT 1",
            arrayOf(app, since.toString())
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else -1L
        }
    }

    /** Marks older pending TAPPED/ALERT rows as MISSED when a newer offer card is skipped or replaced. */
    @Synchronized
    fun expirePendingOffers(app: String, reason: String = "Superseded by newer offer") {
        val cv = ContentValues().apply {
            put("state", "MISSED")
            put("reason", reason)
        }
        writableDatabase.update(
            "rides",
            cv,
            "app=? AND state IN ('TAPPED','ALERT')",
            arrayOf(app)
        )
    }

    @Synchronized
    fun confirmOrInsertAccepted(
        app: String,
        rideId: Long,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        speedMs: Long,
        pickupAddr: String? = null,
        dropAddr: String? = null
    ): Long {
        val resolvedId = when {
            rideId > 0L && stateOf(rideId) != null -> rideId
            else -> latestPendingRideId(app)
        }
        if (resolvedId > 0L) {
            updateState(resolvedId, "ACCEPTED", "Confirmed by driver app", speedMs)
            backfillMissingAddresses(resolvedId, pickupAddr, dropAddr)
            return resolvedId
        }
        val fallbackTrip = RideParser.Trip(
            fare = fare.coerceAtLeast(0.0),
            pickupKm = pickupKm,
            tripKm = tripKm,
            pickupAddr = pickupAddr,
            dropAddr = dropAddr
        )
        return recordOffer(app, fallbackTrip, "ACCEPTED", "Confirmed by driver app", speedMs)
    }

    @Synchronized
    private fun backfillMissingAddresses(id: Long, pickupAddr: String?, dropAddr: String?) {
        if (id <= 0L || (pickupAddr.isNullOrBlank() && dropAddr.isNullOrBlank())) return
        readableDatabase.rawQuery("SELECT paddr, daddr FROM rides WHERE id=?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return
            val existingPickup = c.getString(0)
            val existingDrop = c.getString(1)
            val cv = ContentValues()
            if (existingPickup.isNullOrBlank() && !pickupAddr.isNullOrBlank()) cv.put("paddr", pickupAddr)
            if (existingDrop.isNullOrBlank() && !dropAddr.isNullOrBlank()) cv.put("daddr", dropAddr)
            if (cv.size() > 0) {
                writableDatabase.update("rides", cv, "id=?", arrayOf(id.toString()))
            }
        }
    }

    private fun todayStartMillis(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Archives rides older than 7 days into lifetime counters and deletes detailed rows older than 7 days. */
    @Synchronized
    fun pruneOlderThan7Days(nowMs: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        ensureArchiveTable(db)
        val cutoff7d = AdminTime.retentionCutoff7d(nowMs)
        var oldRides = 0L
        var oldEarned = 0.0
        db.rawQuery(
            "SELECT COUNT(*), IFNULL(SUM(fare),0) FROM rides WHERE state='ACCEPTED' AND ts>0 AND ts<?",
            arrayOf(cutoff7d.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                oldRides = c.getLong(0)
                oldEarned = c.getDouble(1)
            }
        }
        if (oldRides > 0L || oldEarned > 0.0) {
            db.execSQL(
                "UPDATE ride_archive_totals SET local_rides = local_rides + ?, local_earned = local_earned + ? WHERE id = 1",
                arrayOf<Any>(oldRides, oldEarned)
            )
        }
        db.delete("rides", "ts<?", arrayOf(cutoff7d.toString()))
    }

    @Synchronized
    fun syncCloudArchivedTotals(cloudRides: Long, cloudEarned: Double) {
        val db = writableDatabase
        ensureArchiveTable(db)
        db.execSQL(
            "UPDATE ride_archive_totals SET cloud_rides = MAX(cloud_rides, ?), cloud_earned = MAX(cloud_earned, ?) WHERE id = 1",
            arrayOf<Any>(cloudRides.coerceAtLeast(0L), cloudEarned.coerceAtLeast(0.0))
        )
    }

    @Synchronized
    fun listTodayAccepted(limit: Int = 200): List<RideEntry> {
        val todayStart = todayStartMillis()
        writableDatabase.delete("rides", "state!='ACCEPTED' AND ts<?", arrayOf(todayStart.toString()))
        pruneOlderThan7Days()
        val rows = ArrayList<RideEntry>()
        readableDatabase.rawQuery(
            "SELECT id,ts,app,fare,fpk,pkm,tkm,pmin,tmin,paddr,daddr,state,reason,speed_ms FROM rides WHERE state='ACCEPTED' AND ts>=? ORDER BY id DESC LIMIT ?",
            arrayOf(todayStart.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    RideEntry(
                        id = c.getLong(0),
                        ts = c.getLong(1),
                        app = c.getString(2),
                        fare = c.getDouble(3),
                        farePerKm = c.getDouble(4),
                        pickupKm = c.getDouble(5),
                        tripKm = c.getDouble(6),
                        pickupMin = c.getInt(7),
                        tripMin = c.getInt(8),
                        pickupAddr = c.getString(9),
                        dropAddr = c.getString(10),
                        state = c.getString(11),
                        reason = c.getString(12),
                        speedMs = c.getLong(13)
                    )
                )
            }
        }
        return rows
    }

    /** Lists accepted rides from the last 7 days (newest first), pruning anything older first. */
    @Synchronized
    fun listRecent7DaysAccepted(limit: Int = 200): List<RideEntry> {
        val now = System.currentTimeMillis()
        pruneOlderThan7Days(now)
        val cutoff7d = AdminTime.retentionCutoff7d(now)
        val rows = ArrayList<RideEntry>()
        readableDatabase.rawQuery(
            "SELECT id,ts,app,fare,fpk,pkm,tkm,pmin,tmin,paddr,daddr,state,reason,speed_ms FROM rides WHERE state='ACCEPTED' AND ts>=? ORDER BY ts DESC, id DESC LIMIT ?",
            arrayOf(cutoff7d.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    RideEntry(
                        id = c.getLong(0),
                        ts = c.getLong(1),
                        app = c.getString(2),
                        fare = c.getDouble(3),
                        farePerKm = c.getDouble(4),
                        pickupKm = c.getDouble(5),
                        tripKm = c.getDouble(6),
                        pickupMin = c.getInt(7),
                        tripMin = c.getInt(8),
                        pickupAddr = c.getString(9),
                        dropAddr = c.getString(10),
                        state = c.getString(11),
                        reason = c.getString(12),
                        speedMs = c.getLong(13)
                    )
                )
            }
        }
        return rows
    }

    @Synchronized
    fun list(limit: Int = 200): List<RideEntry> {
        val rows = ArrayList<RideEntry>()
        readableDatabase.rawQuery(
            "SELECT id,ts,app,fare,fpk,pkm,tkm,pmin,tmin,paddr,daddr,state,reason,speed_ms FROM rides ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    RideEntry(
                        id = c.getLong(0),
                        ts = c.getLong(1),
                        app = c.getString(2),
                        fare = c.getDouble(3),
                        farePerKm = c.getDouble(4),
                        pickupKm = c.getDouble(5),
                        tripKm = c.getDouble(6),
                        pickupMin = c.getInt(7),
                        tripMin = c.getInt(8),
                        pickupAddr = c.getString(9),
                        dropAddr = c.getString(10),
                        state = c.getString(11),
                        reason = c.getString(12),
                        speedMs = c.getLong(13)
                    )
                )
            }
        }
        return rows
    }

    /** Local driver history: confirmed rides plus the latest missed offers only. */
    @Synchronized
    fun listRecentAcceptedAndMissed(limit: Int = 30): List<RideEntry> {
        val rows = ArrayList<RideEntry>()
        readableDatabase.rawQuery(
            "SELECT id,ts,app,fare,fpk,pkm,tkm,pmin,tmin,paddr,daddr,state,reason,speed_ms " +
                "FROM rides WHERE state='ACCEPTED' OR (state='MISSED' AND id IN (" +
                "SELECT id FROM rides WHERE state='MISSED' ORDER BY ts DESC, id DESC LIMIT ?" +
                ")) ORDER BY ts DESC, id DESC",
            arrayOf(limit.coerceIn(1, 100).toString())
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    RideEntry(
                        id = c.getLong(0),
                        ts = c.getLong(1),
                        app = c.getString(2),
                        fare = c.getDouble(3),
                        farePerKm = c.getDouble(4),
                        pickupKm = c.getDouble(5),
                        tripKm = c.getDouble(6),
                        pickupMin = c.getInt(7),
                        tripMin = c.getInt(8),
                        pickupAddr = c.getString(9),
                        dropAddr = c.getString(10),
                        state = c.getString(11),
                        reason = c.getString(12),
                        speedMs = c.getLong(13)
                    )
                )
            }
        }
        // If a pending row was briefly marked MISSED and then confirmed, show
        // the accepted ride only. This removes the confusing duplicate card.
        val accepted = rows.filter { it.state == "ACCEPTED" }
        return rows.filterNot { missed ->
            missed.state == "MISSED" && accepted.any { ok ->
                ok.app.equals(missed.app, ignoreCase = true) &&
                    kotlin.math.abs(ok.fare - missed.fare) < 1.0 &&
                    kotlin.math.abs(ok.ts - missed.ts) <= 20_000L &&
                    (ok.pickupAddr.isNullOrBlank() || missed.pickupAddr.isNullOrBlank() ||
                        ok.pickupAddr.equals(missed.pickupAddr, ignoreCase = true))
            }
        }
    }

    @Synchronized
    fun summary(): RideSummary {
        val now = System.currentTimeMillis()
        pruneOlderThan7Days(now)
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = cal.timeInMillis
        val yesterdayStart = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
        val weekStart = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -6) }.timeInMillis
        val monthStart = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }.timeInMillis

        val db = readableDatabase
        ensureArchiveTable(writableDatabase)
        var todayEarned = 0.0
        var todayCount = 0
        db.rawQuery(
            "SELECT IFNULL(SUM(fare),0), COUNT(*) FROM rides WHERE state='ACCEPTED' AND ts>=?",
            arrayOf(todayStart.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                todayEarned = c.getDouble(0)
                todayCount = c.getInt(1)
            }
        }

        var yesterdayEarned = 0.0
        var yesterdayCount = 0
        db.rawQuery(
            "SELECT IFNULL(SUM(fare),0), COUNT(*) FROM rides WHERE state='ACCEPTED' AND ts>=? AND ts<?",
            arrayOf(yesterdayStart.toString(), todayStart.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                yesterdayEarned = c.getDouble(0)
                yesterdayCount = c.getInt(1)
            }
        }

        var weekEarned = 0.0
        var recent7dCount = 0
        db.rawQuery(
            "SELECT IFNULL(SUM(fare),0), COUNT(*) FROM rides WHERE state='ACCEPTED' AND ts>=?",
            arrayOf(weekStart.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                weekEarned = c.getDouble(0)
                recent7dCount = c.getInt(1)
            }
        }

        var monthEarned = 0.0
        db.rawQuery(
            "SELECT IFNULL(SUM(fare),0) FROM rides WHERE state='ACCEPTED' AND ts>=?",
            arrayOf(monthStart.toString())
        ).use { c ->
            if (c.moveToFirst()) monthEarned = c.getDouble(0)
        }

        var totalKm = 0.0
        db.rawQuery(
            "SELECT IFNULL(SUM(CASE WHEN tkm > 0 THEN tkm ELSE 0 END),0) FROM rides WHERE state='ACCEPTED'",
            null
        ).use { c ->
            if (c.moveToFirst()) totalKm = c.getDouble(0)
        }

        var totalDetected = 0
        db.rawQuery("SELECT COUNT(*) FROM rides", null).use { c ->
            if (c.moveToFirst()) totalDetected = c.getInt(0)
        }

        var archivedRides = 0L
        var archivedEarned = 0.0
        db.rawQuery(
            "SELECT local_rides, local_earned, cloud_rides, cloud_earned FROM ride_archive_totals WHERE id=1",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                archivedRides = maxOf(c.getLong(0), c.getLong(2))
                archivedEarned = maxOf(c.getDouble(1), c.getDouble(3))
            }
        }

        val allTimeRides = (archivedRides + recent7dCount).toInt().coerceAtLeast(recent7dCount)
        val allTimeEarned = archivedEarned + weekEarned

        return RideSummary(
            todayEarned = todayEarned,
            yesterdayEarned = yesterdayEarned,
            weekEarned = weekEarned,
            monthEarned = maxOf(monthEarned, weekEarned),
            todayConfirmedCount = todayCount,
            yesterdayConfirmedCount = yesterdayCount,
            weekConfirmedCount = recent7dCount,
            totalConfirmedKm = totalKm,
            totalDetected = totalDetected,
            allTimeRides = allTimeRides,
            allTimeEarned = allTimeEarned
        )
    }

    /** Returns today's confirmed (ACCEPTED) earnings grouped by driver app. */
    @Synchronized
    fun todayBreakdownByApp(): Map<String, Double> {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val out = LinkedHashMap<String, Double>()
        readableDatabase.rawQuery(
            "SELECT app, IFNULL(SUM(fare),0) FROM rides WHERE state='ACCEPTED' AND ts>=? GROUP BY app ORDER BY SUM(fare) DESC",
            arrayOf(cal.timeInMillis.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val appName = c.getString(0)?.ifBlank { "Ride" } ?: "Ride"
                val earned = c.getDouble(1)
                if (earned > 0.0) {
                    out[appName] = (out[appName] ?: 0.0) + earned
                }
            }
        }
        return out
    }

    /** Inserts cloud-synced confirmed bookings from the last 7 days missing locally. */
    @Synchronized
    fun restoreCloudBookings(bookings: List<FirebaseUserRepo.BookingSummary>): Int {
        if (bookings.isEmpty()) return 0
        val cutoff7d = AdminTime.retentionCutoff7d(System.currentTimeMillis())
        pruneOlderThan7Days()
        var inserted = 0
        val db = writableDatabase
        for (b in bookings) {
            if (b.bookedAt < cutoff7d || b.fare < 0.0) continue
            val minTs = b.bookedAt - 120_000L
            val maxTs = b.bookedAt + 120_000L
            val exists = db.rawQuery(
                "SELECT 1 FROM rides WHERE state='ACCEPTED' AND ts BETWEEN ? AND ? AND ABS(fare - ?) < 0.01 LIMIT 1",
                arrayOf(minTs.toString(), maxTs.toString(), b.fare.toString())
            ).use { c -> c.moveToFirst() }
            if (!exists) {
                val cv = ContentValues().apply {
                    put("ts", b.bookedAt)
                    put("app", b.app.ifBlank { "Ride" })
                    put("fare", b.fare)
                    if (b.pickupKm >= 0.0) put("pkm", b.pickupKm)
                    if (b.tripKm >= 0.0) put("tkm", b.tripKm)
                    if (b.pickupAddr.isNotBlank()) put("paddr", b.pickupAddr)
                    if (b.dropAddr.isNotBlank()) put("daddr", b.dropAddr)
                    put("state", "ACCEPTED")
                    put("reason", "Synced from Firebase")
                    put("speed_ms", 0L)
                }
                if (db.insert("rides", null, cv) > 0L) inserted++
            }
        }
        db.execSQL(
            "DELETE FROM rides WHERE reason='Synced from Firebase' AND EXISTS (" +
                "SELECT 1 FROM rides r2 WHERE r2.state='ACCEPTED' AND r2.reason!='Synced from Firebase' " +
                "AND ABS(r2.fare - rides.fare) < 0.01 AND ABS(r2.ts - rides.ts) < 120000)"
        )
        return inserted
    }

    @Synchronized
    fun clear() {
        writableDatabase.execSQL("DELETE FROM rides")
        lastSig = ""
        lastSigId = -1L
    }

    companion object {
        @Volatile private var instance: RideStore? = null
        @Volatile private var instanceOwner = ""

        fun get(context: Context): RideStore {
            val appContext = context.applicationContext
            val owner = AuthSession.email(appContext).trim().lowercase(java.util.Locale.ROOT)
                .ifBlank { "device:${AuthSession.deviceId(appContext)}" }
            return instance?.takeIf { instanceOwner == owner } ?: synchronized(this) {
                if (instanceOwner != owner) {
                    instance?.close()
                    instanceOwner = owner
                    instance = RideStore(appContext)
                }
                instance!!
            }

        }

        private fun databaseName(context: Context): String {
            val owner = AuthSession.email(context).trim().lowercase(java.util.Locale.ROOT)
                .ifBlank { "device:${AuthSession.deviceId(context)}" }
            val digest = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray())
                .take(12).joinToString("") { "%02x".format(it) }
            return "tripfilter_rides_$digest.db"
        }
    }
}
