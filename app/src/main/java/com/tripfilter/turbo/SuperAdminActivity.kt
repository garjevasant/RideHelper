package com.vasant.cab

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
import com.vasant.cab.databinding.SheetAdminDriverDetailsBinding
import com.vasant.cab.databinding.SheetAdminUserFormBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Filters shown as chips on the Drivers tab. */
internal enum class UserFilter(val label: String) {
    ALL("All"), ACTIVE("Active Pro"), EXPIRING("Expiring"),
    EXPIRED("Expired"), PENDING("No plan"), BLOCKED("Blocked"),
    RT_ACTIVE("RT Active"), HEALTH_ISSUES("Issues"),
    INSTALLED("Installed"), UNINSTALLED("Uninstalled (5d+)");

    fun matches(user: RegisteredUser, now: Long): Boolean = when (this) {
        ALL -> true
        ACTIVE -> {
            val st = user.state(now)
            st == UserState.PRO || st == UserState.EXPIRING
        }
        EXPIRING -> user.state(now) == UserState.EXPIRING
        EXPIRED -> user.state(now) == UserState.EXPIRED
        PENDING -> user.state(now) == UserState.PENDING
        BLOCKED -> user.state(now) == UserState.BLOCKED
        RT_ACTIVE -> user.health?.rtActive == true
        HEALTH_ISSUES -> user.health?.hasCriticalIssue() == true
        INSTALLED -> {
            val ins = user.installState(now)
            ins == AppInstallState.ACTIVE || ins == AppInstallState.IDLE
        }
        UNINSTALLED -> user.installState(now) == AppInstallState.LIKELY_UNINSTALLED
    }
}

