package com.vasant.cab

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.app.DatePickerDialog
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.media.MediaPlayer
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vasant.cab.databinding.ActivityMainBinding
import com.vasant.cab.update.AppUpdater
import java.security.MessageDigest
import java.util.Locale
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private lateinit var b: ActivityMainBinding
    private val historyAdapter = RideHistoryAdapter()
    private var selectedHistoryApp: String = "ALL"
    private var cachedHistory: List<RideEntry> = emptyList()
    private val adminIo = Executors.newSingleThreadExecutor()
    private var permissionDialogShown = false
    private var guidingPermissions = false
    private var activeSetupDialog: android.app.Dialog? = null
    private var activeMandatoryAlertDialog: androidx.appcompat.app.AlertDialog? = null
    private var pairingCodeDialog: androidx.appcompat.app.AlertDialog? = null
    private var pairingPlayer: MediaPlayer? = null
    private var pairingResultPending = false
    private var pairingResultDialogShowing = false
    private var changingPage = false
    private var pinUnlocked = false
    private var proReminderShownThisLaunch = false
    private var mandatoryUpdateRequired = false
    private var mandatoryGlobalForcedUpdate = false
    private var mandatoryUserForcedUpdate = false
    private var lastAnnouncementCheckAtMs = 0L
    private var lastHeroActive: Boolean? = null
    private var selectedProStartAt: Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    private var selectedProPlan: ProPlan = ProPlans.defaultPlan()
    private var renewExpanded = false
    private var pendingRechargeRequest: FirebaseUserRepo.RechargeRequest? = null
    private val reminderPrefs by lazy { getSharedPreferences("pro_reminders", MODE_PRIVATE) }
    private val accountRevokedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            AuthSession.clear(this@MainActivity)
            TurboRuntime.enabled = false
            saveAndService()
            Toast.makeText(this@MainActivity, getString(R.string.toast_account_blocked), Toast.LENGTH_LONG).show()
            startActivity(Intent(this@MainActivity, LoginActivity::class.java))
            finish()
        }
    }
    private var accountRevokedReceiverRegistered = false
    private val accountCheckHandler = Handler(Looper.getMainLooper())
    private var proCountdownAnimator: android.animation.ObjectAnimator? = null
    private var validTillGlowAnimator: android.animation.ObjectAnimator? = null
    private var rechargePillAnimator: android.animation.AnimatorSet? = null
    private var engineGlowAnimator: android.animation.ObjectAnimator? = null
    private var announcementIconAnimator: android.animation.AnimatorSet? = null
    private var profileRingAnimator: android.animation.ObjectAnimator? = null
    private val proCountdownRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed && ::b.isInitialized) {
                updateProMembershipUi()
            }
        }
    }
    private fun isNonProOnHome(): Boolean =
        ::b.isInitialized &&
            !AuthSession.isSuperAdmin(this) &&
            !AuthSession.hasPro(this) &&
            b.homePanel.visibility == View.VISIBLE

    private fun accountCheckIntervalMs(): Long =
        if (isNonProOnHome() || pendingRechargeRequest != null) 5_000L
        else TimeUnit.MINUTES.toMillis(15)

    private val accountCheckRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            ) {
                if (isNonProOnHome() || pendingRechargeRequest != null || AuthSession.hasPro(this@MainActivity)) {
                    refreshAccountEntitlement(force = true)
                }
                accountCheckHandler.postDelayed(this, accountCheckIntervalMs())
            }
        }
    }
    private var lastAccountCheckAtMs = 0L
    private var lastAutoUpdateCheckAtMs = 0L
    private var lastReferralCheckAtMs = 0L
    @Volatile private var referralCheckInFlight = false
    private var activeReferralDialog: android.app.Dialog? = null
    private var suppressGenericExtensionFireworksOnce = false
    private var healthCheckGeneration = 0
    private var connectivitySession: ConnectivityMonitor.Session? = null
    private var whatsappLabelExpandedWidth = 0
    private var whatsappAnimPhase = 0 // 0=idle/wait->expand, 1=expanding, 2=holding, 3=collapsing
    private var whatsappPhaseStartMs = 0L
    private val whatsappAnimRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || !::b.isInitialized ||
                !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
                b.homeWhatsappHelpButton.visibility != View.VISIBLE
            ) {
                return
            }
            if (whatsappLabelExpandedWidth <= 0) {
                b.homeWhatsappHelpLabel.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                whatsappLabelExpandedWidth = b.homeWhatsappHelpLabel.measuredWidth
                    .coerceAtLeast((44 * resources.displayMetrics.density).toInt())
            }
            val now = android.os.SystemClock.uptimeMillis()
            val elapsed = now - whatsappPhaseStartMs
            val lp = b.homeWhatsappHelpLabel.layoutParams
            when (whatsappAnimPhase) {
                0 -> {
                    whatsappAnimPhase = 1
                    whatsappPhaseStartMs = now
                    accountCheckHandler.postDelayed(this, 16L)
                }
                1 -> {
                    val dur = 380f
                    val t = (elapsed / dur).coerceIn(0f, 1f)
                    val ease = 1f - (1f - t) * (1f - t) * (1f - t)
                    lp.width = (whatsappLabelExpandedWidth * ease).toInt()
                    b.homeWhatsappHelpLabel.layoutParams = lp
                    b.homeWhatsappHelpLabel.alpha = ease
                    b.homeWhatsappHelpIcon.rotation = kotlin.math.sin(t * Math.PI * 2.0).toFloat() * 14f
                    val s = 1f + 0.13f * kotlin.math.sin(t * Math.PI).toFloat()
                    b.homeWhatsappHelpIcon.scaleX = s
                    b.homeWhatsappHelpIcon.scaleY = s
                    if (t >= 1f) {
                        whatsappAnimPhase = 2
                        whatsappPhaseStartMs = now
                        b.homeWhatsappHelpIcon.rotation = 0f
                        b.homeWhatsappHelpIcon.scaleX = 1f
                        b.homeWhatsappHelpIcon.scaleY = 1f
                        accountCheckHandler.postDelayed(this, 2_100L)
                    } else {
                        accountCheckHandler.postDelayed(this, 16L)
                    }
                }
                2 -> {
                    whatsappAnimPhase = 3
                    whatsappPhaseStartMs = now
                    accountCheckHandler.postDelayed(this, 16L)
                }
                else -> {
                    val dur = 340f
                    val t = (elapsed / dur).coerceIn(0f, 1f)
                    val ease = 1f - (t * t * (3f - 2f * t))
                    lp.width = (whatsappLabelExpandedWidth * ease).toInt()
                    b.homeWhatsappHelpLabel.layoutParams = lp
                    b.homeWhatsappHelpLabel.alpha = ease
                    if (t >= 1f) {
                        lp.width = 0
                        b.homeWhatsappHelpLabel.layoutParams = lp
                        b.homeWhatsappHelpLabel.alpha = 0f
                        whatsappAnimPhase = 0
                        whatsappPhaseStartMs = now
                        accountCheckHandler.postDelayed(this, 2_800L)
                    } else {
                        accountCheckHandler.postDelayed(this, 16L)
                    }
                }
            }
        }
    }
    private val mandatoryPollRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            ) {
                if (!AuthSession.isSuperAdmin(this@MainActivity)) {
                    loadAnnouncementForUser(force = true)
                    checkReferralUpdatesAndCelebrations(force = false)
                    if (mandatoryUpdateRequired && !AppUpdater.isBusyWithUpdate()) {
                        triggerMandatoryUpdateDialogNow("")
                    }
                }
                accountCheckHandler.postDelayed(this, 30_000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIntegrity.isTrusted(this)) {
            TurboRuntime.enabled = false
            Toast.makeText(this, "Modified app build detected. Please install official Ride Helper.", Toast.LENGTH_LONG).show()
            finishAffinity()
            return
        }
        if (!AuthSession.isLoggedIn(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        if (AuthSession.isSuperAdmin(this)) {
            startActivity(Intent(this, SuperAdminActivity::class.java))
            finish()
            return
        }
        window.navigationBarColor = android.graphics.Color.rgb(16, 22, 42)
        runCatching { DeviceTuning.applyWindowMaxRefreshRate(window) }
        TurboRuntime.load(this)
        TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
        if (!AuthSession.hasPro(this)) {
            TurboRuntime.enabled = false
            TurboRuntime.save(this)
        }
        HelperTap.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.announcementText.movementMethod = android.text.method.ScrollingMovementMethod()
        b.announcementText.setOnTouchListener { v, event ->
            if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE -> v.parent?.requestDisallowInterceptTouchEvent(true)
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        if (intent.getBooleanExtra(EXTRA_FIRST_TIME_WELCOME, false)) {
            val celebKey = "first_reg_celebration_${AuthSession.email(this)}"
            if (!reminderPrefs.getBoolean(celebKey, false)) {
                reminderPrefs.edit().putBoolean(celebKey, true).apply()
                b.root.post { showWelcomeBonusPopup() }
            }
        }
        syncProfileRingAnimator()
        bindState()
        bindActions()
        handleUpdateNotificationIntent(intent)
        connectivitySession = ConnectivityMonitor.Session(this) {
            loadAnnouncementForUser(force = true)
            refreshAccountEntitlement(force = true)
            checkReferralUpdatesAndCelebrations(force = true)
            loadReferralSection(forceRefresh = true)
            checkAppUpdate(autoPrompt = true)
        }
        ContextCompat.registerReceiver(this, accountRevokedReceiver,
            IntentFilter(ACTION_ACCOUNT_REVOKED), ContextCompat.RECEIVER_NOT_EXPORTED)
        accountRevokedReceiverRegistered = true
        Helper.onStateChanged = {
            if (!isFinishing && !isDestroyed) {
                refreshPermissionState()
                refreshHelperUi()
                HelperSetupWizardDialog.refreshIfShowing()
                refreshDashboard()
                showPairingOutcomeIfReady()
            }
        }
        val initialPage = intent.getIntExtra(
            "open_tab",
            savedInstanceState?.getInt("selected_page", R.id.nav_home) ?: R.id.nav_home
        )
        b.bottomNav.selectedItemId = initialPage
        b.homeWhatsappHelpButton.visibility = if (initialPage == R.id.nav_home) View.VISIBLE else View.GONE
        b.updateCardStatusPill.text = "v${AppUpdater.currentVersionName(this)}"
        checkAppUpdate(autoPrompt = true)
        restoreCloudBookingsFromFirebase()
        StartupPermissions.requestOnFirstLaunch(this)
        AppHeartbeatJobService.schedule(this)
        handlePairingNotificationIntent(intent)
        handleMandatoryUpdatePushIntent(intent)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.ridesPanel.visibility == View.VISIBLE ||
                    b.revenuePanel.visibility == View.VISIBLE ||
                    b.settingsPanel.visibility == View.VISIBLE ||
                    b.helpPanel.visibility == View.VISIBLE
                ) {
                    showPage(R.id.nav_home)
                } else {
                    finish()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val tab = intent.getIntExtra("open_tab", 0)
        if (tab != 0 && ::b.isInitialized) {
            b.bottomNav.selectedItemId = tab
        }
        handleUpdateNotificationIntent(intent)
        handlePairingNotificationIntent(intent)
        handleMandatoryUpdatePushIntent(intent)
    }

    private fun handleMandatoryUpdatePushIntent(intent: Intent?) {
        if (intent == null || !intent.getBooleanExtra("force_mandatory_update", false)) return
        intent.removeExtra("force_mandatory_update")
        if (!AuthSession.isSuperAdmin(this)) {
            mandatoryUpdateRequired = true
            loadAnnouncementForUser(force = true)
            refreshAccountEntitlement(force = true)
            triggerMandatoryUpdateDialogNow("")
        }
    }

    private fun handleUpdateNotificationIntent(intent: Intent?) {
        if (intent == null || !intent.getBooleanExtra("open_update", false)) return
        intent.removeExtra("open_update")
        val mandatory = intent.getBooleanExtra("force_mandatory_update", false)
        if (!::b.isInitialized || isFinishing || isDestroyed) return
        AppUpdater.checkLatest(this, force = true) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
            result.onSuccess { info ->
                if (info.isNewer || mandatory) {
                    AppUpdater.showUpdateDialog(this, info, mandatory = mandatory)
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.update_latest_msg_fmt, AppUpdater.currentVersionName(this)),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                Toast.makeText(
                    this,
                    ConnectivityMonitor.friendlyNetworkError(this, err),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun handlePairingNotificationIntent(intent: Intent?) {
        if (intent == null || !intent.getBooleanExtra("open_pairing_code", false)) return
        intent.removeExtra("open_pairing_code")
        if (!::b.isInitialized || isFinishing || isDestroyed) return
        pairingResultPending = true
        showPairingCodeDialog()
    }

    private fun showPairingCodeDialog() {
        if (pairingCodeDialog?.isShowing == true || isFinishing || isDestroyed) return
        val input = EditText(this).apply {
            hint = "123456 or 123456 37123"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setSelectAllOnFocus(false)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24f * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Enter pairing code")
            .setMessage("Enter the 6-digit code shown under Pair device with pairing code.")
            .setView(box)
            .setNegativeButton("Cancel") { _, _ ->
                if (Helper.isAwaitingCodeOrWireless()) {
                    Helper.cancelPairing(this)
                    pairingResultPending = false
                }
            }
            .setPositiveButton("Connect", null)
            .create()
        pairingCodeDialog = dialog
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            )
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text?.toString()?.trim().orEmpty()
                val error = Helper.submitCode(this, raw)
                if (error.isNotEmpty()) {
                    input.error = error
                    input.requestFocus()
                } else {
                    dialog.dismiss()
                    hideKeyboard()
                    Toast.makeText(this, "Connecting to Wireless debugging…", Toast.LENGTH_SHORT).show()
                }
            }
            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                    dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                    true
                } else false
            }
        }
        dialog.setOnDismissListener {
            if (pairingCodeDialog === dialog) pairingCodeDialog = null
        }
        dialog.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        StartupPermissions.onRequestPermissionsResult(this, requestCode)
        refreshPermissionState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::b.isInitialized) {
            outState.putInt("selected_page", b.bottomNav.selectedItemId)
        }
    }

    private fun bindState() {
        val displayUser = AuthSession.username(this)
        val firstName = displayUser.trim().split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotBlank() } ?: "Driver"
        val userEmail = AuthSession.email(this)
        b.welcomeTitle.text = getString(R.string.welcome_driver_fmt, firstName)
        b.welcomeSubtitle.text = userEmail.ifBlank { getString(R.string.subtitle_smart_cab) }
        b.signedInAccountText.text = if (userEmail.isNotBlank()) getString(R.string.signed_in_as_fmt, displayUser, userEmail) else ""
        b.appVersionText.text = appVersionLabel()
        loadHeaderProfilePhoto()

        refreshFareUi(syncInputs = true)
        b.masterSwitch.isChecked = TurboRuntime.enabled
        b.clickDelay.setText("0")
        b.olaSwitch.isChecked = TurboRuntime.targetOla
        b.uberSwitch.isChecked = TurboRuntime.targetUber
        b.rapidoSwitch.isChecked = TurboRuntime.targetRapido
        b.bharatTaxiSwitch.isChecked = TurboRuntime.targetBharatTaxi
        b.autoDeclineSwitch.isChecked = TurboRuntime.autoDecline
        b.gotoEnabledSwitch.isChecked = TurboRuntime.gotoEnabled
        b.gotoAreasContainer.visibility = if (TurboRuntime.gotoEnabled) View.VISIBLE else View.GONE
        renderGotoAreasList()
        b.maxPickupKmInput.setText(formatKmInput(TurboRuntime.maxPickupKm))
        b.maxDropKmInput.setText(formatKmInput(TurboRuntime.maxDropKm))
        b.keywords.setText(TurboRuntime.defaultKeywords().joinToString(", "))
        b.disableAnimSwitch.isChecked = Helper.animDisabledWanted()
        b.autoDisableDeveloperOptionsSwitch.isChecked = Helper.autoDisableDeveloperOptionsAfterPairing()

        b.adminCreateUserSection.visibility = if (AuthSession.isSuperAdmin(this)) View.VISIBLE else View.GONE
        updateProMembershipUi()
        if (AuthSession.isSuperAdmin(this)) {
            b.adminSubscriptionStartText.text = "New user Pro start: ${formatDate(selectedProStartAt)} · 30 days"
            loadAdminUsers()
            loadAnnouncementForAdmin()
        }
        loadAnnouncementForUser()

        b.historyLogs.layoutManager = LinearLayoutManager(this)
        b.historyLogs.adapter = historyAdapter
        setupHistoryControls()

        setupLanguageSelector()

        refreshLogs()
        refreshPermissionState()
        refreshHelperUi()
        loadReferralSection(forceRefresh = false)
    }

    private fun bindActions() {
        b.setMinFareButton.setOnClickListener {
            val parsed = b.dashboardMinFare.text?.toString()?.trim()?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.coerceAtLeast(0.0)
            if (parsed == null) {
                Toast.makeText(this, getString(R.string.toast_enter_valid_fare), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val maxRaw = b.dashboardMaxFare.text?.toString()?.trim().orEmpty()
            val parsedMax = if (maxRaw.isEmpty()) {
                0.0
            } else {
                maxRaw.toDoubleOrNull()?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: run {
                    Toast.makeText(this, getString(R.string.toast_enter_valid_fare), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            }
            if (parsedMax > 0.0 && parsedMax < parsed) {
                Toast.makeText(this, getString(R.string.toast_invalid_max_fare), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            applyFareRange(parsed, parsedMax)
            b.dashboardMinFare.clearFocus()
            b.dashboardMaxFare.clearFocus()
            b.homePanel.requestFocus()
            hideKeyboard()
            val toastMsg = if (parsedMax > 0.0) {
                getString(R.string.toast_fare_range_set_fmt, parsed.toInt(), parsedMax.toInt())
            } else {
                getString(R.string.toast_min_fare_set_fmt, parsed.toInt())
            }
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
        }

        b.masterSwitch.setOnCheckedChangeListener { _, checked ->
            val changed = checked != TurboRuntime.enabled
            if (checked && !AuthSession.hasPro(this)) {
                b.masterSwitch.isChecked = false
                Toast.makeText(this, getString(R.string.pro_required_toast), Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            if (changed) SoundChime.playToggle(checked)
            TurboRuntime.enabled = checked
            if (checked) {
                TurboRuntime.pause = false
                if (!TurboRuntime.targetOla && !TurboRuntime.targetUber &&
                    !TurboRuntime.targetRapido && !TurboRuntime.targetBharatTaxi
                ) {
                    TurboRuntime.targetOla = true
                    TurboRuntime.targetRapido = true
                    b.olaSwitch.isChecked = true
                    b.rapidoSwitch.isChecked = true
                }
            }
            if (b.gotoEnabledSwitch.isChecked && !b.gotoAreasInput.text.isNullOrBlank()) {
                addGotoAreaFromInput(silent = true)
            }
            saveAndService()
            refreshDashboard()
            if (checked && !allPermissionsReady()) showPermissionSetupIfNeeded(force = true)
        }

        b.saveButton.setOnClickListener {
            readAndSave()
            Toast.makeText(this, getString(R.string.toast_settings_saved), Toast.LENGTH_SHORT).show()
        }

        b.olaSwitch.setOnCheckedChangeListener { _, value -> TurboRuntime.targetOla = value; TurboRuntime.save(this) }
        b.uberSwitch.setOnCheckedChangeListener { _, value -> TurboRuntime.targetUber = value; TurboRuntime.save(this) }
        b.rapidoSwitch.setOnCheckedChangeListener { _, value -> TurboRuntime.targetRapido = value; TurboRuntime.save(this) }
        b.bharatTaxiSwitch.setOnCheckedChangeListener { _, value -> TurboRuntime.targetBharatTaxi = value; TurboRuntime.save(this) }
        b.autoDeclineSwitch.setOnCheckedChangeListener { _, value ->
            TurboRuntime.autoDecline = value
            TurboRuntime.save(this)
        }
        b.gotoEnabledSwitch.setOnCheckedChangeListener { _, value ->
            TurboRuntime.gotoEnabled = value
            b.gotoAreasContainer.visibility = if (value) View.VISIBLE else View.GONE
            if (value) renderGotoAreasList()
            TurboRuntime.save(this)
        }
        setupGotoSuggestions()
        b.gotoAddButton.setOnClickListener { addGotoAreaFromInput() }
        b.gotoAreasInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                addGotoAreaFromInput()
                true
            } else {
                false
            }
        }
        b.distanceLimitSaveButton.setOnClickListener {
            if (!applyDistanceInputs(showError = true)) return@setOnClickListener
            b.maxPickupKmInput.clearFocus()
            b.maxDropKmInput.clearFocus()
            hideKeyboard()
            Toast.makeText(this, getString(R.string.toast_distance_saved), Toast.LENGTH_SHORT).show()
        }

        b.helperGuidedSetupButton.setOnClickListener {
            HelperSetupWizardDialog.show(
                this,
                object : HelperSetupWizardDialog.HostCallbacks {
                    override fun isAccessibilityServiceEnabled(): Boolean = isAccessibilityEnabled()
                    override fun openAccessibilityGuide() = openAccessibility()
                    override fun openRestrictedSettingsGuide() = openRestrictedSettingsAppInfo()
                    override fun openDeveloperOptionsGuide(settingKey: String, targetLabels: List<String>) =
                        openDeveloperOptions(settingKey, targetLabels)
                    override fun onPairingPrompted() {
                        pairingResultPending = true
                        playPairingSound()
                    }
                    override fun onWizardStateSynced() {
                        refreshPermissionState()
                        refreshHelperUi()
                    }
                    override fun onWizardAllDone() {
                        refreshPermissionState()
                        refreshHelperUi()
                        runSettingsHealthCheck()
                    }
                }
            )
        }
        b.helperPairButton.setOnClickListener {
            val missingPairingPerms = StartupPermissions.missingRuntimePermissions(this)
            if (missingPairingPerms.isNotEmpty()) {
                Toast.makeText(this, "Allow Notifications & Nearby devices so Wireless debugging pairing can work.", Toast.LENGTH_LONG).show()
                requestPermissions(missingPairingPerms.toTypedArray(), 40)
                return@setOnClickListener
            }
            pairingResultPending = true
            val err = Helper.beginPairing(this) { playPairingSound() }
            if (err.isNotEmpty()) {
                pairingResultPending = false
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Wireless debugging opened. Turn it on, then tap Pair device with pairing code.", Toast.LENGTH_LONG).show()
            }
        }
        b.helperCodeButton.visibility = View.GONE
        b.helperDeveloperSwitch.setOnClickListener {
            if (Helper.canWriteSecureSettings(this)) {
                Helper.setDeveloperOptionsEnabled(this, !developerOptionsEnabled())
                refreshHelperUi()
            } else {
                refreshHelperUi()
                openDeveloperOptions()
            }
        }
        b.helperDeveloperStatusRow.setOnClickListener {
            if (Helper.canWriteSecureSettings(this)) {
                Helper.setDeveloperOptionsEnabled(this, !developerOptionsEnabled())
                refreshHelperUi()
            } else {
                openDeveloperOptions()
            }
        }
        b.autoDisableDeveloperOptionsSwitch.setOnCheckedChangeListener { _, checked ->
            Helper.setAutoDisableDeveloperOptionsAfterPairing(this, checked, userInitiated = true)
            if (checked && developerOptionsEnabled() && (Helper.canWriteSecureSettings(this) || HelperTap.available())) {
                Helper.autoHideDeveloperOptionsNow(this)
                refreshHelperUi()
            }
        }
        b.helperToggleButton.setOnClickListener {
            if (HelperTap.available()) Helper.stop(this) else Helper.start(this)
            refreshHelperUi()
        }
        b.oemSecurityOpenDevButton.setOnClickListener {
            val advice = Helper.oemSecurityAdvice(this)
            if (!developerOptionsEnabled()) {
                Helper.requestSettingsAutoScroll(
                    Helper.SettingsScrollTarget.GENERIC_SETTING,
                    listOf("Build number", "Software version", "OS version", "MIUI version", "Version info", "Version")
                )
                Toast.makeText(this, getString(R.string.dev_needed_sub), Toast.LENGTH_LONG).show()
                openAboutPhone()
            } else {
                val labels = when {
                    advice.isXiaomi -> listOf(
                        "USB debugging (Security settings)",
                        "USB डिबगिंग (सुरक्षा सेटिंग)"
                    )
                    advice.hasToggleSetting -> listOf(
                        "Disable permission monitoring",
                        "Permission monitoring",
                        "अनुमति निगरानी अक्षम करें"
                    )
                    else -> emptyList()
                }
                openDeveloperOptions(advice.settingKey, labels)
            }
        }
        b.oemSecurityRetryButton.setOnClickListener {
            Helper.start(this)
            refreshHelperUi()
        }
        b.disableAnimSwitch.setOnCheckedChangeListener { _, checked ->
            val applied = Helper.setAnimationsDisabled(this, checked)
            syncProfileRingAnimator()
            updateProMembershipUi()
            refreshDashboard()
            if (checked) {
                announcementIconAnimator?.cancel()
                announcementIconAnimator = null
                b.announcementCardIcon.scaleX = 1f
                b.announcementCardIcon.scaleY = 1f
                Toast.makeText(
                    this,
                    if (applied) "Animations disabled." else "Preference saved — start Real-Touch Helper in Settings to apply.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        b.engineCard.setOnClickListener { b.masterSwitch.isChecked = !b.masterSwitch.isChecked }
        b.settingsHealthCheckBtn.setOnClickListener { runSettingsHealthCheck() }

        b.adminCreateUserButton.setOnClickListener { createUserAsSuperAdmin() }
        b.proPayButton.setOnClickListener { startUpiPayment() }
        b.adminSubscriptionStartButton.setOnClickListener {
            showDatePicker(selectedProStartAt) { chosen ->
                selectedProStartAt = chosen
                b.adminSubscriptionStartText.text = "New user Pro start: ${formatDate(chosen)} · 30 days"
            }
        }
        b.adminRefreshUsersButton.setOnClickListener { loadAdminUsers() }
        b.adminSaveAnnouncementButton.setOnClickListener { saveAnnouncement(true) }
        b.adminDeleteAnnouncementButton.setOnClickListener { saveAnnouncement(false) }
        b.creditContactPhone.setOnClickListener {
            startUpiPayment()
        }
        val logoutAction = {
            LogoutDialog.show(this, AuthSession.email(this)) {
                TurboRuntime.enabled = false
                TurboRuntime.pause = false
                saveAndService()
                FloatingOverlayController.clearPausedBadge()
                AuthSession.clear(this)
                FloatingOverlayController.refreshNow()
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
        }
        b.headerLogoutButton.setOnClickListener { logoutAction() }

        b.accessibilityButton.setOnClickListener { openAccessibility() }
        b.notificationButton.setOnClickListener { openNotificationAccess() }
        b.overlayButton.setOnClickListener { openOverlay() }
        b.batteryButton.setOnClickListener { openBatterySettings() }
        b.postNotificationsButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 40)
        }
        b.helperDeveloperButton.setOnClickListener { openAboutPhone() }
        b.checkUpdateButton.setOnClickListener { checkAppUpdate(autoPrompt = false) }
        b.creditContactRow.setOnClickListener {
            startUpiPayment()
        }
        b.homeWhatsappHelpButton.setOnClickListener { openWhatsappChannel() }
        b.creditWhatsappButton.setOnClickListener { openWhatsappChannel() }
        b.referralCopyBtn.setOnClickListener {
            val code = AuthSession.referralCode(this)
            if (!ReferralRepo.isValidCodeFormat(code)) {
                loadReferralSection(forceRefresh = true)
                return@setOnClickListener
            }
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Referral Code", code))
            Toast.makeText(this, getString(R.string.referral_code_copied, code), Toast.LENGTH_SHORT).show()
        }
        b.referralShareBtn.setOnClickListener {
            val code = AuthSession.referralCode(this)
            if (!ReferralRepo.isValidCodeFormat(code)) {
                loadReferralSection(forceRefresh = true)
                return@setOnClickListener
            }
            val msg = getString(R.string.referral_share_text_fmt, code)
            runCatching {
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, msg)
                        },
                        getString(R.string.referral_share_btn)
                    )
                )
            }
        }
        b.creditWebsiteButton.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://garjevasant.github.io/RideHelper/")))
            }.onFailure {
                Toast.makeText(this, getString(R.string.toast_website_error), Toast.LENGTH_SHORT).show()
            }
        }
        b.driverAppsHeader.setOnClickListener {
            val expanding = b.driverAppsContent.visibility != View.VISIBLE
            b.driverAppsContent.visibility = if (expanding) View.VISIBLE else View.GONE
            b.driverAppsArrow.animate().rotation(if (expanding) 180f else 0f).setDuration(200L).start()
        }
        b.headerRechargeButton.setOnClickListener { showRechargePlansDialog() }
        b.proRenewToggleButton.setOnClickListener {
            showRechargePlansDialog()
        }
        b.bottomNav.setOnItemSelectedListener { itemId ->
            if (!changingPage) showPage(itemId)
            true
        }
    }

    private fun setupGotoSuggestions() {
        val locations = PUNE_GOTO_SUGGESTIONS.toList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, locations)
        b.gotoAreasInput.setAdapter(adapter)
        b.gotoAreasInput.threshold = 1
        b.gotoAreasInput.setOnItemClickListener { parent, _, position, _ ->
            val selected = parent.getItemAtPosition(position)?.toString().orEmpty()
            if (selected.isNotBlank()) {
                b.gotoAreasInput.setText(selected)
                b.gotoAreasInput.setSelection(selected.length)
                addGotoAreaFromInput()
            }
        }
    }

    private fun checkAppUpdate(autoPrompt: Boolean) {
        lastAutoUpdateCheckAtMs = System.currentTimeMillis()
        val current = AppUpdater.currentVersionName(this)
        if (!autoPrompt) {
            b.checkUpdateButton.isEnabled = false
            b.checkUpdateButton.text = getString(R.string.update_checking_btn)
            b.updateCardMessage.text = getString(R.string.update_checking_msg)
            SkeletonPulse.setVisible(b.settingsUpdateSkeleton, true)
        }
        AppUpdater.checkLatest(this, force = !autoPrompt) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
            SkeletonPulse.setVisible(b.settingsUpdateSkeleton, false)
            if (!autoPrompt) {
                b.checkUpdateButton.isEnabled = true
                b.checkUpdateButton.text = getString(R.string.btn_check_update)
            }
            result.onSuccess { info ->
                if (info.isNewer) {
                    b.updateCardStatusPill.text = "NEW ${info.tagName}"
                    b.updateCardStatusPill.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
                    b.updateCardMessage.text = getString(R.string.update_available_msg_fmt, info.tagName)
                    b.checkUpdateButton.text = getString(R.string.update_download_btn_fmt, info.tagName)
                    b.checkUpdateButton.setOnClickListener {
                        AppUpdater.showUpdateDialog(this, info, mandatory = mandatoryUpdateRequired)
                    }
                    val notifKey = "notified_update_${info.tagName}"
                    if (!reminderPrefs.getBoolean(notifKey, false)) {
                        reminderPrefs.edit().putBoolean(notifKey, true).apply()
                        AppNotifier.showHeadsUpNotification(
                            this,
                            2001,
                            getString(R.string.notif_update_title),
                            getString(R.string.update_available_msg_fmt, info.tagName),
                            openUpdate = true
                        )
                    }
                    if (!AppUpdater.isBusyWithUpdate() &&
                        (mandatoryUpdateRequired || !autoPrompt || !AppUpdater.isSkipped(this, info.tagName))
                    ) {
                        AppUpdater.showUpdateDialog(this, info, mandatory = mandatoryUpdateRequired)
                    }
                } else {
                    b.updateCardStatusPill.text = "v$current"
                    b.updateCardStatusPill.setTextColor(ContextCompat.getColor(this, R.color.turbo_accent))
                    b.updateCardMessage.text = getString(R.string.update_latest_msg_fmt, current)
                    if (!autoPrompt) {
                        Toast.makeText(this, getString(R.string.update_latest_msg_fmt, current), Toast.LENGTH_SHORT).show()
                    }
                    b.checkUpdateButton.setOnClickListener { checkAppUpdate(autoPrompt = false) }
                }
            }.onFailure { err ->
                if (!autoPrompt) {
                    val friendly = ConnectivityMonitor.friendlyNetworkError(this, err)
                    connectivitySession?.notifyNetworkFailure()
                    b.updateCardMessage.text = friendly
                    b.checkUpdateButton.setOnClickListener { checkAppUpdate(autoPrompt = false) }
                    Toast.makeText(this, friendly, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyFareRange(minValue: Double, maxValue: Double) {
        TurboRuntime.minFare = minValue
        TurboRuntime.maxFare = if (maxValue > 0.0) maxValue else 0.0
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.olaMinFare = minValue
        TurboRuntime.uberMinFare = minValue
        TurboRuntime.rapidoMinFare = minValue
        TurboRuntime.bharatTaxiMinFare = minValue
        refreshFareUi(syncInputs = true)
        saveAndService()
        refreshDashboard()
    }

    private fun refreshFareUi(syncInputs: Boolean) {
        val minInt = TurboRuntime.minFare.toInt().toString()
        val maxVal = TurboRuntime.maxFare
        b.activeFareBadge.text = if (maxVal.isFinite() && maxVal > 0.0) {
            getString(R.string.active_fare_range_fmt, minInt, maxVal.toInt().toString())
        } else {
            getString(R.string.active_fare_fmt, minInt)
        }
        if (syncInputs) {
            b.dashboardMinFare.setText(minInt)
            b.dashboardMaxFare.setText(if (maxVal.isFinite() && maxVal > 0.0) maxVal.toInt().toString() else "")
            b.minFare.setText(minInt)
        }
    }

    private fun createUserAsSuperAdmin() {
        if (!AuthSession.isSuperAdmin(this)) {
            Toast.makeText(this, "Only superadmin can create users.", Toast.LENGTH_SHORT).show()
            return
        }
        val username = b.adminUsernameInput.text?.toString().orEmpty()
        val targetEmail = b.adminEmailInput.text?.toString().orEmpty()
        val mobile = b.adminMobileInput.text?.toString().orEmpty()
        val resetLock = false

        b.adminCreateUserButton.isEnabled = false
        b.adminUserStatusText.visibility = View.VISIBLE
        b.adminUserStatusText.setTextColor(ContextCompat.getColor(this, R.color.turbo_text_dim))
        b.adminUserStatusText.text = "Saving user to Firebase..."

        val actingEmail = AuthSession.email(this)
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                b.adminCreateUserButton.isEnabled = true
                b.adminUserStatusText.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
                b.adminUserStatusText.text = "Firebase session expired — sign out and sign in once as $actingEmail."
                return@freshIdToken
            }
            adminIo.execute {
                val res = FirebaseUserRepo.upsertUserBySuperAdmin(
                    idToken = token,
                    actingEmail = actingEmail,
                    targetEmailRaw = targetEmail,
                    usernameRaw = username,
                    mobileRaw = mobile,
                    resetDeviceLock = resetLock
                )
                val subError = res.getOrNull()?.let {
                    FirebaseUserRepo.setSubscription(token, actingEmail, it.email, selectedProStartAt,
                        selectedProStartAt + TimeUnit.DAYS.toMillis(30))
                }
                runOnUiThread {
                    b.adminCreateUserButton.isEnabled = true
                    res.onSuccess { created ->
                        if (subError != null) {
                            b.adminUserStatusText.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
                            b.adminUserStatusText.text = "User saved, but Pro activation failed: $subError"
                            return@onSuccess
                        }
                        b.adminUserStatusText.setTextColor(ContextCompat.getColor(this, R.color.turbo_accent))
                        b.adminUserStatusText.text = "Saved ✓ ${created.username} (${created.email} • ${created.mobile})"
                        b.adminUsernameInput.setText("")
                        b.adminEmailInput.setText("")
                        b.adminMobileInput.setText("")
                        b.adminResetDeviceCheck.visibility = View.GONE
                        b.adminResetDeviceCheck.isChecked = false
                        Toast.makeText(this, "${created.email} registered with 30-day Pro access.", Toast.LENGTH_SHORT).show()
                        loadAdminUsers()
                    }.onFailure { err ->
                        b.adminUserStatusText.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
                        b.adminUserStatusText.text = err.message ?: "Failed to create user."
                    }
                }
            }
        }
    }

    private fun startUpiPayment() {
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_clay_upi_pay)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.setCancelable(true)

        dialog.findViewById<TextView>(R.id.upiPayBadge).text =
            getString(R.string.upi_badge_fmt, localizedPlanTitle(selectedProPlan.days).uppercase(Locale.getDefault()), selectedProPlan.priceRs)
        dialog.findViewById<TextView>(R.id.upiPayTitle).text =
            getString(R.string.upi_title_fmt, selectedProPlan.priceRs)
        dialog.findViewById<TextView>(R.id.upiStepPaidHint).text =
            getString(R.string.upi_step_paid_hint)

        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.copyUpiIdButton).setOnClickListener {
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("UPI ID", UpiPaymentHelper.MERCHANT_UPI_ID))
            Toast.makeText(this, getString(R.string.toast_upi_copied), Toast.LENGTH_SHORT).show()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.copyMobilePayButton).setOnClickListener {
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Mobile", UpiPaymentHelper.MERCHANT_MOBILE))
            Toast.makeText(this, getString(R.string.toast_mobile_copied), Toast.LENGTH_SHORT).show()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.downloadQrButton).setOnClickListener {
            saveUpiQrToGallery()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.openUpiAppButton).setOnClickListener {
            openInstalledUpiApp()
        }
        val requestWrap = dialog.findViewById<View>(R.id.requestActivationWrap)
        val requestShimmer = dialog.findViewById<View>(R.id.requestActivationShimmer)
        val requestBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.requestActivationButton)
        requestBtn.text = getString(R.string.btn_request_activation)
        val paidPulseX = android.animation.ObjectAnimator.ofFloat(requestWrap, View.SCALE_X, 1f, 1.032f, 1f).apply {
            duration = 1150L
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        val paidPulseY = android.animation.ObjectAnimator.ofFloat(requestWrap, View.SCALE_Y, 1f, 1.032f, 1f).apply {
            duration = 1150L
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        val paidPulseSet = android.animation.AnimatorSet().apply {
            playTogether(paidPulseX, paidPulseY)
            start()
        }
        var shimmerAnim: android.animation.ObjectAnimator? = null
        requestWrap.post {
            if (!dialog.isShowing || isFinishing || isDestroyed) return@post
            val widthPx = requestWrap.width.toFloat().coerceAtLeast(320f)
            requestShimmer.translationX = -96f
            shimmerAnim = android.animation.ObjectAnimator.ofFloat(requestShimmer, View.TRANSLATION_X, -96f, widthPx + 96f).apply {
                duration = 1750L
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                start()
            }
        }
        dialog.setOnDismissListener {
            paidPulseSet.cancel()
            shimmerAnim?.cancel()
            requestWrap.scaleX = 1f
            requestWrap.scaleY = 1f
        }
        val planForRequest = selectedProPlan
        requestBtn.setOnClickListener {
            paidPulseSet.cancel()
            shimmerAnim?.cancel()
            requestShimmer.visibility = View.GONE
            requestWrap.scaleX = 1f
            requestWrap.scaleY = 1f
            requestBtn.isEnabled = false
            requestBtn.text = getString(R.string.btn_sending_request)
            FirebaseUserRepo.freshIdToken { token ->
                if (token.isNullOrBlank()) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        requestBtn.isEnabled = true
                        requestBtn.text = getString(R.string.btn_request_activation)
                        Toast.makeText(this, "Please sign in again to send request.", Toast.LENGTH_LONG).show()
                    }
                    return@freshIdToken
                }
                val email = AuthSession.email(this)
                val username = AuthSession.username(this)
                val mobile = AuthSession.mobile(this)
                val vehicleNo = AuthSession.vehicleNo(this)
                adminIo.execute {
                    val res = FirebaseUserRepo.submitRechargeRequest(
                        token, email, username, mobile, vehicleNo, planForRequest, ""
                    )
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        res.onSuccess { req ->
                            pendingRechargeRequest = req
                            Toast.makeText(this, getString(R.string.toast_request_sent), Toast.LENGTH_LONG).show()
                            dialog.dismiss()
                            updateProMembershipUi()
                        }.onFailure { err ->
                            requestBtn.isEnabled = true
                            requestBtn.text = getString(R.string.btn_request_activation)
                            connectivitySession?.notifyNetworkFailure()
                            val friendly = ConnectivityMonitor.friendlyNetworkError(this, err)
                            Toast.makeText(
                                this,
                                getString(R.string.toast_request_failed_fmt, friendly),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.closeUpiDialogButton).setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun openInstalledUpiApp() {
        val upiPackages = listOf(
            "com.phonepe.app",
            "com.google.android.apps.nbu.paisa.user",
            "net.one97.paytm",
            "in.org.npci.upiapp",
            "com.dreamplug.androidapp",
            "in.amazon.mShop.android.shopping"
        )
        val launchIntents = upiPackages.mapNotNull { pkg ->
            packageManager.getLaunchIntentForPackage(pkg)
        }.toMutableList()
        if (launchIntents.isEmpty()) {
            val upiQuery = Intent(Intent.ACTION_VIEW, Uri.parse("upi://pay"))
            val resolved = packageManager.queryIntentActivities(upiQuery, 0)
            resolved.mapNotNull { info ->
                packageManager.getLaunchIntentForPackage(info.activityInfo.packageName)
            }.forEach { launchIntents.add(it) }
        }
        if (launchIntents.isEmpty()) {
            Toast.makeText(this, getString(R.string.toast_no_upi_app), Toast.LENGTH_LONG).show()
            return
        }
        if (launchIntents.size == 1) {
            runCatching { startActivity(launchIntents.first()) }
        } else {
            val chooser = Intent.createChooser(launchIntents.first(), getString(R.string.btn_open_upi_app)).apply {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, launchIntents.drop(1).toTypedArray())
            }
            runCatching { startActivity(chooser) }
        }
    }

    private fun saveUpiQrToGallery() {
        runCatching {
            val fileName = "RideHelper_Paytm_QR_${System.currentTimeMillis()}.jpg"
            val writeQr: (java.io.OutputStream) -> Unit = { out ->
                resources.openRawResource(R.drawable.paytm_qr).use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_PICTURES}/RideHelper")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not create MediaStore entry")
                contentResolver.openOutputStream(uri)?.use(writeQr)
            } else {
                val dir = java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES),
                    "RideHelper"
                ).apply { mkdirs() }
                val outFile = java.io.File(dir, fileName)
                java.io.FileOutputStream(outFile).use(writeQr)
            }
            Toast.makeText(this, "QR saved to Gallery (Pictures/RideHelper)", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(this, "Could not save QR image.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadHeaderProfilePhoto() {
        val url = AuthSession.photoUrl(this)
        if (url.isBlank()) return
        adminIo.execute {
            val circleBmp = runCatching {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val raw = conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) } ?: return@runCatching null
                    val size = minOf(raw.width, raw.height).coerceAtLeast(1)
                    val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(out)
                    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    val shader = android.graphics.BitmapShader(
                        raw,
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    val matrix = android.graphics.Matrix()
                    matrix.setTranslate(-((raw.width - size) / 2f), -((raw.height - size) / 2f))
                    shader.setLocalMatrix(matrix)
                    paint.shader = shader
                    val r = size / 2f
                    canvas.drawCircle(r, r, r, paint)
                    out
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@execute
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::b.isInitialized) {
                    b.headerProfileImage.setPadding(0, 0, 0, 0)
                    b.headerProfileImage.setImageBitmap(circleBmp)
                }
            }
        }
    }

    private fun updateProMembershipUi() {
        val expiry = AuthSession.renewalAt(this)
        val pro = AuthSession.hasPro(this)
        val isAdmin = AuthSession.isSuperAdmin(this)
        val timeLeft = expiry - TrustedClock.nowMs(this)
        val renewalWindow = pro && !isAdmin && timeLeft in 1L..TimeUnit.HOURS.toMillis(2)
        val lastHour = pro && !isAdmin && timeLeft in 1L..TimeUnit.HOURS.toMillis(1)
        val showHeaderExtras = b.homePanel.visibility == View.VISIBLE
        if (!pro || !renewalWindow) renewExpanded = false
        accountCheckHandler.removeCallbacks(proCountdownRunnable)
        if (lastHour) {
            val totalSecs = (timeLeft / 1000L).coerceAtLeast(1L)
            val mins = (totalSecs / 60L).toInt()
            val secs = (totalSecs % 60L).toInt()
            b.proCountdownText.visibility = View.VISIBLE
            b.proCountdownText.text = getString(R.string.pro_countdown_fmt, mins, secs)
            if (!Helper.animDisabledWanted()) {
                if (proCountdownAnimator == null) {
                    proCountdownAnimator = android.animation.ObjectAnimator.ofFloat(b.proCountdownText, View.ALPHA, 1f, 0.45f).apply {
                        duration = 650L
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        start()
                    }
                }
            } else {
                proCountdownAnimator?.cancel()
                proCountdownAnimator = null
                b.proCountdownText.alpha = 1f
            }
            accountCheckHandler.postDelayed(proCountdownRunnable, 1000L)
        } else {
            b.proCountdownText.visibility = View.GONE
            proCountdownAnimator?.cancel()
            proCountdownAnimator = null
            b.proCountdownText.alpha = 1f
        }
        b.headerBadge.setBackgroundResource(if (pro) R.drawable.bg_pro_badge_gold else R.drawable.bg_clay_pill)
        if (pro) {
            b.headerBadge.text = "👑 PRO"
            b.headerBadge.setTextColor(android.graphics.Color.parseColor("#FBBF24"))
        }
        if (!isAdmin && showHeaderExtras) {
            b.headerValidityRow.visibility = View.VISIBLE
            b.headerValidTillText.visibility = View.VISIBLE
            b.headerRechargeButton.visibility = View.VISIBLE
            when {
                pro && expiry > 0L -> {
                    b.headerValidTillText.text = getString(R.string.pro_valid_till_fmt, formatDateTime(expiry))
                    b.headerValidTillText.setTextColor(
                        android.graphics.Color.parseColor(if (lastHour) "#FCA5A5" else "#FFD21C")
                    )
                }
                !pro && expiry > 0L -> {
                    b.headerValidTillText.text = getString(R.string.pro_expired_title)
                    b.headerValidTillText.setTextColor(android.graphics.Color.parseColor("#FCA5A5"))
                }
                !pro -> {
                    b.headerValidTillText.text = getString(R.string.recharge_no_plan_chip)
                    b.headerValidTillText.setTextColor(android.graphics.Color.parseColor("#FDE047"))
                }
                else -> {
                    b.headerValidTillText.text = getString(R.string.pro_active_title)
                    b.headerValidTillText.setTextColor(android.graphics.Color.parseColor("#5CF29B"))
                }
            }
            if (!Helper.animDisabledWanted()) {
                if (validTillGlowAnimator == null) {
                    validTillGlowAnimator = android.animation.ObjectAnimator.ofFloat(b.headerValidTillText, View.ALPHA, 1f, 0.72f).apply {
                        duration = 1400L
                        repeatMode = android.animation.ValueAnimator.REVERSE
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                        start()
                    }
                }
            } else {
                validTillGlowAnimator?.cancel()
                validTillGlowAnimator = null
                b.headerValidTillText.alpha = 1f
            }
            if ((!pro || renewalWindow) && !Helper.animDisabledWanted()) {
                if (rechargePillAnimator == null) {
                    val sx = android.animation.ObjectAnimator.ofFloat(b.headerRechargeButton, View.SCALE_X, 1f, 1.06f, 1f).apply {
                        duration = 1200L
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                    }
                    val sy = android.animation.ObjectAnimator.ofFloat(b.headerRechargeButton, View.SCALE_Y, 1f, 1.06f, 1f).apply {
                        duration = 1200L
                        repeatCount = android.animation.ValueAnimator.INFINITE
                        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                    }
                    rechargePillAnimator = android.animation.AnimatorSet().apply {
                        playTogether(sx, sy)
                        start()
                    }
                }
            } else {
                rechargePillAnimator?.cancel()
                rechargePillAnimator = null
                b.headerRechargeButton.scaleX = 1f
                b.headerRechargeButton.scaleY = 1f
            }
        } else {
            b.headerValidityRow.visibility = View.GONE
            b.headerValidTillText.visibility = View.GONE
            b.headerRechargeButton.visibility = View.GONE
            validTillGlowAnimator?.cancel()
            validTillGlowAnimator = null
            rechargePillAnimator?.cancel()
            rechargePillAnimator = null
            b.headerValidTillText.alpha = 1f
            b.headerRechargeButton.scaleX = 1f
            b.headerRechargeButton.scaleY = 1f
        }
        val showProCard = !pro || renewalWindow || lastHour
        b.proMembershipCard.visibility = if (showProCard) View.VISIBLE else View.GONE

        b.proMembershipTitle.text = when {
            pro -> "👑  ${getString(R.string.pro_active_title)}"
            expiry > 0L -> getString(R.string.pro_expired_title)
            else -> getString(R.string.pro_choose_plan_title)
        }
        b.proMembershipStatus.visibility = View.VISIBLE
        val pendingReq = pendingRechargeRequest?.takeIf { it.status.equals("PENDING", ignoreCase = true) }
        val baseStatus = when {
            isAdmin -> getString(R.string.pro_superadmin_status)
            pro && renewalWindow && expiry > 0L -> getString(R.string.pro_valid_expiring_fmt, formatDateTime(expiry))
            pro && expiry > 0L -> getString(R.string.pro_valid_till_fmt, formatDateTime(expiry))
            pro -> getString(R.string.pro_active_status)
            expiry > 0L -> getString(R.string.pro_expired_fmt, formatDateTime(expiry))
            else -> getString(R.string.pro_select_plan_msg)
        }
        b.proMembershipStatus.text = if (pendingReq != null && (!pro || renewalWindow)) {
            val planTitle = localizedPlanTitle(pendingReq.planDays)
            "$baseStatus\n\n${getString(R.string.pro_request_pending_fmt, planTitle, pendingReq.priceRs)}"
        } else {
            baseStatus
        }

        b.proRenewToggleButton.visibility = if (pro && renewalWindow && !renewExpanded) View.VISIBLE else View.GONE
        val showPlansAndPay = !isAdmin && (!pro || (renewalWindow && renewExpanded))
        b.proPlansContainer.visibility = if (showPlansAndPay) View.VISIBLE else View.GONE
        b.proPayButton.visibility = if (showPlansAndPay) View.VISIBLE else View.GONE
        if (showPlansAndPay) {
            renderProPlans()
            b.proPayButton.text = if (pro) {
                "👑  ${getString(R.string.pro_renew_btn_fmt, localizedPlanTitle(selectedProPlan.days), selectedProPlan.priceRs)}  →"
            } else {
                "👑  ${getString(R.string.pro_pay_btn_fmt, selectedProPlan.priceRs, localizedPlanTitle(selectedProPlan.days))}  →"
            }
        }
    }

    private fun localizedPlanTitle(days: Int): String = when (days) {
        1 -> getString(R.string.plan_1d_title)
        3 -> getString(R.string.plan_3d_title)
        7 -> getString(R.string.plan_7d_title)
        15 -> getString(R.string.plan_15d_title)
        else -> getString(R.string.plan_30d_title)
    }

    private fun localizedPlanSubtitle(days: Int): String = when (days) {
        1 -> getString(R.string.plan_1d_sub)
        3 -> getString(R.string.plan_3d_sub)
        7 -> getString(R.string.plan_7d_sub)
        15 -> getString(R.string.plan_15d_sub)
        else -> getString(R.string.plan_30d_sub)
    }

    private fun renderProPlans() {
        b.proPlansContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        ProPlans.ALL.forEach { plan ->
            val selected = plan.days == selectedProPlan.days
            val row = buildPlanRowView(plan, selected, enhanced = false) {
                selectedProPlan = plan
                updateProMembershipUi()
            }
            b.proPlansContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * dp).toInt()
            })
        }
    }

    private fun buildPlanRowView(
        plan: ProPlan,
        selected: Boolean,
        enhanced: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val dp = resources.displayMetrics.density
        val padV = if (enhanced) (12 * dp).toInt() else (10 * dp).toInt()
        val padH = if (enhanced) (14 * dp).toInt() else (12 * dp).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(
                when {
                    enhanced && selected -> R.drawable.bg_plan_card_selected
                    enhanced -> R.drawable.bg_plan_card_unselected
                    selected -> R.drawable.bg_plan_selected
                    else -> R.drawable.bg_plan_unselected
                }
            )
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = if (selected) "◉" else "○"
            setTextColor(if (selected) android.graphics.Color.parseColor("#5CF29B") else android.graphics.Color.parseColor("#94A3B8"))
            textSize = if (enhanced) 18f else 16f
            setPadding(0, 0, (10 * dp).toInt(), 0)
        })
        val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = localizedPlanTitle(plan.days)
            setTextColor(android.graphics.Color.WHITE)
            textSize = if (enhanced) 15f else 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        if (plan.days == 30 || (enhanced && plan.days == 15)) {
            val badgeText = if (plan.days == 30) {
                getString(R.string.plan_popular_badge)
            } else {
                getString(R.string.recharge_best_value)
            }
            titleRow.addView(TextView(this).apply {
                text = badgeText
                setTextColor(if (plan.days == 30) android.graphics.Color.parseColor("#111827") else android.graphics.Color.WHITE)
                textSize = 9.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
                setBackgroundResource(if (plan.days == 30) R.drawable.bg_clay_btn_gold else R.drawable.bg_recharge_pill_btn)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = (8 * dp).toInt()
            })
        }
        infoCol.addView(titleRow)
        infoCol.addView(TextView(this).apply {
            text = localizedPlanSubtitle(plan.days)
            setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val priceCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.END
        }
        priceCol.addView(TextView(this).apply {
            text = "₹${plan.priceRs}"
            setTextColor(if (selected) android.graphics.Color.parseColor("#5CF29B") else android.graphics.Color.parseColor("#FDE047"))
            textSize = if (enhanced) 17.5f else 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        if (enhanced) {
            val perDay = kotlin.math.max(1, kotlin.math.round(plan.priceRs.toDouble() / plan.days.coerceAtLeast(1)).toInt())
            priceCol.addView(TextView(this).apply {
                text = getString(R.string.recharge_per_day_fmt, perDay)
                setTextColor(android.graphics.Color.parseColor("#93C5FD"))
                textSize = 10.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
        row.addView(priceCol)
        return row
    }

    private fun showRechargePlansDialog() {
        if (isFinishing || isDestroyed) return
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_clay_recharge_plans)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.setCancelable(true)

        val halo = dialog.findViewById<View>(R.id.rechargeHeroHalo)
        val statusPill = dialog.findViewById<TextView>(R.id.rechargeCurrentStatusPill)
        val pendingBanner = dialog.findViewById<TextView>(R.id.rechargePendingBanner)
        val plansList = dialog.findViewById<LinearLayout>(R.id.rechargePlansList)
        val proceedBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.rechargeProceedButton)
        val closeBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.rechargeCloseButton)

        val expiry = AuthSession.renewalAt(this)
        val pro = AuthSession.hasPro(this)
        statusPill.text = when {
            pro && expiry > 0L -> getString(R.string.recharge_active_chip_fmt, formatDateTime(expiry))
            expiry > 0L -> getString(R.string.recharge_expired_chip_fmt, formatDateTime(expiry))
            else -> getString(R.string.recharge_no_plan_chip)
        }
        statusPill.setTextColor(
            android.graphics.Color.parseColor(
                when {
                    pro -> "#5CF29B"
                    expiry > 0L -> "#FCA5A5"
                    else -> "#FDE047"
                }
            )
        )

        val pendingReq = pendingRechargeRequest?.takeIf { it.status.equals("PENDING", ignoreCase = true) }
        if (pendingReq != null) {
            pendingBanner.visibility = View.VISIBLE
            pendingBanner.text = getString(
                R.string.pro_request_pending_fmt,
                localizedPlanTitle(pendingReq.planDays),
                pendingReq.priceRs
            )
        } else {
            pendingBanner.visibility = View.GONE
        }

        val dp = resources.displayMetrics.density
        lateinit var renderSheetPlans: () -> Unit
        renderSheetPlans = {
            plansList.removeAllViews()
            ProPlans.ALL.forEach { plan ->
                val selected = plan.days == selectedProPlan.days
                val card = buildPlanRowView(plan, selected, enhanced = true) {
                    selectedProPlan = plan
                    renderSheetPlans()
                    updateProMembershipUi()
                }
                if (selected) {
                    card.scaleX = 0.97f
                    card.scaleY = 0.97f
                    card.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
                }
                plansList.addView(card, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (9 * dp).toInt()
                })
            }
            proceedBtn.text = getString(
                R.string.recharge_proceed_btn_fmt,
                selectedProPlan.priceRs,
                localizedPlanTitle(selectedProPlan.days)
            )
        }
        renderSheetPlans()

        val haloPulse = android.animation.AnimatorSet().apply {
            val sx = android.animation.ObjectAnimator.ofFloat(halo, View.SCALE_X, 1f, 1.08f, 1f).apply {
                duration = 1400L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            val sy = android.animation.ObjectAnimator.ofFloat(halo, View.SCALE_Y, 1f, 1.08f, 1f).apply {
                duration = 1400L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            playTogether(sx, sy)
            start()
        }

        proceedBtn.setOnClickListener {
            dialog.dismiss()
            startUpiPayment()
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { haloPulse.cancel() }

        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun formatDate(time: Long): String = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(java.util.Date(time))
    private fun formatDateTime(time: Long): String = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(java.util.Date(time))

    private fun showDatePicker(initial: Long, onChosen: (Long) -> Unit) {
        val calendar = Calendar.getInstance().apply { timeInMillis = initial }
        DatePickerDialog(this, { _, year, month, day ->
            val chosen = Calendar.getInstance().apply {
                set(year, month, day, 0, 0, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            onChosen(chosen)
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun loadAdminUsers() {
        if (!AuthSession.isSuperAdmin(this)) return
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            adminIo.execute {
                val result = FirebaseUserRepo.listUsers(token, AuthSession.email(this))
                runOnUiThread {
                    if (!::b.isInitialized || isFinishing) return@runOnUiThread
                    b.adminUsersList.removeAllViews()
                    result.onSuccess { users ->
                        if (users.isEmpty()) addAdminUserLabel("No registered users found.")
                        users.forEach { user -> renderAdminUser(user) }
                    }.onFailure { addAdminUserLabel(ConnectivityMonitor.friendlyNetworkError(this, it)) }
                }
            }
        }
    }

    private fun addAdminUserLabel(text: String) {
        b.adminUsersList.addView(TextView(this).apply {
            this.text = text; setTextColor(android.graphics.Color.WHITE); textSize = 12f
            setPadding(4, 10, 4, 10)
        })
    }

    private fun renderAdminUser(user: RegisteredUser) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 10, 12, 10)
            setBackgroundResource(R.drawable.bg_clay_surface)
            val margin = (resources.displayMetrics.density * 7).toInt()
            (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = margin
        }
        val state = when {
            !user.active -> "BLOCKED"
            user.renewalAt > System.currentTimeMillis() -> "PRO until ${formatDate(user.renewalAt)}"
            user.renewalAt > 0L -> "PRO expired"
            else -> "PENDING PRO · payment awaits admin verification"
        }
        row.addView(TextView(this).apply {
            text = "${user.username} · ${user.email}\n${user.mobile} · ${user.vehicleNo.ifBlank { "Vehicle not added" }} · $state"
            setTextColor(android.graphics.Color.WHITE); textSize = 12f
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun action(label: String, click: () -> Unit) {
            actions.addView(com.google.android.material.button.MaterialButton(this).apply {
                text = label; isAllCaps = false; textSize = 10f
                setOnClickListener { click() }
            }, LinearLayout.LayoutParams(0, (40 * resources.displayMetrics.density).toInt(), 1f))
        }
        action("30 days") { changeUserSubscription(user, null) }
        action("Set date") { showDatePicker(user.renewalAt.takeIf { it > 0 } ?: System.currentTimeMillis()) { changeUserSubscription(user, it) } }
        action(if (user.active) "Block" else "Unblock") { setUserBlocked(user, !user.active) }
        row.addView(actions)
        b.adminUsersList.addView(row)
    }

    private fun changeUserSubscription(user: RegisteredUser, chosenExpiry: Long?) {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            val start = System.currentTimeMillis()
            val expiry = chosenExpiry?.let { Calendar.getInstance().apply {
                timeInMillis = it; set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59); set(Calendar.MILLISECOND, 999)
            }.timeInMillis } ?: (start + TimeUnit.DAYS.toMillis(30))
            adminIo.execute {
                val error = FirebaseUserRepo.setSubscription(token, AuthSession.email(this), user.email, start, expiry)
                runOnUiThread {
                    Toast.makeText(this, error ?: "Pro membership updated for ${user.email}", Toast.LENGTH_LONG).show()
                    loadAdminUsers()
                }
            }
        }
    }

    private fun setUserBlocked(user: RegisteredUser, blocked: Boolean) {
        if (user.email.equals(AuthSession.email(this), true)) {
            Toast.makeText(this, "Superadmin account cannot be blocked here.", Toast.LENGTH_SHORT).show(); return
        }
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            adminIo.execute {
                val error = FirebaseUserRepo.setUserActive(token, AuthSession.email(this), user.email, !blocked)
                runOnUiThread {
                    Toast.makeText(this, error ?: if (blocked) "User blocked. Sign-in will be rejected on next check." else "User access restored.", Toast.LENGTH_LONG).show()
                    loadAdminUsers()
                }
            }
        }
    }

    private fun saveAnnouncement(active: Boolean) {
        val message = b.adminAnnouncementInput.text?.toString().orEmpty().trim()
        val showAlert = b.adminAnnouncementAlertCheck.isChecked
        if (active && message.isBlank()) {
            Toast.makeText(this, "Enter a message first.", Toast.LENGTH_SHORT).show(); return
        }
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            adminIo.execute {
                val error = FirebaseUserRepo.setAnnouncement(token, AuthSession.email(this), if (active) message else "", active,
                    if (active) showAlert else false)
                runOnUiThread {
                    Toast.makeText(this, error ?: if (active) "Message sent to users." else "Message deleted.", Toast.LENGTH_SHORT).show()
                    if (!active) {
                        b.adminAnnouncementInput.setText("")
                        b.adminAnnouncementAlertCheck.isChecked = false
                    }
                    loadAnnouncementForAdmin(); loadAnnouncementForUser()
                }
            }
        }
    }

    private fun loadAnnouncementForAdmin() {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            adminIo.execute {
                FirebaseUserRepo.fetchAnnouncement(token).onSuccess { announcement ->
                    runOnUiThread {
                        if (::b.isInitialized && !isFinishing) {
                            b.adminAnnouncementInput.setText(if (announcement.active) announcement.message else "")
                            b.adminAnnouncementAlertCheck.isChecked = announcement.active && announcement.showAlert
                        }
                    }
                }
            }
        }
    }

    private fun loadAnnouncementForUser(force: Boolean = false) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (!force && nowMs - lastAnnouncementCheckAtMs < 20_000L) return
        lastAnnouncementCheckAtMs = nowMs
        RemoteSpeedConfig.loadAndApply(this)
        if (b.announcementCard.visibility != View.VISIBLE) {
            SkeletonPulse.setVisible(b.homeCloudSkeleton, true)
        }
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                runOnUiThread { SkeletonPulse.setVisible(b.homeCloudSkeleton, false) }
                return@freshIdToken
            }
            adminIo.execute {
                FirebaseUserRepo.fetchSpeedConfig(token).onSuccess { cfg ->
                    RemoteSpeedConfig.saveAndApply(this, cfg)
                }
                val annRes = FirebaseUserRepo.fetchAnnouncement(token)
                if (annRes.isFailure) {
                    runOnUiThread {
                        if (::b.isInitialized && !isFinishing) SkeletonPulse.setVisible(b.homeCloudSkeleton, false)
                    }
                    return@execute
                }
                annRes.onSuccess { announcement ->
                    val localizedMsg = if (announcement.active && announcement.message.isNotBlank()) {
                        AppNotifier.translateForCurrentLanguage(this, announcement.message)
                    } else {
                        announcement.message
                    }
                    runOnUiThread {
                        if (!::b.isInitialized || isFinishing) return@runOnUiThread
                        SkeletonPulse.setVisible(b.homeCloudSkeleton, false)
                        val localVer = AppUpdater.currentVersionName(this)
                        val decision = AppUpdater.shouldShowAnnouncement(announcement, localVer)
                        if (decision == null) {
                            b.announcementCard.visibility = View.GONE
                            announcementIconAnimator?.cancel()
                            announcementIconAnimator = null
                            mandatoryGlobalForcedUpdate = false
                            mandatoryUpdateRequired = !AuthSession.isSuperAdmin(this) && mandatoryUserForcedUpdate
                            AppUpdater.checkLatest(this) { updRes ->
                                val latestVer = updRes.getOrNull()?.versionName ?: return@checkLatest
                                if (!::b.isInitialized || isFinishing || isDestroyed) return@checkLatest
                                applyAnnouncementUi(announcement, localizedMsg, localVer, latestVer)
                            }
                        } else {
                            applyAnnouncementUi(announcement, localizedMsg, localVer, latestRemoteVer = null)
                        }
                    }
                }
            }
        }
    }

    private fun applyAnnouncementUi(
        announcement: FirebaseUserRepo.Announcement,
        localizedMsg: String,
        localVer: String,
        latestRemoteVer: String?
    ) {
        val showAnnouncement = AppUpdater.shouldShowAnnouncement(
            announcement, localVer, latestRemoteVer
        ) == true && localizedMsg.isNotBlank()
        b.announcementText.text = localizedMsg
        val announcementWasVisible = b.announcementCard.visibility == View.VISIBLE
        b.announcementCard.visibility = if (showAnnouncement) View.VISIBLE else View.GONE
        if (!showAnnouncement) {
            announcementIconAnimator?.cancel()
            announcementIconAnimator = null
            mandatoryGlobalForcedUpdate = false
            mandatoryUpdateRequired = !AuthSession.isSuperAdmin(this) && mandatoryUserForcedUpdate
            b.announcementUpdateButton.visibility = View.GONE
            return
        }
        if (!announcementWasVisible && !Helper.animDisabledWanted()) {
            b.announcementCard.alpha = 0f
            b.announcementCard.translationY = 14f
            b.announcementCard.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(320L)
                .start()
        }
        if (!Helper.animDisabledWanted() && announcementIconAnimator == null) {
            val icon = b.announcementCardIcon
            val px = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 1.16f, 1f).apply {
                duration = 1_100L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            val py = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 1.16f, 1f).apply {
                duration = 1_100L
                repeatCount = android.animation.ValueAnimator.INFINITE
            }
            announcementIconAnimator = android.animation.AnimatorSet().apply {
                playTogether(px, py)
                start()
            }
        }
        val needsGlobalUpdate = announcement.mandatoryUpdate && announcement.showAlert
        mandatoryGlobalForcedUpdate = !AuthSession.isSuperAdmin(this) && needsGlobalUpdate
        mandatoryUpdateRequired = !AuthSession.isSuperAdmin(this) &&
            (mandatoryGlobalForcedUpdate || mandatoryUserForcedUpdate)
        val looksLikeUpdateMsg = AppUpdater.isUpdateAnnouncementText(announcement.message) || announcement.mandatoryUpdate
        val wireInstallButton = {
                btn: com.google.android.material.button.MaterialButton,
                mandatory: Boolean,
                onBeforeOpenDialog: (() -> Unit)? ->
            val checkingLabel = getString(R.string.update_checking_btn)
            val defaultLabel = getString(R.string.btn_download_install)
            btn.isEnabled = true
            btn.isClickable = true
            if (btn.text.toString() == checkingLabel) {
                btn.text = defaultLabel
            }
            btn.setOnClickListener {
                btn.isEnabled = false
                btn.text = checkingLabel
                AppUpdater.checkLatest(this, force = true) { updRes ->
                    if (isFinishing || isDestroyed) return@checkLatest
                    btn.isEnabled = true
                    btn.text = defaultLabel
                    updRes.onSuccess { info ->
                        if (info.isNewer || mandatory) {
                            onBeforeOpenDialog?.invoke()
                            AppUpdater.showUpdateDialog(this, info, mandatory = mandatory)
                        } else {
                            Toast.makeText(this, getString(R.string.update_latest_msg_fmt, localVer), Toast.LENGTH_SHORT).show()
                        }
                    }.onFailure { err ->
                        connectivitySession?.notifyNetworkFailure()
                        Toast.makeText(
                            this,
                            ConnectivityMonitor.friendlyNetworkError(this, err),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        b.announcementUpdateButton.visibility = if (needsGlobalUpdate || looksLikeUpdateMsg) View.VISIBLE else View.GONE
        wireInstallButton(b.announcementUpdateButton, needsGlobalUpdate, null)
        if (needsGlobalUpdate && announcement.showAlert && !AuthSession.isSuperAdmin(this) && !AppUpdater.isMandatoryShowing()) {
            triggerMandatoryUpdateDialogNow(localizedMsg)
        }
        val notifKey = "notified_announcement_${announcement.updatedAt}_${announcement.message.hashCode()}"
        if (!reminderPrefs.getBoolean(notifKey, false)) {
            reminderPrefs.edit().putBoolean(notifKey, true).apply()
            AppNotifier.showHeadsUpNotification(
                this,
                2002,
                getString(R.string.msg_from_ridehelper),
                localizedMsg,
                openUpdate = needsGlobalUpdate || looksLikeUpdateMsg
            )
        }
        if (announcement.showAlert && !needsGlobalUpdate) {
            val key = "announcement_${announcement.updatedAt}_${announcement.message.hashCode()}"
            if (!reminderPrefs.getBoolean(key, false)) {
                reminderPrefs.edit().putBoolean(key, true).apply()
                val dialogView = layoutInflater.inflate(R.layout.dialog_announcement, null, false)
                dialogView.findViewById<TextView>(R.id.announcementDialogBody).text = localizedMsg
                val alertIcon = dialogView.findViewById<android.widget.ImageView>(R.id.announcementDialogIcon)
                val installButton = dialogView.findViewById<com.google.android.material.button.MaterialButton>(
                    R.id.announcementInstallButton
                )
                installButton.visibility = if (needsGlobalUpdate || looksLikeUpdateMsg) View.VISIBLE else View.GONE
                val alertDialog = MaterialAlertDialogBuilder(this)
                    .setView(dialogView)
                    .setPositiveButton(getString(R.string.btn_got_it), null)
                    .create()
                wireInstallButton(installButton, needsGlobalUpdate) {
                    runCatching { alertDialog.dismiss() }
                }
                val iconPulseX = android.animation.ObjectAnimator.ofFloat(
                    alertIcon, View.SCALE_X, 1f, 1.12f, 1f
                ).apply {
                    duration = 1_100L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                }
                val iconPulseY = android.animation.ObjectAnimator.ofFloat(
                    alertIcon, View.SCALE_Y, 1f, 1.12f, 1f
                ).apply {
                    duration = 1_100L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                }
                alertDialog.setOnShowListener {
                    dialogView.alpha = 0f
                    dialogView.scaleX = 0.94f
                    dialogView.scaleY = 0.94f
                    dialogView.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(260L)
                        .start()
                    iconPulseX.start()
                    iconPulseY.start()
                }
                alertDialog.setOnDismissListener {
                    iconPulseX.cancel()
                    iconPulseY.cancel()
                }
                alertDialog.show()
            }
        }
    }

    private fun triggerMandatoryUpdateDialogNow(notifMsg: String) {
        if (AuthSession.isSuperAdmin(this) || isFinishing || isDestroyed) return
        val localVer = AppUpdater.currentVersionName(this)
        AppUpdater.checkLatest(this) { updRes ->
            updRes.onSuccess { info ->
                if (isFinishing || isDestroyed || AppUpdater.isMandatoryShowing()) return@onSuccess
                val canInstallRemote = info.apkUrl.isNotBlank() && (
                    info.isNewer ||
                        (!info.versionName.equals(localVer, ignoreCase = true) &&
                            !AppUpdater.isNewerVersion(localVer, info.versionName))
                    )
                if (canInstallRemote) {
                    AppNotifier.showHeadsUpNotification(
                        this,
                        2003,
                        getString(R.string.dialog_mandatory_update_title),
                        notifMsg.ifBlank { getString(R.string.update_available_msg_fmt, info.tagName) },
                        forceMandatoryUpdate = true
                    )
                    AppUpdater.showUpdateDialog(this, info, mandatory = true)
                }
            }
        }
    }

    private fun showProReminderIfNeeded() {
        if (AuthSession.isSuperAdmin(this) || proReminderShownThisLaunch) return
        val expires = AuthSession.renewalAt(this)
        val left = expires - TrustedClock.nowMs(this)
        if (left <= 0L || left > TimeUnit.HOURS.toMillis(2)) return
        proReminderShownThisLaunch = true
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.pro_reminder_title))
            .setMessage(getString(R.string.pro_reminder_msg_fmt, formatDateTime(expires)))
            .setNegativeButton(getString(R.string.btn_skip), null)
            .setPositiveButton(getString(R.string.btn_renew_pro)) { _, _ ->
                renewExpanded = true
                updateProMembershipUi()
                startUpiPayment()
            }
            .show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun showPage(pageId: Int) {
        val incoming = when (pageId) {
            R.id.nav_rides -> b.ridesPanel
            R.id.nav_revenue -> b.revenuePanel
            R.id.nav_settings -> b.settingsPanel
            R.id.nav_help -> b.helpPanel
            else -> b.homePanel
        }
        val noAnim = Helper.animDisabledWanted()
        listOf(b.homePanel, b.ridesPanel, b.revenuePanel, b.settingsPanel, b.helpPanel).filter { it != incoming }.forEach { panel ->
            if (noAnim) {
                panel.animate().cancel()
                panel.visibility = View.GONE
                panel.alpha = 1f
            } else {
                panel.animate().alpha(0f).setDuration(100).withEndAction { panel.visibility = View.GONE }.start()
            }
        }
        if (noAnim) {
            incoming.animate().cancel()
            incoming.alpha = 1f
            incoming.translationY = 0f
            incoming.visibility = View.VISIBLE
        } else {
            incoming.alpha = 0f
            incoming.visibility = View.VISIBLE
            incoming.translationY = 12f
            incoming.animate().alpha(1f).translationY(0f).setDuration(200).start()
        }
        if (b.bottomNav.selectedItemId != pageId) {
            changingPage = true
            b.bottomNav.selectedItemId = pageId
            changingPage = false
        }
        if (pageId == R.id.nav_home || pageId == R.id.nav_settings) {
            refreshPermissionState()
            refreshHelperUi()
        }
        if (pageId == R.id.nav_help) {
            loadReferralSection(forceRefresh = true)
        }
        val onHome = pageId == R.id.nav_home
        b.headerWelcomeCard.visibility = if (onHome) View.VISIBLE else View.GONE
        if (!onHome) {
            b.headerValidityRow.visibility = View.GONE
            b.headerValidTillText.visibility = View.GONE
            b.headerRechargeButton.visibility = View.GONE
        } else {
            updateProMembershipUi()
        }
        b.homeWhatsappHelpButton.visibility = if (onHome) View.VISIBLE else View.GONE
        if (onHome) {
            startWhatsappHelpAnimLoop(initialDelayMs = 800L)
        } else {
            stopAndResetWhatsappHelpAnim()
        }
        if (pageId == R.id.nav_rides || pageId == R.id.nav_revenue || pageId == R.id.nav_home) refreshLogs()
        accountCheckHandler.removeCallbacks(accountCheckRunnable)
        accountCheckHandler.postDelayed(accountCheckRunnable, accountCheckIntervalMs())
    }

    private fun setupLanguageSelector() {
        val current = LocaleHelper.currentLanguage(this)
        val buttons = listOf(
            b.langEnButton to LocaleHelper.LANG_EN,
            b.langHiButton to LocaleHelper.LANG_HI,
            b.langMrButton to LocaleHelper.LANG_MR
        )
        buttons.forEach { (btn, code) ->
            btn.setBackgroundResource(if (current == code) R.drawable.bg_clay_btn_green else R.drawable.bg_clay_pill)
            btn.setOnClickListener {
                if (LocaleHelper.setLanguage(this, code)) {
                    val msgId = when (code) {
                        LocaleHelper.LANG_HI -> R.string.language_changed_hi
                        LocaleHelper.LANG_MR -> R.string.language_changed_mr
                        else -> R.string.language_changed_en
                    }
                    Toast.makeText(this, getString(msgId), Toast.LENGTH_SHORT).show()
                    val relaunch = Intent(this, MainActivity::class.java).apply {
                        putExtra("open_tab", R.id.nav_settings)
                        addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    startActivity(relaunch)
                    finish()
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            }
        }
    }

    private fun refreshDashboard() {
        val permissionsReady = allPermissionsReady()
        val enabled = TurboRuntime.enabled
        val active = enabled && permissionsReady
        val titleText = when {
            enabled && permissionsReady -> getString(R.string.ride_helper_on)
            enabled -> "${getString(R.string.ride_helper_on)} (Setup)"
            else -> getString(R.string.ride_helper_off)
        }
        if (b.heroTitle.text != titleText) b.heroTitle.text = titleText
        val subText = getString(if (enabled) R.string.auto_booking_on_sub else R.string.auto_booking_off_sub)
        if (b.heroSubtitle.text != subText) b.heroSubtitle.text = subText

        val desiredBg = if (enabled) R.drawable.bg_clay_active_on else R.drawable.bg_clay_active_off
        if (b.engineCard.tag != desiredBg) {
            b.engineCard.tag = desiredBg
            b.engineCard.setBackgroundResource(desiredBg)
        }
        if (enabled && !Helper.animDisabledWanted()) {
            if (b.engineGlowBorder.visibility != View.VISIBLE) {
                b.engineGlowBorder.visibility = View.VISIBLE
            }
            if (engineGlowAnimator == null) {
                engineGlowAnimator = android.animation.ObjectAnimator.ofFloat(b.engineGlowBorder, View.ALPHA, 0.12f, 1f).apply {
                    duration = 650L
                    repeatMode = android.animation.ValueAnimator.REVERSE
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            engineGlowAnimator?.cancel()
            engineGlowAnimator = null
            b.engineGlowBorder.visibility = if (enabled) View.VISIBLE else View.GONE
            b.engineGlowBorder.alpha = 1f
        }

        val isPro = AuthSession.hasPro(this)
        b.headerBadge.visibility = if (isPro) android.view.View.VISIBLE else android.view.View.GONE
        if (isPro) {
            if (b.headerBadge.text != "👑 PRO") b.headerBadge.text = "👑 PRO"
            b.headerBadge.setBackgroundResource(R.drawable.bg_pro_badge_gold)
            b.headerBadge.setTextColor(android.graphics.Color.parseColor("#FBBF24"))
        }

        if (lastHeroActive != active) {
            lastHeroActive = active
            if (Helper.animDisabledWanted()) {
                b.statusIcon.rotation = if (active) 360f else 0f
            } else {
                b.statusIcon.animate().rotationBy(if (active) 360f else 0f).setDuration(650).start()
            }
        }
    }

    private fun refreshPermissionState() {
        val accessibility = isAccessibilityEnabled()
        val notification = isNotificationAccessEnabled()
        val overlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        val battery = isIgnoringBatteryOptimizations()
        val postNotifications = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        setPermissionRow(b.permissionAccessibilityStatus, b.accessibilityButton, getString(R.string.perm_acc_label), accessibility, getString(R.string.perm_acc_btn))
        setPermissionRow(b.permissionPostNotificationsStatus, b.postNotificationsButton, getString(R.string.perm_post_notif_label), postNotifications, getString(R.string.perm_post_notif_btn))
        setPermissionRow(b.permissionNotificationStatus, b.notificationButton, getString(R.string.perm_notif_access_label), notification, getString(R.string.perm_notif_access_btn))
        setPermissionRow(b.permissionOverlayStatus, b.overlayButton, getString(R.string.perm_overlay_label), overlay, getString(R.string.perm_overlay_btn))
        setPermissionRow(b.permissionBatteryStatus, b.batteryButton, getString(R.string.perm_battery_label), battery, getString(R.string.perm_battery_btn))
        b.permissionPostNotificationsStatus.visibility = if (Build.VERSION.SDK_INT >= 33 && !postNotifications) View.VISIBLE else View.GONE
        b.postNotificationsButton.visibility = if (Build.VERSION.SDK_INT >= 33 && !postNotifications) View.VISIBLE else View.GONE
        b.permissionSetupCard.visibility = if (missingPermissions().isEmpty()) View.GONE else View.VISIBLE
        refreshDashboard()
    }

    private fun setPermissionRow(status: android.widget.TextView, button: com.google.android.material.button.MaterialButton,
                                 label: String, granted: Boolean, actionText: String) {
        status.text = getString(R.string.perm_needs_setup_fmt, label)
        status.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
        status.visibility = if (granted) View.GONE else View.VISIBLE
        button.text = actionText
        button.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun missingPermissions(): List<String> = buildList {
        if (!isAccessibilityEnabled()) add("Accessibility service")
        if (!isNotificationAccessEnabled()) add("Notification access")
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this@MainActivity)) add("Overlay permission")
        if (!isIgnoringBatteryOptimizations()) add("Battery optimization exemption")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) add("Notifications")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) add("Nearby devices")
    }

    private fun allPermissionsReady() = missingPermissions().isEmpty()

    private fun showPermissionSetupIfNeeded(force: Boolean = false) {
        val missing = missingPermissions()
        val preferences = getSharedPreferences("turbo_settings", MODE_PRIVATE)
        if (missing.isEmpty() || (!force && (permissionDialogShown || preferences.getBoolean("permission_intro_shown", false)))) return
        permissionDialogShown = true
        preferences.edit().putBoolean("permission_intro_shown", true).apply()
        activeSetupDialog?.dismiss()
        val dialog = android.app.Dialog(this)
        activeSetupDialog = dialog
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_clay_setup)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.setCancelable(true)
        dialog.findViewById<TextView>(R.id.setupDialogSubtitle).text =
            "${missing.size} permission${if (missing.size == 1) " is" else "s are"} needed to detect and accept rides automatically."
        dialog.findViewById<TextView>(R.id.setupChecklistText).text =
            missing.joinToString("\n") { "⚡  $it" }
        val needsRestrictedHelp = Build.VERSION.SDK_INT >= 33 && (!isAccessibilityEnabled() || !isNotificationAccessEnabled())
        val restrictedBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.setupRestrictedBtn)
        val restrictedHint = dialog.findViewById<TextView>(R.id.setupRestrictedHint)
        restrictedBtn.visibility = if (needsRestrictedHelp) View.VISIBLE else View.GONE
        restrictedHint.visibility = if (needsRestrictedHelp) View.VISIBLE else View.GONE
        restrictedBtn.setOnClickListener {
            guidingPermissions = true
            dialog.dismiss()
            openRestrictedSettingsAppInfo()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.setupLaterBtn).setOnClickListener {
            guidingPermissions = false
            dialog.dismiss()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.setupStartBtn).setOnClickListener {
            guidingPermissions = true
            dialog.dismiss()
            openFirstMissingPermission()
        }
        dialog.show()
    }

    private fun openRestrictedSettingsAppInfo() {
        val brand = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        val isVivoFamily = brand.contains("vivo") || brand.contains("iqoo")
        if (isVivoFamily) {
            Helper.requestSettingsAutoScroll(
                Helper.SettingsScrollTarget.RESTRICTED_SETTINGS,
                listOf("Ride Helper")
            )
            val manageIntent = Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val bundle = Bundle().apply {
                    putString(":settings:fragment_args_key", packageName)
                    putString(Intent.EXTRA_PACKAGE_NAME, packageName)
                }
                putExtra(":settings:fragment_args_key", packageName)
                putExtra(":settings:show_fragment_args", bundle)
                putExtra(Intent.EXTRA_PACKAGE_NAME, packageName)
            }
            if (runCatching { startActivity(manageIntent) }.isSuccess) {
                Toast.makeText(
                    this,
                    "Tap 'Ride Helper' → ⋮ (top right) → Allow restricted settings!",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            Toast.makeText(
                this,
                "Tap ⋮ (top right) → Allow restricted settings, then come back!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openFirstMissingPermission() {
        when {
            !isAccessibilityEnabled() -> openAccessibility()
            !isNotificationAccessEnabled() -> openNotificationAccess()
            Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this) -> openOverlay()
            !isIgnoringBatteryOptimizations() -> openBatterySettings()
            Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 40)
            Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES), 40)
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, com.core.helper.UiAssistService::class.java)
        val legacyExpected = ComponentName(this, TripAccessibilityService::class.java)
        val listed = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { raw ->
                val parsed = ComponentName.unflattenFromString(raw.trim())
                parsed == expected || parsed == legacyExpected ||
                    raw.trim().equals(expected.flattenToString(), ignoreCase = true)
            }
        if (listed) return true
        val am = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val enabledList = runCatching {
            am?.getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        }.getOrNull().orEmpty()
        return enabledList.any { info ->
            val id = info.id ?: return@any false
            val parsed = ComponentName.unflattenFromString(id)
            parsed == expected || parsed == legacyExpected ||
                id.equals(expected.flattenToString(), ignoreCase = true)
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

    private fun isIgnoringBatteryOptimizations(): Boolean =
        AccessibilityAlertManager.isBatteryExemptSatisfied(this)

    private fun openAccessibility() {
        Helper.requestSettingsAutoScroll(
            Helper.SettingsScrollTarget.ACCESSIBILITY_APP,
            listOf("Ride Helper")
        )
        val component = "$packageName/com.core.helper.UiAssistService"
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            val bundle = Bundle().apply { putString(":settings:fragment_args_key", component) }
            putExtra(":settings:fragment_args_key", component)
            putExtra(":settings:show_fragment_args", bundle)
        }
        runCatching { startActivity(intent) }
            .onFailure { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    private fun openNotificationAccess() {
        Helper.requestSettingsAutoScroll(
            Helper.SettingsScrollTarget.GENERIC_SETTING,
            listOf("Ride Helper")
        )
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
    private fun openOverlay() {
        Helper.requestSettingsAutoScroll(
            Helper.SettingsScrollTarget.GENERIC_SETTING,
            listOf("Ride Helper")
        )
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }
    private fun openBatterySettings() {
        val osExempt = Build.VERSION.SDK_INT < 23 ||
            getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        AccessibilityAlertManager.markBatteryPromptOpened(this)
        Helper.requestSettingsAutoScroll(
            Helper.SettingsScrollTarget.GENERIC_SETTING,
            listOf("Ride Helper", "Unrestricted", "Allow background usage")
        )
        if (osExempt) {
            StartupPermissions.openOemAutostartOrBatterySettings(this)
        } else {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }.onFailure {
                StartupPermissions.openOemAutostartOrBatterySettings(this)
            }
        }
    }

    private fun openAboutPhone() {
        DevOptionsGuide.openAboutPhone(this)
    }

    private fun readAndSave() {
        val dashFare = b.dashboardMinFare.text?.toString()?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: TurboRuntime.minFare
        val maxRaw = b.dashboardMaxFare.text?.toString()?.trim().orEmpty()
        val dashMaxFare = if (maxRaw.isEmpty()) {
            0.0
        } else {
            maxRaw.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: TurboRuntime.maxFare
        }
        TurboRuntime.minFare = dashFare
        TurboRuntime.maxFare = if (dashMaxFare > 0.0 && dashMaxFare >= dashFare) dashMaxFare else 0.0
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.olaMinFare = dashFare
        TurboRuntime.uberMinFare = dashFare
        TurboRuntime.rapidoMinFare = dashFare
        TurboRuntime.bharatTaxiMinFare = dashFare
        refreshFareUi(syncInputs = false)
        TurboRuntime.minFarePerKm = 0.0
        applyDistanceInputs(showError = false)
        TurboRuntime.airportOnly = false
        TurboRuntime.longTripOnly = false
        TurboRuntime.surgeRequired = false
        TurboRuntime.dryRun = false
        TurboRuntime.manualConfirm = false
        TurboRuntime.dailyLimit = 0
        TurboRuntime.workingStartHour = 0
        TurboRuntime.workingEndHour = 0
        TurboRuntime.clickDelayMs = 0L
        TurboRuntime.keywords = TurboRuntime.defaultKeywords()
        TurboRuntime.perAppKeywordsCustom = false
        TurboRuntime.olaKeywords = TurboRuntime.keywords
        TurboRuntime.uberKeywords = TurboRuntime.keywords
        TurboRuntime.rapidoKeywords = TurboRuntime.keywords
        TurboRuntime.bharatTaxiKeywords = TurboRuntime.keywords
        if (b.gotoEnabledSwitch.isChecked && !b.gotoAreasInput.text.isNullOrBlank()) {
            addGotoAreaFromInput(silent = true)
        }
        TurboRuntime.gotoEnabled = b.gotoEnabledSwitch.isChecked
        TurboRuntime.targetOla = b.olaSwitch.isChecked
        TurboRuntime.targetUber = b.uberSwitch.isChecked
        TurboRuntime.targetRapido = b.rapidoSwitch.isChecked
        TurboRuntime.targetBharatTaxi = b.bharatTaxiSwitch.isChecked
        TurboRuntime.save(this)
        saveAndService()
        refreshDashboard()
    }

    private fun saveAndService() {
        TurboRuntime.save(this)
        if (TurboRuntime.enabled) {
            runCatching {
                ContextCompat.startForegroundService(this, Intent(this, com.core.helper.BackgroundKeepService::class.java))
            }
        } else {
            runCatching { stopService(Intent(this, com.core.helper.BackgroundKeepService::class.java)) }
            FloatingOverlayController.clearPausedBadge()
        }
        TripAccessibilityService.refreshPill(this)
        adminIo.execute {
            runCatching {
                val e = AuthSession.email(applicationContext)
                if (e.isNotBlank()) FirebaseUserRepo.syncDriverHealthIfDue(applicationContext, e, force = false)
            }
        }
    }

    private fun formatKmInput(value: Double): String {
        if (!value.isFinite() || value <= 0.0) return ""
        val rounded = kotlin.math.round(value * 100.0) / 100.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
    }

    private fun parseDistanceKm(raw: String?): Double? {
        val clean = raw.orEmpty().trim()
        if (clean.isEmpty()) return 0.0
        val parsed = clean.toDoubleOrNull() ?: return null
        if (!parsed.isFinite() || parsed < 0.0) return null
        return parsed
    }

    private fun applyDistanceInputs(showError: Boolean): Boolean {
        val pickupKm = parseDistanceKm(b.maxPickupKmInput.text?.toString())
        val dropKm = parseDistanceKm(b.maxDropKmInput.text?.toString())
        if (pickupKm == null || dropKm == null) {
            if (showError) {
                Toast.makeText(this, getString(R.string.toast_invalid_distance), Toast.LENGTH_SHORT).show()
            }
            return false
        }
        TurboRuntime.maxPickupKm = pickupKm
        TurboRuntime.maxDropKm = dropKm
        if (showError) {
            b.maxPickupKmInput.setText(formatKmInput(pickupKm))
            b.maxDropKmInput.setText(formatKmInput(dropKm))
            TurboRuntime.save(this)
        }
        return true
    }

    private fun addGotoAreaFromInput(silent: Boolean = false) {
        val raw = b.gotoAreasInput.text?.toString().orEmpty()
        val entries = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (entries.isEmpty()) {
            if (!silent) {
                Toast.makeText(this, getString(R.string.goto_enter_area_toast), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val list = TurboRuntime.gotoAreas.toMutableList()
        if (list.size >= TurboRuntime.MAX_GOTO_AREAS) {
            if (!silent) {
                Toast.makeText(this, getString(R.string.goto_max_limit_toast), Toast.LENGTH_SHORT).show()
            }
            return
        }
        var lastAdded: String? = null
        var sawDuplicate = false
        var hitLimit = false
        for (entry in entries) {
            if (list.any { it.equals(entry, ignoreCase = true) }) {
                sawDuplicate = true
                continue
            }
            if (list.size >= TurboRuntime.MAX_GOTO_AREAS) {
                hitLimit = true
                break
            }
            list.add(entry)
            lastAdded = entry
        }
        if (lastAdded != null) {
            TurboRuntime.gotoAreas = list.toTypedArray()
            TurboRuntime.save(this)
            b.gotoAreasInput.setText("")
            if (!silent) hideKeyboard()
            renderGotoAreasList()
            if (!silent) {
                val msg = if (hitLimit) {
                    getString(R.string.goto_max_limit_toast)
                } else {
                    getString(R.string.goto_added_fmt, lastAdded, list.size)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        } else if (!silent && hitLimit) {
            Toast.makeText(this, getString(R.string.goto_max_limit_toast), Toast.LENGTH_SHORT).show()
        } else if (!silent && sawDuplicate) {
            Toast.makeText(this, getString(R.string.goto_duplicate_toast), Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeGotoArea(index: Int) {
        val list = TurboRuntime.gotoAreas.toMutableList()
        if (index !in list.indices) return
        val removed = list.removeAt(index)
        TurboRuntime.gotoAreas = list.toTypedArray()
        TurboRuntime.save(this)
        renderGotoAreasList()
        Toast.makeText(this, getString(R.string.goto_removed_fmt, removed), Toast.LENGTH_SHORT).show()
    }

    private fun renderGotoAreasList() {
        val areas = TurboRuntime.gotoAreas
        b.gotoAreaCountText.text = getString(R.string.goto_count_fmt, areas.size)
        b.gotoAddButton.alpha = if (areas.size >= TurboRuntime.MAX_GOTO_AREAS) 0.55f else 1f
        val container = b.gotoAreasListContainer
        container.removeAllViews()
        val d = resources.displayMetrics.density
        fun dp(v: Float) = (v * d + 0.5f).toInt()
        if (areas.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = getString(R.string.goto_empty_list)
                textSize = 11.5f
                setTextColor(0xFF94A3B8.toInt())
                setPadding(dp(4f), dp(4f), dp(4f), dp(2f))
            }
            container.addView(emptyTv)
            return
        }
        areas.forEachIndexed { index, area ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_hero_msg)
                setPadding(dp(12f), dp(6f), dp(6f), dp(6f))
            }
            val label = TextView(this).apply {
                text = "${index + 1}. $area"
                textSize = 13f
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val delBtn = android.widget.ImageButton(this).apply {
                setImageResource(android.R.drawable.ic_menu_delete)
                setColorFilter(0xFFF87171.toInt())
                contentDescription = "Remove $area"
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(10f).toFloat()
                    setColor(0x29EF4444)
                }
                setOnClickListener { removeGotoArea(index) }
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            })
            row.addView(delBtn, LinearLayout.LayoutParams(dp(34f), dp(34f)))
            container.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (index == 0) 0 else dp(6f)
            })
        }
    }

    private fun restoreCloudBookingsFromFirebase() {
        val syncMeta = getSharedPreferences("rf_sync_meta", MODE_PRIVATE)
        val lastRestoreAt = syncMeta.getLong("last_cloud_restore_at", 0L)
        val now = System.currentTimeMillis()
        val localEmpty = RideStore.get(this).list(limit = 1).isEmpty()
        if (!localEmpty && now - lastRestoreAt < TimeUnit.HOURS.toMillis(24)) return
        if (localEmpty) {
            SkeletonPulse.setVisible(b.ridesSkeleton, true)
            SkeletonPulse.setVisible(b.revenueSkeleton, true)
        }
        FirebaseUserRepo.fetchDriverBookings(this) { bookings ->
            syncMeta.edit().putLong("last_cloud_restore_at", System.currentTimeMillis()).apply()
            val inserted = if (bookings.isNotEmpty()) RideStore.get(this).restoreCloudBookings(bookings) else 0
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::b.isInitialized) {
                    SkeletonPulse.setVisible(b.ridesSkeleton, false)
                    SkeletonPulse.setVisible(b.revenueSkeleton, false)
                    if (inserted > 0) refreshLogs()
                }
            }
        }
    }

    private fun setupHistoryControls() {
        val tabs = listOf(
            "ALL" to b.historyFilterAll,
            "Ola" to b.historyFilterOla,
            "Uber" to b.historyFilterUber,
            "Rapido" to b.historyFilterRapido,
            "BharatTaxi" to b.historyFilterBharat
        )
        tabs.forEach { (key, view) ->
            view.setOnClickListener {
                selectedHistoryApp = key
                applyHistoryFilter(cachedHistory)
            }
        }
        b.clearHistoryBtn.setOnClickListener {
            if (cachedHistory.isEmpty()) {
                Toast.makeText(this, "No rides to clear", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear today's rides?")
                .setMessage("This will clear today's accepted rides from your Rides tab.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    RideStore.get(this).clear()
                    refreshLogs()
                    Toast.makeText(this, "Today's rides cleared", Toast.LENGTH_SHORT).show()
                }
                .show()
        }
    }

    private fun applyHistoryFilter(todayAccepted: List<RideEntry>) {
        cachedHistory = todayAccepted
        val olaCount = todayAccepted.count { it.app.equals("Ola", ignoreCase = true) }
        val uberCount = todayAccepted.count { it.app.equals("Uber", ignoreCase = true) }
        val rapidoCount = todayAccepted.count { it.app.equals("Rapido", ignoreCase = true) }
        val bharatCount = todayAccepted.count { it.app.equals("BharatTaxi", ignoreCase = true) }

        b.historyFilterAll.text = "All (${todayAccepted.size})"
        b.historyFilterOla.text = "Ola ($olaCount)"
        b.historyFilterUber.text = "Uber ($uberCount)"
        b.historyFilterRapido.text = "Rapido ($rapidoCount)"
        b.historyFilterBharat.text = "BharatTaxi ($bharatCount)"

        val tabs = listOf(
            "ALL" to b.historyFilterAll,
            "Ola" to b.historyFilterOla,
            "Uber" to b.historyFilterUber,
            "Rapido" to b.historyFilterRapido,
            "BharatTaxi" to b.historyFilterBharat
        )
        tabs.forEach { (key, view) ->
            val active = selectedHistoryApp == key
            view.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF94A3B8.toInt())
            view.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (active) 0xFF2563EB.toInt() else 0xFF1E293B.toInt()
            )
        }

        val filtered = if (selectedHistoryApp == "ALL") {
            todayAccepted
        } else {
            todayAccepted.filter { it.app.equals(selectedHistoryApp, ignoreCase = true) }
        }
        historyAdapter.replace(filtered)
        b.emptyHistoryText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshRevenueAndHistory(todayAccepted: List<RideEntry>, historyRows: List<RideEntry> = todayAccepted) {
        val sum = RideStore.get(this).summary()
        fun money(value: Double) = String.format(Locale.US, "₹%.0f", value)
        b.revenueToday.text = money(sum.todayEarned)
        b.revenueYesterday.text = money(sum.yesterdayEarned)
        b.revenueYesterdaySub.text = AdminFormat.plural(sum.yesterdayConfirmedCount, "ride")
        b.revenueWeek.text = money(sum.weekEarned)
        b.revenueWeekSub.text = AdminFormat.plural(sum.weekConfirmedCount, "ride")
        b.revenueMonth.text = money(sum.allTimeEarned)
        b.revenueAllTimeSub.text = "${AdminFormat.plural(sum.allTimeRides, "total ride")}"
        b.revenueBookings.text = getString(
            R.string.revenue_stats_fmt,
            sum.todayConfirmedCount,
            String.format(Locale.US, "%.1f", sum.totalConfirmedKm),
            sum.totalDetected
        )
        val appBreakdown = RideStore.get(this).todayBreakdownByApp()
        val breakdownLine = if (appBreakdown.isNotEmpty()) {
            "Today by App: " + appBreakdown.entries.joinToString(" • ") { (appName, amt) ->
                "$appName ${money(amt)}"
            }
        } else {
            ""
        }
        val allTimeLine = "All-Time Total: ${sum.allTimeRides} rides • ${money(sum.allTimeEarned)}"
        val latestAccepted = todayAccepted.firstOrNull()
        val latestLine = latestAccepted?.let {
            "Latest confirmed: ${it.app} • ${money(it.fare)} • ${it.pickupAddr ?: "Pickup"} → ${it.dropAddr ?: "Drop"}"
        } ?: "Only driver-app confirmed bookings count toward revenue."
        b.revenueLatest.text = listOf(allTimeLine, breakdownLine, latestLine)
            .filter { it.isNotBlank() }
            .joinToString("\n")

        applyHistoryFilter(historyRows)
    }

    private fun refreshLogs() {
        val recentAccepted = RideStore.get(this).listRecent7DaysAccepted(200)
        val localHistory = RideStore.get(this).listRecentAcceptedAndMissed(30)
        if (::b.isInitialized) {
            refreshRevenueAndHistory(recentAccepted, localHistory)
        }
    }

    override fun onResume() {
        super.onResume()
        FloatingOverlayController.setAppVisible(true)
        AccessibilityAlertManager.consumeBatteryPromptOpened(this)
        if (pairingResultPending && pairingCodeDialog?.isShowing != true && Helper.isAwaitingCodeOrWireless()) {
            Helper.cancelPairing(this)
            pairingResultPending = false
        }
        if (TurboForegroundService.isPausedForUpi()) {
            runCatching {
                startService(
                    Intent(this, com.core.helper.BackgroundKeepService::class.java)
                        .setAction(TurboForegroundService.ACTION_RESUME_ACCESSIBILITY)
                )
            }
        }
        val missingIssue = AccessibilityAlertManager.firstMissingMandatory(this)
        if (missingIssue == null) {
            activeMandatoryAlertDialog?.dismiss()
            activeMandatoryAlertDialog = null
            AccessibilityAlertManager.dismiss(this)
        } else if (TurboRuntime.enabled && !TurboRuntime.pause && !TurboForegroundService.isPausedForUpi()) {
            AccessibilityAlertManager.showAlert(this, forceNow = false, issueOverride = missingIssue)
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this) &&
                activeSetupDialog?.isShowing != true && !AccessibilityAlertManager.isIssueSnoozed(missingIssue)
            ) {
                activeMandatoryAlertDialog?.dismiss()
                val (alertTitle, alertMsg, alertBtn) = AccessibilityAlertManager.issueCopy(this, missingIssue)
                activeMandatoryAlertDialog = MaterialAlertDialogBuilder(this)
                    .setIcon(R.drawable.ic_color_warning)
                    .setTitle(alertTitle)
                    .setMessage(alertMsg)
                    .setPositiveButton(alertBtn) { _, _ ->
                        AccessibilityAlertManager.openIssueSettings(this, missingIssue)
                    }
                    .setNegativeButton(R.string.accessibility_off_alert_later, null)
                    .show()
            }
        }
        if (::b.isInitialized) {
            connectivitySession?.start()
            if (requirePinIfNeeded()) return
            AppUpdater.resumePendingInstallIfAllowed(this)
            if (TurboRuntime.enabled && !TurboRuntime.foregroundRunning) {
                runCatching {
                    ContextCompat.startForegroundService(this, Intent(this, com.core.helper.BackgroundKeepService::class.java))
                }
            }
            if (mandatoryUpdateRequired && !AppUpdater.isBusyWithUpdate()) {
                triggerMandatoryUpdateDialogNow("")
            }
            refreshPermissionState()
            refreshHelperUi()
            HelperSetupWizardDialog.refreshIfShowing()
            showPairingOutcomeIfReady()
            refreshLogs()
            updateProMembershipUi()
            syncProfileRingAnimator()
            showProReminderIfNeeded()
            loadAnnouncementForUser(force = false)
            refreshAccountEntitlement(force = false)
            checkReferralUpdatesAndCelebrations(force = false)
            FirebaseUserRepo.syncPendingBookings(this, RideStore.get(this).list(50))
            accountCheckHandler.removeCallbacks(accountCheckRunnable)
            accountCheckHandler.postDelayed(accountCheckRunnable, accountCheckIntervalMs())
            accountCheckHandler.removeCallbacks(mandatoryPollRunnable)
            if (!AuthSession.isSuperAdmin(this)) {
                accountCheckHandler.postDelayed(mandatoryPollRunnable, 30_000L)
            }
            if (b.homeWhatsappHelpButton.visibility == View.VISIBLE) {
                startWhatsappHelpAnimLoop(initialDelayMs = 900L)
            }
            if (guidingPermissions) {
                if (allPermissionsReady()) {
                    guidingPermissions = false
                    Toast.makeText(this, "All required permissions enabled!", Toast.LENGTH_SHORT).show()
                } else {
                    showPermissionSetupIfNeeded(force = true)
                }
            } else {
                showPermissionSetupIfNeeded()
            }
        }
    }

    private fun refreshAccountEntitlement(force: Boolean = false) {
        if (AuthSession.isSuperAdmin(this)) {
            TurboRuntime.proUntilAt = Long.MAX_VALUE
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && AuthSession.hasPro(this) && now - lastAccountCheckAtMs < TimeUnit.MINUTES.toMillis(30)) return
        lastAccountCheckAtMs = now
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            val email = AuthSession.email(this)
            val mobile = AuthSession.mobile(this)
            val name = AuthSession.username(this)
            adminIo.execute {
                val outcome = FirebaseUserRepo.verifyAndBindLogin(token, email, name, mobile, AuthSession.deviceId(this))
                val latestReq = if (outcome is LoginOutcome.Success) {
                    val refProfile = runCatching {
                        ReferralRepo.fetchUserProfile(outcome.user.email).getOrNull()
                    }.getOrNull()
                    if (refProfile != null) {
                        AuthSession.saveReferralBonusUntil(this, refProfile.welcomeBonusUntil)
                        AuthSession.saveReferralCode(this, refProfile.code)
                    }
                    val currentVer = AppUpdater.currentVersionName(this)
                    FirebaseUserRepo.sendAppHeartbeatIfDue(
                        this,
                        token,
                        outcome.user.email,
                        currentVer,
                        outcome.user.appVersion
                    )
                    val photoUrl = AuthSession.resolveGooglePhotoUrl(this)
                    FirebaseUserRepo.syncDriverPhoto(
                        this,
                        token,
                        outcome.user.email,
                        photoUrl,
                        outcome.user.photoUrl
                    )
                    FirebaseUserRepo.syncDriverHealthIfDue(this, outcome.user.email)
                    FirebaseUserRepo.fetchMyRechargeRequest(token, outcome.user.email).getOrNull()
                } else null
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (outcome) {
                        is LoginOutcome.Success -> {
                            val hadProBefore = AuthSession.hasPro(this)
                            val prevRenewalAt = AuthSession.renewalAt(this)
                            AuthSession.save(this, outcome.user)
                            TurboRuntime.proUntilAt = AuthSession.renewalAt(this)
                            RideStore.get(this).syncCloudArchivedTotals(
                                outcome.user.archivedRides,
                                outcome.user.archivedEarnings
                            )
                            pendingRechargeRequest = latestReq?.takeIf { it.status.equals("PENDING", ignoreCase = true) }
                            updateProMembershipUi()
                            val notified = AppNotifier.notifyPlanActivatedIfNew(
                                this,
                                outcome.user,
                                prevRenewalAt,
                                hadProBefore
                            )
                            if (notified) {
                                val celebMsg = getString(
                                    if (hadProBefore && prevRenewalAt > TrustedClock.nowMs(this)) R.string.notif_pro_extended_title
                                    else R.string.notif_pro_activated_title
                                )
                                Toast.makeText(this, celebMsg, Toast.LENGTH_LONG).show()
                                val suppressFireworks = suppressGenericExtensionFireworksOnce || activeReferralDialog?.isShowing == true
                                suppressGenericExtensionFireworksOnce = false
                                if (!suppressFireworks) {
                                    runCatching { b.fireworksCelebration.startCelebration(celebMsg) }
                                }
                            } else if (!hadProBefore && AuthSession.hasPro(this)) {
                                Toast.makeText(this, getString(R.string.notif_pro_activated_title), Toast.LENGTH_SHORT).show()
                            }
                            if (!AuthSession.hasPro(this)) {
                                val wasOn = TurboRuntime.enabled || b.masterSwitch.isChecked
                                TurboRuntime.enabled = false
                                if (b.masterSwitch.isChecked) b.masterSwitch.isChecked = false
                                if (wasOn) saveAndService()
                                if (wasOn) Toast.makeText(this, getString(R.string.pro_expired_off_toast), Toast.LENGTH_LONG).show()
                            }
                            showProReminderIfNeeded()
                            val forcedVer = outcome.user.forceUpdateVersion.trim()
                            val localVer = AppUpdater.currentVersionName(this)
                            mandatoryUserForcedUpdate = !AuthSession.isSuperAdmin(this) &&
                                forcedVer.isNotBlank() &&
                                AppUpdater.isNewerVersion(forcedVer, localVer)
                            mandatoryUpdateRequired = !AuthSession.isSuperAdmin(this) &&
                                (mandatoryGlobalForcedUpdate || mandatoryUserForcedUpdate)
                            if (mandatoryUserForcedUpdate && !AppUpdater.isMandatoryShowing()) {
                                triggerMandatoryUpdateDialogNow("")
                            }
                        }
                        is LoginOutcome.Unregistered -> {
                            AuthSession.clear(this)
                            TurboRuntime.enabled = false
                            saveAndService()
                            Toast.makeText(this, getString(R.string.toast_account_blocked), Toast.LENGTH_LONG).show()
                            startActivity(Intent(this, LoginActivity::class.java)); finish()
                        }
                        is LoginOutcome.NeedsRegistration -> {
                            AuthSession.clear(this)
                            TurboRuntime.enabled = false
                            saveAndService()
                            startActivity(Intent(this, LoginActivity::class.java)); finish()
                        }
                        else -> Unit // Keep cached session if the network temporarily fails.
                    }
                }
            }
        }
    }

    override fun onPause() {
        healthCheckGeneration++
        if (::b.isInitialized) {
            b.settingsHealthCheckBtn.isEnabled = true
            b.settingsHealthCheckBtn.text = getString(R.string.health_check_btn)
        }
        SkeletonPulse.clearAll()
        connectivitySession?.stop()
        accountCheckHandler.removeCallbacks(accountCheckRunnable)
        accountCheckHandler.removeCallbacks(mandatoryPollRunnable)
        accountCheckHandler.removeCallbacks(proCountdownRunnable)
        stopAndResetWhatsappHelpAnim()
        proCountdownAnimator?.cancel()
        proCountdownAnimator = null
        validTillGlowAnimator?.cancel()
        validTillGlowAnimator = null
        b.headerValidTillText.alpha = 1f
        rechargePillAnimator?.cancel()
        rechargePillAnimator = null
        b.headerRechargeButton.scaleX = 1f
        b.headerRechargeButton.scaleY = 1f
        engineGlowAnimator?.cancel()
        engineGlowAnimator = null
        announcementIconAnimator?.cancel()
        announcementIconAnimator = null
        profileRingAnimator?.cancel()
        profileRingAnimator = null
        b.profileVerifiedRing.rotation = 0f
        FloatingOverlayController.setAppVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        healthCheckGeneration++
        SkeletonPulse.clearAll()
        connectivitySession?.stop()
        accountCheckHandler.removeCallbacksAndMessages(null)
        proCountdownAnimator?.cancel()
        validTillGlowAnimator?.cancel()
        rechargePillAnimator?.cancel()
        engineGlowAnimator?.cancel()
        announcementIconAnimator?.cancel()
        profileRingAnimator?.cancel()
        if (accountRevokedReceiverRegistered) runCatching { unregisterReceiver(accountRevokedReceiver) }
        Helper.onStateChanged = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_ACCOUNT_REVOKED = "com.vasant.cab.ACCOUNT_REVOKED"
        const val EXTRA_FIRST_TIME_WELCOME = "first_time_welcome"
        private val PUNE_GOTO_SUGGESTIONS = arrayOf(
            "Pune", "Shivajinagar", "Deccan Gymkhana", "Camp", "Pune Cantonment", "MG Road",
            "Koregaon Park", "Boat Club Road", "Bund Garden Road", "Dhole Patil Road", "Sangamwadi",
            "Yerawada", "Tadiwala Road", "Swargate", "Model Colony", "Prabhat Road", "Law College Road",
            "Senapati Bapat Road", "FC Road", "JM Road", "Gokhale Nagar", "Bhosale Nagar", "Mukund Nagar",
            "Salisbury Park", "Gultekdi", "Market Yard", "Parvati", "Sahakar Nagar", "Kasba Peth",
            "Shaniwar Peth", "Budhwar Peth", "Raviwar Peth", "Somwar Peth", "Mangalwar Peth",
            "Guruwar Peth", "Shukrawar Peth", "Sadashiv Peth", "Narayan Peth", "Nana Peth", "Rasta Peth",
            "Bhawani Peth", "Ganesh Peth", "Ganj Peth", "Mahatma Phule Peth", "Ghorpade Peth",
            "Kharadi", "Viman Nagar", "Kalyani Nagar", "Wadgaon Sheri", "Hadapsar", "Magarpatta City",
            "Amanora Park Town", "Mundhwa", "Keshav Nagar", "Wagholi", "Chandan Nagar", "Sopan Baug",
            "Ghorpadi", "B.T. Kawade Road", "Fatima Nagar", "Wanowrie", "Wanwadi", "Ramtekdi",
            "Manjri Budruk", "Manjri Khurd", "Sasane Nagar", "Bhekrai Nagar", "Phursungi", "Shewalwadi",
            "Loni Kalbhor", "Kesnand", "Bakori", "Awhalwadi", "Uruli Kanchan", "Uruli Devachi",
            "Kothrud", "Baner", "Balewadi", "Aundh", "Pashan", "Bavdhan", "Warje", "Karve Nagar",
            "Erandwane", "Wakad", "Hinjewadi", "Hinjewadi Phase 1", "Hinjewadi Phase 2", "Hinjewadi Phase 3",
            "Sus", "Mahalunge", "Baner-Pashan Link Road", "Pashan-Sus Road", "Bhugaon", "Bhukum",
            "Lavale", "Nande", "Marunji", "Pirangut", "Paud Road", "Chandani Chowk", "Bhusari Colony",
            "Ideal Colony", "Vanaz", "Rambaug Colony", "Shivane", "Uttam Nagar", "Kondhawe Dhawade",
            "Khadakwasla", "Nanded City", "Kirkatwadi", "Kondhwa", "Kondhwa Budruk", "Kondhwa Khurd",
            "Katraj", "Bibwewadi", "Dhankawadi", "NIBM Road", "NIBM Annexe", "Mohammedwadi", "Undri",
            "Pisoli", "Sinhagad Road", "Dhayari", "Salunke Vihar", "Lulla Nagar", "Ganga Dham",
            "Sukhsagar Nagar", "Balaji Nagar", "Padmavati", "Ambegaon", "Ambegaon Budruk", "Ambegaon Khurd",
            "Narhe", "Vadgaon Budruk", "Hingne Khurd", "Anand Nagar", "Manik Baug", "Yewalewadi",
            "Handewadi", "Wadki", "Khed Shivapur", "Vishrantwadi", "Dhanori", "Lohegaon", "Tingre Nagar",
            "Dighi", "Kalas", "Khadki", "Bopodi", "Dapodi", "Sanjay Park", "Vidyanagar", "Charholi",
            "Charholi Budruk", "Charholi Khurd", "Alandi", "Bopkhel", "Range Hills", "Wakadewadi",
            "Old Sangvi", "New Sangvi", "Pimple Gurav", "Pimple Saudagar", "Pimple Nilakh", "Pimpri",
            "Chinchwad", "Pimpri-Chinchwad", "Akurdi", "Nigdi", "Pradhikaran", "Bhosari", "Moshi",
            "Ravet", "Tathawade", "Punawale", "Thergaon", "Kalewadi", "Rahatani", "Chikhali", "Kiwale",
            "Mamurdi", "Dehu", "Dehu Road", "Talawade", "Kasarwadi", "Phugewadi", "Chakan",
            "Talegaon Dabhade", "Somatne Phata", "Gahunje", "Maan", "Sangavade", "Shikrapur", "Sanaswadi",
            "Ranjangaon", "Koregaon Bhima", "Saswad", "Jejuri", "Daund", "Shirur", "Baramati", "Bhor",
            "Lonavala", "Kamshet", "Mulshi", "Panshet", "Lavasa", "Rajgurunagar", "Manchar", "Narayangaon",
            "Junnar", "Alephata", "Pune Airport"
        )
    }

    private fun refreshHelperUi() {
        if (!::b.isInitialized) return
        val running = HelperTap.available()
        val accRunning = isAccessibilityEnabled()
        val engineOn = TurboRuntime.enabled && !TurboRuntime.pause
        val maxHz = kotlin.math.round(DeviceTuning.maxRefreshRateHz(this)).toInt()
        val curHz = kotlin.math.round(DeviceTuning.currentRefreshRateHz(this)).toInt()
        val hzLabel = when {
            maxHz <= 61 -> "${maxHz}Hz"
            curHz != maxHz -> "${curHz}Hz / ${maxHz}Hz Max"
            else -> "${maxHz}Hz (Max)"
        }
        val animScale = runCatching {
            Settings.Global.getString(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        }.getOrNull().orEmpty().ifBlank { "1" }
        val animFast = animScale.toFloatOrNull()?.let { it <= 0.1f } == true
        val triggerReady = running && accRunning

        b.triggerEnginePill.text = when {
            triggerReady && engineOn -> "CONNECTED"
            triggerReady -> "READY"
            accRunning -> "FALLBACK"
            else -> "OFF"
        }
        val pillColor = when {
            triggerReady -> R.color.turbo_success
            accRunning -> R.color.turbo_warning
            else -> R.color.turbo_error
        }
        b.triggerEnginePill.setTextColor(ContextCompat.getColor(this, pillColor))
        val helperVer = if (running) "v${HelperTap.version()}" else ""
        val helperLine = when {
            running -> "Real-Touch Trigger: Connected ($helperVer · ${HelperTap.injectPath().ifBlank { "ready" }})"
            Helper.paired() -> "Real-Touch Trigger: Standby (Accessibility fallback active)"
            else -> "Real-Touch Trigger: Not paired (Accessibility fallback)"
        }
        val accLine = "Accessibility Engine: ${if (accRunning) "Connected" else "Not enabled"}"
        val tuningLine = "Display & Anim: $hzLabel · Anim ${if (animFast) "$animScale (Fast)" else animScale}"
        b.triggerEngineDetailText.text = "$helperLine\n$accLine\n$tuningLine"
        b.triggerEngineDetailText.setTextColor(
            ContextCompat.getColor(this, if (triggerReady) R.color.turbo_success else R.color.turbo_warning)
        )
        val oemAdvice = Helper.oemSecurityAdvice(this)
        if (oemAdvice.show) {
            b.oemSecurityAlertBox.visibility = View.VISIBLE
            if (oemAdvice.hasToggleSetting && oemAdvice.settingName.isNotBlank()) {
                b.oemSecurityAlertTitle.text = if (oemAdvice.blocked) {
                    getString(R.string.oem_sec_blocked_title, oemAdvice.settingName)
                } else {
                    getString(R.string.oem_sec_prepare_title)
                }
                b.oemSecurityAlertDesc.text = if (oemAdvice.blocked) {
                    getString(R.string.oem_sec_blocked_desc, oemAdvice.settingName)
                } else {
                    getString(R.string.oem_sec_prepare_desc, oemAdvice.settingName)
                }
                b.oemSecurityOpenDevButton.visibility = View.VISIBLE
            } else {
                b.oemSecurityAlertTitle.text = "Real-Touch blocked by device"
                b.oemSecurityAlertDesc.text = "Your phone blocked Real-Touch injection. Tap Retry Helper or keep Accessibility mode active."
                b.oemSecurityOpenDevButton.visibility = View.GONE
            }
            b.oemSecurityAlertTitle.setTextColor(
                ContextCompat.getColor(this, if (oemAdvice.blocked) R.color.turbo_error else R.color.turbo_warning)
            )
            b.oemSecurityRetryButton.visibility = if (Helper.paired()) View.VISIBLE else View.GONE
        } else {
            b.oemSecurityAlertBox.visibility = View.GONE
        }
        val setupHidden = Helper.shouldHideSetup()
        b.helperSetupCard.visibility = if (setupHidden) View.GONE else View.VISIBLE
        if (setupHidden) return
        val developerOptionsOn = developerOptionsEnabled()
        if (b.helperDeveloperSwitch.isChecked != developerOptionsOn) {
            b.helperDeveloperSwitch.isChecked = developerOptionsOn
        }
        b.helperDeveloperStatusText.text = when {
            developerOptionsOn -> getString(R.string.dev_status_on)
            Helper.paired() && Helper.canWriteSecureSettings(this) -> getString(R.string.dev_status_hidden)
            else -> getString(R.string.dev_status_off)
        }
        b.helperDeveloperStatusText.setTextColor(
            ContextCompat.getColor(this, if (developerOptionsOn) R.color.turbo_success else R.color.turbo_warning)
        )
        b.helperDeveloperGuide.visibility = if (developerOptionsOn || Helper.paired()) View.GONE else View.VISIBLE
        b.helperPairButton.visibility = if (developerOptionsOn) View.VISIBLE else View.GONE
        b.helperCodeButton.visibility = View.GONE
        b.helperToggleButton.visibility = if (developerOptionsOn || Helper.paired() || running) View.VISIBLE else View.GONE
        val summary = Helper.statusSummary()
        if (b.helperStatusText.text != summary) b.helperStatusText.text = summary
        b.helperStatusText.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.turbo_accent else R.color.turbo_warning)
        )
        val pill = when {
            running -> getString(R.string.helper_pill_active)
            Helper.paired() -> getString(R.string.helper_pill_standby)
            else -> getString(R.string.helper_pill_not_paired)
        }
        if (b.helperStatePill.text != pill) b.helperStatePill.text = pill
        b.helperStatePill.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.turbo_accent else R.color.turbo_warning)
        )
        val toggleText = if (running) getString(R.string.stop_helper) else getString(R.string.start_helper)
        if (b.helperToggleButton.text != toggleText) b.helperToggleButton.text = toggleText
        b.helperToggleButton.isEnabled = Helper.paired()
    }

    private data class SettingsHealthCheckItem(
        val label: String,
        val statusText: String,
        val isOk: Boolean,
        val isWarning: Boolean = false,
        val onFixClick: (() -> Unit)? = null
    )

    private fun buildSettingsHealthItems(): List<SettingsHealthCheckItem> {
        val proOk = AuthSession.hasPro(this)
        val rtRunning = HelperTap.available()
        val rtPaired = Helper.paired()
        val accOk = isAccessibilityEnabled()
        val devOn = developerOptionsEnabled()
        val notifOk = isNotificationAccessEnabled()
        val overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        val batteryOk = isIgnoringBatteryOptimizations()
        val missingRuntime = StartupPermissions.missingRuntimePermissions(this)
        val oemAdvice = Helper.oemSecurityAdvice(this)

        return listOf(
            SettingsHealthCheckItem(
                label = "Active Pro Plan",
                statusText = if (proOk) "✓ Active" else "✗ No Active Plan",
                isOk = proOk,
                onFixClick = { showPage(R.id.nav_home) }
            ),
            SettingsHealthCheckItem(
                label = "Real-Touch Helper (RT)",
                statusText = when {
                    rtRunning -> "✓ RT Active (${HelperTap.injectPath().ifBlank { "ready" }})"
                    rtPaired -> "⚠ Standby · Tap to Start"
                    else -> "⚠ Not Paired"
                },
                isOk = rtRunning,
                isWarning = !rtRunning,
                onFixClick = {
                    val target = if (b.helperSetupCard.visibility == View.VISIBLE) b.helperSetupCard else b.triggerEngineStatusCard
                    b.settingsPanel.post { b.settingsPanel.smoothScrollTo(0, target.top) }
                }
            ),
            SettingsHealthCheckItem(
                label = "Accessibility Engine",
                statusText = if (accOk) "✓ Connected" else "✗ OFF · Tap to enable",
                isOk = accOk,
                onFixClick = { openAccessibility() }
            ),
            SettingsHealthCheckItem(
                label = "Developer Options (Ola Safe)",
                statusText = if (!devOn) "✓ OFF / Hidden" else "✗ ON · Blocks Ola",
                isOk = !devOn,
                onFixClick = {
                    if (Helper.canWriteSecureSettings(this)) {
                        Helper.setDeveloperOptionsEnabled(this, false)
                        refreshHelperUi()
                        runSettingsHealthCheck()
                    } else {
                        openDeveloperOptions()
                    }
                }
            ),
            SettingsHealthCheckItem(
                label = "Notification Access",
                statusText = if (notifOk) "✓ Allowed" else "✗ Missing · Tap to allow",
                isOk = notifOk,
                onFixClick = { openNotificationAccess() }
            ),
            SettingsHealthCheckItem(
                label = "Floating Overlay Permission",
                statusText = if (overlayOk) "✓ Allowed" else "✗ Missing · Tap to allow",
                isOk = overlayOk,
                onFixClick = { openOverlay() }
            ),
            SettingsHealthCheckItem(
                label = "Battery Optimization",
                statusText = if (batteryOk) "✓ Unrestricted" else "⚠ Restricted · Tap to allow",
                isOk = batteryOk,
                isWarning = !batteryOk,
                onFixClick = { openBatterySettings() }
            ),
            SettingsHealthCheckItem(
                label = "Notifications & Nearby Wi-Fi",
                statusText = if (missingRuntime.isEmpty()) "✓ Allowed" else "⚠ Missing · Tap to grant",
                isOk = missingRuntime.isEmpty(),
                isWarning = missingRuntime.isNotEmpty(),
                onFixClick = { requestPermissions(missingRuntime.toTypedArray(), 40) }
            ),
            SettingsHealthCheckItem(
                label = "OEM Background Security",
                statusText = if (!oemAdvice.blocked) "✓ Ready" else "✗ ${oemAdvice.settingName.ifBlank { "Blocked" }}",
                isOk = !oemAdvice.blocked,
                onFixClick = {
                    if (oemAdvice.hasToggleSetting) {
                        openDeveloperOptions(oemAdvice.settingKey)
                    } else {
                        b.settingsPanel.post { b.settingsPanel.smoothScrollTo(0, b.triggerEngineStatusCard.top) }
                    }
                }
            )
        )
    }

    private fun runSettingsHealthCheck() {
        if (!::b.isInitialized || isFinishing || isDestroyed) return
        val gen = ++healthCheckGeneration
        val items = buildSettingsHealthItems()
        val total = items.size

        b.settingsHealthReportContainer.animate().cancel()
        b.settingsHealthReportContainer.alpha = 1f
        b.settingsHealthReportContainer.visibility = View.VISIBLE
        b.settingsHealthRowsContainer.removeAllViews()
        b.settingsHealthSummaryBanner.visibility = View.GONE
        b.settingsHealthCheckBtn.isEnabled = false
        b.settingsHealthCheckBtn.text = getString(R.string.health_check_scanning)
        b.settingsHealthPill.text = getString(R.string.health_check_pill_checking)
        b.settingsHealthPill.setTextColor(android.graphics.Color.parseColor("#93C5FD"))
        b.settingsHealthProgressText.text = "Checking 0 / $total…"
        b.settingsHealthProgressText.setTextColor(android.graphics.Color.parseColor("#93C5FD"))

        val dp = resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        items.forEachIndexed { idx, item ->
            accountCheckHandler.postDelayed({
                if (gen != healthCheckGeneration || isFinishing || isDestroyed || !::b.isInitialized) return@postDelayed

                b.settingsHealthProgressText.text = "Checking ${idx + 1} / $total · ${item.label}…"
                val accentHex = when {
                    item.isOk -> "#5CF29B"
                    item.isWarning -> "#FACC15"
                    else -> "#FCA5A5"
                }
                val strokeHex = when {
                    item.isOk -> "#445CF29B"
                    item.isWarning -> "#55FACC15"
                    else -> "#66EF4444"
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#111B36"))
                        cornerRadius = px(11).toFloat()
                        setStroke(px(1), android.graphics.Color.parseColor(strokeHex))
                    }
                    setPadding(px(12), px(9), px(12), px(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) topMargin = px(6) }
                    alpha = 0f
                    translationY = px(6).toFloat()
                    if (!item.isOk && item.onFixClick != null) {
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { item.onFixClick.invoke() }
                    }
                }
                row.addView(TextView(this).apply {
                    text = item.label
                    textSize = 12.5f
                    setTextColor(android.graphics.Color.parseColor("#E2E8F0"))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = item.statusText
                    textSize = 12f
                    setTextColor(android.graphics.Color.parseColor(accentHex))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(px(8), 0, 0, 0)
                })
                b.settingsHealthRowsContainer.addView(row)
                row.animate().alpha(1f).translationY(0f).setDuration(160L).start()

                if (idx == total - 1) {
                    val issueCount = items.count { !it.isOk }
                    val okCount = total - issueCount
                    b.settingsHealthCheckBtn.isEnabled = true
                    b.settingsHealthCheckBtn.text = getString(R.string.health_check_btn_recheck)
                    b.settingsHealthSummaryBanner.visibility = View.VISIBLE
                    if (issueCount == 0) {
                        b.settingsHealthProgressText.text = "Checked $total / $total · All Green ✓"
                        b.settingsHealthProgressText.setTextColor(android.graphics.Color.parseColor("#5CF29B"))
                        b.settingsHealthPill.text = getString(R.string.health_check_pill_all_ok)
                        b.settingsHealthPill.setTextColor(android.graphics.Color.parseColor("#5CF29B"))
                        b.settingsHealthSummaryBanner.text = getString(R.string.health_check_all_ok_banner, okCount, total)
                        b.settingsHealthSummaryBanner.setTextColor(android.graphics.Color.parseColor("#5CF29B"))
                        accountCheckHandler.postDelayed({
                            if (gen == healthCheckGeneration && !isFinishing && !isDestroyed && ::b.isInitialized) {
                                b.settingsHealthReportContainer.animate()
                                    .alpha(0f)
                                    .setDuration(220L)
                                    .withEndAction {
                                        if (gen == healthCheckGeneration && ::b.isInitialized) {
                                            b.settingsHealthReportContainer.visibility = View.GONE
                                            b.settingsHealthReportContainer.alpha = 1f
                                        }
                                    }
                                    .start()
                            }
                        }, 2_000L)
                    } else {
                        b.settingsHealthProgressText.text = "Checked $total / $total · $okCount OK, $issueCount Needs Fix"
                        b.settingsHealthProgressText.setTextColor(android.graphics.Color.parseColor("#FDE047"))
                        b.settingsHealthPill.text = "$issueCount ISSUES"
                        b.settingsHealthPill.setTextColor(android.graphics.Color.parseColor("#FCA5A5"))
                        b.settingsHealthSummaryBanner.text = getString(R.string.health_check_issues_banner, issueCount)
                        b.settingsHealthSummaryBanner.setTextColor(android.graphics.Color.parseColor("#FDE047"))
                    }
                    b.settingsHealthSummaryBanner.alpha = 0f
                    b.settingsHealthSummaryBanner.animate().alpha(1f).setDuration(220L).start()
                }
            }, (idx + 1) * 135L)
        }
    }

    private fun playPairingSound() {
        runCatching {
            pairingPlayer?.let { prev ->
                runCatching { if (prev.isPlaying) prev.stop() }
                runCatching { prev.release() }
            }
            pairingPlayer = null
            MediaPlayer.create(applicationContext, R.raw.connect1)?.let { player ->
                pairingPlayer = player
                player.setOnCompletionListener {
                    if (pairingPlayer === it) pairingPlayer = null
                    runCatching { it.release() }
                }
                player.setOnErrorListener { mediaPlayer, _, _ ->
                    if (pairingPlayer === mediaPlayer) pairingPlayer = null
                    runCatching { mediaPlayer.release() }
                    true
                }
                player.start()
            }
        }
    }

    private fun showPairingOutcomeIfReady() {
        if (!pairingResultPending || pairingResultDialogShowing || isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) return

        val phase = Helper.phase
        val (title, message, icon) = when (phase) {
            "done" -> Triple(
                "Wireless debugging connected",
                "Pairing successful. RideHelper is active and ready to assist.",
                R.drawable.ic_color_shield
            )
            "startfail" -> Triple(
                "Device paired successfully",
                "Wireless debugging pairing is saved, but the touch helper did not start yet. Check the helper status and try Start helper.",
                R.drawable.ic_color_warning
            )
            else -> return
        }

        pairingResultPending = false
        pairingResultDialogShowing = true
        MaterialAlertDialogBuilder(this)
            .setIcon(icon)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Continue", null)
            .setOnDismissListener { pairingResultDialogShowing = false }
            .show()
    }

    private fun developerOptionsEnabled(): Boolean = runCatching {
        Settings.Global.getInt(contentResolver, "development_settings_enabled", 0) == 1
    }.getOrDefault(false)

    private fun openDeveloperOptions(settingKey: String = "", targetLabels: List<String> = emptyList()) {
        if (targetLabels.isNotEmpty()) {
            Helper.requestSettingsAutoScroll(Helper.SettingsScrollTarget.OEM_SECURITY, targetLabels)
        }
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            if (settingKey.isNotBlank()) {
                val args = Bundle().apply { putString(":settings:fragment_args_key", settingKey) }
                putExtra(":settings:fragment_args_key", settingKey)
                putExtra(":settings:show_fragment_args", args)
            }
        }
        runCatching {
            startActivity(devIntent)
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
        }
    }

    private fun requirePinIfNeeded(): Boolean {
        val stored = getSharedPreferences("turbo_settings", MODE_PRIVATE).getString("settings_pin_hash", "").orEmpty()
        if (stored.isEmpty() || pinUnlocked) return false
        val input = EditText(this).apply {
            hint = "PIN"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Unlock settings")
            .setMessage("Enter your local RideHelper PIN.")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Unlock") { _, _ ->
                if (sha256(input.text?.toString().orEmpty()) == stored) {
                    pinUnlocked = true
                    if (mandatoryUpdateRequired && !AppUpdater.isMandatoryShowing()) {
                checkAppUpdate(autoPrompt = true)
            }
            refreshPermissionState()
                    refreshLogs()
                } else {
                    Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
        return true
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun appVersionLabel(): String = runCatching {
        "v${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()}"
    }.getOrDefault("RideHelper")

    private fun syncProfileRingAnimator() {
        if (!::b.isInitialized) return
        if (!Helper.animDisabledWanted()) {
            if (profileRingAnimator == null) {
                profileRingAnimator = android.animation.ObjectAnimator.ofFloat(b.profileVerifiedRing, android.view.View.ROTATION, 0f, 360f).apply {
                    duration = 4000L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    start()
                }
            }
        } else {
            profileRingAnimator?.cancel()
            profileRingAnimator = null
            b.profileVerifiedRing.rotation = 0f
        }
    }

    private fun startWhatsappHelpAnimLoop(initialDelayMs: Long = 800L) {
        stopAndResetWhatsappHelpAnim()
        whatsappAnimPhase = 0
        whatsappPhaseStartMs = android.os.SystemClock.uptimeMillis()
        accountCheckHandler.postDelayed(whatsappAnimRunnable, initialDelayMs)
    }

    private fun stopAndResetWhatsappHelpAnim() {
        accountCheckHandler.removeCallbacks(whatsappAnimRunnable)
        whatsappAnimPhase = 0
        if (::b.isInitialized) {
            val lp = b.homeWhatsappHelpLabel.layoutParams
            lp.width = 0
            b.homeWhatsappHelpLabel.layoutParams = lp
            b.homeWhatsappHelpLabel.alpha = 0f
            b.homeWhatsappHelpIcon.rotation = 0f
            b.homeWhatsappHelpIcon.scaleX = 1f
            b.homeWhatsappHelpIcon.scaleY = 1f
        }
    }

    private fun openWhatsappChannel() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/+KszT0KODJNsxNmI9")))
        }.onFailure {
            Toast.makeText(this, getString(R.string.toast_whatsapp_error), Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadReferralSection(forceRefresh: Boolean) {
        if (!::b.isInitialized) return
        val email = AuthSession.email(this)
        if (email.isBlank()) return
        val cachedCode = AuthSession.referralCode(this)
        if (ReferralRepo.isValidCodeFormat(cachedCode)) {
            b.referralCodeText.text = cachedCode
        } else {
            SkeletonPulse.setVisible(b.referralSkeleton, true)
        }
        val username = AuthSession.username(this)
        adminIo.execute {
            val profile = runCatching {
                if (forceRefresh || !ReferralRepo.isValidCodeFormat(cachedCode)) {
                    ReferralRepo.ensureUserProfile(email, username).getOrNull()
                } else {
                    ReferralRepo.fetchUserProfile(email).getOrNull()
                        ?: ReferralRepo.ensureUserProfile(email, username).getOrNull()
                }
            }.getOrNull()
            if (profile == null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && ::b.isInitialized) {
                        SkeletonPulse.setVisible(b.referralSkeleton, false)
                    }
                }
                return@execute
            }
            if (ReferralRepo.isValidCodeFormat(profile.code)) {
                AuthSession.saveReferralCode(this, profile.code)
            }
            val prevBonus = AuthSession.referralBonusUntil(this)
            AuthSession.saveReferralBonusUntil(this, profile.welcomeBonusUntil)
            runOnUiThread {
                if (isFinishing || isDestroyed || !::b.isInitialized) return@runOnUiThread
                SkeletonPulse.setVisible(b.referralSkeleton, false)
                renderReferralProfile(profile)
                if (profile.welcomeBonusUntil > 0L || prevBonus != profile.welcomeBonusUntil) {
                    TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
                    updateProMembershipUi()
                }
            }
        }
    }

    private fun renderReferralProfile(profile: ReferralRepo.ReferralProfile) {
        if (ReferralRepo.isValidCodeFormat(profile.code)) {
            b.referralCodeText.text = profile.code
        }
        val joined = profile.invites.size
        val rewarded = profile.invites.count { it.status.equals("REWARDED", ignoreCase = true) }
        val freeDays = rewarded * ReferralRepo.REFERRAL_BONUS_DAYS
        b.referralJoinedCount.text = joined.toString()
        b.referralRewardedCount.text = rewarded.toString()
        b.referralDaysEarnedText.text = "+$freeDays"

        b.referralInvitesContainer.removeAllViews()
        if (profile.invites.isEmpty()) {
            b.referralInvitesContainer.addView(TextView(this).apply {
                text = getString(R.string.referral_no_invites)
                setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                textSize = 11.5f
                setPadding(4, 6, 4, 4)
            })
            return
        }
        profile.invites.take(15).forEach { invite ->
            val isRewarded = invite.status.equals("REWARDED", ignoreCase = true)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_clay_pill)
                setPadding(24, 16, 24, 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 10 }
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(this).apply {
                text = invite.refereeName.ifBlank { invite.refereeEmail.substringBefore('@') }
                setTextColor(android.graphics.Color.WHITE)
                textSize = 12.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            if (invite.registeredAt > 0L) {
                leftCol.addView(TextView(this).apply {
                    text = formatDate(invite.registeredAt)
                    setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                    textSize = 10.5f
                })
            }
            row.addView(leftCol)
            row.addView(TextView(this).apply {
                text = if (isRewarded) {
                    getString(R.string.referral_status_rewarded, ReferralRepo.REFERRAL_BONUS_DAYS)
                } else {
                    getString(R.string.referral_status_pending)
                }
                setTextColor(
                    android.graphics.Color.parseColor(if (isRewarded) "#5CF29B" else "#FDE047")
                )
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            b.referralInvitesContainer.addView(row)
        }
    }

    private fun checkReferralUpdatesAndCelebrations(force: Boolean) {
        if (AuthSession.isSuperAdmin(this) || referralCheckInFlight) return
        val email = AuthSession.email(this)
        if (email.isBlank()) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (!force && lastReferralCheckAtMs > 0L && nowMs - lastReferralCheckAtMs < 20_000L) return
        lastReferralCheckAtMs = nowMs
        referralCheckInFlight = true
        val eventPrefs = getSharedPreferences("referral_seen_events", MODE_PRIVATE)
        adminIo.execute {
            try {
                val unseen = ReferralRepo.fetchUnseenEvents(email)
                    .filter { !eventPrefs.getBoolean("seen_${it.id}", false) }
                if (unseen.isEmpty()) return@execute

                // Prioritize showing reward event if both arrived while offline
                val chosen = unseen.lastOrNull { it.type == ReferralRepo.EVENT_REF_REWARD_ADDED }
                    ?: unseen.first()
                unseen.forEach { ev ->
                    eventPrefs.edit().putBoolean("seen_${ev.id}", true).apply()
                    ReferralRepo.markEventSeen(email, ev.id)
                }
                val profile = runCatching { ReferralRepo.fetchUserProfile(email).getOrNull() }.getOrNull()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (profile != null) renderReferralProfile(profile)
                    if (chosen.type == ReferralRepo.EVENT_REF_REWARD_ADDED) {
                        suppressGenericExtensionFireworksOnce = true
                        refreshAccountEntitlement(force = true)
                    }
                    showReferralEventPopup(chosen)
                }
            } finally {
                referralCheckInFlight = false
            }
        }
    }

    /**
     * Shows the one-time Welcome Bonus celebration dialog right after a fresh registration.
     * Reuses the premium referral celebration layout with fireworks, bonus badge, and expiry window.
     */
    private fun showWelcomeBonusPopup() {
        if (isFinishing || isDestroyed) return
        val nowMs = TrustedClock.nowMs(this)
        val bonusUntil = AuthSession.referralBonusUntil(this).takeIf { it > nowMs }
            ?: AuthSession.renewalAt(this).takeIf { it > nowMs }
            ?: (nowMs + java.util.concurrent.TimeUnit.HOURS.toMillis(ReferralRepo.NEW_MEMBER_BONUS_HOURS.toLong()))
        val remainingHours = ((bonusUntil - nowMs) / 3_600_000L).coerceAtLeast(1L)
        val isReferralBonus = remainingHours > 6L

        activeReferralDialog?.dismiss()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_referral_celebration)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val fireworks = dialog.findViewById<FireworksCelebrationView>(R.id.refCelebrationFireworks)
        val badge = dialog.findViewById<TextView>(R.id.refCelebrationBadge)
        val icon = dialog.findViewById<android.widget.ImageView>(R.id.refCelebrationIcon)
        val title = dialog.findViewById<TextView>(R.id.refCelebrationTitle)
        val message = dialog.findViewById<TextView>(R.id.refCelebrationMessage)
        val datesBox = dialog.findViewById<LinearLayout>(R.id.refCelebrationDatesBox)
        val oldDateView = dialog.findViewById<TextView>(R.id.refCelebrationOldDate)
        val newDateView = dialog.findViewById<TextView>(R.id.refCelebrationNewDate)
        val closeBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.refCelebrationCloseButton)
        val card = dialog.findViewById<View>(R.id.refCelebrationCard)

        val driverName = AuthSession.username(this).ifBlank { "Driver" }
        if (isReferralBonus) {
            badge.text = "REFERRAL WELCOME BONUS"
            title.text = "🎉 1 Day FREE Pro Unlocked!"
            message.text = "Welcome $driverName! Your referral bonus is active — enjoy full Pro access free."
        } else {
            badge.text = "NEW MEMBER BONUS"
            title.text = "🎉 4 Hours FREE Pro Unlocked!"
            message.text = "Welcome $driverName! Enjoy 4 hours of full Pro auto-accept access free on us."
        }
        datesBox.visibility = View.VISIBLE
        oldDateView.text = formatDateTime(nowMs)
        newDateView.text = formatDateTime(bonusUntil)
        closeBtn.text = "Start Now"

        fireworks.additiveGlow = true
        var pulseX: android.animation.ObjectAnimator? = null
        var pulseY: android.animation.ObjectAnimator? = null
        dialog.setOnShowListener {
            card.alpha = 0f
            card.scaleX = 0.88f
            card.scaleY = 0.88f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260L).start()
            SoundChime.playToggle(true)
            fireworks.startCelebration("", durationMs = 5000L)
            if (!Helper.animDisabledWanted()) {
                pulseX = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 1.12f, 1f).apply {
                    duration = 950L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
                pulseY = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 1.12f, 1f).apply {
                    duration = 950L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
            }
        }
        dialog.setOnDismissListener {
            pulseX?.cancel()
            pulseY?.cancel()
            fireworks.stopAmbientLoop()
            if (activeReferralDialog === dialog) activeReferralDialog = null
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        activeReferralDialog = dialog
        dialog.show()
    }

    private fun showReferralEventPopup(event: ReferralRepo.ReferralEvent) {
        if (isFinishing || isDestroyed) return
        activeReferralDialog?.dismiss()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_referral_celebration)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val fireworks = dialog.findViewById<FireworksCelebrationView>(R.id.refCelebrationFireworks)
        val badge = dialog.findViewById<TextView>(R.id.refCelebrationBadge)
        val icon = dialog.findViewById<android.widget.ImageView>(R.id.refCelebrationIcon)
        val title = dialog.findViewById<TextView>(R.id.refCelebrationTitle)
        val message = dialog.findViewById<TextView>(R.id.refCelebrationMessage)
        val datesBox = dialog.findViewById<LinearLayout>(R.id.refCelebrationDatesBox)
        val oldDateView = dialog.findViewById<TextView>(R.id.refCelebrationOldDate)
        val newDateView = dialog.findViewById<TextView>(R.id.refCelebrationNewDate)
        val closeBtn = dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.refCelebrationCloseButton)
        val card = dialog.findViewById<View>(R.id.refCelebrationCard)

        val friendName = event.refereeName.ifBlank { event.refereeEmail.substringBefore('@').ifBlank { "Driver" } }
        val isReward = event.type == ReferralRepo.EVENT_REF_REWARD_ADDED
        if (isReward) {
            badge.text = getString(R.string.ref_popup_reward_badge)
            title.text = getString(R.string.ref_popup_reward_title)
            message.text = getString(R.string.ref_popup_reward_msg_fmt, friendName, event.daysAdded)
            datesBox.visibility = View.VISIBLE
            oldDateView.text = if (event.oldRenewalAt > 0L) formatDateTime(event.oldRenewalAt) else getString(R.string.ref_popup_no_plan)
            newDateView.text = formatDateTime(event.newRenewalAt)
        } else {
            badge.text = getString(R.string.ref_popup_reg_badge)
            title.text = getString(R.string.ref_popup_reg_title)
            message.text = getString(R.string.ref_popup_reg_msg_fmt, friendName)
            datesBox.visibility = View.GONE
        }

        fireworks.additiveGlow = true
        var pulseX: android.animation.ObjectAnimator? = null
        var pulseY: android.animation.ObjectAnimator? = null
        dialog.setOnShowListener {
            card.alpha = 0f
            card.scaleX = 0.88f
            card.scaleY = 0.88f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260L).start()
            if (isReward) {
                SoundChime.playToggle(true)
                fireworks.startCelebration("", durationMs = 5500L)
            } else {
                fireworks.startCelebration("", durationMs = 2400L)
            }
            if (!Helper.animDisabledWanted()) {
                pulseX = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_X, 1f, 1.12f, 1f).apply {
                    duration = 950L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
                pulseY = android.animation.ObjectAnimator.ofFloat(icon, View.SCALE_Y, 1f, 1.12f, 1f).apply {
                    duration = 950L
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
            }
        }
        dialog.setOnDismissListener {
            pulseX?.cancel()
            pulseY?.cancel()
            fireworks.stopAmbientLoop()
            if (activeReferralDialog === dialog) activeReferralDialog = null
        }
        closeBtn.setOnClickListener { dialog.dismiss() }
        activeReferralDialog = dialog
        dialog.show()
    }
}
