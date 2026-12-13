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

    fun appMix(bookings: List<Booking>): List<AppSlice> = bookings
        .groupBy { canonicalApp(it.app) }
        .map { (app, rows) -> AppSlice(app, rows.size, rows.sumOf { fare(it) }) }
        .sortedByDescending { it.rides }

    fun build(users: List<RegisteredUser>, bookings: List<Booking>, now: Long): DashboardSnapshot {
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

    fun bookingsCsv(rows: List<Booking>, resolver: (String) -> String): String = buildString {
        appendLine(AdminFormat.csv("Date", "Time", "Driver", "Email", "App", "Fare", "Pickup", "Drop", "Pickup Km", "Trip Km"))
        rows.forEach { r ->
            appendLine(
                AdminFormat.csv(
                    if (r.bookedAt > 0L) AdminFormat.date(r.bookedAt) else "",
                    if (r.bookedAt > 0L) AdminFormat.time(r.bookedAt) else "",
                    resolver(r.driverEmail), r.driverEmail, r.app,
                    String.format(Locale.US, "%.2f", r.fare),
                    r.pickupAddr,
                    r.dropAddr,
                    if (r.pickupKm >= 0.0) String.format(Locale.US, "%.1f", r.pickupKm) else "",
                    if (r.tripKm >= 0.0) String.format(Locale.US, "%.1f", r.tripKm) else ""
                )
            )
        }
    }
}