internal enum class UserSort(val label: String) {
    NEWEST("Newest first"), NAME("Name A–Z"), EXPIRY("Expiring first"), TOP_EARNERS("Top all-time income")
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
    private var unarchivedOldBookings: List<Booking> = emptyList()
    private var globalArchiveTotals = FirebaseUserRepo.GlobalArchiveTotals()
    private var bookingsError: String? = null
    private var snapshot: DashboardSnapshot? = null
    private var usersLoadedAt = 0L
    private var bookingsLoadedAt = 0L
    private var lastAdminUpdateCheckAtMs = 0L
    private var pendingRechargeRequests: List<FirebaseUserRepo.RechargeRequest> = emptyList()
    private val snoozedRechargeKeys = HashSet<String>()
    private val alertedRechargeKeys = HashSet<String>()
    private var activeRechargeDialog: android.app.Dialog? = null
    private var activeRechargePaytmUpdater: (() -> Unit)? = null
    private var soundBoxTxnsExpanded = false
    private val paytmCreditListener: (PaytmCreditEvent?) -> Unit = { event ->
        onAdminPaytmCreditUpdate(event)
    }
    private val planActivatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isFinishing || isDestroyed) return
            renderPaytmMonitorCard()
            refreshAll()
        }
    }

    // ── UI state ────────────────────────────────────────────
    private var selectedTab = R.id.admin_nav_dashboard
    private var changingTab = false
    private var userFilter = UserFilter.ALL
    private var userSort = UserSort.NEWEST
    private var bookingCriteria = BookingFilterCriteria(dateFilter = BookingDateFilter.TODAY)
    private var usersLoading = false
    private var bookingsLoading = false
    private var announcementLoading = false
    private var telemetryEvents: List<FirebaseUserRepo.TelemetryEvent> = emptyList()
    private var telemetryLoadedAt = 0L
    private var telemetryLoading = false
    private var telemetryFilter = "ALL"
    @Volatile private var archivingOldBookings = false
    private var connectivitySession: ConnectivityMonitor.Session? = null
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
            refreshRechargeRequests()
            mainHandler.postDelayed(this, AUTO_REFRESH_MS)
        }
    }
    private val rechargePoll = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshRechargeRequests()
            mainHandler.postDelayed(this, RECHARGE_POLL_MS)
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

        setupLists()
        bindActions()
        connectivitySession = ConnectivityMonitor.Session(this) {
            refreshAll(userTriggered = false)
            loadAnnouncement()
        }
        VoiceAnnouncer.get(this)
        AdminSoundBoxService.sync(this)
        renderBookingChips()
        renderRevenueChips()
        renderTemplateChips()
        renderTelemetryChips()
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
        AdminSoundBoxService.isAdminUiVisible = true
        AdminSoundBoxService.sync(this)
        PaytmPaymentStore.addListener(paytmCreditListener)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                planActivatedReceiver,
                IntentFilter(AdminSoundBoxService.ACTION_PLAN_ACTIVATED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        AdminSoundBox.warmUp(this)
        renderPaytmMonitorCard()
        connectivitySession?.start()
        val age = System.currentTimeMillis() - maxOf(usersLoadedAt, bookingsLoadedAt)
        if (age > STALE_MS) refreshAll() else refreshRechargeRequests()
        mainHandler.removeCallbacks(autoRefresh)
        mainHandler.postDelayed(autoRefresh, AUTO_REFRESH_MS)
        mainHandler.removeCallbacks(rechargePoll)
        mainHandler.postDelayed(rechargePoll, RECHARGE_POLL_MS)
    }

    override fun onPause() {
        AdminSoundBoxService.isAdminUiVisible = false
        runCatching { unregisterReceiver(planActivatedReceiver) }
        SkeletonPulse.clearAll()
        PaytmPaymentStore.removeListener(paytmCreditListener)
        connectivitySession?.stop()
        mainHandler.removeCallbacks(autoRefresh)
        mainHandler.removeCallbacks(rechargePoll)
        super.onPause()
    }

    override fun onDestroy() {
        SkeletonPulse.clearAll()
        PaytmPaymentStore.removeListener(paytmCreditListener)
        connectivitySession?.stop()
        mainHandler.removeCallbacks(autoRefresh)
        mainHandler.removeCallbacks(rechargePoll)
        activeRechargePaytmUpdater = null
        activeRechargeDialog?.dismiss()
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
            onManage = { showDriverDetailsSheet(it) },
            onSendUpdate = { confirmSendMandatoryUpdate(it) }
        )
        b.adminUsersList.layoutManager = LinearLayoutManager(this)
        b.adminUsersList.adapter = userAdapter

        bookingAdapter = AdminBookingAdapter { booking, driverName ->
            showBookingDetailsSheet(booking, driverName)
        }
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
            snoozedRechargeKeys.clear()
            refreshAll(userTriggered = true)
        }
        b.adminGoUsers.setOnClickListener { showTab(R.id.admin_nav_users) }
        b.adminGoBookings.setOnClickListener { showTab(R.id.admin_nav_bookings) }
        b.adminGoRevenue.setOnClickListener { showTab(R.id.admin_nav_revenue) }
        b.adminGoMessages.setOnClickListener { showTab(R.id.admin_nav_messages) }
        b.adminSpeedTuningButton.setOnClickListener { showSpeedTuningDialog() }
        b.adminLogout.setOnClickListener {
            LogoutDialog.show(this, AuthSession.email(this)) {
                AdminSoundBoxService.stop(this)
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
        b.adminAppVersionText.setOnClickListener {
            animatePress(it)
            checkAdminAppUpdate(autoPrompt = false)
        }

        // Drivers
        b.adminAddUser.setOnClickListener { showUserForm(null) }
        b.adminUserSearch.addTextChangedListener(afterChange {
            val q = b.adminUserSearch.text?.toString().orEmpty()
            b.adminUserSearchClear.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
            renderUsers()
        })
        b.adminUserSearchClear.setOnClickListener {
            b.adminUserSearch.setText("")
        }
        b.adminUserSort.setOnClickListener { pickUserSort() }
        b.adminExportUsers.setOnClickListener {
            exportDriversMenu()
        }

        // Bookings
        b.adminBookingSearch.addTextChangedListener(afterChange {
            val q = b.adminBookingSearch.text?.toString().orEmpty()
            b.adminBookingSearchClear.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
            bookingCriteria = bookingCriteria.copy(query = q)
            renderBookings()
        })
        b.adminBookingSearchClear.setOnClickListener {
            b.adminBookingSearch.setText("")
        }
        b.adminBookingFilterBtn.setOnClickListener {
            animatePress(it)
            showBookingFilterSheet()
        }
        b.adminBookingClearFilters.setOnClickListener {
            bookingCriteria = BookingFilterCriteria(
                dateFilter = if (bookingCriteria.dateFilter == BookingDateFilter.CUSTOM) BookingDateFilter.TODAY else bookingCriteria.dateFilter,
                query = b.adminBookingSearch.text?.toString().orEmpty()
            )
            renderBookingChips()
            renderBookings()
        }
        b.adminExportBookings.setOnClickListener {
            animatePress(it)
            exportVisibleBookings(asExcel = false)
        }
        b.adminExportBookingsExcel.setOnClickListener {
            animatePress(it)
            exportVisibleBookings(asExcel = true)
        }
        b.adminCleanOldBookings.setOnClickListener {
            animatePress(it)
            confirmAndArchiveOldBookings()
        }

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
        b.adminTelemetryRefresh.setOnClickListener {
            animatePress(it)
            refreshTelemetry(userTriggered = true)
        }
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
        if (id == R.id.admin_nav_messages) {
            loadAnnouncement()
            if (telemetryLoadedAt == 0L || now - telemetryLoadedAt > TimeUnit.MINUTES.toMillis(10)) refreshTelemetry()
        }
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
        refreshRechargeRequests()
        // Telemetry is manual/messages-tab only; it scans up to 600 documents.
    }

    private fun refreshRechargeRequests() {
        authed(onError = {}) { token ->
            val result = FirebaseUserRepo.listPendingRechargeRequests(token, AuthSession.email(this))
            runUi {
                result.onSuccess { list ->
                    pendingRechargeRequests = list
                    renderPaytmMonitorCard()
                    maybeShowNextRechargePopup()
                }
            }
        }
    }

    private fun maybeShowNextRechargePopup() {
        if (usersLoadedAt == 0L || isFinishing || isDestroyed || activeRechargeDialog?.isShowing == true) return
        val next = pendingRechargeRequests.firstOrNull { req ->
            "${req.id}@${req.requestedAt}" !in snoozedRechargeKeys
        } ?: return
        showRechargeRequestPopup(next, pendingRechargeRequests.size)
    }

    private fun showRechargeRequestPopup(req: FirebaseUserRepo.RechargeRequest, totalPending: Int) {
        val now = System.currentTimeMillis()
        val matchedUser = users.firstOrNull { it.email.equals(req.email, ignoreCase = true) }
        val userState = matchedUser?.state(now)
        val currentState = userState?.label ?: "Registered Driver"
        val currentExpiry = matchedUser?.renewalAt?.takeIf { it > 0L }?.let {
            "${AdminFormat.date(it)}, ${AdminFormat.time(it)}"
        } ?: "Not activated"
        val baseStart = if (matchedUser != null && matchedUser.renewalAt > now) matchedUser.renewalAt else now
        val newExpiry = ProPlans.expiryFrom(baseStart, req.planDays)
        val planLabel = req.planLabel.ifBlank { "${req.planDays} Days" }
        val driverName = req.username.ifBlank { "Driver" }
        val reqKey = "${req.id}@${req.requestedAt}"

        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(R.layout.dialog_admin_recharge_request)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dlg.setCancelable(true)

        val halo = dlg.findViewById<View>(R.id.admReqHalo)
        val queueBadge = dlg.findViewById<TextView>(R.id.admReqQueueBadge)
        val amountTv = dlg.findViewById<TextView>(R.id.admReqAmount)
        val planMetaTv = dlg.findViewById<TextView>(R.id.admReqPlanMeta)
        val reqAtTv = dlg.findViewById<TextView>(R.id.admReqRequestedAt)
        val paytmBadgeTv = dlg.findViewById<TextView>(R.id.admReqPaytmBadge)
        val avatarTv = dlg.findViewById<TextView>(R.id.admReqAvatar)
        val nameTv = dlg.findViewById<TextView>(R.id.admReqDriverName)
        val emailTv = dlg.findViewById<TextView>(R.id.admReqEmail)
        val statePill = dlg.findViewById<TextView>(R.id.admReqStatePill)
        val phoneVehicleTv = dlg.findViewById<TextView>(R.id.admReqPhoneVehicle)
        val validityPreviewTv = dlg.findViewById<TextView>(R.id.admReqValidityPreview)
        val activateBtn = dlg.findViewById<com.google.android.material.button.MaterialButton>(R.id.admReqActivateButton)
        val laterBtn = dlg.findViewById<com.google.android.material.button.MaterialButton>(R.id.admReqLaterButton)
        val rejectBtn = dlg.findViewById<com.google.android.material.button.MaterialButton>(R.id.admReqRejectButton)

        queueBadge.text = if (totalPending > 1) {
            "🔔 RECHARGE REQUEST  ·  1 OF $totalPending"
        } else {
            "🔔 NEW RECHARGE REQUEST"
        }
        amountTv.text = "₹${req.priceRs}"
        planMetaTv.text = "$planLabel Pro Plan"
        if (req.requestedAt > 0L) {
            reqAtTv.visibility = View.VISIBLE
            reqAtTv.text = "Requested: ${AdminFormat.date(req.requestedAt)}, ${AdminFormat.time(req.requestedAt)}"
        } else {
            reqAtTv.visibility = View.GONE
        }

        avatarTv.text = driverName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "D"
        nameTv.text = driverName
        emailTv.text = req.email
        statePill.text = currentState
        statePill.setTextColor(
            Color.parseColor(
                when (userState) {
                    UserState.PRO -> "#5CF29B"
                    UserState.EXPIRING -> "#FDE047"
                    UserState.EXPIRED, UserState.BLOCKED -> "#FCA5A5"
                    else -> "#93C5FD"
                }
            )
        )

        val mobileText = req.mobile.ifBlank { "—" }
        val vehicleText = req.vehicleNo.ifBlank { "—" }
        phoneVehicleTv.text = "📱 $mobileText   ·   🚖 $vehicleText"
        validityPreviewTv.text = "Current: $currentExpiry\nAfter activation: Valid till ${AdminFormat.date(newExpiry)}, ${AdminFormat.time(newExpiry)}"

        fun refreshPaytmBadge() {
            val match = PaytmPaymentStore.findMatchForRequest(this, req.priceRs, req.requestedAt)
            val latestOther = if (match == null) PaytmPaymentStore.latestUnusedCredit(this) else null
            paytmBadgeTv.setOnClickListener(null)
            when {
                match != null -> {
                    val who = if (match.payerName.isNotBlank()) " from ${match.payerName}" else ""
                    paytmBadgeTv.visibility = View.VISIBLE
                    paytmBadgeTv.setTextColor(Color.parseColor("#5CF29B"))
                    paytmBadgeTv.text = "✅ ${match.appLabel()} ₹${match.amountRs} Received$who · ${relativeTimeShort(match.receivedAt)}"
                    activateBtn.text = "⚡ Fast Activate · ${match.appLabel()} ₹${req.priceRs} Verified"
                }
                latestOther != null -> {
                    val who = if (latestOther.payerName.isNotBlank()) " from ${latestOther.payerName}" else ""
                    paytmBadgeTv.visibility = View.VISIBLE
                    paytmBadgeTv.setTextColor(Color.parseColor("#FDE047"))
                    paytmBadgeTv.text = "💳 Latest ${latestOther.appLabel()}: ₹${latestOther.amountRs}$who (${relativeTimeShort(latestOther.receivedAt)})"
                    activateBtn.text = "✓  Activate $planLabel  (₹${req.priceRs})"
                }
                !isNotificationAccessEnabled() -> {
                    paytmBadgeTv.visibility = View.VISIBLE
                    paytmBadgeTv.setTextColor(Color.parseColor("#93C5FD"))
                    paytmBadgeTv.text = "ⓘ Tap to enable PhonePe + Paytm Reader for auto-verify"
                    paytmBadgeTv.setOnClickListener { openNotificationAccess() }
                    activateBtn.text = "✓  Activate $planLabel  (₹${req.priceRs})"
                }
                else -> {
                    paytmBadgeTv.visibility = View.GONE
                    activateBtn.text = "✓  Activate $planLabel  (₹${req.priceRs})"
                }
            }
        }
        refreshPaytmBadge()
        activeRechargePaytmUpdater = { if (dlg.isShowing) refreshPaytmBadge() }

        val pulse = android.animation.AnimatorSet().apply {
            val sx = android.animation.ObjectAnimator.ofFloat(halo, View.SCALE_X, 1f, 1.09f, 1f).apply {
                duration = 1250L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            val sy = android.animation.ObjectAnimator.ofFloat(halo, View.SCALE_Y, 1f, 1.09f, 1f).apply {
                duration = 1250L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            val bx = android.animation.ObjectAnimator.ofFloat(activateBtn, View.SCALE_X, 1f, 1.028f, 1f).apply {
                duration = 1250L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            val by = android.animation.ObjectAnimator.ofFloat(activateBtn, View.SCALE_Y, 1f, 1.028f, 1f).apply {
                duration = 1250L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            playTogether(sx, sy, bx, by)
            start()
        }

        activateBtn.setOnClickListener {
            val matchedCreditId = PaytmPaymentStore.findMatchForRequest(this, req.priceRs, req.requestedAt)?.id
            dlg.dismiss()
            activatePlanFromRequest(req, matchedCreditId)
        }
        laterBtn.setOnClickListener {
            snoozedRechargeKeys.add(reqKey)
            dlg.dismiss()
        }
        rejectBtn.setOnClickListener {
            dlg.dismiss()
            rejectRechargeRequest(req)
        }
        dlg.setOnDismissListener {
            pulse.cancel()
            activeRechargePaytmUpdater = null
            if (activeRechargeDialog === dlg) {
                activeRechargeDialog = null
            }
        }
        activeRechargeDialog = dlg
        dlg.show()
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.93).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (alertedRechargeKeys.add(reqKey)) {
            AdminSoundBoxService.markAlertedIfNew(this, reqKey)
            triggerRechargeAlertFeedback(driverName, req.priceRs, planLabel)
        }
    }

    private fun triggerRechargeAlertFeedback(driverName: String, amountRs: Int, planLabel: String) {
        runCatching {
            val pattern = longArrayOf(0L, 220L, 110L, 220L, 110L, 320L)
            val amplitudes = intArrayOf(0, 220, 0, 255, 0, 255)
            val vibrator: android.os.Vibrator? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, amplitudes, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, -1)
                }
            }
        }
        runCatching {
            VoiceAnnouncer.get(this).announceRechargeRequest(driverName, amountRs, planLabel)
        }
    }

    private fun activatePlanFromRequest(
        req: FirebaseUserRepo.RechargeRequest,
        matchedPaytmId: String? = null
    ) {
        val now = System.currentTimeMillis()
        val matchedUser = users.firstOrNull { it.email.equals(req.email, ignoreCase = true) }
        val start = now
        val planLabel = req.planLabel.ifBlank { "${req.planDays} Days" }
        val reqKey = "${req.id}@${req.requestedAt}"
        val previousPending = pendingRechargeRequests
        val previousUsers = users
        val base = if (matchedUser != null && matchedUser.renewalAt > start) matchedUser.renewalAt else start
        val expiry = ProPlans.expiryFrom(base, req.planDays)

        // Hide immediately; backend work continues on IO. Restore only on a failed write.
        pendingRechargeRequests = pendingRechargeRequests.filterNot { it.id == req.id }
        snoozedRechargeKeys.add(reqKey)
        activeRechargeDialog?.dismiss()
        activeRechargeDialog = null
        if (matchedUser != null) {
            users = users.map {
                if (it.email.equals(req.email, ignoreCase = true)) {
                    it.copy(subscriptionStartAt = start, renewalAt = expiry)
                } else it
            }
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
            ?.cancel(AdminSoundBoxService.notifIdForRequest(req.id))
        renderPaytmMonitorCard()

        authed(onError = {
            pendingRechargeRequests = previousPending
            users = previousUsers
            snoozedRechargeKeys.remove(reqKey)
            renderPaytmMonitorCard()
            maybeShowNextRechargePopup()
        }) { token ->
            val adminEmail = AuthSession.email(this)
            val subErr = FirebaseUserRepo.setSubscription(token, adminEmail, req.email, start, expiry)
            val reqErr = if (subErr == null) {
                FirebaseUserRepo.resolveRechargeRequest(token, adminEmail, req.id, "APPROVED")
            } else null
            val refReward = if (subErr == null) {
                ReferralRepo.grantFirstActivationBonusIfEligible(token, adminEmail, req.email, req.username, now)
            } else null
            runUi {
                if (subErr == null && !matchedPaytmId.isNullOrBlank()) {
                    PaytmPaymentStore.markMatched(this, matchedPaytmId, req.email, now)
                }
                if (subErr != null) {
                    pendingRechargeRequests = previousPending
                    users = previousUsers
                    snoozedRechargeKeys.remove(reqKey)
                    toast(subErr)
                } else if (reqErr != null) {
                    toast("Plan activated, but request status update failed: $reqErr")
                } else if (refReward != null && refReward.error == null) {
                    toast("✅ $planLabel activated for ${req.username.ifBlank { req.email }} + 🎁 +3 days bonus to ${refReward.referrerName}")
                } else {
                    toast("✅ $planLabel (₹${req.priceRs}) activated for ${req.username.ifBlank { req.email }}")
                }
                if (subErr == null) {
                    snoozedRechargeKeys.remove(reqKey)
                }
                renderPaytmMonitorCard()
                if (subErr != null) maybeShowNextRechargePopup() else refreshAll()
            }
        }
    }

    private fun rejectRechargeRequest(req: FirebaseUserRepo.RechargeRequest) {
        beginLoad()
        authed(onError = { endLoad() }) { token ->
            val err = FirebaseUserRepo.resolveRechargeRequest(token, AuthSession.email(this), req.id, "REJECTED")
            runUi {
                endLoad()
                if (err != null) {
                    toast(err)
                } else {
                    toast("Request rejected for ${req.username.ifBlank { req.email }}")
                }
                if (err == null) {
                    (getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                        ?.cancel(AdminSoundBoxService.notifIdForRequest(req.id))
                }
                pendingRechargeRequests = pendingRechargeRequests.filterNot { it.id == req.id }
                maybeShowNextRechargePopup()
            }
        }
    }

    private fun refreshUsers() {
        usersLoading = true
        updateAdminSkeletons()
        beginLoad()
        authed(onError = {
            usersLoading = false
            updateAdminSkeletons()
            endLoad()
        }) { token ->
            val result = FirebaseUserRepo.listUsers(token, AuthSession.email(this))
            runUi {
                usersLoading = false
                endLoad()
                result.onSuccess { list ->
                    users = list.filterNot { AuthValidator.isSuperAdmin(it.email) }
                    usersLoadedAt = System.currentTimeMillis()
                    renderUserFilterChips()
                    renderEverything()
                    maybeShowNextRechargePopup()
                    maybeAutoArchiveOldBookings()
                }.onFailure { err ->
                    connectivitySession?.notifyNetworkFailure()
                    toast(ConnectivityMonitor.friendlyNetworkError(this, err))
                }
                updateAdminSkeletons()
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
        bookingsLoading = true
        updateAdminSkeletons()
        beginLoad()
        authed(onError = {
            bookingsLoading = false
            updateAdminSkeletons()
            endLoad()
        }) { token ->
            val nowMs = System.currentTimeMillis()
            val cutoff7d = AdminTime.retentionCutoff7d(nowMs)
            val result = FirebaseUserRepo.listBookings(token, AuthSession.email(this), sinceMs = cutoff7d)
            val oldRes = FirebaseUserRepo.listBookingsBefore(token, AuthSession.email(this), beforeMs = cutoff7d)
            val archiveTotals = FirebaseUserRepo.fetchGlobalArchiveTotals(token)
            runUi {
                bookingsLoading = false
                endLoad()
                result.onSuccess { list ->
                    val minTs = AdminTime.retentionCutoff7d(System.currentTimeMillis())
                    bookings = cleanBookings(list).filter { it.bookedAt >= minTs }
                    unarchivedOldBookings = oldRes.getOrNull()
                        ?.let { cleanBookings(it).filter { b -> b.bookedAt in 1L until minTs } }
                        .orEmpty()
                    globalArchiveTotals = archiveTotals
                    bookingsError = null
                    bookingsLoadedAt = System.currentTimeMillis()
                    if (userTriggered) {
                        val today = AdminTime.dayStart(System.currentTimeMillis())
                        val todayCount = bookings.count { it.bookedAt > 0L && AdminTime.dayStart(it.bookedAt) == today }
                        toast("Refreshed (Last 7 days): $todayCount today · ${bookings.size} bookings")
                    }
                    if (unarchivedOldBookings.isNotEmpty()) {
                        maybeAutoArchiveOldBookings(force = true)
                    }
                }.onFailure { err ->
                    bookings = emptyList()
                    unarchivedOldBookings = emptyList()
                    val friendly = ConnectivityMonitor.friendlyNetworkError(this, err)
                    bookingsError = friendly
                    connectivitySession?.notifyNetworkFailure()
                    if (userTriggered) toast(friendly)
                }
                renderEverything()
            }
        }
    }

    private fun maybeAutoArchiveOldBookings(force: Boolean = false) {
        if (archivingOldBookings || users.isEmpty()) return
        val prefs = getSharedPreferences("adm_retention", MODE_PRIVATE)
        val bootstrapped = prefs.getBoolean("archive_7d_v1_bootstrapped", false)
        val lastRunAt = prefs.getLong("last_archive_at", 0L)
        val lastArchiveDay = prefs.getLong("last_archive_day", 0L)
        val now = System.currentTimeMillis()
        val todayDay = AdminTime.dayStart(now)
        val dueToday = lastArchiveDay != todayDay
        val stale6h = now - lastRunAt >= TimeUnit.HOURS.toMillis(6)
        if (!force && bootstrapped && !dueToday && !stale6h && unarchivedOldBookings.isEmpty()) return
        runArchiveOldBookings(manual = false)
    }

    private fun confirmAndArchiveOldBookings() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Archive & Clean Old Bookings (>7 Days)")
            .setMessage(
                "Bookings older than 7 days will be totalled into each driver's All-Time Ride Count & Income, " +
                    "and their detailed booking records will be deleted from Firebase to reduce reads/writes."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clean Now") { _, _ -> runArchiveOldBookings(manual = true) }
            .show()
    }

    private fun runArchiveOldBookings(manual: Boolean) {
        if (archivingOldBookings) {
            if (manual) toast("Archive & cleanup is already running…")
            return
        }
        archivingOldBookings = true
        if (manual) beginLoad()
        val knownEmails = users.map { AuthValidator.normalizeEmail(it.email) }.filter { it.isNotBlank() }.toSet()
        authed(onError = {
            archivingOldBookings = false
            if (manual) endLoad()
        }) { token ->
            val cutoff7d = AdminTime.retentionCutoff7d(System.currentTimeMillis())
            val res = FirebaseUserRepo.archiveAndDeleteOldBookings(
                idToken = token,
                actingEmail = AuthSession.email(this),
                beforeMs = cutoff7d,
                knownUserEmails = knownEmails
            )
            runUi {
                archivingOldBookings = false
                if (manual) endLoad()
                if (res.error == null) {
                    val nowDone = System.currentTimeMillis()
                    getSharedPreferences("adm_retention", MODE_PRIVATE).edit()
                        .putBoolean("archive_7d_v1_bootstrapped", true)
                        .putLong("last_archive_at", nowDone)
                        .putLong("last_archive_day", AdminTime.dayStart(nowDone))
                        .apply()
                    if (res.deletedDocs > 0) {
                        toast(
                            "Archived ${res.archivedRides} old rides (${AdminFormat.money(res.archivedEarnings)}) " +
                                "& deleted ${res.deletedDocs} old Firestore bookings"
                        )
                        refreshUsers()
                        refreshBookings()
                    } else if (manual) {
                        toast("Already clean — only last 7 days bookings exist in Firebase.")
                    }
                } else if (manual) {
                    toast("Archive error: ${res.error}")
                }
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
        val s = AdminAnalytics.build(
            users = users,
            bookings = bookings,
            now = now,
            orphanArchivedRides = globalArchiveTotals.unattributedRides,
            orphanArchivedEarnings = globalArchiveTotals.unattributedEarnings,
            unarchivedOldBookings = unarchivedOldBookings
        )
        snapshot = s

        // Hero
        b.adminHeroIncome.text = AdminFormat.money(s.todayRevenue)
        val (growthLabel, growthColor) = growthChip(s)
        b.adminHeroGrowth.text = growthLabel
        b.adminHeroGrowth.stylePill(growthColor)
        b.adminHeroTodayRides.text = s.todayRides.toString()
        b.adminHeroYesterday.text = AdminFormat.money(s.yesterdayRevenue)
        b.adminHero7d.text = AdminFormat.money(s.weekRevenue)
        b.adminHeroMonth.text = AdminFormat.money(s.allTimeRevenue)
        val avgToday = if (s.todayRides > 0) AdminFormat.short(s.todayRevenue / s.todayRides) else "₹0"
        b.adminHeroSummary.text = "Avg today: $avgToday  ·  7d: ${AdminFormat.plural(s.weekRides, "ride")}  ·  All-Time: ${AdminFormat.plural(s.allTimeRides.toInt(), "ride")}"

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
        b.adminAppDonut.centerSubtitle = "7d rides"
        b.adminAppDonut.setSlices(slices)
        renderLegend(s.appMix)

        // Pro conversion
        b.adminProRateLabel.text = "${s.proConversionPct}% of drivers have an active plan (${s.proActive} of ${s.totalDrivers})"
        b.adminProRateBar.setProgressCompat(s.proConversionPct.coerceIn(0, 100), true)
        b.adminProBreakdown.text = "Active ${s.proActive - s.expiring}  ·  Expiring ${s.expiring}  ·  " +
            "Expired ${s.expired}  ·  No plan ${s.pending}  ·  Blocked ${s.blocked}"

        renderTopDrivers(s)
        renderExpiring(s, now)
        renderPaytmMonitorCard()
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
        val photoByEmail = users.associate { AuthValidator.normalizeEmail(it.email) to it.photoUrl }
        b.adminTopDrivers.fillRows(top.mapIndexed { i, d ->
            val photoUrl = photoByEmail[AuthValidator.normalizeEmail(d.email)].orEmpty()
            AdminRowModel(
                key = d.email, rank = medals.getOrElse(i) { "${i + 1}" }, title = d.name,
                subtitle = AdminFormat.plural(d.rides, "ride"), value = AdminFormat.money(d.total),
                valueColor = color(R.color.adm_green), fraction = (d.total / best * 100).toInt(),
                photoUrl = photoUrl, showAvatar = true
            )
        })
        b.adminTopDriversEmpty.visibility = if (top.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderExpiring(s: DashboardSnapshot, now: Long) {
        val rows = s.expiringUsers.take(5).map { u ->
            AdminRowModel(
                key = u.email, rank = "⏳", title = u.username.ifBlank { u.email.substringBefore('@') },
                subtitle = "Expires ${AdminFormat.date(u.renewalAt)} · ${u.daysLeft(now)} days left",
                value = "Renew", valueColor = color(R.color.adm_amber),
                photoUrl = u.photoUrl, showAvatar = true
            )
        }
        b.adminExpiringList.fillRows(rows) { row ->
            users.firstOrNull { it.email == row.key }?.let { showManageSheet(it) }
        }
        b.adminExpiringEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun exportDriversMenu() {
        if (users.isEmpty()) {
            toast("No registered drivers loaded yet.")
            return
        }
        showActionSheet(
            "Export Registered Drivers",
            "Choose format (${users.size} drivers)",
            listOf(
                SheetAction("💬", "Save All Contacts (.vcf) — Add to WhatsApp") {
                    val vcf = AdminExport.usersVcard(users)
                    if (vcf.isBlank()) {
                        toast("No valid 10-digit mobile numbers found.")
                        return@SheetAction
                    }
                    runCatching {
                        val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
                        val outFile = java.io.File(dir, "RideHelper_Drivers_${System.currentTimeMillis()}.vcf")
                        outFile.writeText(vcf, Charsets.UTF_8)
                        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
                        val send = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "text/x-vcard")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send, "Import All Drivers into Contacts"))
                    }.onFailure {
                        shareText("Drivers Contacts (.vcf)", vcf)
                    }
                },
                SheetAction("📄", "Export Drivers CSV (.csv)") {
                    val csv = AdminExport.usersCsv(users, System.currentTimeMillis())
                    runCatching {
                        val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
                        val outFile = java.io.File(dir, "RideHelper_Drivers_${System.currentTimeMillis()}.csv")
                        outFile.writeText(csv, Charsets.UTF_8)
                        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/csv"
                            putExtra(Intent.EXTRA_SUBJECT, "RideHelper Drivers CSV")
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send, "Export Drivers CSV"))
                    }.onFailure {
                        shareText("Drivers", csv)
                    }
                }
            )
        )
    }

    // ════════════════════════════════════════════════════════
    //  Drivers tab
    // ════════════════════════════════════════════════════════
    private fun renderUserFilterChips() {
        val now = System.currentTimeMillis()
        b.adminUserFilterGroup.removeAllViews()
        UserFilter.values().forEach { filter ->
            val n = if (filter == UserFilter.ALL) users.size
            else users.count { filter.matches(it, now) }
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
            userFilter.matches(user, now) && (query.isBlank() ||
                user.username.contains(query, true) || user.email.contains(query, true) ||
                user.mobile.contains(query, true) || user.vehicleNo.contains(query, true) ||
                (digits.isNotBlank() && user.mobile.filter(Char::isDigit).contains(digits)))
        }
        val allTimeStats = AdminAnalytics.driverAllTimeMap(users, bookings, unarchivedOldBookings)
        val sorted = when (userSort) {
            UserSort.NEWEST -> filtered.sortedByDescending { it.registeredAt }
            UserSort.NAME -> filtered.sortedBy { it.username.lowercase() }
            UserSort.EXPIRY -> filtered.sortedWith(
                compareBy<RegisteredUser> { if (it.renewalAt > now) 0 else 1 }
                    .thenBy { if (it.renewalAt > now) it.renewalAt else Long.MAX_VALUE }
            )
            UserSort.TOP_EARNERS -> filtered.sortedWith(
                compareByDescending<RegisteredUser> {
                    allTimeStats[AuthValidator.normalizeEmail(it.email)]?.total ?: it.archivedEarnings
                }.thenByDescending {
                    allTimeStats[AuthValidator.normalizeEmail(it.email)]?.rides ?: it.archivedRides.toInt()
                }
            )
        }
        userAdapter.updateAllTimeStats(allTimeStats)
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
        val adminLocalVer = appVersionLabel().removePrefix("v").removePrefix("V")
        val currentVer = user.appVersion.trim().ifBlank { "unknown" }
        b.adminLoading.visibility = View.VISIBLE
        com.vasant.cab.update.AppUpdater.checkLatest(this) { updRes ->
            if (isFinishing || isDestroyed) return@checkLatest
            b.adminLoading.visibility = View.INVISIBLE
            val remoteVer = updRes.getOrNull()?.versionName?.trim().orEmpty()
            val targetVer = when {
                remoteVer.isNotBlank() && com.vasant.cab.update.AppUpdater.isNewerVersion(remoteVer, adminLocalVer) -> remoteVer
                remoteVer.isNotBlank() -> remoteVer
                else -> adminLocalVer
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Send Mandatory Update")
                .setMessage(
                    "Push a mandatory unskippable update popup directly to ${user.username.ifBlank { user.email }} " +
                        "(current: $currentVer) to install Ver. $targetVer?"
                )
                .setPositiveButton("Push Update") { _, _ ->
                    b.adminLoading.visibility = View.VISIBLE
                    FirebaseUserRepo.freshIdToken { token ->
                        if (token.isNullOrBlank()) {
                            runUi { b.adminLoading.visibility = View.INVISIBLE; toast("Session expired.") }
                            return@freshIdToken
                        }
                        io.execute {
                            val err = FirebaseUserRepo.sendMandatoryUpdate(token, AuthSession.email(this), user.email, targetVer)
                            runUi {
                                b.adminLoading.visibility = View.INVISIBLE
                                if (err == null) {
                                    toast("Mandatory update pushed to ${user.username.ifBlank { user.email }}")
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
    }

    private fun showDriverDetailsSheet(user: RegisteredUser) {
        val now = System.currentTimeMillis()
        val dialog = BottomSheetDialog(this)
        val db = SheetAdminDriverDetailsBinding.inflate(layoutInflater)
        dialog.setContentView(db.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }

        val state = user.state(now)
        val accent = state.color(this)
        db.detailDriverAvatar.text = AdminFormat.initial(user.username)
        db.detailDriverAvatar.styleAvatar(accent)
        AdminAvatarLoader.load(user.photoUrl, db.detailDriverPhoto)
        db.detailDriverName.text = user.username.ifBlank { "Driver" }
        db.detailDriverEmail.text = user.email
        db.detailDriverState.text = state.label
        db.detailDriverState.stylePill(accent)

        val verText = user.appVersion.trim().takeIf { it.isNotBlank() }?.let { "v$it" } ?: "—"
        val joinedText = user.registeredAt.takeIf { it > 0L }?.let { AdminFormat.dateTimeSec(it) } ?: "—"
        db.detailDriverMeta.text = buildString {
            appendLine("☎ Mobile: ${user.mobile.ifBlank { "—" }}   ·   🚘 ${user.vehicleNo.ifBlank { "No vehicle" }}")
            appendLine("📱 App: $verText   ·   Joined: $joinedText")
            append(user.installStatusText(now))
        }

        // Settings & RT Health rows
        val health = user.health
        db.detailHealthRows.removeAllViews()
        if (health == null) {
            db.detailHealthBadge.text = "No Sync (Old App)"
            db.detailHealthBadge.stylePill(color(R.color.adm_text_dim))
            db.detailHealthUpdated.text = "Driver needs latest app update to report RT & permissions status."
        } else {
            val badgeColor = when {
                health.hasCriticalIssue() -> color(R.color.adm_red)
                health.isHealthy() -> color(R.color.adm_green)
                else -> color(R.color.adm_amber)
            }
            db.detailHealthBadge.text = when {
                health.hasCriticalIssue() -> "⚠ Issue Found"
                health.isHealthy() -> "✅ All OK"
                else -> "🟡 Check Setup"
            }
            db.detailHealthBadge.stylePill(badgeColor)
            val modelPrefix = health.deviceModel.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
            val syncText = if (health.updatedAt > 0L) AdminFormat.dateTimeSec(health.updatedAt) else "—"
            db.detailHealthUpdated.text = "${modelPrefix}Synced: $syncText"

            fun addHealthRow(label: String, value: String, valueColor: Int) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(TextView(this).apply {
                    text = label
                    textSize = 12.5f
                    setTextColor(color(R.color.adm_text_dim))
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(this).apply {
                    text = value
                    textSize = 11.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    stylePill(valueColor, radiusDp = 8)
                })
                db.detailHealthRows.addView(row)
            }

            addHealthRow(
                "Auto-Booking Engine",
                if (health.engineEnabled) "ON" else "OFF",
                color(if (health.engineEnabled) R.color.adm_green else R.color.adm_amber)
            )
            addHealthRow(
                "Real-Touch Helper (RT)",
                when {
                    health.rtActive -> "RT ACTIVE"
                    health.rtPaired -> "STANDBY"
                    else -> "NOT PAIRED"
                },
                color(
                    when {
                        health.rtActive -> R.color.adm_green
                        health.rtPaired -> R.color.adm_amber
                        else -> R.color.adm_red
                    }
                )
            )
            addHealthRow(
                "Accessibility Service",
                if (health.accessibilityOn) "ON" else "OFF",
                color(if (health.accessibilityOn) R.color.adm_green else R.color.adm_red)
            )
            addHealthRow(
                "Developer Options",
                if (health.devOptionsOn) "ON" else "OFF / Hidden",
                color(if (health.devOptionsOn) R.color.adm_amber else R.color.adm_green)
            )
            addHealthRow(
                "Floating Overlay",
                if (health.overlayOk) "Allowed" else "Missing",
                color(if (health.overlayOk) R.color.adm_green else R.color.adm_red)
            )
            addHealthRow(
                "Notification Access",
                if (health.notifAccessOk) "Allowed" else "Missing",
                color(if (health.notifAccessOk) R.color.adm_green else R.color.adm_red)
            )
            addHealthRow(
                "Battery Unrestricted",
                if (health.batteryOk) "Allowed" else "Restricted",
                color(if (health.batteryOk) R.color.adm_green else R.color.adm_amber)
            )
            if (health.oemSecurityBlocked) {
                addHealthRow(
                    "OEM Security",
                    health.oemSettingName.ifBlank { "Blocked" },
                    color(R.color.adm_red)
                )
            }
        }

        // Expiry details (with seconds)
        db.detailSubStartText.text = if (user.subscriptionStartAt > 0L) {
            "Started: ${AdminFormat.dateTimeSec(user.subscriptionStartAt)}"
        } else {
            "Started: —"
        }
        db.detailCurrentExpiryText.text = if (user.renewalAt > 0L) {
            "Expires: ${AdminFormat.dateTimeSec(user.renewalAt)}"
        } else {
            "Expires: No active plan"
        }
        db.detailCurrentExpiryText.setTextColor(accent)
        db.detailRemainingText.text = when {
            user.renewalAt <= 0L -> "Validity not set yet"
            user.renewalAt > now -> {
                val remSec = (user.renewalAt - now) / 1000L
                val d = remSec / 86_400L
                val h = (remSec % 86_400L) / 3_600L
                val m = (remSec % 3_600L) / 60L
                val s = remSec % 60L
                "Remaining: ${d}d ${h}h ${m}m ${s}s"
            }
            else -> "Expired ${AdminTime.daysBetween(user.renewalAt, now)}d ago"
        }

        // Exact expiry Date + Time + Seconds picker
        val selectedCal = Calendar.getInstance().apply {
            timeInMillis = if (user.renewalAt > 0L) user.renewalAt else AdminTime.endOfDay(now)
        }
        db.detailSecInput.setText(String.format(Locale.US, "%02d", selectedCal.get(Calendar.SECOND)))

        fun refreshExactPickerUi() {
            db.detailPickDateBtn.text = "📅 ${AdminFormat.date(selectedCal.timeInMillis)}"
            db.detailPickTimeBtn.text = "🕒 ${AdminFormat.time(selectedCal.timeInMillis)}"
            db.detailNewExpiryPreview.text = "Selected: ${AdminFormat.dateTimeSec(selectedCal.timeInMillis)}"
        }
        refreshExactPickerUi()

        db.detailPickDateBtn.setOnClickListener {
            chooseDate(selectedCal.timeInMillis) { chosenDay ->
                val dayCal = Calendar.getInstance().apply { timeInMillis = chosenDay }
                selectedCal.set(Calendar.YEAR, dayCal.get(Calendar.YEAR))
                selectedCal.set(Calendar.MONTH, dayCal.get(Calendar.MONTH))
                selectedCal.set(Calendar.DAY_OF_MONTH, dayCal.get(Calendar.DAY_OF_MONTH))
                refreshExactPickerUi()
            }
        }
        db.detailPickTimeBtn.setOnClickListener {
            TimePickerDialog(
                this,
                { _, hourOfDay, minute ->
                    selectedCal.set(Calendar.HOUR_OF_DAY, hourOfDay)
                    selectedCal.set(Calendar.MINUTE, minute)
                    refreshExactPickerUi()
                },
                selectedCal.get(Calendar.HOUR_OF_DAY),
                selectedCal.get(Calendar.MINUTE),
                false
            ).show()
        }
        db.detailSecInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val sec = s?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                selectedCal.set(Calendar.SECOND, sec)
                selectedCal.set(Calendar.MILLISECOND, 0)
                refreshExactPickerUi()
            }
        })
        db.detailEndOfDayBtn.setOnClickListener {
            selectedCal.set(Calendar.HOUR_OF_DAY, 23)
            selectedCal.set(Calendar.MINUTE, 59)
            selectedCal.set(Calendar.SECOND, 59)
            selectedCal.set(Calendar.MILLISECOND, 0)
            db.detailSecInput.setText("59")
            refreshExactPickerUi()
        }
        db.detailApplyExactExpiryBtn.setOnClickListener {
            val secVal = db.detailSecInput.text?.toString()?.trim()?.toIntOrNull()
            if (secVal == null || secVal !in 0..59) {
                toast("Enter seconds between 00 and 59")
                return@setOnClickListener
            }
            selectedCal.set(Calendar.SECOND, secVal)
            selectedCal.set(Calendar.MILLISECOND, 0)
            val chosenExpiry = selectedCal.timeInMillis
            dialog.dismiss()
            setMembershipExact(user, chosenExpiry)
        }

        // Load Referral profile & referred drivers live from RTDB
        db.detailRefCode.stylePill(color(R.color.adm_blue), radiusDp = 8)
        io.execute {
            val profile = ReferralRepo.fetchUserProfile(user.email).getOrNull()
            runUi {
                if (!dialog.isShowing || isFinishing || isDestroyed) return@runUi
                db.detailReferralList.removeAllViews()
                if (profile == null) {
                    db.detailRefCode.text = "Code: —"
                    db.detailRefBy.text = "Referred by: None / Old app"
                    db.detailRefTotal.text = "0"
                    db.detailRefClaimed.text = "0d (0)"
                    db.detailRefPending.text = "0"
                    db.detailReferralStatus.text = "No referral record yet for this driver."
                } else {
                    db.detailRefCode.text = if (profile.code.isNotBlank()) "Code: ${profile.code}" else "Code: —"
                    val joinedLine = when {
                        profile.referredByCode.isNotBlank() && profile.referredByEmail.isNotBlank() ->
                            "Joined using code ${profile.referredByCode} (${profile.referredByEmail})"
                        profile.referredByCode.isNotBlank() -> "Joined using code ${profile.referredByCode}"
                        else -> "Joined directly (no referral code used)"
                    }
                    val trialSuffix = if (profile.welcomeBonusUntil > 0L) {
                        "\n🎁 1-Day Referral Trial till ${AdminFormat.dateTimeSec(profile.welcomeBonusUntil)}"
                    } else ""
                    db.detailRefBy.text = "$joinedLine$trialSuffix"
                    val total = profile.invites.size
                    val rewarded = profile.invites.filter { it.status == "REWARDED" }
                    val pending = total - rewarded.size
                    val daysClaimed = rewarded.size * ReferralRepo.REFERRAL_BONUS_DAYS
                    db.detailRefTotal.text = total.toString()
                    db.detailRefClaimed.text = "+${daysClaimed}d (${rewarded.size})"
                    db.detailRefPending.text = pending.toString()
                    db.detailReferralStatus.text = if (profile.invites.isEmpty()) {
                        "Driver has not referred anyone yet."
                    } else {
                        "Referred drivers list (${profile.invites.size}):"
                    }
                    profile.invites.forEachIndexed { idx, inv ->
                        val itemCard = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setBackgroundResource(R.drawable.bg_adm_chip_idle)
                            setPadding(dp(10), dp(8), dp(10), dp(8))
                        }
                        val isRewarded = inv.status == "REWARDED"
                        itemCard.addView(TextView(this).apply {
                            text = "${idx + 1}. ${inv.refereeName} · ${inv.refereeEmail}"
                            textSize = 12f
                            setTextColor(color(R.color.adm_text))
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        })
                        val regAt = if (inv.registeredAt > 0L) AdminFormat.dateTimeSec(inv.registeredAt) else "—"
                        val stLine = if (isRewarded) {
                            val rewAt = if (inv.rewardedAt > 0L) " on ${AdminFormat.dateTimeSec(inv.rewardedAt)}" else ""
                            "✅ +${ReferralRepo.REFERRAL_BONUS_DAYS} Days Claimed$rewAt"
                        } else {
                            "⏳ Pending first recharge"
                        }
                        itemCard.addView(TextView(this).apply {
                            text = "Joined: $regAt\n$stLine"
                            textSize = 11f
                            setTextColor(color(if (isRewarded) R.color.adm_green else R.color.adm_amber))
                            setPadding(0, dp(2), 0, 0)
                        })
                        db.detailReferralList.addView(
                            itemCard,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = if (idx == 0) 0 else dp(6) }
                        )
                    }
                }
            }
        }

        db.detailPlanBtn.setOnClickListener { dialog.dismiss(); pickPlan(user, extend = user.renewalAt > now) }
        db.detailEditBtn.setOnClickListener { dialog.dismiss(); showUserForm(user) }
        db.detailMoreActionsBtn.setOnClickListener { dialog.dismiss(); showManageSheet(user) }
        db.detailCloseBtn.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun setMembershipExact(user: RegisteredUser, chosenExpiryMs: Long) {
        val now = System.currentTimeMillis()
        val start = when {
            chosenExpiryMs <= now -> (chosenExpiryMs - 60_000L).coerceAtLeast(1L)
            user.subscriptionStartAt in 1 until chosenExpiryMs -> user.subscriptionStartAt
            else -> now
        }
        mutate("Exact expiry updated: ${AdminFormat.dateTimeSec(chosenExpiryMs)}") { token ->
            val adminEmail = AuthSession.email(this)
            val err = FirebaseUserRepo.setSubscription(token, adminEmail, user.email, start, chosenExpiryMs)
            if (err == null && chosenExpiryMs > now) {
                ReferralRepo.grantFirstActivationBonusIfEligible(token, adminEmail, user.email, user.username, now)
            }
            err
        }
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
        val verb = if (extend) "added to" else "activated for"
        mutate("${plan.label} (₹${plan.priceRs}) $verb ${user.email}") { token ->
            val adminEmail = AuthSession.email(this)
            val base = if (extend && user.renewalAt > start) user.renewalAt else start
            val expiry = ProPlans.expiryFrom(base, plan.days)
            val err = FirebaseUserRepo.setSubscription(token, adminEmail, user.email, start, expiry)
            if (err == null) {
                ReferralRepo.grantFirstActivationBonusIfEligible(token, adminEmail, user.email, user.username, now)
            }
            err
        }
    }

    private fun setMembership(user: RegisteredUser, chosenExpiry: Long) {
        val now = System.currentTimeMillis()
        val start = now
        val expiry = AdminTime.endOfDay(chosenExpiry)
        mutate("Pro expiry updated for ${user.email}") { token ->
            val adminEmail = AuthSession.email(this)
            val err = FirebaseUserRepo.setSubscription(token, adminEmail, user.email, start, expiry)
            if (err == null) {
                ReferralRepo.grantFirstActivationBonusIfEligible(token, adminEmail, user.email, user.username, now)
            }
            err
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
        else "Update driver contact details (unlimited devices enabled)."
        f.formSave.text = if (isNew) "Create driver" else "Save changes"
        f.formNewUserGroup.visibility = if (isNew) View.VISIBLE else View.GONE
        f.formResetDevice.visibility = View.GONE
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

    private fun chooseDate(
        initial: Long,
        minDateMs: Long? = null,
        maxDateMs: Long? = null,
        chosen: (Long) -> Unit
    ) {
        val cal = Calendar.getInstance().apply { timeInMillis = initial }
        val picker = DatePickerDialog(this, { _, year, month, day ->
            chosen(Calendar.getInstance().apply {
                set(year, month, day, 0, 0, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
        minDateMs?.let { picker.datePicker.minDate = it }
        maxDateMs?.let { picker.datePicker.maxDate = it }
        picker.show()
    }

    // ════════════════════════════════════════════════════════
    //  Bookings tab
    // ════════════════════════════════════════════════════════
    private fun renderBookingChips() {
        b.adminBookingPeriodGroup.removeAllViews()
        val now = System.currentTimeMillis()
        AdminBookingsHelper.VISIBLE_7D_DATE_FILTERS.forEach { df ->
            val active = df == bookingCriteria.dateFilter
            val label = if (df == BookingDateFilter.CUSTOM && bookingCriteria.customDayStartMs > 0L && active) {
                SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(bookingCriteria.customDayStartMs))
            } else {
                df.label
            }
            val pill = bookingDatePill(label, active) {
                if (df == BookingDateFilter.CUSTOM) {
                    val initial = bookingCriteria.customDayStartMs.takeIf { it > 0L } ?: now
                    chooseDate(
                        initial = initial,
                        minDateMs = AdminTime.retentionCutoff7d(now),
                        maxDateMs = AdminTime.endOfDay(now)
                    ) { chosenDay ->
                        bookingCriteria = bookingCriteria.copy(
                            dateFilter = BookingDateFilter.CUSTOM,
                            customDayStartMs = AdminTime.dayStart(chosenDay)
                        )
                        renderBookingChips()
                        renderBookings()
                    }
                } else {
                    bookingCriteria = bookingCriteria.copy(dateFilter = df)
                    renderBookingChips()
                    renderBookings()
                }
            }
            b.adminBookingPeriodGroup.addView(pill)
        }
    }

    private fun bookingDatePill(label: String, active: Boolean, onClick: () -> Unit): LinearLayout {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(if (active) R.drawable.bg_adm_chip_active_cyan else R.drawable.bg_adm_chip_idle)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }
        val icon = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_adm_calendar)
            setColorFilter(if (active) android.graphics.Color.parseColor("#041128") else android.graphics.Color.parseColor("#CBD5E1"))
        }
        pill.addView(icon, LinearLayout.LayoutParams(dp(14), dp(14)))
        pill.addView(TextView(this).apply {
            text = label
            setTextColor(if (active) android.graphics.Color.parseColor("#041128") else android.graphics.Color.parseColor("#E2E8F0"))
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(6), 0, 0, 0)
        })
        pill.setOnClickListener {
            animatePress(pill)
            onClick()
        }
        return pill
    }

    private fun animatePress(v: View) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
        v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(75L).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
        }.start()
    }

    private fun visibleBookings(now: Long): List<Booking> {
        val resolver = AdminAnalytics.nameResolver(users)
        return AdminBookingsHelper.filterAndSort(bookings, bookingCriteria, resolver, now)
    }

    private fun updateAdminSkeletons() {
        val showUsersSkel = usersLoading && users.isEmpty()
        val showBookingsSkel = bookingsLoading && bookings.isEmpty()
        val showDashSkel = showUsersSkel && showBookingsSkel

        SkeletonPulse.setVisible(b.adminDashboardSkeleton, showDashSkel)
        SkeletonPulse.setVisible(b.adminUsersSkeleton, showUsersSkel)
        b.adminUsersList.visibility = if (showUsersSkel) View.INVISIBLE else View.VISIBLE
        if (showUsersSkel) b.adminUsersEmpty.visibility = View.GONE

        SkeletonPulse.setVisible(b.adminBookingsSkeleton, showBookingsSkel)
        b.adminBookingsList.visibility = if (showBookingsSkel) View.INVISIBLE else View.VISIBLE
        if (showBookingsSkel) b.adminBookingsEmpty.visibility = View.GONE

        SkeletonPulse.setVisible(b.adminRevenueSkeleton, showBookingsSkel)
        SkeletonPulse.setVisible(
            b.adminMessagesSkeleton,
            announcementLoading && b.adminPublishedMessageCard.visibility != View.VISIBLE
        )
    }

    private fun renderBookings() {
        updateAdminSkeletons()
        val now = System.currentTimeMillis()
        val resolver = AdminAnalytics.nameResolver(users)
        val photoByEmail = users.associate { AuthValidator.normalizeEmail(it.email) to it.photoUrl }
        val rows = visibleBookings(now)
        val metrics = AdminBookingsHelper.computeMetrics(rows)

        b.adminBookingStatTotal.text = metrics.totalBookings.toString()
        b.adminBookingStatEarnings.text = AdminFormat.money(metrics.totalEarnings)
        b.adminBookingStatCompleted.text = metrics.completedCount.toString()
        b.adminBookingStatCancelled.text = metrics.cancelledCount.toString()

        val hasExtraFilters = bookingCriteria.appFilter.isNotBlank() || bookingCriteria.sort != BookingSort.LATEST
        b.adminBookingFilterBadge.visibility = if (hasExtraFilters) View.VISIBLE else View.GONE
        if (hasExtraFilters) {
            val parts = ArrayList<String>(2)
            if (bookingCriteria.appFilter.isNotBlank()) parts.add("App: ${bookingCriteria.appFilter}")
            if (bookingCriteria.sort != BookingSort.LATEST) parts.add("Sort: ${bookingCriteria.sort.label}")
            b.adminBookingActiveFilterChip.text = parts.joinToString("  ·  ")
            b.adminBookingActiveFiltersRow.visibility = View.VISIBLE
        } else {
            b.adminBookingActiveFiltersRow.visibility = View.GONE
        }

        val list = mutableListOf<BookingRow>()
        if (bookingCriteria.sort == BookingSort.HIGHEST_FARE) {
            if (rows.isNotEmpty()) {
                list += BookingRow.Header("Highest Fare", rows.size, metrics.totalEarnings)
                rows.forEach { booking ->
                    val photo = photoByEmail[AuthValidator.normalizeEmail(booking.driverEmail)].orEmpty()
                    list += BookingRow.Item(booking, resolver(booking.driverEmail), photo)
                }
            }
        } else {
            rows.groupBy { if (it.bookedAt > 0L) AdminTime.dayStart(it.bookedAt) else null }
                .entries.sortedByDescending { it.key ?: Long.MIN_VALUE }
                .forEach { (day, items) ->
                    list += BookingRow.Header(
                        day?.let { AdminFormat.dayLabel(it, now) } ?: "Date unavailable",
                        items.size, items.sumOf { AdminAnalytics.fare(it) }
                    )
                    items.sortedByDescending { it.bookedAt }.forEach { booking ->
                        val photo = photoByEmail[AuthValidator.normalizeEmail(booking.driverEmail)].orEmpty()
                        list += BookingRow.Item(booking, resolver(booking.driverEmail), photo)
                    }
                }
        }
        bookingAdapter.submitList(list)

        b.adminBookingsSummary.text = "📊  ${AdminFormat.plural(metrics.totalBookings, "booking")} · ${AdminFormat.money(metrics.totalEarnings)}"
        val showEmpty = rows.isEmpty() && !(bookingsLoading && bookings.isEmpty())
        b.adminBookingsEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
        val periodName = if (bookingCriteria.dateFilter == BookingDateFilter.CUSTOM && bookingCriteria.customDayStartMs > 0L) {
            AdminFormat.date(bookingCriteria.customDayStartMs)
        } else {
            bookingCriteria.dateFilter.label.lowercase()
        }
        b.adminBookingsEmpty.text = bookingsError ?: when {
            bookings.isEmpty() -> "No confirmed bookings in the last 7 days."
            else -> "No bookings matched for $periodName."
        }
    }

    private fun showBookingFilterSheet() {
        val sheet = BottomSheetDialog(this)
        val fb = com.vasant.cab.databinding.DialogAdminBookingFiltersBinding.inflate(layoutInflater)
        sheet.setContentView(fb.root)
        sheet.setOnShowListener {
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        var draftApp = bookingCriteria.appFilter
        var draftSort = bookingCriteria.sort

        fun renderFilterPills() {
            fb.filterPlatformGroup.removeAllViews()
            val platforms = listOf("" to "All Apps") + AdminBookingsHelper.SUPPORTED_PLATFORMS.map { it to it }
            platforms.forEach { (value, label) ->
                val selected = draftApp.equals(value, ignoreCase = true)
                fb.filterPlatformGroup.addView(TextView(this).apply {
                    text = label
                    textSize = 12.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (selected) android.graphics.Color.parseColor("#041128") else android.graphics.Color.WHITE)
                    setBackgroundResource(if (selected) R.drawable.bg_adm_chip_active_cyan else R.drawable.bg_adm_chip_idle)
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                    setOnClickListener {
                        draftApp = value
                        renderFilterPills()
                    }
                })
            }

            fb.filterSortGroup.removeAllViews()
            BookingSort.values().forEach { sortOption ->
                val selected = draftSort == sortOption
                fb.filterSortGroup.addView(TextView(this).apply {
                    text = sortOption.label
                    textSize = 12.5f
                    gravity = android.view.Gravity.CENTER
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (selected) android.graphics.Color.parseColor("#041128") else android.graphics.Color.WHITE)
                    setBackgroundResource(if (selected) R.drawable.bg_adm_chip_active_cyan else R.drawable.bg_adm_chip_idle)
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (sortOption == BookingSort.LATEST) marginEnd = dp(8)
                    }
                    setOnClickListener {
                        draftSort = sortOption
                        renderFilterPills()
                    }
                })
            }
        }

        renderFilterPills()
        fb.filterCustomDateBtn.text = if (bookingCriteria.dateFilter == BookingDateFilter.CUSTOM && bookingCriteria.customDayStartMs > 0L) {
            "Custom Date: ${AdminFormat.date(bookingCriteria.customDayStartMs)}"
        } else {
            "Pick Custom Date..."
        }
        fb.filterCustomDateBtn.setOnClickListener {
            val initial = bookingCriteria.customDayStartMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            chooseDate(initial) { chosen ->
                bookingCriteria = bookingCriteria.copy(
                    dateFilter = BookingDateFilter.CUSTOM,
                    customDayStartMs = AdminTime.dayStart(chosen),
                    appFilter = draftApp,
                    sort = draftSort
                )
                sheet.dismiss()
                renderBookingChips()
                renderBookings()
            }
        }
        fb.filterResetBtn.setOnClickListener {
            bookingCriteria = BookingFilterCriteria(query = bookingCriteria.query)
            sheet.dismiss()
            renderBookingChips()
            renderBookings()
        }
        fb.filterDoneBtn.setOnClickListener {
            bookingCriteria = bookingCriteria.copy(appFilter = draftApp, sort = draftSort)
            sheet.dismiss()
            renderBookingChips()
            renderBookings()
        }
        sheet.show()
    }

    private fun showBookingDetailsSheet(booking: Booking, driverName: String) {
        val sheet = BottomSheetDialog(this)
        val db = com.vasant.cab.databinding.DialogAdminBookingDetailsBinding.inflate(layoutInflater)
        sheet.setContentView(db.root)
        sheet.setOnShowListener {
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        val status = AdminBookingsHelper.resolveStatus(booking)
        val (statusLabel, statusColor) = when (status) {
            BookingStatus.CONFIRMED -> "✓ Confirmed" to android.graphics.Color.parseColor("#4ADE80")
            BookingStatus.COMPLETED -> "✓ Completed" to android.graphics.Color.parseColor("#4ADE80")
            BookingStatus.CANCELLED -> "✕ Cancelled" to android.graphics.Color.parseColor("#EF4444")
            BookingStatus.PENDING -> "⏳ Pending" to android.graphics.Color.parseColor("#FACC15")
        }
        db.detailBookingFare.text = AdminFormat.money(booking.fare)
        db.detailBookingStatus.text = statusLabel
        db.detailBookingStatus.stylePill(statusColor, radiusDp = 14)
        if (booking.speedMs > 0L) {
            db.detailBookingSpeed.visibility = View.VISIBLE
            db.detailBookingSpeed.text = "⚡ Accepted in ${booking.speedMs} ms"
            db.detailBookingSpeed.stylePill(android.graphics.Color.parseColor("#38BDF8"), radiusDp = 12)
        } else {
            db.detailBookingSpeed.visibility = View.GONE
        }
        db.detailBookingTime.text = if (booking.bookedAt > 0L) {
            "${AdminFormat.date(booking.bookedAt)} · ${AdminFormat.time(booking.bookedAt)}"
        } else {
            "Confirmation time unavailable"
        }

        val matchedUser = users.firstOrNull {
            AuthValidator.normalizeEmail(it.email) == AuthValidator.normalizeEmail(booking.driverEmail)
        }
        db.detailDriverAvatar.text = AdminFormat.initial(driverName)
        db.detailDriverAvatar.styleAvatar(android.graphics.Color.parseColor("#38BDF8"))
        AdminAvatarLoader.load(matchedUser?.photoUrl, db.detailDriverPhoto)
        db.detailDriverName.text = driverName
        db.detailDriverEmail.text = booking.driverEmail.ifBlank { "Email unavailable" }

        val metaParts = listOfNotNull(
            matchedUser?.mobile?.takeIf { it.isNotBlank() }?.let { "📞 $it" },
            matchedUser?.vehicleNo?.takeIf { it.isNotBlank() }?.let { "🚘 $it" }
        )
        if (metaParts.isNotEmpty()) {
            db.detailDriverVehicleMobile.visibility = View.VISIBLE
            db.detailDriverVehicleMobile.text = metaParts.joinToString("   ·   ")
        }

        val appName = AdminAnalytics.canonicalApp(booking.app)
        db.detailBookingAppName.text = appName
        val assetFile = AdminAssetIcons.assetFileFor(booking.app)
        val appBmp = assetFile?.let { AdminAssetIcons.get(this, it) }
        if (appBmp != null) {
            db.detailBookingAppIcon.setImageBitmap(appBmp)
            db.detailBookingAppIcon.visibility = View.VISIBLE
        } else {
            db.detailBookingAppIcon.visibility = View.GONE
        }

        db.detailPickupAddress.text = "🟢 Pickup: ${booking.pickupAddr.trim().ifEmpty { "Not captured" }}"
        db.detailDropAddress.text = "📍 Drop: ${booking.dropAddr.trim().ifEmpty { "Not captured" }}"
        val distList = ArrayList<String>(2)
        if (booking.pickupKm >= 0.0) distList.add("Pickup: ${String.format(Locale.US, "%.1f", booking.pickupKm)} km")
        if (booking.tripKm >= 0.0) distList.add("Trip Distance: ${String.format(Locale.US, "%.1f", booking.tripKm)} km")
        db.detailDistances.text = if (distList.isNotEmpty()) "🛣  ${distList.joinToString("  ·  ")}" else "🛣  Distance unavailable"

        if (matchedUser != null && matchedUser.mobile.isNotBlank()) {
            db.detailCallDriverBtn.visibility = View.VISIBLE
            db.detailCallDriverBtn.setOnClickListener {
                sheet.dismiss()
                dial(matchedUser)
            }
        }
        db.detailShareBtn.setOnClickListener {
            val summary = buildString {
                appendLine("RideHelper Booking Details")
                appendLine("Driver: $driverName (${booking.driverEmail})")
                appendLine("App: $appName · Status: ${status.label}")
                if (booking.speedMs > 0L) appendLine("Accept Speed: ${booking.speedMs} ms")
                appendLine("Fare: ${AdminFormat.money(booking.fare)}")
                if (booking.bookedAt > 0L) appendLine("Time: ${AdminFormat.date(booking.bookedAt)}, ${AdminFormat.time(booking.bookedAt)}")
                appendLine("Pickup: ${booking.pickupAddr.ifBlank { "N/A" }}")
                appendLine("Drop: ${booking.dropAddr.ifBlank { "N/A" }}")
            }
            shareText("Booking Details", summary)
        }
        db.detailCloseBtn.setOnClickListener { sheet.dismiss() }
        sheet.show()
    }

    private fun exportVisibleBookings(asExcel: Boolean = false) {
        val rows = visibleBookings(System.currentTimeMillis())
        if (rows.isEmpty()) { toast("Nothing to export for this filter."); return }
        val resolver = AdminAnalytics.nameResolver(users)
        val content = if (asExcel) {
            AdminExport.bookingsExcelXml(rows, resolver)
        } else {
            AdminExport.bookingsCsv(rows, resolver)
        }
        val ext = if (asExcel) "xls" else "csv"
        val mime = if (asExcel) "application/vnd.ms-excel" else "text/csv"
        val title = if (asExcel) "Bookings Excel" else "Bookings CSV"
        runCatching {
            val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
            val outFile = java.io.File(dir, "RideHelper_Bookings_${System.currentTimeMillis()}.$ext")
            outFile.writeText(content, Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Export $title"))
        }.onFailure {
            shareText(title, content)
        }
    }

    // ════════════════════════════════════════════════════════
    //  Revenue tab
    // ════════════════════════════════════════════════════════
    private fun renderRevenueChips() {
        b.adminRevenuePeriodGroup.removeAllViews()
        listOf(Period.TODAY, Period.YESTERDAY, Period.WEEK, Period.ALL).forEach { period ->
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
        val allActive = if (unarchivedOldBookings.isEmpty()) bookings else {
            (bookings + unarchivedOldBookings).distinctBy { it.id.ifBlank { "${it.driverEmail}|${it.app}|${it.bookedAt}|${it.fare}" } }
        }
        val allTimeRevenue = users.sumOf { it.archivedEarnings.coerceAtLeast(0.0) } +
            globalArchiveTotals.unattributedEarnings.coerceAtLeast(0.0) +
            allActive.sumOf { AdminAnalytics.fare(it) }
        val allTimeRides = (users.sumOf { it.archivedRides.coerceAtLeast(0L) } +
            globalArchiveTotals.unattributedRides.coerceAtLeast(0L) +
            allActive.size.toLong()).toInt()
        b.adminRevToday.text = AdminFormat.money(today)
        b.adminRevTodaySub.text = AdminFormat.plural(todayRides, "ride")
        b.adminRevYesterday.text = AdminFormat.money(yesterday)
        b.adminRevYesterdaySub.text = AdminFormat.plural(yesterdayRides, "ride")
        b.adminRevWeek.text = AdminFormat.money(week)
        b.adminRevWeekSub.text = "${AdminFormat.plural(weekRides, "ride")} · avg ${AdminFormat.short(if (weekRides > 0) week / weekRides else 0.0)}"
        b.adminRevMonth.text = AdminFormat.money(allTimeRevenue)
        b.adminRevMonthSub.text = AdminFormat.plural(allTimeRides, "total ride")

        // Ranking for the chosen period: Game-style Top 1-3 Podium + #4..50 rows
        val totals = AdminAnalytics.driverTotalsWithArchived(users, bookings, revenuePeriod, now, resolver, unarchivedOldBookings)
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
        val photoByEmail = users.associate { AuthValidator.normalizeEmail(it.email) to it.photoUrl }
        val remaining = totals.drop(3).take(47)
        rankAdapter.submitList(remaining.mapIndexed { i, d ->
            val photoUrl = photoByEmail[AuthValidator.normalizeEmail(d.email)].orEmpty()
            AdminRowModel(
                key = d.email, rank = "#${i + 4}", title = d.name,
                subtitle = AdminFormat.plural(d.rides, "ride"), value = AdminFormat.money(d.total),
                valueColor = color(R.color.adm_green), fraction = (d.total / best * 100).toInt(),
                photoUrl = photoUrl, showAvatar = true
            )
        })
        val periodTotal = if (revenuePeriod == Period.ALL) allTimeRevenue else totals.sumOf { it.total }
        val periodRides = if (revenuePeriod == Period.ALL) allTimeRides else totals.sumOf { it.rides }
        b.adminRevenueRankSummary.text = "${revenuePeriod.label}: ${AdminFormat.money(periodTotal)} · " +
            "${AdminFormat.plural(periodRides, "ride")} · ${AdminFormat.plural(totals.size, "driver")}"
        b.adminDriverRevenueList.visibility = if (remaining.isEmpty()) View.GONE else View.VISIBLE
        b.adminRevenueEmpty.visibility = if (totals.isEmpty()) View.VISIBLE else View.GONE
        b.adminRevenueEmpty.text = bookingsError
            ?: "No confirmed rides for ${revenuePeriod.label.lowercase()}."

        renderArchive(now)
    }

    private fun renderArchive(now: Long) {
        val todayStart = AdminTime.dayStart(now)
        val combined = if (unarchivedOldBookings.isEmpty()) bookings else {
            (bookings + unarchivedOldBookings).distinctBy { it.id.ifBlank { "${it.driverEmail}|${it.app}|${it.bookedAt}|${it.fare}" } }
        }
        val pastDays = combined.filter { it.bookedAt > 0L && AdminTime.dayStart(it.bookedAt) < todayStart }
            .groupBy { AdminTime.dayStart(it.bookedAt) }
            .entries.sortedByDescending { it.key }
            .take(14)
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
    }

    private fun showSpeedTuningDialog() {
        val current = RemoteSpeedConfig.loadAndApply(this)
        val dialog = BottomSheetDialog(this)
        val inputs = mutableMapOf<String, EditText>()
        val inset = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_adm_sheet)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.9f).toInt()
            )
        }
        val status = TextView(this).apply {
            text = "Loading cloud settings…"
            textSize = 11f
            stylePill(color(R.color.adm_amber))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, dp(18), inset, dp(12))
        }
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleColumn.addView(TextView(this).apply {
            text = "LIVE CONTROL CENTER"
            textSize = 10f
            letterSpacing = 0.12f
            setTextColor(color(R.color.adm_blue))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        titleColumn.addView(TextView(this).apply {
            text = "Trip speed tuning"
            textSize = 22f
            setTextColor(color(R.color.adm_text))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(3), 0, 0)
        })
        heading.addView(titleColumn)
        heading.addView(TextView(this).apply {
            text = "×"
            textSize = 28f
            gravity = android.view.Gravity.CENTER
            setTextColor(color(R.color.adm_text_dim))
            contentDescription = "Close speed tuning"
            setPadding(dp(12), 0, dp(4), dp(4))
            setOnClickListener { dialog.dismiss() }
        })
        header.addView(heading)
        header.addView(TextView(this).apply {
            text = "Tune retry timing and tap duration separately for each ride app."
            textSize = 13f
            setTextColor(color(R.color.adm_text_dim))
            setPadding(0, dp(6), 0, dp(12))
        })
        header.addView(status)
        root.addView(header)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(inset, dp(4), inset, dp(14))
        }
        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            addView(content)
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        data class SpeedField(
            val key: String,
            val label: String,
            val value: String,
            val unit: String,
            val range: String
        )

        fun field(spec: SpeedField): View {
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(TextView(this).apply {
                text = spec.label
                textSize = 11f
                setTextColor(color(R.color.adm_text_dim))
                maxLines = 1
            })
            val entry = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(color(R.color.adm_surface_alt))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), color(R.color.adm_stroke))
                }
                setPadding(dp(10), 0, dp(10), 0)
            }
            val edit = EditText(this).apply {
                setText(spec.value)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                textSize = 15f
                setTextColor(color(R.color.adm_text))
                setPadding(0, dp(10), dp(4), dp(10))
                background = null
                isSingleLine = true
                filters = arrayOf(android.text.InputFilter.LengthFilter(5))
            }
            inputs[spec.key] = edit
            entry.addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            entry.addView(TextView(this).apply {
                text = spec.unit
                textSize = 11f
                setTextColor(color(R.color.adm_text_dim))
            })
            column.addView(entry, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(5)
            })
            column.addView(TextView(this).apply {
                text = spec.range
                textSize = 9f
                setTextColor(color(R.color.adm_text_dim))
                setPadding(0, dp(3), 0, 0)
            })
            return column
        }

        fun addPlatformCard(name: String, initial: String, accent: Int, rows: List<List<SpeedField>>) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_adm_card)
                setPadding(dp(14), dp(14), dp(14), dp(12))
            }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(this).apply {
                text = initial
                textSize = 16f
                gravity = android.view.Gravity.CENTER
                setTextColor(accent)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(color(R.color.adm_surface_alt))
                }
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
            })
            titleRow.addView(TextView(this).apply {
                text = name
                textSize = 15f
                setTextColor(accent)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(titleRow)
            rows.forEachIndexed { rowIndex, specs ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.TOP
                }
                specs.forEachIndexed { index, spec ->
                    val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    if (index > 0) params.marginStart = dp(8)
                    row.addView(field(spec), params)
                }
                card.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = if (rowIndex == 0) dp(14) else dp(10) })
            }
            content.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) })
        }

        fun ms(key: String, label: String, value: Long, range: String) =
            SpeedField(key, label, value.toString(), "ms", range)
        fun taps(key: String, value: Int, range: String) =
            SpeedField(key, "Max retries", value.toString(), "taps", range)

        addPlatformCard("Uber", "U", color(R.color.adm_green), listOf(
            listOf(
                ms("uberGap", "Retry gap", current.uberGapMs, "10–500 ms"),
                ms("uberHold", "Tap hold", current.uberHoldMs.toLong(), "8–120 ms"),
                taps("uberMax", current.uberMaxTaps, "1–30 taps")
            ),
            listOf(ms("uberBackup", "First backup delay", current.uberBackup1Ms, "6–250 ms"))
        ))
        addPlatformCard("Ola", "O", color(R.color.adm_amber), listOf(listOf(
            ms("olaGap", "Retry gap", current.olaGapMs, "15–600 ms"),
            ms("olaHold", "Tap hold", current.olaHoldMs.toLong(), "8–120 ms"),
            taps("olaMax", current.olaMaxTaps, "1–20 taps")
        )))
        addPlatformCard("Rapido", "R", color(R.color.adm_purple), listOf(listOf(
            ms("rapidoGap", "Retry gap", current.rapidoGapMs, "10–500 ms"),
            ms("rapidoHold", "Tap hold", current.rapidoHoldMs.toLong(), "8–120 ms"),
            taps("rapidoMax", current.rapidoMaxTaps, "1–30 taps")
        )))
        addPlatformCard("Bharat Taxi", "B", color(R.color.adm_blue), listOf(listOf(
            ms("btGap", "Retry gap", current.btGapMs, "15–600 ms"),
            ms("btHold", "Tap hold", current.btHoldMs.toLong(), "8–120 ms"),
            taps("btMax", current.btMaxTaps, "1–20 taps")
        )))
        content.addView(TextView(this).apply {
            text = "These controls tune retries and touch duration. Ride detection and minimum-fare filtering are unchanged."
            textSize = 11f
            setTextColor(color(R.color.adm_text_dim))
            setPadding(dp(4), dp(2), dp(4), dp(4))
        })

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(inset, dp(10), inset, dp(16))
            setBackgroundColor(color(R.color.adm_surface))
        }
        val resetButton = com.google.android.material.button.MaterialButton(this).apply {
            text = "Defaults"
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.adm_blue))
            backgroundTintList = android.content.res.ColorStateList.valueOf(color(R.color.adm_surface_alt))
            strokeColor = android.content.res.ColorStateList.valueOf(color(R.color.adm_stroke))
            cornerRadius = dp(14)
        }
        val saveButton = com.google.android.material.button.MaterialButton(this).apply {
            text = "Save to cloud"
            isAllCaps = false
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(color(R.color.adm_bg))
            backgroundTintList = android.content.res.ColorStateList.valueOf(color(R.color.adm_green))
            cornerRadius = dp(14)
        }
        footer.addView(resetButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(8) })
        footer.addView(saveButton, LinearLayout.LayoutParams(0, dp(50), 1.5f))
        root.addView(footer)

        fun fillFields(cfg: RemoteSpeedConfig) {
            inputs["uberGap"]?.setText(cfg.uberGapMs.toString())
            inputs["uberHold"]?.setText(cfg.uberHoldMs.toString())
            inputs["uberMax"]?.setText(cfg.uberMaxTaps.toString())
            inputs["uberBackup"]?.setText(cfg.uberBackup1Ms.toString())
            inputs["olaGap"]?.setText(cfg.olaGapMs.toString())
            inputs["olaHold"]?.setText(cfg.olaHoldMs.toString())
            inputs["olaMax"]?.setText(cfg.olaMaxTaps.toString())
            inputs["rapidoGap"]?.setText(cfg.rapidoGapMs.toString())
            inputs["rapidoHold"]?.setText(cfg.rapidoHoldMs.toString())
            inputs["rapidoMax"]?.setText(cfg.rapidoMaxTaps.toString())
            inputs["btGap"]?.setText(cfg.btGapMs.toString())
            inputs["btHold"]?.setText(cfg.btHoldMs.toString())
            inputs["btMax"]?.setText(cfg.btMaxTaps.toString())
        }

        fun readLong(key: String): Long? {
            val edit = inputs[key] ?: return null
            val value = edit.text.toString().trim().toLongOrNull()
            if (value == null) {
                edit.error = "Enter a whole number"
                edit.requestFocus()
            }
            return value
        }
        fun readInt(key: String): Int? {
            val edit = inputs[key] ?: return null
            val value = edit.text.toString().trim().toIntOrNull()
            if (value == null) {
                edit.error = "Enter a whole number"
                edit.requestFocus()
            }
            return value
        }
        fun persist(cfg: RemoteSpeedConfig, successText: String) {
            val safe = cfg.clamped()
            RemoteSpeedConfig.saveAndApply(this, safe)
            status.text = "Applying settings and syncing to cloud…"
            saveButton.isEnabled = false
            resetButton.isEnabled = false
            beginLoad()
            authed(onError = {
                endLoad()
                runUi {
                    status.text = "Cloud sync failed · local settings applied"
                    saveButton.isEnabled = true
                    resetButton.isEnabled = true
                }
            }) { token ->
                val error = FirebaseUserRepo.setSpeedConfig(token, AuthSession.email(this), safe)
                runUi {
                    endLoad()
                    if (error == null) {
                        toast(successText)
                        dialog.dismiss()
                    } else {
                        status.text = "Cloud sync failed · local settings applied"
                        saveButton.isEnabled = true
                        resetButton.isEnabled = true
                        toast(error)
                    }
                }
            }
        }

        saveButton.setOnClickListener {
            val cfg = RemoteSpeedConfig(
                uberGapMs = readLong("uberGap") ?: return@setOnClickListener,
                uberHoldMs = readInt("uberHold") ?: return@setOnClickListener,
                uberMaxTaps = readInt("uberMax") ?: return@setOnClickListener,
                uberBackup1Ms = readLong("uberBackup") ?: return@setOnClickListener,
                olaGapMs = readLong("olaGap") ?: return@setOnClickListener,
                olaHoldMs = readInt("olaHold") ?: return@setOnClickListener,
                olaMaxTaps = readInt("olaMax") ?: return@setOnClickListener,
                rapidoGapMs = readLong("rapidoGap") ?: return@setOnClickListener,
                rapidoHoldMs = readInt("rapidoHold") ?: return@setOnClickListener,
                rapidoMaxTaps = readInt("rapidoMax") ?: return@setOnClickListener,
                btGapMs = readLong("btGap") ?: return@setOnClickListener,
                btHoldMs = readInt("btHold") ?: return@setOnClickListener,
                btMaxTaps = readInt("btMax") ?: return@setOnClickListener
            )
            persist(cfg, if (cfg != cfg.clamped()) "Saved with safe timing limits." else "Live speed tuning saved.")
        }
        resetButton.setOnClickListener {
            persist(RemoteSpeedConfig.defaults(), "Speed tuning reset to defaults.")
        }

        dialog.setContentView(root)
        dialog.setOnShowListener {
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            dialog.behavior.skipCollapsed = true
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()

        authed(onError = {
            runUi { status.text = "Using saved device settings · cloud unavailable" }
        }) { token ->
            val result = FirebaseUserRepo.fetchSpeedConfig(token)
            runUi {
                result.onSuccess { remote ->
                    if (dialog.isShowing) {
                        fillFields(remote)
                        status.text = "Cloud settings loaded"
                    }
                }.onFailure {
                    if (dialog.isShowing) status.text = "Using saved device settings · cloud unavailable"
                }
            }
        }
    }

    private fun saveMessage(active: Boolean) {
        val message = b.adminMessageInput.text?.toString().orEmpty().trim()
        val alert = b.adminMessageAlert.isChecked
        val mandatory = active && b.adminMandatoryUpdateSwitch.isChecked
        if (active && message.isBlank() && !mandatory) { toast("Write a message first."); return }
        beginLoad()
        val updateTargeted = active && mandatory
        if (updateTargeted) {
            com.vasant.cab.update.AppUpdater.checkLatest(this) { updRes ->
                val latestVer = updRes.getOrNull()?.versionName?.trim().orEmpty()
                    .ifBlank { com.vasant.cab.update.AppUpdater.currentVersionName(this) }
                val finalMessage = message.ifBlank {
                    "Mandatory update Ver. $latestVer is required. Please install now to continue using Ride Helper."
                }
                if (finalMessage != message) {
                    b.adminMessageInput.setText(finalMessage)
                }
                publishAnnouncementMessage(active, finalMessage, alert, mandatory = mandatory, minVer = latestVer)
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
                    showPublishedMessage(if (active) message else "", active, minVer)
                }
            }
        }
    }

    private fun showPublishedMessage(message: String, active: Boolean, minVer: String = "") {
        b.adminPublishedMessageText.text = if (active && message.isNotBlank() && minVer.isNotBlank()) {
            "$message\n\nTarget: Only older versions below v$minVer"
        } else {
            message
        }
        b.adminPublishedMessageCard.visibility =
            if (active && message.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun loadAnnouncement() {
        announcementLoading = true
        updateAdminSkeletons()
        authed(onError = {
            announcementLoading = false
            updateAdminSkeletons()
        }) { token ->
            val res = FirebaseUserRepo.fetchAnnouncement(token)
            runUi {
                announcementLoading = false
                res.onSuccess { announcement ->
                    showPublishedMessage(announcement.message, announcement.active, announcement.minAppVersion)
                    b.adminMessageAlert.isChecked = announcement.active && announcement.showAlert
                    b.adminMandatoryUpdateSwitch.isChecked = announcement.active && announcement.mandatoryUpdate
                }
                updateAdminSkeletons()
            }
        }
    }

    private fun refreshTelemetry(userTriggered: Boolean = false) {
        if (!::b.isInitialized) return
        telemetryLoading = true
        b.adminTelemetryLoader.visibility = View.VISIBLE
        b.adminTelemetryRefresh.isEnabled = false
        if (telemetryEvents.isEmpty()) b.adminTelemetrySummary.text = "Loading driver ride telemetry..."
        authed(onError = {
            telemetryLoading = false
            b.adminTelemetryLoader.visibility = View.GONE
            b.adminTelemetryRefresh.isEnabled = true
            if (userTriggered) toast("Session expired. Please sign in again.")
        }) { token ->
            val res = FirebaseUserRepo.listTelemetryEvents(token, AuthSession.email(this))
            runUi {
                telemetryLoading = false
                b.adminTelemetryLoader.visibility = View.GONE
                b.adminTelemetryRefresh.isEnabled = true
                res.onSuccess { list ->
                    telemetryEvents = list
                    telemetryLoadedAt = System.currentTimeMillis()
                    renderTelemetrySection()
                    if (userTriggered) toast("Loaded ${list.size} telemetry events")
                }.onFailure { err ->
                    val msg = ConnectivityMonitor.friendlyNetworkError(this, err)
                    b.adminTelemetrySummary.text = "Telemetry error: $msg"
                    if (userTriggered) toast(msg)
                }
            }
        }
    }

    private fun renderTelemetryChips() {
        val filters = listOf(
            "ALL" to "All",
            "MISSED" to "Missed",
            "ACCEPTED" to "Accepted",
            "CRASH" to "Crashes",
            "LOGIC" to "Logic Errors",
            "Ola" to "Ola",
            "Rapido" to "Rapido",
            "Uber" to "Uber",
            "SLOW" to "Slow >80ms"
        )
        b.adminTelemetryFilterChips.removeAllViews()
        filters.forEach { (key, label) ->
            b.adminTelemetryFilterChips.addView(filterChip(label, telemetryFilter == key) {
                telemetryFilter = key
                renderTelemetryChips()
                renderTelemetrySection()
            })
        }
    }

    private fun isTelemetryMissed(reason: String): Boolean {
        return reason.contains("unavailable", ignoreCase = true) ||
            reason.contains("expired", ignoreCase = true) ||
            reason.contains("vanished", ignoreCase = true) ||
            reason.contains("failed", ignoreCase = true) ||
            reason.contains("remained on screen", ignoreCase = true) ||
            reason.contains("without confirmation", ignoreCase = true) ||
            reason.contains("stayed up", ignoreCase = true)
    }

    private fun isSlowTelemetry(reason: String, dispatchMs: Long): Boolean {
        return dispatchMs > 80L ||
            reason.startsWith("Slow ", ignoreCase = true) ||
            reason.contains("Slow tap", ignoreCase = true)
    }

    private fun renderTelemetrySection() {
        if (!::b.isInitialized) return
        val filtered = telemetryEvents.filter { ev ->
            when (telemetryFilter) {
                "ALL" -> true
                "MISSED" -> isTelemetryMissed(ev.reason)
                "ACCEPTED" -> ev.reason.startsWith("Accepted", ignoreCase = true)
                "CRASH" -> ev.reason.contains("CRASH", ignoreCase = true) || ev.app.equals("App", ignoreCase = true)
                "LOGIC" -> ev.reason.startsWith("Logic:", ignoreCase = true) ||
                    ev.reason.contains("Accessibility error", ignoreCase = true) ||
                    ev.reason.contains("failed", ignoreCase = true) ||
                    ev.reason.contains("vanished", ignoreCase = true) ||
                    ev.reason.contains("without confirmation", ignoreCase = true)
                "SLOW" -> isSlowTelemetry(ev.reason, ev.dispatchMs)
                else -> ev.app.equals(telemetryFilter, ignoreCase = true)
            }
        }
        val crashCount = telemetryEvents.count { it.reason.contains("CRASH", ignoreCase = true) || it.app.equals("App", ignoreCase = true) }
        val logicCount = telemetryEvents.count { it.reason.startsWith("Logic:", ignoreCase = true) || it.reason.contains("Accessibility error", ignoreCase = true) }
        val missedCount = telemetryEvents.count { isTelemetryMissed(it.reason) }
        val acceptedCount = telemetryEvents.count { it.reason.startsWith("Accepted", ignoreCase = true) }
        val slowCount = telemetryEvents.count { isSlowTelemetry(it.reason, it.dispatchMs) }
        val olaCount = telemetryEvents.count { it.app.equals("Ola", ignoreCase = true) }
        val rapidoCount = telemetryEvents.count { it.app.equals("Rapido", ignoreCase = true) }
        b.adminTelemetrySummary.text = if (telemetryEvents.isEmpty()) {
            "0 crashes, logic errors, or misses in last 2 days"
        } else {
            "Showing ${filtered.size} of ${telemetryEvents.size} (2d) · Crash $crashCount · Miss $missedCount · Ok $acceptedCount · Logic $logicCount · Ola $olaCount · Rapido $rapidoCount · >80ms $slowCount"
        }

        b.adminTelemetryList.removeAllViews()
        if (filtered.isEmpty()) {
            b.adminTelemetryEmpty.visibility = if (telemetryLoading) View.GONE else View.VISIBLE
            return
        }
        b.adminTelemetryEmpty.visibility = View.GONE

        val resolver = AdminAnalytics.nameResolver(users)
        val timeFmt = SimpleDateFormat("dd MMM · hh:mm:ss a", Locale.getDefault())
        filtered.take(150).forEachIndexed { idx, ev ->
            val isAccepted = ev.reason.startsWith("Accepted", ignoreCase = true)
            val isCrash = ev.reason.contains("CRASH", ignoreCase = true) || ev.app.equals("App", ignoreCase = true)
            val isLogic = ev.reason.startsWith("Logic:", ignoreCase = true) || ev.reason.contains("Accessibility error", ignoreCase = true)
            val isSlow = isSlowTelemetry(ev.reason, ev.dispatchMs)
            val isUnavailable = isCrash || isTelemetryMissed(ev.reason)
            val accent = when {
                isUnavailable -> color(R.color.adm_red)
                isAccepted -> color(R.color.adm_green)
                isLogic || isSlow -> color(R.color.adm_amber)
                else -> color(R.color.adm_blue)
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(color(R.color.adm_surface_alt))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), color(R.color.adm_stroke))
                }
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(8) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val appText = TextView(this).apply {
                val farePart = if (ev.fare > 0) " · ₹${ev.fare}" else ""
                text = "${ev.app}$farePart"
                textSize = 13f
                setTextColor(accent)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val timingPill = TextView(this).apply {
                text = "d:${ev.dispatchMs}ms · s:${ev.scanMs}ms · q:${ev.queueMs}ms"
                textSize = 10.5f
                setTextColor(if (ev.dispatchMs > 80L) color(R.color.adm_amber) else color(R.color.adm_text_dim))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            topRow.addView(appText)
            topRow.addView(timingPill)
            row.addView(topRow)

            row.addView(TextView(this).apply {
                text = ev.reason
                textSize = 12.5f
                setTextColor(color(R.color.adm_text))
                setPadding(0, dp(4), 0, dp(4))
            })

            val who = resolver(ev.driverEmail).ifBlank { ev.driverEmail.ifBlank { "Driver" } }
            val devicePart = if (ev.deviceModel.isNotBlank()) " · ${ev.deviceModel} (API ${ev.androidSdk})" else ""
            val verPart = if (ev.appVersion.isNotBlank()) " · v${ev.appVersion}" else ""
            val helperPart = if (ev.helperReady) " · Helper ON" else " · Helper OFF"
            val whenStr = if (ev.ts > 0L) timeFmt.format(Date(ev.ts)) else ""
            row.addView(TextView(this).apply {
                text = "$who$devicePart$verPart$helperPart · $whenStr"
                textSize = 11f
                setTextColor(color(R.color.adm_text_dim))
            })

            b.adminTelemetryList.addView(row)
        }
    }

    // ════════════════════════════════════════════════════════
    //  Admin Paytm-Only Payment Reader & Fast Approval
    // ════════════════════════════════════════════════════════
    private fun onAdminPaytmCreditUpdate(event: PaytmCreditEvent?) {
        if (isFinishing || isDestroyed || !::b.isInitialized) return
        renderPaytmMonitorCard()
        activeRechargePaytmUpdater?.invoke()
        if (event != null) {
            pulseSoundBoxBadge()
            val who = if (event.payerName.isNotBlank()) " from ${event.payerName}" else ""
            toast("🔊 ${event.appLabel()} ₹${event.amountRs} received$who")
            val matched = pendingRechargeRequests.firstOrNull { it.priceRs == event.amountRs }
            if (matched != null) {
                snoozedRechargeKeys.removeAll { it.startsWith("${matched.id}@") }
                maybeShowNextRechargePopup()
            }
            refreshRechargeRequests()
        }
    }

    private fun pulseSoundBoxBadge() {
        if (!::b.isInitialized) return
        b.adminSoundBoxBadgeBg.animate().cancel()
        b.adminSoundBoxBadgeBg.scaleX = 1f
        b.adminSoundBoxBadgeBg.scaleY = 1f
        b.adminSoundBoxBadgeBg.animate()
            .scaleX(1.18f)
            .scaleY(1.18f)
            .setDuration(180L)
            .withEndAction {
                if (!isFinishing && !isDestroyed && ::b.isInitialized) {
                    b.adminSoundBoxBadgeBg.animate().scaleX(1f).scaleY(1f).setDuration(220L).start()
                }
            }
            .start()
    }

    private fun renderPaytmMonitorCard() {
        if (!::b.isInitialized) return
        val enabled = isNotificationAccessEnabled()
        val credits = PaytmPaymentStore.listRecent(this)
        val recentTen = credits.take(10)
        val soundEnabled = AdminSoundBox.isEnabled(this)
        val langMode = AdminSoundBox.getLanguageMode(this)
        val resolvedLang = AdminSoundBox.resolveLanguage(this)
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        val matchedPair = pendingRechargeRequests.firstNotNullOfOrNull { req ->
            PaytmPaymentStore.findMatchForRequest(this, req.priceRs, req.requestedAt)?.let { credit ->
                req to credit
            }
        }

        // Control strip: Voice ON/OFF, Language (Auto/Hindi/EN), Test
        b.adminSoundBoxAudioToggle.text = if (soundEnabled) "🔊 Voice ON" else "🔇 Voice OFF"
        b.adminSoundBoxAudioToggle.setBackgroundResource(
            if (soundEnabled) R.drawable.bg_adm_chip_active_cyan else R.drawable.bg_adm_chip_idle
        )
        b.adminSoundBoxAudioToggle.setTextColor(
            Color.parseColor(if (soundEnabled) "#FFFFFF" else "#FCA5A5")
        )
        b.adminSoundBoxAudioToggle.setOnClickListener {
            animatePress(it)
            val next = !AdminSoundBox.isEnabled(this)
            AdminSoundBox.setEnabled(this, next)
            renderPaytmMonitorCard()
            toast(if (next) "🔊 Payment SoundBox Voice ON" else "🔇 Payment SoundBox Muted")
        }

        val autoResolvedTag = if (AdminSoundBox.resolveLanguage(
                LocaleHelper.currentLanguage(this),
                AdminSoundBox.MODE_AUTO
            ) == AdminSoundBox.MODE_HI
        ) "HI" else "EN"
        b.adminSoundBoxLangAuto.text = "Auto·$autoResolvedTag"

        fun styleLangChip(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(
                if (selected) R.drawable.bg_adm_chip_active_cyan else R.drawable.bg_adm_chip_idle
            )
            tv.setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#CBD5E1"))
        }
        styleLangChip(b.adminSoundBoxLangAuto, langMode == AdminSoundBox.MODE_AUTO)
        styleLangChip(b.adminSoundBoxLangHi, langMode == AdminSoundBox.MODE_HI)
        styleLangChip(b.adminSoundBoxLangEn, langMode == AdminSoundBox.MODE_EN)

        b.adminSoundBoxLangAuto.setOnClickListener {
            animatePress(it)
            AdminSoundBox.setLanguageMode(this, AdminSoundBox.MODE_AUTO)
            renderPaytmMonitorCard()
            toast("SoundBox language: Auto ($autoResolvedTag)")
        }
        b.adminSoundBoxLangHi.setOnClickListener {
            animatePress(it)
            AdminSoundBox.setLanguageMode(this, AdminSoundBox.MODE_HI)
            renderPaytmMonitorCard()
            toast("SoundBox language: हिंदी")
        }
        b.adminSoundBoxLangEn.setOnClickListener {
            animatePress(it)
            AdminSoundBox.setLanguageMode(this, AdminSoundBox.MODE_EN)
            renderPaytmMonitorCard()
            toast("SoundBox language: English")
        }

        b.adminSoundBoxTestBtn.setOnClickListener {
            animatePress(it)
            pulseSoundBoxBadge()
            val outcome = AdminSoundBox.playLastAnnouncement(this)
            val played = outcome.playedEvent
            val msg = when {
                outcome.warningHint != null -> outcome.warningHint
                played != null -> {
                    val who = played.payerName.ifBlank { played.appLabel() + " Customer" }
                    "🔊 Last Play: $who · ₹${played.amountRs}"
                }
                else -> "🔊 Playing SoundBox (${if (resolvedLang == AdminSoundBox.MODE_HI) "हिंदी" else "English"})"
            }
            toast(msg)
        }

        // Badge + Header Status
        b.adminSoundBoxIcon.alpha = if (enabled && soundEnabled && ringerMode != AudioManager.RINGER_MODE_SILENT) 1f else 0.55f
        b.adminSoundBoxBadgeBg.setBackgroundResource(
            when {
                !enabled -> R.drawable.bg_clay_amber
                soundEnabled -> R.drawable.bg_adm_chip_active_cyan
                else -> R.drawable.bg_adm_chip_idle
            }
        )

        val audioModeTag = when {
            !soundEnabled -> "Voice OFF"
            ringerMode == AudioManager.RINGER_MODE_SILENT -> "Phone Silent (Paused)"
            ringerMode == AudioManager.RINGER_MODE_VIBRATE -> "Phone Vibrate Only"
            resolvedLang == AdminSoundBox.MODE_HI -> "हिंदी + Vibrate"
            else -> "English + Vibrate"
        }

        when {
            !enabled -> {
                b.adminPaytmStatusTitle.text = "⚠️ Payment SoundBox OFF"
                b.adminPaytmStatusTitle.setTextColor(Color.parseColor("#FDE047"))
                b.adminPaytmSubtitle.text =
                    "Enable Notification Access for instant PhonePe + Paytm Business audio alerts"
                b.adminPaytmActionBtn.visibility = View.VISIBLE
                b.adminPaytmActionBtn.text = "Enable"
                b.adminPaytmActionBtn.setBackgroundResource(R.drawable.bg_clay_btn_cyan)
                b.adminPaytmActionBtn.setOnClickListener { openNotificationAccess() }
            }
            matchedPair != null -> {
                val (req, credit) = matchedPair
                val driverLabel = req.username.ifBlank { req.email }
                val who = if (credit.payerName.isNotBlank()) " from ${credit.payerName}" else ""
                b.adminPaytmStatusTitle.text = "⚡ ${credit.appLabel()} ₹${credit.amountRs} Verified · Ready"
                b.adminPaytmStatusTitle.setTextColor(Color.parseColor("#5CF29B"))
                b.adminPaytmSubtitle.text =
                    "$driverLabel (${req.planLabel.ifBlank { "${req.planDays}d" }}) ·$who ${relativeTimeShort(credit.receivedAt)}"
                b.adminPaytmActionBtn.visibility = View.VISIBLE
                b.adminPaytmActionBtn.text = "Approve"
                b.adminPaytmActionBtn.setBackgroundResource(R.drawable.bg_clay_btn_green)
                b.adminPaytmActionBtn.setOnClickListener {
                    animatePress(it)
                    activatePlanFromRequest(req, credit.id)
                }
            }
            credits.isNotEmpty() -> {
                val latest = credits.first()
                val who = if (latest.payerName.isNotBlank()) latest.payerName else latest.appLabel()
                val usedTag = if (latest.matchedRequestEmail.isNotBlank()) " · Approved" else ""
                b.adminPaytmStatusTitle.text = "🔊 SoundBox LIVE · ₹${latest.amountRs}$usedTag"
                b.adminPaytmStatusTitle.setTextColor(Color.parseColor("#5CF29B"))
                b.adminPaytmSubtitle.text = if (pendingRechargeRequests.isNotEmpty()) {
                    "$who (${relativeTimeShort(latest.receivedAt)}) · ${pendingRechargeRequests.size} pending · $audioModeTag"
                } else {
                    "$who · ${relativeTimeShort(latest.receivedAt)} · $audioModeTag"
                }
                if (pendingRechargeRequests.isNotEmpty()) {
                    b.adminPaytmActionBtn.visibility = View.VISIBLE
                    b.adminPaytmActionBtn.text = "Review (${pendingRechargeRequests.size})"
                    b.adminPaytmActionBtn.setBackgroundResource(R.drawable.bg_clay_btn_cyan)
                    b.adminPaytmActionBtn.setOnClickListener {
                        snoozedRechargeKeys.clear()
                        maybeShowNextRechargePopup()
                    }
                } else {
                    b.adminPaytmActionBtn.visibility = View.GONE
                }
            }
            else -> {
                b.adminPaytmStatusTitle.text = "🔊 Payment SoundBox Active"
                b.adminPaytmStatusTitle.setTextColor(Color.parseColor("#5CF29B"))
                if (pendingRechargeRequests.isNotEmpty()) {
                    b.adminPaytmSubtitle.text =
                        "${pendingRechargeRequests.size} pending recharge · $audioModeTag"
                    b.adminPaytmActionBtn.visibility = View.VISIBLE
                    b.adminPaytmActionBtn.text = "Review"
                    b.adminPaytmActionBtn.setBackgroundResource(R.drawable.bg_clay_btn_cyan)
                    b.adminPaytmActionBtn.setOnClickListener {
                        snoozedRechargeKeys.clear()
                        maybeShowNextRechargePopup()
                    }
                } else {
                    b.adminPaytmSubtitle.text = "Listening PhonePe + Paytm Business · $audioModeTag"
                    b.adminPaytmActionBtn.visibility = View.GONE
                }
            }
        }

        // Totals strip (Today + All Stored Txns)
        val todayStartMs = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val todayTxns = credits.filter { it.receivedAt >= todayStartMs }
        val todayTotalRs = todayTxns.sumOf { it.amountRs }
        val allTotalRs = credits.sumOf { it.amountRs }
        val recentSumRs = recentTen.sumOf { it.amountRs }
        b.adminSoundBoxTodayTotal.text = "Today: ₹$todayTotalRs (${todayTxns.size})"
        b.adminSoundBoxAllTotal.text = "Total: ₹$allTotalRs (${credits.size})"

        // Collapsible Last 10 Transactions section (minimized by default)
        b.adminSoundBoxTxnTitle.text = if (recentTen.isNotEmpty()) {
            "Last 10 Payment Txns (${recentTen.size}) · ₹$recentSumRs"
        } else {
            "Last 10 Payment Txns (0)"
        }
        b.adminSoundBoxTxnToggle.text = if (soundBoxTxnsExpanded) "Minimize ▴" else "Maximize ▾"
        b.adminSoundBoxTxnHeader.setOnClickListener {
            soundBoxTxnsExpanded = !soundBoxTxnsExpanded
            renderPaytmMonitorCard()
        }
        b.adminSoundBoxTxnBody.visibility = if (soundBoxTxnsExpanded) View.VISIBLE else View.GONE
        if (soundBoxTxnsExpanded) {
            renderSoundBoxTxnList(recentTen)
        }
    }

    private fun renderSoundBoxTxnList(recent: List<PaytmCreditEvent>) {
        b.adminSoundBoxTxnList.removeAllViews()
        if (recent.isEmpty()) {
            b.adminSoundBoxEmptyText.visibility = View.VISIBLE
            b.adminSoundBoxClearBtn.visibility = View.GONE
            return
        }
        b.adminSoundBoxEmptyText.visibility = View.GONE
        b.adminSoundBoxClearBtn.visibility = View.VISIBLE
        b.adminSoundBoxClearBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Payment History?")
                .setMessage("Saved payment SoundBox transactions remain stored locally until you clear them manually. Clear all now?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    PaytmPaymentStore.clearAll(this)
                    renderPaytmMonitorCard()
                    toast("Payment SoundBox history cleared")
                }
                .show()
        }

        val timeFmt = SimpleDateFormat("dd MMM · hh:mm:ss a", Locale.getDefault())
        recent.forEachIndexed { idx, c ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#111B36"))
                    cornerRadius = dp(11).toFloat()
                    setStroke(dp(1), Color.parseColor(if (c.matchedRequestEmail.isNotBlank()) "#445CF29B" else "#333B82F6"))
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(6) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val who = c.payerName.ifBlank { "${c.appLabel()} Customer" }
            topRow.addView(TextView(this).apply {
                text = who
                textSize = 12.5f
                setTextColor(Color.parseColor("#F8FAFC"))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(this).apply {
                text = "+₹${c.amountRs}"
                textSize = 13.5f
                setTextColor(Color.parseColor("#5CF29B"))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            })
            card.addView(topRow)

            val metaParts = buildString {
                append(timeFmt.format(Date(c.receivedAt)))
                append(" (")
                append(relativeTimeShort(c.receivedAt))
                append(")")
                if (c.matchedRequestEmail.isNotBlank()) {
                    append(" · ✓ ")
                    append(c.matchedRequestEmail)
                }
            }
            card.addView(TextView(this).apply {
                text = metaParts
                textSize = 10.5f
                setTextColor(Color.parseColor(if (c.matchedRequestEmail.isNotBlank()) "#86EFAC" else "#94A3B8"))
                setPadding(0, dp(2), 0, 0)
            })

            if (c.summary.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = c.summary
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#64748B"))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                })
            }

            b.adminSoundBoxTxnList.addView(card)
        }
    }

    private fun isNotificationAccessEnabled(): Boolean {
        val expected = ComponentName(this, com.core.helper.NoticeBridgeService::class.java)
        val legacyExpected = ComponentName(this, TripNotificationService::class.java)
        return Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            .orEmpty().split(':').any { raw ->
                val parsed = ComponentName.unflattenFromString(raw.trim())
                parsed == expected || parsed == legacyExpected ||
                    raw.trim().equals(expected.flattenToString(), ignoreCase = true)
            }
    }

    private fun openNotificationAccess() {
        val component = ComponentName(this, com.core.helper.NoticeBridgeService::class.java).flattenToString()
        if (Build.VERSION.SDK_INT >= 30) {
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
            }
            if (runCatching { startActivity(detail) }.isSuccess) return
        }
        val listIntent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            val bundle = Bundle().apply { putString(":settings:fragment_args_key", component) }
            putExtra(":settings:fragment_args_key", component)
            putExtra(":settings:show_fragment_args", bundle)
        }
        runCatching { startActivity(listIntent) }
            .onFailure { startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
    }

    private fun relativeTimeShort(ts: Long): String {
        if (ts <= 0L) return ""
        val diffSec = ((System.currentTimeMillis() - ts) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "just now"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86_400L -> "${diffSec / 3600L}h ago"
            else -> "${diffSec / 86_400L}d ago"
        }
    }

    // ════════════════════════════════════════════════════════
    //  App update
    // ════════════════════════════════════════════════════════
    private fun checkAdminAppUpdate(autoPrompt: Boolean) {
        lastAdminUpdateCheckAtMs = System.currentTimeMillis()
        val current = com.vasant.cab.update.AppUpdater.currentVersionName(this)
        if (!autoPrompt) {
            b.adminAppVersionText.isEnabled = false
            b.adminAppVersionText.text = "Checking…"
            b.adminAppVersionText.setTextColor(color(R.color.adm_blue))
            beginLoad()
        }
        com.vasant.cab.update.AppUpdater.checkLatest(this, force = !autoPrompt) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
            if (!autoPrompt) {
                b.adminAppVersionText.isEnabled = true
                endLoad()
            }
            result.onSuccess { info ->
                if (info.isNewer) {
                    b.adminAppVersionText.text = "New ${info.tagName}"
                    b.adminAppVersionText.setTextColor(color(R.color.adm_amber))
                    if (!com.vasant.cab.update.AppUpdater.isBusyWithUpdate() &&
                        (!autoPrompt || !com.vasant.cab.update.AppUpdater.isSkipped(this, info.tagName))
                    ) {
                        com.vasant.cab.update.AppUpdater.showUpdateDialog(this, info, mandatory = false)
                    }
                } else {
                    b.adminAppVersionText.text = "v$current"
                    b.adminAppVersionText.setTextColor(android.graphics.Color.parseColor("#93C5FD"))
                    if (!autoPrompt) toast("App is up to date (v$current)")
                }
            }.onFailure { err ->
                if (!autoPrompt) {
                    b.adminAppVersionText.text = "v$current"
                    b.adminAppVersionText.setTextColor(android.graphics.Color.parseColor("#93C5FD"))
                    val friendly = ConnectivityMonitor.friendlyNetworkError(this, err)
                    connectivitySession?.notifyNetworkFailure()
                    toast(friendly)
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
        private val STALE_MS = TimeUnit.HOURS.toMillis(1)
        private val AUTO_REFRESH_MS = TimeUnit.HOURS.toMillis(1)
        private val RECHARGE_POLL_MS = TimeUnit.MINUTES.toMillis(10)
    }
}
