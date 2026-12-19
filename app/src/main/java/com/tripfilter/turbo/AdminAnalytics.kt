package com.vasant.cab

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Short alias so the rest of the admin code stays readable. */
typealias Booking = FirebaseUserRepo.BookingSummary

// ─────────────────────────────────────────────────────────────
//  Time helpers
// ─────────────────────────────────────────────────────────────
object AdminTime {
    private val DAY = TimeUnit.DAYS.toMillis(1)

    fun dayStart(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = time
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun addDays(time: Long, days: Int): Long = Calendar.getInstance().apply {
        timeInMillis = time; add(Calendar.DAY_OF_YEAR, days)
    }.timeInMillis

    fun endOfDay(time: Long): Long = addDays(dayStart(time), 1) - 1

    fun monthStart(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = dayStart(time); set(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    /** Whole days from [from] to [to], rounded up (never negative). */
    fun daysBetween(from: Long, to: Long): Int =
        ((to - from + DAY - 1) / DAY).toInt().coerceAtLeast(0)

    /** Start of the 7-day retention window (today + past 6 calendar days). */
    fun retentionCutoff7d(now: Long): Long = addDays(dayStart(now), -6)
}

// ─────────────────────────────────────────────────────────────
//  Periods used by the Bookings and Revenue tabs
// ─────────────────────────────────────────────────────────────
enum class Period(val label: String) {
    TODAY("Today"), YESTERDAY("Yesterday"), WEEK("7 days"), MONTH("This month"), ALL("All time");

    /** Returns [start, endExclusive) in epoch millis. */
    fun bounds(now: Long): Pair<Long, Long> {
        val today = AdminTime.dayStart(now)
        val tomorrow = AdminTime.addDays(today, 1)
        return when (this) {
            TODAY -> today to tomorrow
            YESTERDAY -> AdminTime.addDays(today, -1) to today
            WEEK -> AdminTime.addDays(today, -6) to tomorrow
            MONTH -> AdminTime.monthStart(now) to tomorrow
            ALL -> Long.MIN_VALUE to Long.MAX_VALUE
        }
    }

    fun contains(time: Long, now: Long): Boolean {
        val (start, end) = bounds(now)
        return time >= start && time < end
    }
}

// ─────────────────────────────────────────────────────────────
//  Driver membership state
// ─────────────────────────────────────────────────────────────
enum class UserState(val label: String) {
    BLOCKED("Blocked"), PRO("Pro active"), EXPIRING("Expiring soon"),
    EXPIRED("Pro expired"), PENDING("No plan yet")
}

private val EXPIRY_WARNING_MS = TimeUnit.DAYS.toMillis(7)

fun RegisteredUser.state(now: Long = System.currentTimeMillis()): UserState = when {
    !active -> UserState.BLOCKED
    renewalAt > now && renewalAt - now <= EXPIRY_WARNING_MS -> UserState.EXPIRING
    renewalAt > now -> UserState.PRO
    renewalAt > 0L -> UserState.EXPIRED
    else -> UserState.PENDING
}

fun RegisteredUser.daysLeft(now: Long = System.currentTimeMillis()): Int =
    AdminTime.daysBetween(now, renewalAt)

enum class AppInstallState {
    ACTIVE, IDLE, LIKELY_UNINSTALLED, UNKNOWN
}

fun RegisteredUser.installState(now: Long = System.currentTimeMillis()): AppInstallState {
    if (appVersion.isBlank() || lastSeenAt <= 0L) return AppInstallState.UNKNOWN
    val ageMs = (now - lastSeenAt).coerceAtLeast(0L)
    return when {
        ageMs <= TimeUnit.HOURS.toMillis(48) -> AppInstallState.ACTIVE
        ageMs <= TimeUnit.DAYS.toMillis(5) -> AppInstallState.IDLE
        else -> AppInstallState.LIKELY_UNINSTALLED
    }
}

fun RegisteredUser.installStatusText(now: Long = System.currentTimeMillis()): String = when (installState(now)) {
    AppInstallState.ACTIVE -> {
        val hrs = TimeUnit.MILLISECONDS.toHours((now - lastSeenAt).coerceAtLeast(0L))
        val ago = when {
            hrs < 1L -> "Just now"
            hrs < 24L -> "${hrs}h ago"
            else -> "1d ago"
        }
        "🟢 App Installed · Active ($ago)"
    }
    AppInstallState.IDLE -> {
        val days = TimeUnit.MILLISECONDS.toDays((now - lastSeenAt).coerceAtLeast(0L)).coerceAtLeast(2L)
        "🟡 App Inactive · ${days}d ago"
    }
    AppInstallState.LIKELY_UNINSTALLED -> {
        val days = TimeUnit.MILLISECONDS.toDays((now - lastSeenAt).coerceAtLeast(0L)).coerceAtLeast(5L)
        "🔴 Likely Uninstalled · ${days}d+ no ping"
    }
    AppInstallState.UNKNOWN -> "⚪ Install status pending (old build)"
}

// ─────────────────────────────────────────────────────────────
//  Formatting
// ─────────────────────────────────────────────────────────────
object AdminFormat {
    fun money(v: Double): String = String.format(Locale.US, "₹%,.0f", v)

    /** Compact money for chart labels: ₹950, ₹1.2k, ₹1.4L. */
    fun short(v: Double): String = when {
        v >= 100_000 -> String.format(Locale.US, "₹%.1fL", v / 100_000)
        v >= 1_000 -> String.format(Locale.US, "₹%.1fk", v / 1_000)
        else -> String.format(Locale.US, "₹%.0f", v)
    }

    fun date(t: Long): String = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(t))
    fun time(t: Long): String = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(t))
    fun timeSec(t: Long): String = SimpleDateFormat("hh:mm:ss a", Locale.getDefault()).format(Date(t))
    fun dateTimeSec(t: Long): String = SimpleDateFormat("dd MMM yyyy, hh:mm:ss a", Locale.getDefault()).format(Date(t))
    fun weekday(t: Long): String = SimpleDateFormat("EEE", Locale.getDefault()).format(Date(t))

    fun dayLabel(day: Long, now: Long): String {
        val today = AdminTime.dayStart(now)
        val short = SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(day))
        return when (day) {
            today -> "Today, $short"
            AdminTime.addDays(today, -1) -> "Yesterday, $short"
            else -> date(day)
        }
    }

