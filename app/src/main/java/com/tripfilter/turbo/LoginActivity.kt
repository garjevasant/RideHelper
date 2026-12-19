package com.vasant.cab

import android.app.Dialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.material.button.MaterialButton
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.vasant.cab.databinding.ActivityLoginBinding
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
class LoginActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private lateinit var b: ActivityLoginBinding
    private lateinit var googleClient: GoogleSignInClient
    private val io = Executors.newSingleThreadExecutor()
    private var connectivitySession: ConnectivityMonitor.Session? = null

    private val googleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account.idToken
            val email = account.email.orEmpty()
            val displayName = account.displayName.orEmpty()
            if (idToken.isNullOrBlank() || email.isBlank()) {
                setLoading(false, getString(R.string.login_google_err))
                return@registerForActivityResult
            }
            firebaseSignInAndVerify(idToken, email, displayName)
        } catch (e: ApiException) {
            val msg = when (e.statusCode) {
                12501 -> "Sign-in cancelled."
                10 -> "Google Sign-In SHA-1 config mismatch (code 10)."
                7 -> {
                    connectivitySession?.notifyNetworkFailure()
                    ConnectivityMonitor.friendlyNetworkError(this)
                }
                else -> "Google Login failed (${e.statusCode})."
            }
            setLoading(false, msg)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AuthSession.isLoggedIn(this)) {
            openMain()
            return
        }
        b = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(b.root)
        connectivitySession = ConnectivityMonitor.Session(this) {
            if (::b.isInitialized && b.loginStatusPill.visibility == View.VISIBLE) {
                b.loginStatusPill.visibility = View.GONE
            }
        }
        b.loginAppVersionText.text = appVersionLabel()
        LoginUiEffects.playEntrance(b)
        LoginUiEffects.pressable(b.googleLoginButton)

        runCatching {
            assets.open("bg.webp").use { stream ->
                b.loginBgImage.setImageBitmap(BitmapFactory.decodeStream(stream))
            }
        }

        val webClientId = getString(R.string.default_web_client_id)
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(webClientId)
            .requestEmail()
            .requestProfile()
            .build()
        googleClient = GoogleSignIn.getClient(this, gso)

        b.googleLoginButton.setOnClickListener {
            b.loginStatusPill.visibility = View.GONE
            setLoading(true, null)
            googleClient.signOut().addOnCompleteListener {
                googleLauncher.launch(googleClient.signInIntent)
            }
        }

        val currentLang = LocaleHelper.currentLanguage(this)
        b.loginLangCurrent.text = when (currentLang) {
            LocaleHelper.LANG_HI -> "हिं"
            LocaleHelper.LANG_MR -> "मरा"
            else -> "EN"
        }
        var langOpen = false
        fun toggleLangMenu(open: Boolean) {
            langOpen = open
            b.loginLangArrow.animate().rotation(if (open) 180f else 0f).setDuration(200).start()
            if (open) {
                b.loginLangDropdown.visibility = View.VISIBLE
                b.loginLangDropdown.alpha = 0f
                b.loginLangDropdown.translationY = -10f
                b.loginLangDropdown.animate().alpha(1f).translationY(0f).setDuration(200).start()
            } else {
                b.loginLangDropdown.animate().alpha(0f).translationY(-10f).setDuration(160)
                    .withEndAction { b.loginLangDropdown.visibility = View.GONE }.start()
            }
        }
        LoginUiEffects.pressable(b.loginLangToggle)
        b.loginLangToggle.setOnClickListener { toggleLangMenu(!langOpen) }

        val langButtons = listOf(
            b.loginLangEn to LocaleHelper.LANG_EN,
            b.loginLangHi to LocaleHelper.LANG_HI,
            b.loginLangMr to LocaleHelper.LANG_MR
        )
        langButtons.forEach { (btn, code) ->
            val selected = currentLang == code
            btn.setBackgroundResource(if (selected) R.drawable.bg_login_chip_blue else R.drawable.bg_login_seg_off)
            btn.setTextColor(Color.parseColor(if (selected) "#0369A1" else "#1E293B"))
            btn.setOnClickListener {
                toggleLangMenu(false)
                if (LocaleHelper.setLanguage(this, code)) {
                    recreate()
                }
            }
        }
        StartupPermissions.requestOnFirstLaunch(this)
    }

    override fun onResume() {
        super.onResume()
        AccessibilityAlertManager.consumeBatteryPromptOpened(this)
        if (::b.isInitialized) connectivitySession?.start()
    }

    override fun onPause() {
        connectivitySession?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        connectivitySession?.stop()
        io.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        StartupPermissions.onRequestPermissionsResult(this, requestCode)
    }

    private fun firebaseSignInAndVerify(googleIdToken: String, email: String, displayName: String) {
        setLoading(true, getString(R.string.login_verifying))
        val cred = GoogleAuthProvider.getCredential(googleIdToken, null)
        FirebaseAuth.getInstance().signInWithCredential(cred)
            .addOnSuccessListener {
                FirebaseUserRepo.freshIdToken { fbToken ->
                    if (fbToken.isNullOrBlank()) {
                        signOutClients()
                        setLoading(false, getString(R.string.login_token_err))
                        return@freshIdToken
                    }
                    val devId = AuthSession.deviceId(this)
                    io.execute {
                        val outcome = FirebaseUserRepo.verifyAndBindLogin(
                            idToken = fbToken,
                            rawEmail = email,
                            googleName = displayName,
                            enteredMobile = "",
                            currentDeviceId = devId
                        )
                        if (outcome is LoginOutcome.Success) {
                            val refProfile = runCatching {
                                ReferralRepo.ensureUserProfile(outcome.user.email, outcome.user.username).getOrNull()
                            }.getOrNull()
                            if (refProfile != null) {
                                AuthSession.saveReferralBonusUntil(this, refProfile.welcomeBonusUntil)
                                AuthSession.saveReferralCode(this, refProfile.code)
                            }
                            val currentVer = runCatching {
                                packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
                            }.getOrDefault("")
                            if (currentVer.isNotBlank() && outcome.user.appVersion != currentVer) {
                                FirebaseUserRepo.updateAppVersion(fbToken, outcome.user.email, currentVer)
                            }
                            val photoUrl = AuthSession.resolveGooglePhotoUrl(this)
                            FirebaseUserRepo.syncDriverPhoto(
                                this, fbToken, outcome.user.email, photoUrl, outcome.user.photoUrl
                            )
                        }
                        runOnUiThread { handleOutcome(outcome) }
                    }
                }
            }
            .addOnFailureListener { err ->
                signOutClients()
                connectivitySession?.notifyNetworkFailure()
                setLoading(false, ConnectivityMonitor.friendlyNetworkError(this, err))
            }
    }

    private fun handleOutcome(outcome: LoginOutcome) {
        when (outcome) {
            is LoginOutcome.Success -> {
                setLoading(false, null)
                AuthSession.save(this, outcome.user)
                AuthSession.savePhotoUrl(this, FirebaseAuth.getInstance().currentUser?.photoUrl?.toString())
                Toast.makeText(this, getString(R.string.toast_login_welcome_fmt, outcome.user.username), Toast.LENGTH_SHORT).show()
                openMain()
            }

            is LoginOutcome.NeedsRegistration -> {
                setLoading(false, null)
                startActivity(Intent(this, RegistrationActivity::class.java).apply {
                    putExtra(RegistrationActivity.EXTRA_EMAIL, outcome.email)
                    putExtra(RegistrationActivity.EXTRA_GOOGLE_NAME, outcome.googleName)
                })
                finish()
            }

            is LoginOutcome.Unregistered -> {
                signOutClients()
                setLoading(false, null)
                val msg = outcome.detail.ifBlank {
                    "This account is not active. Please contact admin."
                }
                showClayAlertDialog(
                    title = "Not Registered",
                    email = outcome.email,
                    message = msg
                )
            }

            is LoginOutcome.DeviceLocked -> {
                signOutClients()
                setLoading(false, null)
                showClayAlertDialog(
                    title = "1 Device Limit Reached",
                    email = outcome.email,
                    message = "This account is already active on another phone.\nOnly 1 device per email is allowed.\n\nContact admin to reset your device lock."
                )
            }

            is LoginOutcome.MobileMismatch, is LoginOutcome.NeedsMobileVerification -> {
                signOutClients()
                setLoading(false, null)
                showClayAlertDialog(
                    title = "Registration Required",
                    email = null,
                    message = "Please contact Garje Vasant (${AuthValidator.ADMIN_CONTACT}) to register your Gmail and mobile number."
                )
            }

            is LoginOutcome.Error -> {
                signOutClients()
                connectivitySession?.notifyNetworkFailure()
                setLoading(false, ConnectivityMonitor.friendlyNetworkError(this, rawMessage = outcome.message))
            }
        }
    }

    private fun showClayAlertDialog(title: String, email: String?, message: String) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_clay_alert)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )

        dialog.findViewById<ImageView>(R.id.alertIcon).setImageResource(R.drawable.ic_color_warning)
        dialog.findViewById<TextView>(R.id.alertTitle).text = title
        val emailChip = dialog.findViewById<TextView>(R.id.alertEmailChip)
        if (!email.isNullOrBlank()) {
            emailChip.text = email
            emailChip.visibility = View.VISIBLE
        }
        dialog.findViewById<TextView>(R.id.alertMessage).text = message
        dialog.findViewById<MaterialButton>(R.id.alertContactBtn).setOnClickListener {
            dialAdmin()
        }
        dialog.findViewById<MaterialButton>(R.id.alertCloseBtn).setOnClickListener {
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun dialAdmin() {
        runCatching {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${AuthValidator.ADMIN_CONTACT}")))
        }
    }

    private fun signOutClients() {
        runCatching { FirebaseAuth.getInstance().signOut() }
        runCatching { googleClient.signOut() }
    }

    private fun setLoading(loading: Boolean, message: String?) {
        b.loginProgress.visibility = if (loading) View.VISIBLE else View.GONE
        b.googleLoginButton.isEnabled = !loading
        b.googleLoginButton.text = getString(if (loading) R.string.login_btn_signing else R.string.login_btn_google)
        if (message.isNullOrBlank()) {
            b.loginStatusPill.visibility = View.GONE
        } else {
            b.loginStatusPill.visibility = View.VISIBLE
            b.loginStatusPill.setBackgroundResource(
                if (loading) R.drawable.bg_login_status_waiting else R.drawable.bg_login_status_error
            )
            b.loginStatusText.text = message
            b.loginStatusText.setTextColor(
                getColor(if (loading) android.R.color.white else R.color.turbo_error)
            )
            b.loginStatusIcon.setImageResource(
                if (loading) R.drawable.ic_lock_secure else R.drawable.ic_color_warning
            )
        }
    }

    private fun openMain() {
        val destination = if (AuthSession.isSuperAdmin(this)) SuperAdminActivity::class.java else MainActivity::class.java
        startActivity(Intent(this, destination))
        finish()
    }

    @Suppress("DEPRECATION")
    private fun appVersionLabel(): String = runCatching {
        "Ver. ${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()}"
    }.getOrDefault("Ride Helper")
}
