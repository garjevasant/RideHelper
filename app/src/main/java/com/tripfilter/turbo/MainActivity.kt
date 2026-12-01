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
    private val adminIo = Executors.newSingleThreadExecutor()
    private var permissionDialogShown = false
    private var pairingResultPending = false
    private var pairingResultDialogShowing = false
    private var changingPage = false
    private var pinUnlocked = false
    private var proReminderShownThisLaunch = false
    private var lastHeroActive: Boolean? = null
    private var selectedProStartAt: Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    private var selectedProPlan: ProPlan = ProPlans.defaultPlan()
    private val reminderPrefs by lazy { getSharedPreferences("pro_reminders", MODE_PRIVATE) }
    private val accountRevokedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            AuthSession.clear(this@MainActivity)
            TurboRuntime.enabled = false
            saveAndService()
            Toast.makeText(this@MainActivity, "Account access was blocked or expired. Contact admin.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this@MainActivity, LoginActivity::class.java))
            finish()
        }
    }
    private var accountRevokedReceiverRegistered = false
    private val accountCheckHandler = Handler(Looper.getMainLooper())
    private val accountCheckRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                refreshAccountEntitlement()
                accountCheckHandler.postDelayed(this, TimeUnit.MINUTES.toMillis(2))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        TurboRuntime.load(this)
        TurboRuntime.proUntilAt = if (AuthSession.isSuperAdmin(this)) Long.MAX_VALUE else AuthSession.renewalAt(this)
        if (!AuthSession.hasPro(this)) {
            TurboRuntime.enabled = false
            TurboRuntime.save(this)
        }
        HelperTap.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        bindState()
        bindActions()
        ContextCompat.registerReceiver(this, accountRevokedReceiver,
            IntentFilter(ACTION_ACCOUNT_REVOKED), ContextCompat.RECEIVER_NOT_EXPORTED)
        accountRevokedReceiverRegistered = true
        Helper.onStateChanged = {
            if (!isFinishing && !isDestroyed) {
                refreshHelperUi()
                refreshDashboard()
                showPairingOutcomeIfReady()
            }
        }
        val initialPage = intent.getIntExtra(
            "open_tab",
            savedInstanceState?.getInt("selected_page", R.id.nav_home) ?: R.id.nav_home
        )
        b.bottomNav.selectedItemId = initialPage
        b.updateCardStatusPill.text = "v${AppUpdater.currentVersionName(this)}"
        checkAppUpdate(autoPrompt = true)
        StartupPermissions.requestOnFirstLaunch(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.ridesPanel.visibility == View.VISIBLE ||
                    b.revenuePanel.visibility == View.VISIBLE ||
                    b.settingsPanel.visibility == View.VISIBLE
                ) {
                    showPage(R.id.nav_home)
                } else {
                    finish()
                }
            }
        })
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

        val fareInt = TurboRuntime.minFare.toInt().toString()
        b.dashboardMinFare.setText(fareInt)
        b.activeFareBadge.text = getString(R.string.active_fare_fmt, fareInt)
        b.masterSwitch.isChecked = TurboRuntime.enabled

        b.minFare.setText(fareInt)
        b.clickDelay.setText("0")
        b.olaSwitch.isChecked = TurboRuntime.targetOla
        b.uberSwitch.isChecked = TurboRuntime.targetUber
        b.rapidoSwitch.isChecked = TurboRuntime.targetRapido
        b.bharatTaxiSwitch.isChecked = TurboRuntime.targetBharatTaxi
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

        setupLanguageSelector()

        refreshLogs()
        refreshPermissionState()
        refreshHelperUi()
    }

    private fun bindActions() {
        b.setMinFareButton.setOnClickListener {
            val parsed = b.dashboardMinFare.text?.toString()?.trim()?.toDoubleOrNull()?.coerceAtLeast(0.0)
            if (parsed == null) {
                Toast.makeText(this, getString(R.string.toast_enter_valid_fare), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            applyMinFare(parsed)
            hideKeyboard()
            Toast.makeText(this, getString(R.string.toast_min_fare_set_fmt, parsed.toInt()), Toast.LENGTH_SHORT).show()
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
                    TurboRuntime.targetUber = true
                    TurboRuntime.targetRapido = true
                    TurboRuntime.targetBharatTaxi = true
                    b.olaSwitch.isChecked = true
                    b.uberSwitch.isChecked = true
                    b.rapidoSwitch.isChecked = true
                    b.bharatTaxiSwitch.isChecked = true
                }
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

        b.helperPairButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "Allow Notifications so the 6-digit pairing box can appear.", Toast.LENGTH_LONG).show()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 40)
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
        b.helperCodeButton.setOnClickListener { promptPairingCode() }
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
            Helper.setAutoDisableDeveloperOptionsAfterPairing(this, checked)
            if (checked && developerOptionsEnabled() && Helper.canWriteSecureSettings(this)) {
                Helper.setDeveloperOptionsEnabled(this, false)
                refreshHelperUi()
            }
        }
        b.helperToggleButton.setOnClickListener {
            if (HelperTap.available()) Helper.stop(this) else Helper.start(this)
            refreshHelperUi()
        }
        b.disableAnimSwitch.setOnCheckedChangeListener { _, checked ->
            val applied = Helper.setAnimationsDisabled(this, checked)
            if (checked && !applied) {
                Toast.makeText(this, "Preference saved — start Real-Touch Helper in Settings to apply.", Toast.LENGTH_SHORT).show()
            }
        }
        b.engineCard.setOnClickListener { b.masterSwitch.isChecked = !b.masterSwitch.isChecked }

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
            runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${AuthValidator.ADMIN_CONTACT}"))) }
        }
        b.logoutButton.setOnClickListener {
            LogoutDialog.show(this, AuthSession.email(this)) {
                AuthSession.clear(this)
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
        }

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
            runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:8622006644"))) }
        }
        b.creditWhatsappButton.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://whatsapp.com/channel/0029VbEOOM4GpLHOkjZ9uW1W")))
            }.onFailure {
                Toast.makeText(this, "Could not open WhatsApp channel", Toast.LENGTH_SHORT).show()
            }
        }
        b.bottomNav.setOnItemSelectedListener { item ->
            if (!changingPage) showPage(item.itemId)
            true
        }
    }

    private fun checkAppUpdate(autoPrompt: Boolean) {
        val current = AppUpdater.currentVersionName(this)
        if (!autoPrompt) {
            b.checkUpdateButton.isEnabled = false
            b.checkUpdateButton.text = getString(R.string.update_checking_btn)
            b.updateCardMessage.text = getString(R.string.update_checking_msg)
        }
        AppUpdater.checkLatest(this) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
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
                    if (!autoPrompt || !AppUpdater.isSkipped(this, info.tagName)) {
                        AppUpdater.showUpdateDialog(this, info)
                    }
                } else {
                    b.updateCardStatusPill.text = "v$current"
                    b.updateCardStatusPill.setTextColor(ContextCompat.getColor(this, R.color.turbo_accent))
                    b.updateCardMessage.text = getString(R.string.update_latest_msg_fmt, current)
                    if (!autoPrompt) {
                        Toast.makeText(this, getString(R.string.update_latest_msg_fmt, current), Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure {
                if (!autoPrompt) {
                    b.updateCardMessage.text = getString(R.string.update_error_msg)
                    Toast.makeText(this, getString(R.string.update_error_toast), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyMinFare(value: Double) {
        TurboRuntime.minFare = value
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.olaMinFare = value
        TurboRuntime.uberMinFare = value
        TurboRuntime.rapidoMinFare = value
        TurboRuntime.bharatTaxiMinFare = value
        b.activeFareBadge.text = getString(R.string.active_fare_fmt, value.toInt().toString())
        b.minFare.setText(value.toInt().toString())
        saveAndService()
        refreshDashboard()
    }

    private fun createUserAsSuperAdmin() {
        if (!AuthSession.isSuperAdmin(this)) {
            Toast.makeText(this, "Only superadmin can create users.", Toast.LENGTH_SHORT).show()
            return
        }
        val username = b.adminUsernameInput.text?.toString().orEmpty()
        val targetEmail = b.adminEmailInput.text?.toString().orEmpty()
        val mobile = b.adminMobileInput.text?.toString().orEmpty()
        val resetLock = b.adminResetDeviceCheck.isChecked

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
            getString(R.string.upi_badge_fmt, selectedProPlan.label.uppercase(Locale.getDefault()), selectedProPlan.priceRs)
        dialog.findViewById<TextView>(R.id.upiPayTitle).text =
            getString(R.string.upi_title_fmt, selectedProPlan.priceRs)

        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.copyUpiIdButton).setOnClickListener {
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("UPI ID", "garjevithal@ybl"))
            Toast.makeText(this, "UPI ID copied: garjevithal@ybl", Toast.LENGTH_SHORT).show()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.copyMobilePayButton).setOnClickListener {
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Mobile", "9422737984"))
            Toast.makeText(this, "Mobile copied: 9422737984", Toast.LENGTH_SHORT).show()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.downloadQrButton).setOnClickListener {
            saveUpiQrToGallery()
        }
        dialog.findViewById<com.google.android.material.button.MaterialButton>(R.id.openUpiAppButton).setOnClickListener {
            openInstalledUpiApp()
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
            Toast.makeText(this, "No UPI app found. Copy UPI ID and pay ₹299.", Toast.LENGTH_LONG).show()
            return
        }
        if (launchIntents.size == 1) {
            runCatching { startActivity(launchIntents.first()) }
        } else {
            val chooser = Intent.createChooser(launchIntents.first(), "Open UPI app to pay ₹299").apply {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, launchIntents.drop(1).toTypedArray())
            }
            runCatching { startActivity(chooser) }
        }
    }

    private fun saveUpiQrToGallery() {
        runCatching {
            val fileName = "RideHelper_UPI_QR_${System.currentTimeMillis()}.jpg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_PICTURES}/RideHelper")
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not create MediaStore entry")
                contentResolver.openOutputStream(uri)?.use { out ->
                    resources.openRawResource(R.drawable.upi_qr).use { input -> input.copyTo(out) }
                }
            } else {
                val dir = java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES),
                    "RideHelper"
                ).apply { mkdirs() }
                val outFile = java.io.File(dir, fileName)
                java.io.FileOutputStream(outFile).use { out ->
                    resources.openRawResource(R.drawable.upi_qr).use { input -> input.copyTo(out) }
                }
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
        val timeLeft = expiry - System.currentTimeMillis()
        val renewalWindow = pro && !AuthSession.isSuperAdmin(this) &&
            timeLeft > 0L && timeLeft <= TimeUnit.HOURS.toMillis(24)
        b.proMembershipTitle.text = if (pro) getString(R.string.pro_active_title) else getString(R.string.pro_choose_plan_title)
        b.proMembershipStatus.visibility = View.VISIBLE
        b.proMembershipStatus.text = when {
            AuthSession.isSuperAdmin(this) -> getString(R.string.pro_superadmin_status)
            pro && renewalWindow && expiry > 0L -> getString(R.string.pro_expires_renew_fmt, formatDate(expiry))
            pro && expiry > 0L -> getString(R.string.pro_expires_on_fmt, formatDate(expiry))
            pro -> getString(R.string.pro_active_status)
            expiry > 0L -> getString(R.string.pro_expired_fmt, formatDate(expiry))
            else -> getString(R.string.pro_select_plan_msg)
        }
        val showPayment = !AuthSession.isSuperAdmin(this) && (!pro || renewalWindow)
        b.proPlansContainer.visibility = if (showPayment) View.VISIBLE else View.GONE
        b.proPayButton.visibility = if (showPayment) View.VISIBLE else View.GONE
        if (showPayment) {
            renderProPlans()
            b.proPayButton.text = if (pro) {
                getString(R.string.pro_renew_btn_fmt, selectedProPlan.label, selectedProPlan.priceRs)
            } else {
                getString(R.string.pro_pay_btn_fmt, selectedProPlan.priceRs, selectedProPlan.label)
            }
        }
    }

    private fun renderProPlans() {
        b.proPlansContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        ProPlans.ALL.forEach { plan ->
            val selected = plan.days == selectedProPlan.days
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
                setBackgroundResource(if (selected) R.drawable.bg_clay_btn_green else R.drawable.bg_clay_pill)
                setOnClickListener {
                    selectedProPlan = plan
                    updateProMembershipUi()
                }
            }
            row.addView(TextView(this).apply {
                text = if (selected) "●  ${plan.label}" else "○  ${plan.label}"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = "₹${plan.priceRs}"
                setTextColor(if (selected) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#5CF29B"))
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            b.proPlansContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (7 * dp).toInt()
            })
        }
    }

    private fun formatDate(time: Long): String = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(java.util.Date(time))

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
                    }.onFailure { addAdminUserLabel("Could not load users: ${it.message}") }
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
                timeInMillis = it; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis } ?: Calendar.getInstance().apply {
                timeInMillis = start; add(Calendar.DAY_OF_YEAR, 30)
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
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

    private fun loadAnnouncementForUser() {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            adminIo.execute {
                FirebaseUserRepo.fetchAnnouncement(token).onSuccess { announcement ->
                    runOnUiThread {
                        if (!::b.isInitialized || isFinishing) return@runOnUiThread
                        b.announcementText.text = announcement.message
                        b.announcementCard.visibility = if (announcement.active && announcement.message.isNotBlank()) View.VISIBLE else View.GONE
                        if (announcement.active && announcement.showAlert && announcement.message.isNotBlank()) {
                            val key = "announcement_${announcement.updatedAt}_${announcement.message.hashCode()}"
                            if (!reminderPrefs.getBoolean(key, false)) {
                                reminderPrefs.edit().putBoolean(key, true).apply()
                                val dialogView = layoutInflater.inflate(R.layout.dialog_announcement, null, false)
                                dialogView.findViewById<TextView>(R.id.announcementDialogBody).text = announcement.message
                                MaterialAlertDialogBuilder(this)
                                    .setView(dialogView)
                                    .setPositiveButton("Got it", null)
                                    .show()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun showProReminderIfNeeded() {
        if (AuthSession.isSuperAdmin(this) || proReminderShownThisLaunch) return
        val expires = AuthSession.renewalAt(this)
        val left = expires - System.currentTimeMillis()
        if (left <= 0L || left > TimeUnit.HOURS.toMillis(24)) return
        proReminderShownThisLaunch = true
        MaterialAlertDialogBuilder(this)
            .setTitle("RideHelper Pro renewal")
            .setMessage("Your Pro membership expires ${formatDate(expires)}. Renew for ₹299 to keep Ride Helper available.")
            .setNegativeButton("Skip", null)
            .setPositiveButton("Pay ₹299") { _, _ -> startUpiPayment() }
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
            else -> b.homePanel
        }
        listOf(b.homePanel, b.ridesPanel, b.revenuePanel, b.settingsPanel).filter { it != incoming }.forEach { panel ->
            panel.animate().alpha(0f).setDuration(100).withEndAction { panel.visibility = View.GONE }.start()
        }
        incoming.alpha = 0f
        incoming.visibility = View.VISIBLE
        incoming.translationY = 12f
        incoming.animate().alpha(1f).translationY(0f).setDuration(200).start()
        if (b.bottomNav.selectedItemId != pageId) {
            changingPage = true
            b.bottomNav.selectedItemId = pageId
            changingPage = false
        }
        if (pageId == R.id.nav_settings) refreshPermissionState()
        if (pageId == R.id.nav_rides || pageId == R.id.nav_revenue || pageId == R.id.nav_home) refreshLogs()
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

        val desiredBg = if (enabled) R.drawable.bg_clay_active_on else R.drawable.bg_clay_active_off
        if (b.engineCard.tag != desiredBg) {
            b.engineCard.tag = desiredBg
            b.engineCard.setBackgroundResource(desiredBg)
        }

        val badgeText = when {
            active -> getString(R.string.status_active)
            permissionsReady -> getString(R.string.status_ready)
            else -> "● SETUP"
        }
        if (b.headerBadge.text != badgeText) b.headerBadge.text = badgeText
        b.headerBadge.setTextColor(ContextCompat.getColor(this, if (active) R.color.turbo_accent else R.color.turbo_blue))

        if (lastHeroActive != active) {
            lastHeroActive = active
            b.statusIcon.animate().rotationBy(if (active) 360f else 0f).setDuration(650).start()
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
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.setup_dialog_title))
            .setMessage("${missing.size} permission${if (missing.size == 1) " is" else "s are"} needed: ${missing.joinToString(", ")}.")
            .setNegativeButton(getString(R.string.btn_later), null)
            .setPositiveButton(getString(R.string.setup_dialog_start)) { _, _ -> openFirstMissingPermission() }
            .show()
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
        if (Build.VERSION.SDK_INT >= 23) (getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true) else true

    private fun openAccessibility() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    private fun openNotificationAccess() = startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
    private fun openOverlay() = startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    private fun openBatterySettings() = startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))

    private fun openAboutPhone() {
        runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    private fun readAndSave() {
        val dashFare = b.dashboardMinFare.text?.toString()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: TurboRuntime.minFare
        TurboRuntime.minFare = dashFare
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.olaMinFare = dashFare
        TurboRuntime.uberMinFare = dashFare
        TurboRuntime.rapidoMinFare = dashFare
        TurboRuntime.bharatTaxiMinFare = dashFare
        TurboRuntime.minFarePerKm = 0.0
        TurboRuntime.maxPickupKm = 0.0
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
        }
        TripAccessibilityService.refreshPill(this)
    }

    private fun refreshRevenueAndHistory(allRides: List<RideEntry>) {
        val sum = RideStore.get(this).summary()
        fun money(value: Double) = String.format(Locale.US, "₹%.0f", value)
        b.revenueToday.text = money(sum.todayEarned)
        b.revenueWeek.text = money(sum.weekEarned)
        b.revenueMonth.text = money(sum.monthEarned)
        b.revenueBookings.text = getString(
            R.string.revenue_stats_fmt,
            sum.todayConfirmedCount,
            String.format(Locale.US, "%.1f", sum.totalConfirmedKm),
            sum.totalDetected
        )
        val latestAccepted = allRides.firstOrNull { it.state == "ACCEPTED" }
        b.revenueLatest.text = latestAccepted?.let {
            "Latest confirmed: ${it.app} • ${money(it.fare)} • ${it.pickupAddr ?: "Pickup"} → ${it.dropAddr ?: "Drop"}"
        } ?: "Only driver-app confirmed bookings count toward revenue; all requests appear in Rides tab."

        historyAdapter.replace(allRides)
        b.emptyHistoryText.visibility = if (allRides.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshLogs() {
        val allRides = RideStore.get(this).list(200)
        if (::b.isInitialized) {
            refreshRevenueAndHistory(allRides)
        }
    }

    override fun onResume() {
        super.onResume()
        FloatingOverlayController.setAppVisible(true)
        if (::b.isInitialized) {
            if (requirePinIfNeeded()) return
            if (TurboRuntime.enabled && !TurboRuntime.foregroundRunning) {
                runCatching {
                    ContextCompat.startForegroundService(this, Intent(this, com.core.helper.BackgroundKeepService::class.java))
                }
            }
            refreshPermissionState()
            refreshHelperUi()
            showPairingOutcomeIfReady()
            refreshLogs()
            updateProMembershipUi()
            showProReminderIfNeeded()
            refreshAccountEntitlement()
            FirebaseUserRepo.syncPendingBookings(this, RideStore.get(this).list(50))
            accountCheckHandler.removeCallbacks(accountCheckRunnable)
            accountCheckHandler.postDelayed(accountCheckRunnable, TimeUnit.MINUTES.toMillis(2))
            showPermissionSetupIfNeeded()
        }
    }

    private fun refreshAccountEntitlement() {
        if (AuthSession.isSuperAdmin(this)) {
            TurboRuntime.proUntilAt = Long.MAX_VALUE
            return
        }
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            val email = AuthSession.email(this)
            val mobile = AuthSession.mobile(this)
            val name = AuthSession.username(this)
            adminIo.execute {
                val outcome = FirebaseUserRepo.verifyAndBindLogin(token, email, name, mobile, AuthSession.deviceId(this))
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (outcome) {
                        is LoginOutcome.Success -> {
                            AuthSession.save(this, outcome.user)
                            TurboRuntime.proUntilAt = outcome.user.renewalAt
                            updateProMembershipUi()
                            if (!AuthSession.hasPro(this)) {
                                val wasOn = TurboRuntime.enabled || b.masterSwitch.isChecked
                                TurboRuntime.enabled = false
                                if (b.masterSwitch.isChecked) b.masterSwitch.isChecked = false
                                if (wasOn) saveAndService()
                                if (wasOn) Toast.makeText(this, "Pro expired. Ride Helper has been turned off.", Toast.LENGTH_LONG).show()
                            }
                            showProReminderIfNeeded()
                        }
                        is LoginOutcome.Unregistered -> {
                            AuthSession.clear(this)
                            TurboRuntime.enabled = false
                            saveAndService()
                            Toast.makeText(this, "Your account is blocked or unregistered. Please contact admin.", Toast.LENGTH_LONG).show()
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
        accountCheckHandler.removeCallbacks(accountCheckRunnable)
        FloatingOverlayController.setAppVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        accountCheckHandler.removeCallbacksAndMessages(null)
        if (accountRevokedReceiverRegistered) runCatching { unregisterReceiver(accountRevokedReceiver) }
        Helper.onStateChanged = null
        super.onDestroy()
    }

    companion object { const val ACTION_ACCOUNT_REVOKED = "com.vasant.cab.ACCOUNT_REVOKED" }

    private fun refreshHelperUi() {
        if (!::b.isInitialized) return
        val running = HelperTap.available()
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
        b.helperCodeButton.visibility = if (developerOptionsOn) View.VISIBLE else View.GONE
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

    private fun playPairingSound() {
        runCatching {
            MediaPlayer.create(applicationContext, R.raw.connect1)?.let { player ->
                player.setOnCompletionListener { it.release() }
                player.setOnErrorListener { mediaPlayer, _, _ -> mediaPlayer.release(); true }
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

    private fun openDeveloperOptions() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun promptPairingCode() {
        val input = EditText(this).apply {
            hint = "6-digit code (or PORT CODE / CODE PORT)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Wireless debugging pairing code")
            .setMessage("Best: keep 'Pair device with pairing code' open and enter the 6 digits in the notification bar. Or enter 'CODE PORT' / 'PORT CODE' here.")
            .setView(input)
            .setNegativeButton("Cancel") { _, _ -> Helper.cancelPairing(this) }
            .setPositiveButton("Pair") { _, _ ->
                val msg = Helper.submitCode(this, input.text?.toString().orEmpty())
                if (msg.isNotEmpty()) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                else Toast.makeText(this, "Pairing started...", Toast.LENGTH_SHORT).show()
                refreshHelperUi()
            }
            .show()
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

}