    fun initial(name: String): String = name.trim().firstOrNull()?.uppercase() ?: "D"

    fun plural(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"

    fun csv(vararg cells: String): String =
        cells.joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" }
}

// ─────────────────────────────────────────────────────────────
//  Data produced for the dashboard
// ─────────────────────────────────────────────────────────────
data class DayPoint(val dayStart: Long, val total: Double, val rides: Int)
data class DriverTotal(val email: String, val name: String, val total: Double, val rides: Int)
data class AppSlice(val app: String, val rides: Int, val total: Double)

data class DashboardSnapshot(
    val totalDrivers: Int,
    val proActive: Int,
    val expiring: Int,
    val expired: Int,
    val pending: Int,
    val blocked: Int,
    val newUsers7d: Int,
    val userGrowthPct: Int,
    val proConversionPct: Int,
    val todayRevenue: Double,
    val yesterdayRevenue: Double,
    val weekRevenue: Double,
    val monthRevenue: Double,
    val todayRides: Int,
    val weekRides: Int,
    val monthRides: Int,
    val allTimeRevenue: Double = 0.0,
    val allTimeRides: Long = 0L,
    val incomeGrowthPct: Int,
    val avgPerRide: Double,
    val last7Days: List<DayPoint>,
    val appMix: List<AppSlice>,
    val topDrivers: List<DriverTotal>,
    val expiringUsers: List<RegisteredUser>,
    val recentBookings: List<Booking>
)

object AdminAnalytics {
    private val KNOWN_APPS = listOf("Ola", "Uber", "Rapido", "BharatTaxi")

