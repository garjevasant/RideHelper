package com.vasant.cab

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.auth.FirebaseAuth
import com.vasant.cab.databinding.ActivityRegistrationBinding
import java.util.concurrent.Executors

class RegistrationActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    companion object {
        const val EXTRA_EMAIL = "registration_email"
        const val EXTRA_GOOGLE_NAME = "registration_google_name"
    }

    private lateinit var b: ActivityRegistrationBinding
    private val io = Executors.newSingleThreadExecutor()
    private var connectivitySession: ConnectivityMonitor.Session? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityRegistrationBinding.inflate(layoutInflater)
        setContentView(b.root)
        connectivitySession = ConnectivityMonitor.Session(this) { }

        val user = FirebaseAuth.getInstance().currentUser
        val email = intent.getStringExtra(EXTRA_EMAIL).orEmpty().trim().lowercase()
        val googleName = intent.getStringExtra(EXTRA_GOOGLE_NAME).orEmpty()
        if (user == null || email.isBlank() || user.email.orEmpty().trim().lowercase() != email) {
            FirebaseAuth.getInstance().signOut()
            openLogin()
            return
        }

        b.registrationEmail.setText(email)
        b.registrationName.setText(googleName)
        b.registrationSubmit.setOnClickListener { submit(email) }
        b.registrationCancel.setOnClickListener {
            FirebaseAuth.getInstance().signOut()
            openLogin()
        }
    }

    private fun submit(email: String) {
        val name = b.registrationName.text?.toString().orEmpty().trim()
        val mobile = b.registrationMobile.text?.toString().orEmpty().trim()
        val vehicle = b.registrationVehicle.text?.toString().orEmpty().trim()
        val rawReferral = b.registrationReferralCode.text?.toString().orEmpty()
        val normalizedReferral = ReferralRepo.normalizeCode(rawReferral)
        if (name.length !in 2..80) return showError("Enter your name (2–80 characters).")
        if (!AuthValidator.isValidMobile10(mobile)) return showError("Enter a valid 10-digit mobile number.")
        if (!vehicle.trim().uppercase().matches(Regex("[A-Z0-9 -]{4,16}"))) {
            return showError("Enter a valid vehicle number, for example MH12AB1234.")
        }
        if (rawReferral.trim().isNotEmpty() && !ReferralRepo.isValidCodeFormat(normalizedReferral)) {
            return showError(getString(R.string.reg_referral_invalid))
        }

        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(b.root.windowToken, 0)
        setBusy(true)
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                runOnUiThread { setBusy(false); showError("Sign-in expired. Please sign in again.") }
                return@freshIdToken
            }
            io.execute {
                var referrerOwner: ReferralRepo.CodeOwner? = null
                if (normalizedReferral.isNotEmpty()) {
                    val ownerRes = ReferralRepo.resolveReferralCode(normalizedReferral)
                    if (ownerRes.isFailure) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                setBusy(false)
                                connectivitySession?.notifyNetworkFailure()
                                showError(ConnectivityMonitor.friendlyNetworkError(this, ownerRes.exceptionOrNull()))
                            }
                        }
                        return@execute
                    }
                    val resolved = ownerRes.getOrNull()
                    if (resolved == null || resolved.email.equals(email, ignoreCase = true)) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                setBusy(false)
                                showError(getString(R.string.reg_referral_invalid))
                            }
                        }
                        return@execute
                    }
                    referrerOwner = resolved
                }

                val currentVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }.getOrDefault("")
                val result = FirebaseUserRepo.registerSelf(
                    idToken = token,
                    emailRaw = email,
                    usernameRaw = name,
                    mobileRaw = mobile,
                    vehicleNoRaw = vehicle,
                    deviceId = AuthSession.deviceId(this),
                    appVersion = currentVer
                )
                val registeredUser = result.getOrNull()
                if (registeredUser != null) {
                    val photoUrl = AuthSession.resolveGooglePhotoUrl(this)
                    FirebaseUserRepo.syncDriverPhoto(this, token, registeredUser.email, photoUrl, "")
                    var welcomeBonusUntil = 0L
                    if (referrerOwner != null) {
                        welcomeBonusUntil = ReferralRepo.recordReferralRegistration(
                            refereeEmailRaw = registeredUser.email,
                            refereeNameRaw = registeredUser.username,
                            referrerOwner = referrerOwner,
                            registeredAtMs = registeredUser.registeredAt
                        ).getOrDefault(
                            ReferralRepo.computeWelcomeBonusUntil(registeredUser.registeredAt, hasReferral = true)
                        )
                    } else {
                        welcomeBonusUntil = ReferralRepo.grantNewMemberBonus(
                            emailRaw = registeredUser.email,
                            usernameRaw = registeredUser.username,
                            registeredAtMs = registeredUser.registeredAt
                        ).getOrDefault(
                            ReferralRepo.computeWelcomeBonusUntil(registeredUser.registeredAt, hasReferral = false)
                        )
                    }
                    AuthSession.saveReferralBonusUntil(this, welcomeBonusUntil)
                    runCatching {
                        ReferralRepo.ensureUserProfile(registeredUser.email, registeredUser.username).getOrNull()
                            ?.let { AuthSession.saveReferralCode(this, it.code) }
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    result.onSuccess { registered ->
                        AuthSession.save(this, registered)
                        TurboRuntime.proUntilAt = AuthSession.renewalAt(this)
                        val toastMsg = if (referrerOwner != null) {
                            getString(R.string.reg_referral_bonus_toast)
                        } else {
                            getString(R.string.reg_complete_toast)
                        }
                        Toast.makeText(this, toastMsg, Toast.LENGTH_LONG).show()
                        startActivity(Intent(this, MainActivity::class.java).apply {
                            putExtra(MainActivity.EXTRA_FIRST_TIME_WELCOME, true)
                            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                        finish()
                    }.onFailure { error ->
                        setBusy(false)
                        connectivitySession?.notifyNetworkFailure()
                        showError(ConnectivityMonitor.friendlyNetworkError(this, error))
                    }
                }
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        b.registrationSubmit.isEnabled = !busy
        b.registrationCancel.isEnabled = !busy
        b.registrationSubmit.text = if (busy) getString(R.string.reg_creating) else getString(R.string.reg_submit)
        b.registrationStatusCard.visibility = if (busy) View.VISIBLE else View.GONE
        b.registrationProgress.visibility = if (busy) View.VISIBLE else View.GONE
        b.registrationStatusIcon.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            b.registrationStatusIcon.setImageResource(R.drawable.ic_color_admin)
            b.registrationStatus.setTextColor(getColor(R.color.turbo_accent))
            b.registrationStatus.text = getString(R.string.reg_saving)
        }
    }

    private fun showError(message: String) {
        b.registrationStatusCard.visibility = View.VISIBLE
        b.registrationProgress.visibility = View.GONE
        b.registrationStatusIcon.visibility = View.VISIBLE
        b.registrationStatusIcon.setImageResource(R.drawable.ic_color_warning)
        b.registrationStatus.setTextColor(getColor(R.color.turbo_error))
        b.registrationStatus.text = message
    }

    private fun openLogin() {
        startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    override fun onResume() {
        super.onResume()
        connectivitySession?.start()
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
}
