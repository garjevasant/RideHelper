package com.vasant.cab

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Patterns
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vasant.cab.databinding.ActivitySuperadminBinding
import com.vasant.cab.databinding.SheetAdminUserFormBinding
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Filters shown as chips on the Drivers tab. */
internal enum class UserFilter(val label: String) {
    ALL("All"), ACTIVE("Active Pro"), EXPIRING("Expiring"),
    EXPIRED("Expired"), PENDING("No plan"), BLOCKED("Blocked");

    fun matches(state: UserState): Boolean = when (this) {
        ALL -> true
        ACTIVE -> state == UserState.PRO || state == UserState.EXPIRING
        EXPIRING -> state == UserState.EXPIRING
        EXPIRED -> state == UserState.EXPIRED
        PENDING -> state == UserState.PENDING
        BLOCKED -> state == UserState.BLOCKED
    }
}

internal enum class UserSort(val label: String) {
    NEWEST("Newest first"), NAME("Name A–Z"), EXPIRY("Expiring first")
}

class SuperAdminActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    // ── View + threading ────────────────────────────────────
    private lateinit var b: ActivitySuperadminBinding
    private val io = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingLoads = 0

    // ── Data ────────────────────────────────────────────────
    private var users: List<RegisteredUser> = emptyList()
    private var bookings: List<Booking> = emptyList()
    private var bookingsError: String? = null
    private var snapshot: DashboardSnapshot? = null
    private var usersLoadedAt = 0L
    private var bookingsLoadedAt = 0L

    // ── UI state ────────────────────────────────────────────
    private var selectedTab = R.id.admin_nav_dashboard
    private var changingTab = false
    private var userFilter = UserFilter.ALL
    private var userSort = UserSort.NEWEST
    private var bookingPeriod = Period.TODAY
    private var revenuePeriod = Period.TODAY
    private var archiveExpanded = false

    // ── Adapters ────────────────────────────────────────────
    private lateinit var userAdapter: AdminUserAdapter
    private lateinit var bookingAdapter: AdminBookingAdapter
    private lateinit var rankAdapter: AdminRowAdapter

    private val autoRefresh = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshUsers()
            refreshBookings()
            mainHandler.postDelayed(this, AUTO_REFRESH_MS)
        }
    }

    // ════════════════════════════════════════════════════════
    //  Lifecycle
    // ════════════════════════════════════════════════════════
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AuthSession.isLoggedIn(this) || !AuthSession.isSuperAdmin(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        window.navigationBarColor = color(R.color.adm_surface)
        window.statusBarColor = color(R.color.adm_bg)
        b = ActivitySuperadminBinding.inflate(layoutInflater)
        setContentView(b.root)

        selectedTab = savedInstanceState?.getInt(KEY_TAB) ?: R.id.admin_nav_dashboard
        b.adminWelcome.text = "Welcome Admin"
        b.adminAppVersionText.text = appVersionLabel()
        b.adminUpdateStatusPill.text = appVersionLabel()

        setupLists()
        bindActions()
        renderBookingChips()
        renderRevenueChips()
        renderTemplateChips()
        showTab(selectedTab)
        refreshAll()
        loadAnnouncement()
        checkAdminAppUpdate(autoPrompt = true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedTab != R.id.admin_nav_dashboard) showTab(R.id.admin_nav_dashboard) else finish()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, selectedTab)
    }

    override fun onResume() {
        super.onResume()
        if (!::b.isInitialized) return
        val age = System.currentTimeMillis() - maxOf(usersLoadedAt, bookingsLoadedAt)
        if (age > STALE_MS) refreshAll()
        mainHandler.removeCallbacks(autoRefresh)
        mainHandler.postDelayed(autoRefresh, AUTO_REFRESH_MS)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(autoRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoRefresh)
        io.shutdown()
        super.onDestroy()
    }

    // ════════════════════════════════════════════════════════
    //  Setup
    // ════════════════════════════════════════════════════════
    private fun setupLists() {
        userAdapter = AdminUserAdapter(
            onCall = { dial(it) },
            onWhatsApp = { openWhatsApp(it) },
            onManage = { showManageSheet(it) },
            onSendUpdate = { confirmSendMandatoryUpdate(it) }
        )
        b.adminUsersList.layoutManager = LinearLayoutManager(this)
        b.adminUsersList.adapter = userAdapter

        bookingAdapter = AdminBookingAdapter()
        b.adminBookingsList.layoutManager = LinearLayoutManager(this)
        b.adminBookingsList.adapter = bookingAdapter

        rankAdapter = AdminRowAdapter()
        b.adminDriverRevenueList.layoutManager = LinearLayoutManager(this)
        b.adminDriverRevenueList.adapter = rankAdapter
    }

    private fun bindActions() {
        b.adminBottomNav.setTabs(
            listOf(
                PremiumBottomNavBar.NavTabSpec(R.id.admin_nav_dashboard, R.drawable.ic_adm_dashboard, "Home"),
                PremiumBottomNavBar.NavTabSpec(R.id.admin_nav_users, R.drawable.ic_adm_users, "Drivers"),
                PremiumBottomNavBar.NavTabSpec(R.id.admin_nav_bookings, R.drawable.ic_adm_bookings, "Bookings"),
                PremiumBottomNavBar.NavTabSpec(R.id.admin_nav_revenue, R.drawable.ic_adm_revenue, "Revenue"),
                PremiumBottomNavBar.NavTabSpec(R.id.admin_nav_messages, R.drawable.ic_adm_messages, "Alerts")
            ),
            selectedTab
        )
        b.adminBottomNav.setOnItemSelectedListener { id ->
            if (!changingTab) showTab(id)
            true
        }
        b.adminRefreshAll.setOnClickListener {
            b.adminRefreshAll.animate().rotationBy(360f).setDuration(550L).start()
            refreshAll(userTriggered = true)
        }
        b.adminGoUsers.setOnClickListener { showTab(R.id.admin_nav_users) }
        b.adminGoBookings.setOnClickListener { showTab(R.id.admin_nav_bookings) }
        b.adminGoRevenue.setOnClickListener { showTab(R.id.admin_nav_revenue) }
        b.adminGoMessages.setOnClickListener { showTab(R.id.admin_nav_messages) }
        b.adminLogout.setOnClickListener {
            LogoutDialog.show(this, AuthSession.email(this)) {
                AuthSession.clear(this)
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
        }

        // Dashboard
        b.adminWeekChart.onBarSelected = { index, _ ->
            snapshot?.last7Days?.getOrNull(index)?.let { day ->
                b.adminWeekSummary.text = "${AdminFormat.date(day.dayStart)} · " +
                    "${AdminFormat.money(day.total)} · ${AdminFormat.plural(day.rides, "ride")}"
            }
        }
        b.adminCheckUpdateButton.setOnClickListener { checkAdminAppUpdate(autoPrompt = false) }

        // Drivers
        b.adminAddUser.setOnClickListener { showUserForm(null) }
        b.adminUserSearch.addTextChangedListener(afterChange { renderUsers() })
        b.adminUserSort.setOnClickListener { pickUserSort() }
        b.adminExportUsers.setOnClickListener {
            shareText("Drivers", AdminExport.usersCsv(users, System.currentTimeMillis()))
        }

        // Bookings
        b.adminBookingSearch.addTextChangedListener(afterChange { renderBookings() })
        b.adminExportBookings.setOnClickListener { exportVisibleBookings() }

        // Revenue
        b.adminRevenueArchiveToggle.setOnClickListener {
            archiveExpanded = !archiveExpanded
            renderRevenue()
        }

        // Alerts
        b.adminMessageInput.filters = arrayOf(InputFilter.LengthFilter(MESSAGE_LIMIT))
        b.adminMessageInput.addTextChangedListener(afterChange {
            b.adminMessageCounter.text = "${b.adminMessageInput.text?.length ?: 0}/$MESSAGE_LIMIT"
        })
        b.adminSendMessage.setOnClickListener { saveMessage(true) }
        b.adminRemovePublishedMessage.setOnClickListener { saveMessage(false) }
    }

    private fun afterChange(block: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = block()
    }

    // ════════════════════════════════════════════════════════
    //  Tabs
    // ════════════════════════════════════════════════════════
    private fun showTab(id: Int) {
        selectedTab = id
        val panels: List<Pair<Int, View>> = listOf(
            R.id.admin_nav_dashboard to b.adminDashboardPanel,
            R.id.admin_nav_users to b.adminUsersPanel,
            R.id.admin_nav_bookings to b.adminBookingsPanel,
            R.id.admin_nav_revenue to b.adminRevenuePanel,
            R.id.admin_nav_messages to b.adminMessagesPanel
        )
        panels.forEach { (tabId, view) -> view.visibility = if (tabId == id) View.VISIBLE else View.GONE }
        if (b.adminBottomNav.selectedItemId != id) {
            changingTab = true
            b.adminBottomNav.selectedItemId = id
            changingTab = false
        }
        val now = System.currentTimeMillis()
        if (now - usersLoadedAt > STALE_MS) refreshUsers()
        if (now - bookingsLoadedAt > STALE_MS) refreshBookings()
        if (id == R.id.admin_nav_messages) loadAnnouncement()
        if (id == R.id.admin_nav_revenue && b.adminDriverPodiumContainer.visibility == View.VISIBLE) {
            b.adminPodiumFireworks.startAmbientLoop()
        } else {
            b.adminPodiumFireworks.stopAmbientLoop()
        }
    }

    // ════════════════════════════════════════════════════════
    //  Networking helpers
    // ════════════════════════════════════════════════════════
    private fun runUi(block: () -> Unit) = runOnUiThread {
        if (!isFinishing && !isDestroyed) block()
    }

    private fun beginLoad() {
        pendingLoads++
        b.adminLoading.visibility = View.VISIBLE
    }

    private fun endLoad() {
        pendingLoads = (pendingLoads - 1).coerceAtLeast(0)
        if (pendingLoads == 0) b.adminLoading.visibility = View.INVISIBLE
    }

    /** Gets a fresh Firebase token, then runs [work] on the IO pool. */
    private fun authed(onError: (() -> Unit)? = null, work: (String) -> Unit) {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                runUi { onError?.invoke(); toast("Admin session expired. Sign in again.") }
            } else if (!io.isShutdown) {
                io.execute { work(token) }
            }
        }
    }

    /** Runs a write call that returns an error string (or null on success), then reloads drivers. */
    private fun mutate(success: String, call: (String) -> String?) {
        beginLoad()
        authed(onError = { endLoad() }) { token ->
            val error = call(token)
            runUi {
                endLoad()
                toast(error ?: success)
                refreshUsers()
            }
        }
    }

    private fun refreshAll(userTriggered: Boolean = false) {
        refreshUsers()
        refreshBookings(userTriggered)
    }

    private fun refreshUsers() {
        beginLoad()
        authed(onError = { endLoad() }) { token ->
            val result = FirebaseUserRepo.listUsers(token, AuthSession.email(this))
            runUi {
                endLoad()
                result.onSuccess { list ->
                    users = list.filterNot { AuthValidator.isSuperAdmin(it.email) }
                    usersLoadedAt = System.currentTimeMillis()
                    renderUserFilterChips()
                    renderEverything()
                }.onFailure { toast("Could not load users: ${it.message}") }
            }
        }
    }

    private fun cleanBookings(list: List<Booking>): List<Booking> {
        val valid = list.filter { it.fare > 0.0 && it.fare < 10_000.0 }
            .sortedBy { it.bookedAt }
        val deduped = ArrayList<Booking>(valid.size)
        val lastSeenByKey = HashMap<String, Long>()
        for (b in valid) {
            val key = "${b.driverEmail.lowercase()}|${AdminAnalytics.canonicalApp(b.app)}|${b.fare.toInt()}"
            val prevAt = lastSeenByKey[key]
            if (prevAt != null && b.bookedAt > 0L && (b.bookedAt - prevAt) < 360_000L) {
                continue
            }
            if (b.bookedAt > 0L) lastSeenByKey[key] = b.bookedAt
            deduped.add(b)
        }
        return deduped.sortedByDescending { it.bookedAt }
    }

    private fun refreshBookings(userTriggered: Boolean = false) {
        beginLoad()
        authed(onError = { endLoad() }) { token ->
            val result = FirebaseUserRepo.listBookings(token, AuthSession.email(this))
            runUi {
                endLoad()
                result.onSuccess { list ->
                    bookings = cleanBookings(list)
                    bookingsError = null
                    bookingsLoadedAt = System.currentTimeMillis()
                    if (userTriggered) {
                        val today = AdminTime.dayStart(System.currentTimeMillis())
                        val todayCount = bookings.count { it.bookedAt > 0L && AdminTime.dayStart(it.bookedAt) == today }
                        toast("Refreshed: $todayCount today · ${bookings.size} total bookings")
                    }
                }.onFailure {
                    bookings = emptyList()
                    bookingsError = it.message ?: "Network error"
                    if (userTriggered) toast("Refresh failed: $bookingsError")
                }
                renderEverything()
            }
        }
    }

    private fun renderEverything() {
        renderUsers()
        renderBookings()
        renderRevenue()
        renderDashboard()
        b.adminSyncText.text = "Updated ${AdminFormat.time(System.currentTimeMillis())} · " +
            "${AdminFormat.plural(users.size, "driver")} · ${AdminFormat.plural(bookings.size, "booking")}"
    }

    // ════════════════════════════════════════════════════════
    //  Dashboard
    // ════════════════════════════════════════════════════════
    private fun renderDashboard() {
        val now = System.currentTimeMillis()
        val s = AdminAnalytics.build(users, bookings, now)
        snapshot = s

        // Hero
        b.adminHeroIncome.text = AdminFormat.money(s.todayRevenue)
        val (growthLabel, growthColor) = growthChip(s)
        b.adminHeroGrowth.text = growthLabel
        b.adminHeroGrowth.stylePill(growthColor)
        b.adminHeroSummary.text = "${AdminFormat.plural(s.todayRides, "ride")} today · " +
            "Yesterday ${AdminFormat.money(s.yesterdayRevenue)} · Month ${AdminFormat.money(s.monthRevenue)}"

        // KPI cards
        b.adminKpiDrivers.text = s.totalDrivers.toString()
        b.adminKpiDriversSub.text = "+${s.newUsers7d} this week (+${s.userGrowthPct}%)"
        b.adminKpiPro.text = s.proActive.toString()
        b.adminKpiProSub.text = "${s.proConversionPct}% of drivers"
        b.adminKpiBookings.text = s.todayRides.toString()
        b.adminKpiBookingsSub.text = "${s.weekRides} in 7 days"

        // 7-day chart
        b.adminWeekChart.setBars(s.last7Days.mapIndexed { index, day ->
            AdminBarChartView.Bar(AdminFormat.weekday(day.dayStart), day.total, index == s.last7Days.lastIndex)
        })
        val best = s.last7Days.maxByOrNull { it.total }
        b.adminWeekSummary.text = if (best != null && best.total > 0.0) {
            "7-day total ${AdminFormat.money(s.weekRevenue)} · Best day ${AdminFormat.weekday(best.dayStart)} " +
                AdminFormat.money(best.total)
        } else "No confirmed rides in the last 7 days"

        // App mix
        val slices = s.appMix.map { AdminDonutChartView.Slice(it.app, it.rides.toDouble(), AdminPalette.forApp(it.app)) }
        b.adminAppDonut.centerTitle = bookings.size.toString()
        b.adminAppDonut.centerSubtitle = "rides"
        b.adminAppDonut.setSlices(slices)
        renderLegend(s.appMix)

        // Pro conversion
        b.adminProRateLabel.text = "${s.proConversionPct}% of drivers have an active plan (${s.proActive} of ${s.totalDrivers})"
        b.adminProRateBar.setProgressCompat(s.proConversionPct.coerceIn(0, 100), true)
        b.adminProBreakdown.text = "Active ${s.proActive - s.expiring}  ·  Expiring ${s.expiring}  ·  " +
            "Expired ${s.expired}  ·  No plan ${s.pending}  ·  Blocked ${s.blocked}"

        renderTopDrivers(s)
        renderExpiring(s, now)
        renderRecent(s, now)
    }

    private fun growthChip(s: DashboardSnapshot): Pair<String, Int> = when {
        s.yesterdayRevenue > 0.0 && s.incomeGrowthPct >= 0 ->
            "▲ ${s.incomeGrowthPct}% vs yesterday" to color(R.color.adm_green)
        s.yesterdayRevenue > 0.0 ->
            "▼ ${-s.incomeGrowthPct}% vs yesterday" to color(R.color.adm_red)
        s.todayRevenue > 0.0 -> "▲ No rides yesterday" to color(R.color.adm_green)
        else -> "No rides yet today" to Color.WHITE
    }

    private fun renderLegend(mix: List<AppSlice>) {
        b.adminAppLegend.removeAllViews()
        if (mix.isEmpty()) {
            b.adminAppLegend.addView(TextView(this).apply {
                setText("Confirmed rides will be split by app here.")
                setTextColor(color(R.color.adm_text_dim))
                textSize = 13f
            })
            return
        }
        val totalRides = mix.sumOf { it.rides }.coerceAtLeast(1)
        mix.forEach { slice ->
            val pct = slice.rides * 100 / totalRides
            val label = SpannableStringBuilder("● ${slice.app}\n").apply {
                append("${AdminFormat.plural(slice.rides, "ride")} · $pct% · ${AdminFormat.short(slice.total)}")
                setSpan(ForegroundColorSpan(AdminPalette.forApp(slice.app)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            b.adminAppLegend.addView(TextView(this).apply {
                setText(label)
                setTextColor(color(R.color.adm_text))
                textSize = 13f
                setPadding(0, 0, 0, dp(8))
            })
        }
    }

    private fun renderTopDrivers(s: DashboardSnapshot) {
        val medals = listOf("🥇", "🥈", "🥉")
        val top = s.topDrivers.take(5)
        val best = top.firstOrNull()?.total?.coerceAtLeast(1.0) ?: 1.0
        b.adminTopDrivers.fillRows(top.mapIndexed { i, d ->
            AdminRowModel(
                key = d.email, rank = medals.getOrElse(i) { "${i + 1}" }, title = d.name,
                subtitle = AdminFormat.plural(d.rides, "ride"), value = AdminFormat.money(d.total),
                valueColor = color(R.color.adm_green), fraction = (d.total / best * 100).toInt()
            )
        })
        b.adminTopDriversEmpty.visibility = if (top.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderExpiring(s: DashboardSnapshot, now: Long) {
        val rows = s.expiringUsers.take(5).map { u ->
            AdminRowModel(
                key = u.email, rank = "⏳", title = u.username.ifBlank { u.email.substringBefore('@') },
                subtitle = "Expires ${AdminFormat.date(u.renewalAt)} · ${u.daysLeft(now)} days left",
                value = "Renew", valueColor = color(R.color.adm_amber)
            )
        }
        b.adminExpiringList.fillRows(rows) { row ->
            users.firstOrNull { it.email == row.key }?.let { showManageSheet(it) }
        }
        b.adminExpiringEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderRecent(s: DashboardSnapshot, now: Long) {
        val resolver = AdminAnalytics.nameResolver(users)
        val rows = s.recentBookings.mapIndexed { i, r ->
            AdminRowModel(
                key = "$i-${r.bookedAt}", rank = "🚖",
                title = "${AdminFormat.money(r.fare)} · ${AdminAnalytics.canonicalApp(r.app)}",
                subtitle = resolver(r.driverEmail) + if (r.bookedAt > 0L) " · ${AdminFormat.time(r.bookedAt)}" else "",
                value = if (r.bookedAt > 0L) AdminFormat.dayLabel(AdminTime.dayStart(r.bookedAt), now).substringBefore(',') else "—",
                valueColor = color(R.color.adm_text_dim)
            )
        }
        b.adminRecentList.fillRows(rows)
        b.adminRecentEmpty.text = bookingsError?.let { "Could not load bookings: $it" }
            ?: "Synced confirmations will appear here."
        b.adminRecentEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    // ════════════════════════════════════════════════════════
    //  Drivers tab
    // ════════════════════════════════════════════════════════
    private fun renderUserFilterChips() {
        val now = System.currentTimeMillis()
        val counts = users.groupingBy { it.state(now) }.eachCount()
        b.adminUserFilterGroup.removeAllViews()
        UserFilter.values().forEach { filter ->
            val n = if (filter == UserFilter.ALL) users.size
            else counts.filter { (state, _) -> filter.matches(state) }.values.sum()
            b.adminUserFilterGroup.addView(filterChip("${filter.label} · $n", filter == userFilter) {
                userFilter = filter
                renderUserFilterChips()
                renderUsers()
            })
        }
        b.adminUserSort.text = "Sort: ${userSort.label}"
    }

    private fun renderUsers() {
        val now = System.currentTimeMillis()
        val query = b.adminUserSearch.text?.toString().orEmpty().trim()
        val digits = query.filter(Char::isDigit)
        val filtered = users.filter { user ->
            userFilter.matches(user.state(now)) && (query.isBlank() ||
                user.username.contains(query, true) || user.email.contains(query, true) ||
                user.mobile.contains(query, true) || user.vehicleNo.contains(query, true) ||
                (digits.isNotBlank() && user.mobile.filter(Char::isDigit).contains(digits)))
        }
        val sorted = when (userSort) {
            UserSort.NEWEST -> filtered.sortedByDescending { it.registeredAt }
            UserSort.NAME -> filtered.sortedBy { it.username.lowercase() }
            UserSort.EXPIRY -> filtered.sortedWith(
                compareBy<RegisteredUser> { if (it.renewalAt > now) 0 else 1 }
                    .thenBy { if (it.renewalAt > now) it.renewalAt else Long.MAX_VALUE }
            )
        }
        userAdapter.submitList(sorted)
        b.adminUsersSummary.text = "${sorted.size} of ${users.size} drivers"
        b.adminUsersEmpty.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
        b.adminUsersEmpty.text = when {
            users.isEmpty() -> "No drivers yet. Tap Add driver to create the first account."
            query.isNotBlank() -> "No drivers match “$query”. Try a different name or mobile number."
            else -> "No drivers in “${userFilter.label}”."
        }
    }

    private fun pickUserSort() {
        showActionSheet("Sort drivers", null, UserSort.values().map { sort ->
            SheetAction(if (sort == userSort) "✔" else "•", sort.label) {
                userSort = sort
                renderUserFilterChips()
                renderUsers()
            }
        })
    }

    private fun confirmSendMandatoryUpdate(user: RegisteredUser) {
        val latestVer = appVersionLabel().removePrefix("v")
        val currentVer = user.appVersion.trim().ifBlank { "unknown" }
        MaterialAlertDialogBuilder(this)
            .setTitle("Send Mandatory Update")
            .setMessage("Send a mandatory update popup to ${user.username.ifBlank { user.email }} (current: $currentVer) to install v$latestVer?")
            .setPositiveButton("Send Update") { _, _ ->
                b.adminLoading.visibility = View.VISIBLE
                FirebaseUserRepo.freshIdToken { token ->
                    if (token.isNullOrBlank()) {
                        runUi { b.adminLoading.visibility = View.INVISIBLE; toast("Session expired.") }
                        return@freshIdToken
                    }
                    io.execute {
                        val err = FirebaseUserRepo.sendMandatoryUpdate(token, AuthSession.email(this), user.email, latestVer)
                        runUi {
                            b.adminLoading.visibility = View.INVISIBLE
                            if (err == null) {
                                toast("Mandatory update sent to ${user.username.ifBlank { user.email }}")
                                refreshUsers()
                            } else {
                                toast(err)
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageSheet(user: RegisteredUser) {
        val now = System.currentTimeMillis()
        val actions = mutableListOf<SheetAction>()
        actions += SheetAction("✏️", "Edit details") { showUserForm(user) }
        actions += SheetAction("⭐", "Activate a new plan") { pickPlan(user, extend = false) }
        if (user.renewalAt > now) {
            actions += SheetAction("➕", "Extend current plan") { pickPlan(user, extend = true) }
        }
        actions += SheetAction("📅", "Set custom expiry date") {
            chooseDate(user.renewalAt.takeIf { it > 0L } ?: now) { setMembership(user, it) }
        }
        actions += SheetAction("📞", "Call driver") { dial(user) }
        actions += SheetAction("💬", "Message on WhatsApp") { openWhatsApp(user) }
        actions += SheetAction(
            if (user.active) "🚫" else "✅",
            if (user.active) "Block driver" else "Unblock driver"
        ) { setBlocked(user, !user.active) }
        actions += SheetAction("🗑️", "Delete account", danger = true) { confirmDelete(user) }
        showActionSheet(
            user.username.ifBlank { "Driver" },
            "${user.email} · ${user.state(now).label}",
            actions
        )
    }

    private fun pickPlan(user: RegisteredUser, extend: Boolean) {
        showActionSheet(
            if (extend) "Extend plan" else "Activate plan", user.email,
            ProPlans.ALL.map { plan -> SheetAction("💎", "${plan.label} · ₹${plan.priceRs}") { applyPlan(user, plan, extend) } }
        )
    }

    private fun applyPlan(user: RegisteredUser, plan: ProPlan, extend: Boolean) {
        val now = System.currentTimeMillis()
        val start = now
        val base = if (extend && user.renewalAt > now) user.renewalAt else start
        val expiry = ProPlans.expiryFrom(base, plan.days)
        val verb = if (extend) "added to" else "activated for"
        mutate("${plan.label} (₹${plan.priceRs}) $verb ${user.email}") { token ->
            FirebaseUserRepo.setSubscription(token, AuthSession.email(this), user.email, start, expiry)
        }
    }

    private fun setMembership(user: RegisteredUser, chosenExpiry: Long) {
        val start = System.currentTimeMillis()
        val expiry = AdminTime.endOfDay(chosenExpiry)
        mutate("Pro expiry updated for ${user.email}") { token ->
            FirebaseUserRepo.setSubscription(token, AuthSession.email(this), user.email, start, expiry)
        }
    }

    private fun setBlocked(user: RegisteredUser, block: Boolean) {
        MaterialAlertDialogBuilder(this)
            .setTitle(if (block) "Block this driver?" else "Restore driver access?")
            .setMessage(
                "${user.email}\n" + if (block) "They will be signed out on the next access check."
                else "They can sign in again."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (block) "Block" else "Unblock") { _, _ ->
                mutate(if (block) "Driver blocked." else "Driver access restored.") { token ->
                    FirebaseUserRepo.setUserActive(token, AuthSession.email(this), user.email, !block)
                }
            }.show()
    }

    private fun confirmDelete(user: RegisteredUser) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete driver account?")
            .setMessage("${user.email}\nThis removes their account record and Pro renewal data. It cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete permanently") { _, _ ->
                mutate("Driver account deleted.") { token ->
                    FirebaseUserRepo.deleteUser(token, AuthSession.email(this), user.email)
                }
            }.show()
    }

    private fun dial(user: RegisteredUser) {
        val number = user.mobile.filter { it.isDigit() || it == '+' }
        if (number.length < 6) { toast("This driver has no valid mobile number."); return }
        runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))) }
            .onFailure { toast("No dialer app found") }
    }

    private fun openWhatsApp(user: RegisteredUser) {
        var digits = user.mobile.filter(Char::isDigit)
        if (digits.length == 10) digits = "91$digits"
        if (digits.length < 10) { toast("This driver has no valid mobile number."); return }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits"))) }
            .onFailure { toast("WhatsApp is not available") }
    }

    // ── Add / edit form ─────────────────────────────────────
    private fun showUserForm(user: RegisteredUser?) {
        val isNew = user == null
        val dialog = BottomSheetDialog(this)
        val f = SheetAdminUserFormBinding.inflate(layoutInflater)
        dialog.setContentView(f.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }

        var planDays = 30
        var start = System.currentTimeMillis()
        var expiry = ProPlans.expiryFrom(start, planDays)

        fun refreshDates() {
            f.formStartButton.text = "Starts ${AdminFormat.date(start)}, ${AdminFormat.time(start)}"
            f.formExpiryButton.text = "Expires ${AdminFormat.date(expiry)}, ${AdminFormat.time(expiry)} (${AdminTime.daysBetween(start, expiry)}d)"
        }

        fun renderPlans() {
            f.formPlanGroup.removeAllViews()
            ProPlans.ALL.forEach { plan ->
                f.formPlanGroup.addView(filterChip("${plan.days}d · ₹${plan.priceRs}", plan.days == planDays) {
                    planDays = plan.days
                    expiry = ProPlans.expiryFrom(start, plan.days)
                    renderPlans()
                    refreshDates()
                })
            }
        }

        f.formTitle.text = if (isNew) "Add driver" else "Edit driver"
        f.formSubtitle.text = if (isNew) "Creates the account and starts a Pro plan right away."
        else "Update contact details or reset the device lock."
        f.formSave.text = if (isNew) "Create driver" else "Save changes"
        f.formNewUserGroup.visibility = if (isNew) View.VISIBLE else View.GONE
        if (user != null) {
            f.formNameInput.setText(user.username)
            f.formEmailInput.setText(user.email)
            f.formEmailInput.isEnabled = false
            f.formMobileInput.setText(user.mobile)
        }
        renderPlans()
        refreshDates()

        f.formStartButton.setOnClickListener {
            chooseDate(start) {
                start = it
                expiry = ProPlans.expiryFrom(start, planDays)
                refreshDates()
            }
        }
        f.formExpiryButton.setOnClickListener {
            chooseDate(expiry) { expiry = AdminTime.endOfDay(it); refreshDates() }
        }
        f.formCancel.setOnClickListener { dialog.dismiss() }

        f.formSave.setOnClickListener {
            val name = f.formNameInput.text?.toString().orEmpty().trim()
            val email = f.formEmailInput.text?.toString().orEmpty().trim()
            val mobile = f.formMobileInput.text?.toString().orEmpty().trim()

            var valid = true
            f.formNameLayout.error = if (name.length < 2) { valid = false; "Enter the driver's name" } else null
            f.formEmailLayout.error =
                if (isNew && !Patterns.EMAIL_ADDRESS.matcher(email).matches()) { valid = false; "Enter a valid email address" }
                else null
            f.formMobileLayout.error =
                if (mobile.filter(Char::isDigit).length < 10) { valid = false; "Enter a 10-digit mobile number" } else null
            if (!valid) return@setOnClickListener

            val resetLock = f.formResetDevice.isChecked
            val planStart = start
            val planExpiry = expiry
            val planLabelDays = planDays
            f.formSave.isEnabled = false
            f.formStatus.visibility = View.VISIBLE
            f.formStatus.text = if (isNew) "Creating driver account…" else "Saving driver details…"

            authed(onError = { f.formSave.isEnabled = true; f.formStatus.text = "Admin session expired. Sign in again." }) { token ->
                val result = FirebaseUserRepo.upsertUserBySuperAdmin(
                    token, AuthSession.email(this), email, name, mobile, resetLock
                )
                val created = result.getOrNull()
                val membershipError = if (created != null && isNew) FirebaseUserRepo.setSubscription(
                    token, AuthSession.email(this), created.email, planStart, planExpiry
                ) else null
                runUi {
                    f.formSave.isEnabled = true
                    result.onSuccess {
                        if (membershipError != null) {
                            f.formStatus.text = "Account saved, but Pro activation failed: $membershipError"
                            refreshUsers()
                        } else {
                            toast(if (isNew) "Driver created with a $planLabelDays-day Pro plan." else "Driver profile updated.")
                            dialog.dismiss()
                            refreshUsers()
                        }
                    }.onFailure { f.formStatus.text = it.message ?: "Save failed. Try again." }
                }
            }
        }
        dialog.show()
    }

    private fun chooseDate(initial: Long, chosen: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = initial }
        DatePickerDialog(this, { _, year, month, day ->
            chosen(Calendar.getInstance().apply {
                set(year, month, day, 0, 0, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    // ════════════════════════════════════════════════════════
    //  Bookings tab
    // ════════════════════════════════════════════════════════
    private fun renderBookingChips() {
        b.adminBookingPeriodGroup.removeAllViews()
        Period.values().forEach { period ->
            b.adminBookingPeriodGroup.addView(filterChip(period.label, period == bookingPeriod) {
                bookingPeriod = period
                renderBookingChips()
                renderBookings()
            })
        }
    }

    private fun visibleBookings(now: Long): List<Booking> {
        val query = b.adminBookingSearch.text?.toString().orEmpty().trim()
        val resolver = AdminAnalytics.nameResolver(users)
        return bookings.filter { bookingPeriod.contains(it.bookedAt, now) }
            .filter {
                query.isBlank() || resolver(it.driverEmail).contains(query, true) ||
                    it.driverEmail.contains(query, true) || it.app.contains(query, true)
            }
    }

    private fun renderBookings() {
        val now = System.currentTimeMillis()
        val resolver = AdminAnalytics.nameResolver(users)
        val rows = visibleBookings(now)
        val total = rows.sumOf { AdminAnalytics.fare(it) }

        val list = mutableListOf<BookingRow>()
        rows.groupBy { if (it.bookedAt > 0L) AdminTime.dayStart(it.bookedAt) else null }
            .entries.sortedByDescending { it.key ?: Long.MIN_VALUE }
            .forEach { (day, items) ->
                list += BookingRow.Header(
                    day?.let { AdminFormat.dayLabel(it, now) } ?: "Date unavailable",
                    items.size, items.sumOf { AdminAnalytics.fare(it) }
                )
                items.sortedByDescending { it.bookedAt }.forEach { list += BookingRow.Item(it, resolver(it.driverEmail)) }
            }
        bookingAdapter.submitList(list)

        b.adminBookingsSummary.text = "${AdminFormat.plural(rows.size, "booking")} · ${AdminFormat.money(total)}"
        b.adminBookingsEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        b.adminBookingsEmpty.text = bookingsError?.let { "Could not load bookings: $it" } ?: when {
            bookings.isEmpty() -> "No confirmed bookings synced yet."
            else -> "No confirmed bookings for ${bookingPeriod.label.lowercase()}. Try a longer period."
        }
    }

    private fun exportVisibleBookings() {
        val rows = visibleBookings(System.currentTimeMillis())
        if (rows.isEmpty()) { toast("Nothing to export for this filter."); return }
        shareText("Bookings", AdminExport.bookingsCsv(rows, AdminAnalytics.nameResolver(users)))
    }

    // ════════════════════════════════════════════════════════
    //  Revenue tab
    // ════════════════════════════════════════════════════════
    private fun renderRevenueChips() {
        b.adminRevenuePeriodGroup.removeAllViews()
        Period.values().forEach { period ->
            b.adminRevenuePeriodGroup.addView(filterChip(period.label, period == revenuePeriod) {
                revenuePeriod = period
                renderRevenueChips()
                renderRevenue()
            })
        }
    }

    private fun renderRevenue() {
        val now = System.currentTimeMillis()
        val resolver = AdminAnalytics.nameResolver(users)

        val (today, todayRides) = AdminAnalytics.sum(bookings, Period.TODAY, now)
        val (yesterday, yesterdayRides) = AdminAnalytics.sum(bookings, Period.YESTERDAY, now)
        val (week, weekRides) = AdminAnalytics.sum(bookings, Period.WEEK, now)
        val (month, monthRides) = AdminAnalytics.sum(bookings, Period.MONTH, now)
        b.adminRevToday.text = AdminFormat.money(today)
        b.adminRevTodaySub.text = AdminFormat.plural(todayRides, "ride")
        b.adminRevYesterday.text = AdminFormat.money(yesterday)
        b.adminRevYesterdaySub.text = AdminFormat.plural(yesterdayRides, "ride")
        b.adminRevWeek.text = AdminFormat.money(week)
        b.adminRevWeekSub.text = "${AdminFormat.plural(weekRides, "ride")} · avg ${AdminFormat.short(if (weekRides > 0) week / weekRides else 0.0)}"
        b.adminRevMonth.text = AdminFormat.money(month)
        b.adminRevMonthSub.text = AdminFormat.plural(monthRides, "ride")

        // Ranking for the chosen period: Game-style Top 1-3 Podium + #4..50 rows
        val totals = AdminAnalytics.driverTotals(bookings, revenuePeriod, now, resolver)
        val best = totals.firstOrNull()?.total?.coerceAtLeast(1.0) ?: 1.0
        fun initialsOf(name: String): String {
            val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return when {
                parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase()
                parts.size == 1 -> parts[0].take(2).uppercase()
                else -> "DR"
            }
        }
        fun bindPodiumSlot(
            card: View,
            avatar: TextView,
            photo: android.widget.ImageView,
            nameView: TextView,
            ridesView: TextView,
            totalView: TextView,
            driver: DriverTotal?
        ) {
            if (driver == null) {
                card.visibility = View.INVISIBLE
            } else {
                card.visibility = View.VISIBLE
                avatar.text = initialsOf(driver.name)
                val photoUrl = users.firstOrNull {
                    AuthValidator.normalizeEmail(it.email) == AuthValidator.normalizeEmail(driver.email)
                }?.photoUrl.orEmpty()
                AdminAvatarLoader.load(photoUrl, photo)
                nameView.text = driver.name
                ridesView.text = AdminFormat.plural(driver.rides, "ride")
                totalView.text = AdminFormat.money(driver.total)
            }
        }
        if (totals.isEmpty()) {
            b.adminDriverPodiumContainer.visibility = View.GONE
            b.adminPodiumFireworks.stopAmbientLoop()
        } else {
            b.adminDriverPodiumContainer.visibility = View.VISIBLE
            bindPodiumSlot(b.adminPodium1Card, b.adminPodium1Avatar, b.adminPodium1Photo, b.adminPodium1Name, b.adminPodium1Rides, b.adminPodium1Total, totals.getOrNull(0))
            bindPodiumSlot(b.adminPodium2Card, b.adminPodium2Avatar, b.adminPodium2Photo, b.adminPodium2Name, b.adminPodium2Rides, b.adminPodium2Total, totals.getOrNull(1))
            bindPodiumSlot(b.adminPodium3Card, b.adminPodium3Avatar, b.adminPodium3Photo, b.adminPodium3Name, b.adminPodium3Rides, b.adminPodium3Total, totals.getOrNull(2))
            if (selectedTab == R.id.admin_nav_revenue) {
                b.adminPodiumFireworks.startAmbientLoop()
            }
        }
        val remaining = totals.drop(3).take(47)
        rankAdapter.submitList(remaining.mapIndexed { i, d ->
            AdminRowModel(
                key = d.email, rank = "#${i + 4}", title = d.name,
                subtitle = AdminFormat.plural(d.rides, "ride"), value = AdminFormat.money(d.total),
                valueColor = color(R.color.adm_green), fraction = (d.total / best * 100).toInt()
            )
        })
        val periodTotal = totals.sumOf { it.total }
        val periodRides = totals.sumOf { it.rides }
        b.adminRevenueRankSummary.text = "${revenuePeriod.label}: ${AdminFormat.money(periodTotal)} · " +
            "${AdminFormat.plural(periodRides, "ride")} · ${AdminFormat.plural(totals.size, "driver")}"
        b.adminDriverRevenueList.visibility = if (remaining.isEmpty()) View.GONE else View.VISIBLE
        b.adminRevenueEmpty.visibility = if (totals.isEmpty()) View.VISIBLE else View.GONE
        b.adminRevenueEmpty.text = bookingsError?.let { "Could not load revenue: $it" }
            ?: "No confirmed rides for ${revenuePeriod.label.lowercase()}."

        renderArchive(now)
    }

    private fun renderArchive(now: Long) {
        val todayStart = AdminTime.dayStart(now)
        val pastDays = bookings.filter { it.bookedAt > 0L && AdminTime.dayStart(it.bookedAt) < todayStart }
            .groupBy { AdminTime.dayStart(it.bookedAt) }
            .entries.sortedByDescending { it.key }
            .take(60)
        val topDay = pastDays.maxOfOrNull { (_, rows) -> rows.sumOf { AdminAnalytics.fare(it) } }?.coerceAtLeast(1.0) ?: 1.0

        b.adminRevenueArchiveList.fillRows(pastDays.map { (day, rows) ->
            val total = rows.sumOf { AdminAnalytics.fare(it) }
            val drivers = rows.map { AuthValidator.normalizeEmail(it.driverEmail) }.distinct().size
            AdminRowModel(
                key = day.toString(), rank = "📅", title = AdminFormat.date(day),
                subtitle = "${AdminFormat.plural(rows.size, "ride")} · ${AdminFormat.plural(drivers, "driver")}",
                value = AdminFormat.money(total), valueColor = color(R.color.adm_blue),
                fraction = (total / topDay * 100).toInt()
            )
        })
        b.adminRevenueArchiveToggle.isEnabled = pastDays.isNotEmpty()
        b.adminRevenueArchiveToggle.text = if (archiveExpanded) "Hide daily archive · ${pastDays.size} days"
        else "Daily income archive · ${pastDays.size} days"
        b.adminRevenueArchiveList.visibility =
            if (archiveExpanded && pastDays.isNotEmpty()) View.VISIBLE else View.GONE
    }

    // ════════════════════════════════════════════════════════
    //  Alerts tab
    // ════════════════════════════════════════════════════════
    private fun renderTemplateChips() {
        val templates = listOf(
            "Maintenance tonight" to "We will be doing short maintenance tonight. The app may be slow for a few minutes.",
            "Update available" to "A new version of the app is available. Please update for the best experience.",
            "Renew Pro" to "Your Pro plan is close to expiring. Contact the admin to renew and keep receiving ride alerts.",
            "Festival wishes" to "Wishing you and your family a happy and safe festival. Drive safe!"
        )
        b.adminMessageTemplates.removeAllViews()
        templates.forEach { (label, body) ->
            b.adminMessageTemplates.addView(filterChip(label, false) {
                b.adminMessageInput.setText(body)
                b.adminMessageInput.setSelection(body.length)
            })
        }
        b.adminMessageTemplates.addView(filterChip("⚡ Speed Tuning", false) {
            showSpeedTuningDialog()
        })
    }

    private fun showSpeedTuningDialog() {
        val current = RemoteSpeedConfig.loadAndApply(this)
        val scroll = android.widget.ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        scroll.addView(root)

        fun rowField(label: String, value: String): EditText {
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.parseColor("#CBD5E1"))
            }
            val et = EditText(this).apply {
                setText(value)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setTextColor(Color.WHITE)
                textSize = 14f
            }
            root.addView(tv)
            root.addView(et)
            return et
        }

        val etUberHold = rowField("Uber Hold (ms) [default 25]", current.uberHoldMs.toString())
        val etUberGap = rowField("Uber Retry Gap (ms) [default 40]", current.uberGapMs.toString())
        val etUberMax = rowField("Uber Max Taps [default 20]", current.uberMaxTaps.toString())
        val etUberB1 = rowField("Uber Slide Backup 1 (ms) [default 18]", current.uberBackup1Ms.toString())

        val etOlaHold = rowField("Ola Hold (ms) [default 35]", current.olaHoldMs.toString())
        val etOlaGap = rowField("Ola Retry Gap (ms) [default 200]", current.olaGapMs.toString())
        val etOlaMax = rowField("Ola Max Taps [default 6]", current.olaMaxTaps.toString())

        val etRapHold = rowField("Rapido Hold (ms) [default 22]", current.rapidoHoldMs.toString())
        val etRapGap = rowField("Rapido Retry Gap (ms) [default 40]", current.rapidoGapMs.toString())
        val etRapMax = rowField("Rapido Max Taps [default 20]", current.rapidoMaxTaps.toString())

        val etBtHold = rowField("BharatTaxi Hold (ms) [default 35]", current.btHoldMs.toString())
        val etBtGap = rowField("BharatTaxi Retry Gap (ms) [default 250]", current.btGapMs.toString())
        val etBtMax = rowField("BharatTaxi Max Taps [default 8]", current.btMaxTaps.toString())

        fun fillFields(c: RemoteSpeedConfig) {
            etUberHold.setText(c.uberHoldMs.toString())
            etUberGap.setText(c.uberGapMs.toString())
            etUberMax.setText(c.uberMaxTaps.toString())
            etUberB1.setText(c.uberBackup1Ms.toString())
            etOlaHold.setText(c.olaHoldMs.toString())
            etOlaGap.setText(c.olaGapMs.toString())
            etOlaMax.setText(c.olaMaxTaps.toString())
            etRapHold.setText(c.rapidoHoldMs.toString())
            etRapGap.setText(c.rapidoGapMs.toString())
            etRapMax.setText(c.rapidoMaxTaps.toString())
            etBtHold.setText(c.btHoldMs.toString())
            etBtGap.setText(c.btGapMs.toString())
            etBtMax.setText(c.btMaxTaps.toString())
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("⚡ Live Remote Speed Tuning")
            .setView(scroll)
            .setPositiveButton("Save Live") { _, _ ->
                val cfg = RemoteSpeedConfig(
                    uberGapMs = etUberGap.text.toString().toLongOrNull() ?: RemoteSpeedConfig.DEFAULT_UBER_GAP_MS,
                    uberHoldMs = etUberHold.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_UBER_HOLD_MS,
                    uberMaxTaps = etUberMax.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_UBER_MAX_TAPS,
                    uberBackup1Ms = etUberB1.text.toString().toLongOrNull() ?: RemoteSpeedConfig.DEFAULT_UBER_BACKUP1_MS,
                    olaGapMs = etOlaGap.text.toString().toLongOrNull() ?: RemoteSpeedConfig.DEFAULT_OLA_GAP_MS,
                    olaHoldMs = etOlaHold.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_OLA_HOLD_MS,
                    olaMaxTaps = etOlaMax.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_OLA_MAX_TAPS,
                    rapidoGapMs = etRapGap.text.toString().toLongOrNull() ?: RemoteSpeedConfig.DEFAULT_RAPIDO_GAP_MS,
                    rapidoHoldMs = etRapHold.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_RAPIDO_HOLD_MS,
                    rapidoMaxTaps = etRapMax.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_RAPIDO_MAX_TAPS,
                    btGapMs = etBtGap.text.toString().toLongOrNull() ?: RemoteSpeedConfig.DEFAULT_BT_GAP_MS,
                    btHoldMs = etBtHold.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_BT_HOLD_MS,
                    btMaxTaps = etBtMax.text.toString().toIntOrNull() ?: RemoteSpeedConfig.DEFAULT_BT_MAX_TAPS
                ).clamped()
                RemoteSpeedConfig.saveAndApply(this, cfg)
                beginLoad()
                authed(onError = { endLoad() }) { token ->
                    val err = FirebaseUserRepo.setSpeedConfig(token, AuthSession.email(this), cfg)
                    runUi {
                        endLoad()
                        toast(err ?: "Live speed tuning saved!")
                    }
                }
            }
            .setNeutralButton("Reset Defaults") { _, _ ->
                val def = RemoteSpeedConfig.defaults()
                RemoteSpeedConfig.saveAndApply(this, def)
                beginLoad()
                authed(onError = { endLoad() }) { token ->
                    val err = FirebaseUserRepo.setSpeedConfig(token, AuthSession.email(this), def)
                    runUi {
                        endLoad()
                        toast(err ?: "Reset to best defaults!")
                    }
                }
            }
            .setNegativeButton("Close", null)
            .create()
        dlg.show()

        authed(onError = {}) { token ->
            val remote = FirebaseUserRepo.fetchSpeedConfig(token).getOrNull() ?: return@authed
            runUi {
                if (dlg.isShowing) fillFields(remote)
            }
        }
    }

    private fun saveMessage(active: Boolean) {
        var message = b.adminMessageInput.text?.toString().orEmpty().trim()
        val alert = b.adminMessageAlert.isChecked
        val mandatory = active && b.adminMandatoryUpdateSwitch.isChecked
        if (active && mandatory && message.isBlank()) {
            message = "A new version of the app is available. Please install the update to continue."
            b.adminMessageInput.setText(message)
        }
        if (active && message.isBlank()) { toast("Write a message first."); return }
        beginLoad()
        if (mandatory) {
            com.vasant.cab.update.AppUpdater.checkLatest(this) { updRes ->
                val latestVer = updRes.getOrNull()?.versionName?.trim().orEmpty()
                    .ifBlank { com.vasant.cab.update.AppUpdater.currentVersionName(this) }
                publishAnnouncementMessage(active, message, alert, mandatory = true, minVer = latestVer)
            }
        } else {
            publishAnnouncementMessage(active, message, alert, mandatory = false, minVer = "")
        }
    }

    private fun publishAnnouncementMessage(
        active: Boolean,
        message: String,
        alert: Boolean,
        mandatory: Boolean,
        minVer: String
    ) {
        authed(onError = { endLoad() }) { token ->
            val error = FirebaseUserRepo.setAnnouncement(
                token, AuthSession.email(this), if (active) message else "", active, alert, mandatory, minVer
            )
            runUi {
                endLoad()
                toast(error ?: if (active) "Message published." else "Message removed.")
                if (error == null) {
                    b.adminMessageInput.setText("")
                    b.adminMessageAlert.isChecked = false
                    b.adminMandatoryUpdateSwitch.isChecked = false
                    showPublishedMessage(if (active) message else "", active)
                }
            }
        }
    }

    private fun showPublishedMessage(message: String, active: Boolean) {
        b.adminPublishedMessageText.text = message
        b.adminPublishedMessageCard.visibility =
            if (active && message.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun loadAnnouncement() {
        authed { token ->
            FirebaseUserRepo.fetchAnnouncement(token).onSuccess { announcement ->
                runUi {
                    showPublishedMessage(announcement.message, announcement.active)
                    b.adminMandatoryUpdateSwitch.isChecked = announcement.active && announcement.mandatoryUpdate
                }
            }
        }
    }

    // ════════════════════════════════════════════════════════
    //  App update
    // ════════════════════════════════════════════════════════
    private fun checkAdminAppUpdate(autoPrompt: Boolean) {
        val current = com.vasant.cab.update.AppUpdater.currentVersionName(this)
        if (!autoPrompt) {
            b.adminCheckUpdateButton.isEnabled = false
            b.adminCheckUpdateButton.text = "Checking…"
            b.adminUpdateMessage.text = "Checking for updates…"
        }
        com.vasant.cab.update.AppUpdater.checkLatest(this) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
            if (!autoPrompt) {
                b.adminCheckUpdateButton.isEnabled = true
                b.adminCheckUpdateButton.text = "Check for update"
            }
            result.onSuccess { info ->
                if (info.isNewer) {
                    b.adminUpdateStatusPill.text = "New ${info.tagName}"
                    b.adminUpdateStatusPill.setTextColor(color(R.color.adm_amber))
                    b.adminUpdateMessage.text = "Update ${info.tagName} is available."
                    b.adminCheckUpdateButton.text = "Download & install (${info.tagName})"
                    if (!autoPrompt || !com.vasant.cab.update.AppUpdater.isSkipped(this, info.tagName)) {
                        com.vasant.cab.update.AppUpdater.showUpdateDialog(this, info)
                    }
                } else {
                    b.adminUpdateStatusPill.text = "v$current"
                    b.adminUpdateStatusPill.setTextColor(color(R.color.adm_green))
                    b.adminUpdateMessage.text = "You are on the latest version (v$current)."
                    b.adminCheckUpdateButton.text = "Check for update"
                    if (!autoPrompt) toast("App is up to date (v$current)")
                }
            }.onFailure { err ->
                if (!autoPrompt) {
                    b.adminUpdateMessage.text = "Could not check for updates: ${err.message ?: "Network error"}"
                    toast("Update check failed: ${err.message ?: "Network error"}")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun appVersionLabel(): String = runCatching {
        "v${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()}"
    }.getOrDefault("RideHelper")

    // ════════════════════════════════════════════════════════
    //  Small utilities
    // ════════════════════════════════════════════════════════
    private fun shareText(title: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(send, "Share $title")) }
            .onFailure { toast("No app available to share with") }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val KEY_TAB = "admin_selected_tab"
        private const val MESSAGE_LIMIT = 280
        private val STALE_MS = TimeUnit.MINUTES.toMillis(5)
        private val AUTO_REFRESH_MS = TimeUnit.MINUTES.toMillis(10)
    }
}