    fun fare(b: Booking): Double = b.fare.coerceAtLeast(0.0)

    fun canonicalApp(raw: String): String {
        val clean = raw.trim()
        return KNOWN_APPS.firstOrNull { it.equals(clean, ignoreCase = true) }
            ?: clean.ifBlank { "Other" }.replaceFirstChar { c -> c.uppercaseChar() }
    }

    /** Total fare and ride count for one period. */
    fun sum(bookings: List<Booking>, period: Period, now: Long): Pair<Double, Int> {
        val rows = bookings.filter { period.contains(it.bookedAt, now) }
        return rows.sumOf { fare(it) } to rows.size
    }

    fun nameResolver(users: List<RegisteredUser>): (String) -> String {
        val byEmail = users.associateBy { AuthValidator.normalizeEmail(it.email) }
        return { email ->
            byEmail[AuthValidator.normalizeEmail(email)]?.username?.trim()?.takeIf { it.isNotBlank() }
                ?: email.substringBefore('@')
        }
    }

    /** One point per day for the last [days] days, oldest first. Days without rides are zero. */
    fun dailySeries(bookings: List<Booking>, days: Int, now: Long): List<DayPoint> {
        val today = AdminTime.dayStart(now)
        val byDay = bookings.filter { it.bookedAt > 0L }.groupBy { AdminTime.dayStart(it.bookedAt) }
        return (days - 1 downTo 0).map { offset ->
            val day = AdminTime.addDays(today, -offset)
            val rows = byDay[day].orEmpty()
            DayPoint(day, rows.sumOf { fare(it) }, rows.size)
        }
    }

    fun driverTotals(
        bookings: List<Booking>, period: Period, now: Long, resolver: (String) -> String
    ): List<DriverTotal> = bookings
        .filter { it.driverEmail.isNotBlank() && period.contains(it.bookedAt, now) }
        .groupBy { AuthValidator.normalizeEmail(it.driverEmail) }
        .map { (email, rows) -> DriverTotal(email, resolver(email), rows.sumOf { fare(it) }, rows.size) }
        .sortedByDescending { it.total }

    /**
     * Combines archived all-time totals from `users` with active `bookings` (plus any unarchived >7-day
     * [unarchivedOldBookings] still in Firestore) when [period] is [Period.ALL], so individual-wise
     * All-Time ride counts & income stay intact even before or after >7-day archiving runs.
     */
    fun driverTotalsWithArchived(
        users: List<RegisteredUser>,
        bookings: List<Booking>,
        period: Period,
        now: Long,
        resolver: (String) -> String,
        unarchivedOldBookings: List<Booking> = emptyList()
    ): List<DriverTotal> {
        if (period != Period.ALL) return driverTotals(bookings, period, now, resolver)
        val combined = LinkedHashMap<String, Pair<Double, Int>>()
        for (u in users) {
            val email = AuthValidator.normalizeEmail(u.email)
            if (email.isBlank()) continue
            if (u.archivedRides > 0L || u.archivedEarnings > 0.0) {
                combined[email] = u.archivedEarnings.coerceAtLeast(0.0) to u.archivedRides.coerceAtLeast(0L).toInt()
            }
        }
        val allActive = if (unarchivedOldBookings.isEmpty()) bookings else {
            (bookings + unarchivedOldBookings).distinctBy { it.id.ifBlank { "${it.driverEmail}|${it.app}|${it.bookedAt}|${it.fare}" } }
        }
        for (b in allActive) {
            val email = AuthValidator.normalizeEmail(b.driverEmail)
            if (email.isBlank()) continue
            val prev = combined[email] ?: (0.0 to 0)
            combined[email] = (prev.first + fare(b)) to (prev.second + 1)
        }
        return combined.map { (email, stats) ->
            DriverTotal(email, resolver(email), stats.first, stats.second)
        }.sortedWith(compareByDescending<DriverTotal> { it.total }.thenByDescending { it.rides })
    }

    /** Per-driver All-Time totals map keyed by normalized email for the Admin Drivers tab. */
    fun driverAllTimeMap(
        users: List<RegisteredUser>,
        bookings: List<Booking>,
        unarchivedOldBookings: List<Booking> = emptyList()
    ): Map<String, DriverTotal> {
        val allActive = if (unarchivedOldBookings.isEmpty()) bookings else {
            (bookings + unarchivedOldBookings).distinctBy { it.id.ifBlank { "${it.driverEmail}|${it.app}|${it.bookedAt}|${it.fare}" } }
        }
        val recentByEmail = allActive
            .filter { it.driverEmail.isNotBlank() }
            .groupBy { AuthValidator.normalizeEmail(it.driverEmail) }
        val out = LinkedHashMap<String, DriverTotal>(users.size)
        for (u in users) {
            val email = AuthValidator.normalizeEmail(u.email)
            if (email.isBlank()) continue
            val recent = recentByEmail[email].orEmpty()
            val totalRides = (u.archivedRides.coerceAtLeast(0L) + recent.size).toInt()
            val totalIncome = u.archivedEarnings.coerceAtLeast(0.0) + recent.sumOf { fare(it) }
            val displayName = u.username.trim().ifBlank { email.substringBefore('@') }
            out[email] = DriverTotal(email, displayName, totalIncome, totalRides)
        }
        return out
    }

    fun appMix(bookings: List<Booking>): List<AppSlice> = bookings
        .groupBy { canonicalApp(it.app) }
        .map { (app, rows) -> AppSlice(app, rows.size, rows.sumOf { fare(it) }) }
        .sortedByDescending { it.rides }

    fun build(
        users: List<RegisteredUser>,
        bookings: List<Booking>,
        now: Long,
        orphanArchivedRides: Long = 0L,
        orphanArchivedEarnings: Double = 0.0,
        unarchivedOldBookings: List<Booking> = emptyList()
    ): DashboardSnapshot {
        val states = users.groupingBy { it.state(now) }.eachCount()
        val total = users.size
        val expiring = states[UserState.EXPIRING] ?: 0
        val proActive = (states[UserState.PRO] ?: 0) + expiring

        val weekAgo = now - TimeUnit.DAYS.toMillis(7)
        val new7d = users.count { it.registeredAt >= weekAgo }
        val prior = (total - new7d).coerceAtLeast(0)
        val userGrowth = when {
            prior > 0 -> new7d * 100 / prior
            new7d > 0 -> 100
            else -> 0
        }

        val (today, todayRides) = sum(bookings, Period.TODAY, now)
        val (yesterday, _) = sum(bookings, Period.YESTERDAY, now)
        val (week, weekRides) = sum(bookings, Period.WEEK, now)
        val (month, monthRides) = sum(bookings, Period.MONTH, now)
        val incomeGrowth = when {
            yesterday > 0.0 -> (((today - yesterday) / yesterday) * 100.0).toInt()
            today > 0.0 -> 100
            else -> 0
        }
        val resolver = nameResolver(users)
        val allActive = if (unarchivedOldBookings.isEmpty()) bookings else {
            (bookings + unarchivedOldBookings).distinctBy { it.id.ifBlank { "${it.driverEmail}|${it.app}|${it.bookedAt}|${it.fare}" } }
        }
        val allTimeRides = users.sumOf { it.archivedRides.coerceAtLeast(0L) } +
            orphanArchivedRides.coerceAtLeast(0L) +
            allActive.size.toLong()
        val allTimeRevenue = users.sumOf { it.archivedEarnings.coerceAtLeast(0.0) } +
            orphanArchivedEarnings.coerceAtLeast(0.0) +
            allActive.sumOf { fare(it) }

        return DashboardSnapshot(
            totalDrivers = total,
            proActive = proActive,
            expiring = expiring,
            expired = states[UserState.EXPIRED] ?: 0,
            pending = states[UserState.PENDING] ?: 0,
            blocked = states[UserState.BLOCKED] ?: 0,
            newUsers7d = new7d,
            userGrowthPct = userGrowth,
            proConversionPct = if (total > 0) proActive * 100 / total else 0,
            todayRevenue = today,
            yesterdayRevenue = yesterday,
            weekRevenue = week,
            monthRevenue = month,
            todayRides = todayRides,
            weekRides = weekRides,
            monthRides = monthRides,
            allTimeRevenue = allTimeRevenue,
            allTimeRides = allTimeRides,
            incomeGrowthPct = incomeGrowth,
            avgPerRide = if (weekRides > 0) week / weekRides else 0.0,
            last7Days = dailySeries(bookings, 7, now),
            appMix = appMix(bookings),
            topDrivers = driverTotals(bookings, Period.WEEK, now, resolver),
            expiringUsers = users.filter { it.state(now) == UserState.EXPIRING }.sortedBy { it.renewalAt },
            recentBookings = bookings.sortedByDescending { it.bookedAt }.take(6)
        )
    }
}

// ─────────────────────────────────────────────────────────────
//  CSV export (shared through the Android share sheet)
// ─────────────────────────────────────────────────────────────
object AdminExport {
    fun usersCsv(users: List<RegisteredUser>, now: Long): String = buildString {
        appendLine(AdminFormat.csv("Name", "Email", "Mobile", "Vehicle", "Status", "Registered", "Pro expires"))
        users.forEach { u ->
            appendLine(
                AdminFormat.csv(
                    u.username, u.email, u.mobile, u.vehicleNo, u.state(now).label,
                    if (u.registeredAt > 0L) AdminFormat.date(u.registeredAt) else "",
                    if (u.renewalAt > 0L) AdminFormat.date(u.renewalAt) else ""
                )
            )
        }
    }

    /** Builds a vCard 3.0 (.vcf) contact file so all registered drivers import into Phone Contacts & WhatsApp in one tap. */
    fun usersVcard(users: List<RegisteredUser>): String = buildString {
        val seenMobiles = HashSet<String>()
        users.forEach { u ->
            val mobile10 = AuthValidator.normalizeMobile10(u.mobile)
            if (mobile10.length != 10 || !seenMobiles.add(mobile10)) return@forEach
            val baseName = u.username.trim().ifBlank { u.email.substringBefore('@') }
                .replace("\r", " ").replace("\n", " ").trim()
            val vehicleSuffix = u.vehicleNo.trim().takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            val fullName = "RH - $baseName$vehicleSuffix"
            appendLine("BEGIN:VCARD")
            appendLine("VERSION:3.0")
            appendLine("N:;$fullName;;;")
            appendLine("FN:$fullName")
            appendLine("TEL;TYPE=CELL:+91$mobile10")
            appendLine("NOTE:RideHelper ${u.email}")
            appendLine("END:VCARD")
        }
    }

    fun bookingsCsv(rows: List<Booking>, resolver: (String) -> String): String = buildString {
        appendLine(AdminFormat.csv("Date", "Time", "Driver", "Email", "App", "Fare", "Pickup", "Drop", "Pickup Km", "Trip Km", "Booking ID", "Status"))
        rows.forEach { r ->
            appendLine(
                AdminFormat.csv(
                    if (r.bookedAt > 0L) AdminFormat.date(r.bookedAt) else "",
                    if (r.bookedAt > 0L) AdminFormat.time(r.bookedAt) else "",
                    resolver(r.driverEmail), r.driverEmail, AdminAnalytics.canonicalApp(r.app),
                    String.format(Locale.US, "%.2f", r.fare),
                    r.pickupAddr,
                    r.dropAddr,
                    if (r.pickupKm >= 0.0) String.format(Locale.US, "%.1f", r.pickupKm) else "",
                    if (r.tripKm >= 0.0) String.format(Locale.US, "%.1f", r.tripKm) else "",
                    r.id,
                    AdminBookingsHelper.resolveStatus(r).label
                )
            )
        }
    }

    /** Generates SpreadsheetML (.xls) XML so Excel/Sheets open filtered bookings with formatted columns. */
    fun bookingsExcelXml(rows: List<Booking>, resolver: (String) -> String): String = buildString {
        fun esc(s: String): String = buildString(s.length) {
            s.forEach { ch ->
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
        fun strCell(v: String, styleId: String? = null): String {
            val sAttr = if (styleId != null) " ss:StyleID=\"$styleId\"" else ""
            return "<Cell$sAttr><Data ss:Type=\"String\">${esc(v)}</Data></Cell>"
        }
        fun numCell(v: Double): String = "<Cell><Data ss:Type=\"Number\">${String.format(Locale.US, "%.2f", v)}</Data></Cell>"

        appendLine("<?xml version=\"1.0\"?>")
        appendLine("<?mso-application progid=\"Excel.Sheet\"?>")
        appendLine("<Workbook xmlns=\"urn:schemas-microsoft-com:office:spreadsheet\" xmlns:ss=\"urn:schemas-microsoft-com:office:spreadsheet\">")
        appendLine("  <Styles><Style ss:ID=\"hdr\"><Font ss:Bold=\"1\" ss:Color=\"#FFFFFF\"/><Interior ss:Color=\"#0F295C\" ss:Pattern=\"Solid\"/></Style></Styles>")
        appendLine("  <Worksheet ss:Name=\"Bookings\">")
        appendLine("    <Table>")
        append("      <Row>")
        listOf("Booking ID", "Date", "Time", "Driver", "Email", "App", "Status", "Fare (INR)", "Pickup", "Drop", "Pickup Km", "Trip Km")
            .forEach { append(strCell(it, "hdr")) }
        appendLine("</Row>")
        rows.forEach { r ->
            append("      <Row>")
            append(strCell(r.id))
            append(strCell(if (r.bookedAt > 0L) AdminFormat.date(r.bookedAt) else ""))
            append(strCell(if (r.bookedAt > 0L) AdminFormat.time(r.bookedAt) else ""))
            append(strCell(resolver(r.driverEmail)))
            append(strCell(r.driverEmail))
            append(strCell(AdminAnalytics.canonicalApp(r.app)))
            append(strCell(AdminBookingsHelper.resolveStatus(r).label))
            append(numCell(r.fare))
            append(strCell(r.pickupAddr))
            append(strCell(r.dropAddr))
            if (r.pickupKm >= 0.0) append(numCell(r.pickupKm)) else append(strCell(""))
            if (r.tripKm >= 0.0) append(numCell(r.tripKm)) else append(strCell(""))
            appendLine("</Row>")
        }
        appendLine("    </Table>")
        appendLine("  </Worksheet>")
        appendLine("</Workbook>")
    }
}

enum class BookingSort(val label: String) {
    LATEST("Latest Booking"),
    HIGHEST_FARE("Highest Fare")
}

enum class BookingDateFilter(val label: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    WEEK("7 days"),
    MONTH("This month"),
    CUSTOM("Custom Date"),
    ALL("All time")
}

enum class BookingStatus(val label: String) {
    CONFIRMED("Confirmed"),
    COMPLETED("Completed"),
    PENDING("Pending"),
    CANCELLED("Cancelled")
}

data class BookingFilterCriteria(
    val dateFilter: BookingDateFilter = BookingDateFilter.TODAY,
    val customDayStartMs: Long = 0L,
    val appFilter: String = "",
    val sort: BookingSort = BookingSort.LATEST,
    val query: String = ""
)

data class BookingMetrics(
    val totalBookings: Int,
    val totalEarnings: Double,
    val completedCount: Int,
    val cancelledCount: Int
)

object AdminBookingsHelper {
    val SUPPORTED_PLATFORMS = listOf("Ola", "Uber", "Rapido", "BharatTaxi")
    val VISIBLE_7D_DATE_FILTERS = listOf(
        BookingDateFilter.TODAY,
        BookingDateFilter.YESTERDAY,
        BookingDateFilter.WEEK,
        BookingDateFilter.CUSTOM
    )

    fun resolveStatus(booking: Booking): BookingStatus = when {
        booking.bookedAt <= 0L -> BookingStatus.PENDING
        booking.fare < 0.0 -> BookingStatus.CANCELLED
        else -> BookingStatus.CONFIRMED
    }

    fun shortBookingId(id: String): String {
        val clean = id.trim()
        return if (clean.length <= 8) clean.uppercase(Locale.US)
        else "#${clean.take(6).uppercase(Locale.US)}"
    }

    fun matchesDateFilter(bookedAt: Long, dateFilter: BookingDateFilter, customDayStartMs: Long, nowMs: Long): Boolean {
        val today = AdminTime.dayStart(nowMs)
        val tomorrow = AdminTime.addDays(today, 1)
        return when (dateFilter) {
            BookingDateFilter.TODAY -> bookedAt in today until tomorrow
            BookingDateFilter.YESTERDAY -> bookedAt in AdminTime.addDays(today, -1) until today
            BookingDateFilter.WEEK -> bookedAt in AdminTime.addDays(today, -6) until tomorrow
            BookingDateFilter.MONTH -> bookedAt in AdminTime.monthStart(nowMs) until tomorrow
            BookingDateFilter.CUSTOM -> {
                if (customDayStartMs <= 0L) true
                else {
                    val start = AdminTime.dayStart(customDayStartMs)
                    val end = AdminTime.addDays(start, 1)
                    bookedAt in start until end
                }
            }
            BookingDateFilter.ALL -> true
        }
    }

    fun filterAndSort(
        bookings: List<Booking>,
        criteria: BookingFilterCriteria,
        resolver: (String) -> String,
        nowMs: Long
    ): List<Booking> {
        val q = criteria.query.trim()
        val appWanted = criteria.appFilter.trim()
        val filtered = bookings.filter { b ->
            matchesDateFilter(b.bookedAt, criteria.dateFilter, criteria.customDayStartMs, nowMs)
        }.filter { b ->
            appWanted.isEmpty() || AdminAnalytics.canonicalApp(b.app).equals(appWanted, ignoreCase = true)
        }.filter { b ->
            q.isEmpty() ||
                resolver(b.driverEmail).contains(q, ignoreCase = true) ||
                b.driverEmail.contains(q, ignoreCase = true) ||
                b.id.contains(q, ignoreCase = true) ||
                shortBookingId(b.id).contains(q, ignoreCase = true) ||
                AdminAnalytics.canonicalApp(b.app).contains(q, ignoreCase = true) ||
                b.app.contains(q, ignoreCase = true) ||
                b.pickupAddr.contains(q, ignoreCase = true) ||
                b.dropAddr.contains(q, ignoreCase = true)
        }
        return when (criteria.sort) {
            BookingSort.LATEST -> filtered.sortedByDescending { it.bookedAt }
            BookingSort.HIGHEST_FARE -> filtered.sortedWith(
                compareByDescending<Booking> { AdminAnalytics.fare(it) }.thenByDescending { it.bookedAt }
            )
        }
    }

    fun computeMetrics(rows: List<Booking>): BookingMetrics {
        var earnings = 0.0
        var completed = 0
        var cancelled = 0
        rows.forEach { b ->
            when (resolveStatus(b)) {
                BookingStatus.CONFIRMED, BookingStatus.COMPLETED -> {
                    completed++
                    earnings += AdminAnalytics.fare(b)
                }
                BookingStatus.CANCELLED -> cancelled++
                BookingStatus.PENDING -> earnings += AdminAnalytics.fare(b)
            }
        }
        return BookingMetrics(
            totalBookings = rows.size,
            totalEarnings = earnings,
            completedCount = completed,
            cancelledCount = cancelled
        )
    }
}
