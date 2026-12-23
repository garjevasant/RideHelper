package com.vasant.cab

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DriverHealthStatus(
    val engineEnabled: Boolean = false,
    val rtActive: Boolean = false,
    val rtPaired: Boolean = false,
    val rtStatus: String = "",
    val accessibilityOn: Boolean = false,
    val devOptionsOn: Boolean = false,
    val overlayOk: Boolean = false,
    val notifAccessOk: Boolean = false,
    val batteryOk: Boolean = false,
    val oemSecurityBlocked: Boolean = false,
    val oemSettingName: String = "",
    val deviceModel: String = "",
    val updatedAt: Long = 0L
) {
    fun issuesList(): List<String> {
        val list = ArrayList<String>(8)
        if (!accessibilityOn) list.add("Accessibility OFF")
        if (oemSecurityBlocked) list.add(oemSettingName.ifBlank { "OEM Security Blocked" })
        if (!overlayOk) list.add("Overlay OFF")
        if (!notifAccessOk) list.add("Notification Access OFF")
        if (!batteryOk) list.add("Battery Restricted")
        if (rtPaired && !rtActive) list.add("RT Standby")
        else if (!rtPaired) list.add("RT Not Paired")
        if (!engineEnabled) list.add("Engine OFF")
        return list
    }

    fun hasCriticalIssue(): Boolean =
        !accessibilityOn || oemSecurityBlocked || !overlayOk || !notifAccessOk

    fun isHealthy(): Boolean =
        accessibilityOn && !oemSecurityBlocked && overlayOk && notifAccessOk && batteryOk && rtActive

    fun fingerprint(): String = listOf(
        engineEnabled, rtActive, rtPaired, accessibilityOn, devOptionsOn,
        overlayOk, notifAccessOk, batteryOk, oemSecurityBlocked, oemSettingName
    ).joinToString("|")

    fun summaryBadge(): String {
        val critical = ArrayList<String>(4)
        if (!accessibilityOn) critical.add("Acc OFF")
        if (oemSecurityBlocked) critical.add("OEM Blocked")
        if (!overlayOk) critical.add("Overlay")
        if (!notifAccessOk) critical.add("Notif")
        if (critical.isNotEmpty()) {
            return "⚠ Issue: ${critical.joinToString(" · ")}"
        }
        val rtTag = when {
            rtActive -> "RT ON"
            rtPaired -> "RT Standby"
            else -> "No RT"
        }
        val engTag = if (engineEnabled) "Engine ON" else "Engine OFF"
        val devTag = if (devOptionsOn) " · Dev ON" else ""
        val prefix = if (rtActive && batteryOk) "✅ Settings OK" else "🟡 Setup OK"
        return "$prefix · $rtTag · $engTag$devTag"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("engineEnabled", engineEnabled)
        .put("rtActive", rtActive)
        .put("rtPaired", rtPaired)
        .put("rtStatus", rtStatus)
        .put("accessibilityOn", accessibilityOn)
        .put("devOptionsOn", devOptionsOn)
        .put("overlayOk", overlayOk)
        .put("notifAccessOk", notifAccessOk)
        .put("batteryOk", batteryOk)
        .put("oemSecurityBlocked", oemSecurityBlocked)
        .put("oemSettingName", oemSettingName)
        .put("deviceModel", deviceModel)
        .put("updatedAt", updatedAt)

    companion object {
        fun fromJson(obj: JSONObject?): DriverHealthStatus? {
            if (obj == null || obj.length() == 0) return null
            val updatedAt = obj.optLong("updatedAt", 0L)
            if (updatedAt <= 0L && !obj.has("accessibilityOn")) return null
            return DriverHealthStatus(
                engineEnabled = obj.optBoolean("engineEnabled", false),
                rtActive = obj.optBoolean("rtActive", false),
                rtPaired = obj.optBoolean("rtPaired", false),
                rtStatus = obj.optString("rtStatus", ""),
                accessibilityOn = obj.optBoolean("accessibilityOn", false),
                devOptionsOn = obj.optBoolean("devOptionsOn", false),
                overlayOk = obj.optBoolean("overlayOk", false),
                notifAccessOk = obj.optBoolean("notifAccessOk", false),
                batteryOk = obj.optBoolean("batteryOk", false),
                oemSecurityBlocked = obj.optBoolean("oemSecurityBlocked", false),
                oemSettingName = obj.optString("oemSettingName", ""),
                deviceModel = obj.optString("deviceModel", ""),
                updatedAt = updatedAt
            )
        }
    }
}

data class RegisteredUser(
    val email: String,
    val username: String,
    val mobile: String,
    val vehicleNo: String = "",
    val deviceId: String = "",
    val role: String = "driver",
    val active: Boolean = true,
    val subscriptionStartAt: Long = 0L,
    val renewalAt: Long = 0L,
    val registeredAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    val appVersion: String = "",
    val forceUpdateVersion: String = "",
    val photoUrl: String = "",
    val archivedRides: Long = 0L,
    val archivedEarnings: Double = 0.0,
    val health: DriverHealthStatus? = null
)

sealed class LoginOutcome {
    data class Success(val user: RegisteredUser) : LoginOutcome()
    data class NeedsRegistration(val email: String, val googleName: String) : LoginOutcome()
    data class Unregistered(val email: String, val detail: String = "") : LoginOutcome()
    data class MobileMismatch(val email: String) : LoginOutcome()
    data class DeviceLocked(val email: String) : LoginOutcome()
    data class NeedsMobileVerification(val user: RegisteredUser) : LoginOutcome()
    data class Error(val message: String) : LoginOutcome()
}

object AuthValidator {
    const val SUPERADMIN_EMAIL = "vasantmonu@gmail.com"
    const val ADMIN_CONTACT = "9422737984"

    fun normalizeEmail(email: String?): String = email.orEmpty().trim().lowercase(Locale.ROOT)

    fun isSuperAdmin(email: String?): Boolean = normalizeEmail(email) == SUPERADMIN_EMAIL

    fun normalizeMobile10(raw: String?): String {
        val digits = buildString {
            raw.orEmpty().forEach { if (it.isDigit()) append(it) }
        }
        return if (digits.length >= 10) digits.takeLast(10) else digits
    }

    fun isValidMobile10(raw: String?): Boolean = normalizeMobile10(raw).length == 10

    fun docIdForEmail(email: String): String = normalizeEmail(email).replace("/", "_")

    fun checkDeviceBinding(storedDeviceId: String?, currentDeviceId: String): Boolean = true
}

data class ProPlan(val days: Int, val priceRs: Int, val label: String)

object ProPlans {
    val ALL = listOf(
        ProPlan(1, 30, "1 Day"),
        ProPlan(3, 50, "3 Days"),
        ProPlan(7, 100, "7 Days"),
        ProPlan(15, 180, "15 Days"),
        ProPlan(30, 299, "30 Days")
    )

    fun defaultPlan(): ProPlan = ALL.last()

    fun expiryFrom(startAt: Long, days: Int): Long {
        val safeDays = days.coerceAtLeast(1)
        return startAt + java.util.concurrent.TimeUnit.DAYS.toMillis(safeDays.toLong())
    }
}

object AuthSession {
    private const val PREFS = "tf_auth"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun deviceId(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val seed = "$androidId|${android.os.Build.BRAND}|${android.os.Build.MODEL}|${context.packageName}"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun isLoggedIn(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean("logged_in", false)) return false
        val email = p.getString("email", "").orEmpty()
        val savedDev = p.getString("device_id", "").orEmpty()
        return email.isNotBlank() && savedDev == deviceId(context)
    }

    fun save(context: Context, user: RegisteredUser) {
        val dev = deviceId(context)
        val p = prefs(context)
        val newEmail = AuthValidator.normalizeEmail(user.email)
        val prevEmail = p.getString("email", "").orEmpty()
        val editor = p.edit()
            .putBoolean("logged_in", true)
            .putString("email", newEmail)
            .putString("username", user.username.ifBlank { user.email.substringBefore('@') })
            .putString("mobile", AuthValidator.normalizeMobile10(user.mobile))
            .putString("vehicle_no", user.vehicleNo)
            .putString("role", user.role)
            .putLong("pro_start_at", user.subscriptionStartAt)
            .putLong("pro_renewal_at", user.renewalAt)
            .putString("device_id", dev)
            .putLong("login_at", System.currentTimeMillis())
        if (prevEmail.isNotBlank() && prevEmail != newEmail) {
            editor.remove("referral_bonus_until").remove("referral_code")
        }
        editor.apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        runCatching { FirebaseAuth.getInstance().signOut() }
    }

    fun email(context: Context): String = prefs(context).getString("email", "").orEmpty()

    fun username(context: Context): String =
        prefs(context).getString("username", "").orEmpty().ifBlank { "Driver" }

    fun mobile(context: Context): String = prefs(context).getString("mobile", "").orEmpty()

    fun vehicleNo(context: Context): String = prefs(context).getString("vehicle_no", "").orEmpty()

    fun role(context: Context): String = prefs(context).getString("role", "driver").orEmpty()

    fun isSuperAdmin(context: Context): Boolean =
        role(context).equals("superadmin", ignoreCase = true) && AuthValidator.isSuperAdmin(email(context))

    fun savePhotoUrl(context: Context, url: String?) {
        val clean = url?.trim().orEmpty()
        if (clean.isNotBlank()) {
            prefs(context).edit().putString("photo_url", clean).apply()
        }
    }

    fun photoUrl(context: Context): String = prefs(context).getString("photo_url", "").orEmpty()

    /** Resolves and caches the signed-in Google account's profile photo URL when available. */
    fun resolveGooglePhotoUrl(context: Context): String {
        val fbUrl = runCatching {
            FirebaseAuth.getInstance().currentUser?.photoUrl?.toString()?.trim().orEmpty()
        }.getOrDefault("")
        val gUrl = if (fbUrl.startsWith("http")) fbUrl else runCatching {
            @Suppress("DEPRECATION")
            com.google.android.gms.auth.api.signin.GoogleSignIn.getLastSignedInAccount(context)
                ?.photoUrl?.toString()?.trim().orEmpty()
        }.getOrDefault("")
        val resolved = when {
            gUrl.startsWith("http") -> gUrl.take(400)
            else -> photoUrl(context).takeIf { it.startsWith("http") }?.take(400).orEmpty()
        }
        if (resolved.isNotBlank()) savePhotoUrl(context, resolved)
        return resolved
    }

    fun saveReferralBonusUntil(context: Context, bonusUntil: Long) {
        prefs(context).edit().putLong("referral_bonus_until", bonusUntil.coerceAtLeast(0L)).apply()
    }

    fun referralBonusUntil(context: Context): Long = prefs(context).getLong("referral_bonus_until", 0L)

    fun saveReferralCode(context: Context, code: String) {
        val clean = ReferralRepo.normalizeCode(code)
        if (clean.isNotBlank()) {
            prefs(context).edit().putString("referral_code", clean).apply()
        }
    }

    fun referralCode(context: Context): String = prefs(context).getString("referral_code", "").orEmpty()

    fun firestoreRenewalAt(context: Context): Long = prefs(context).getLong("pro_renewal_at", 0L)

    fun renewalAt(context: Context): Long =
        maxOf(prefs(context).getLong("pro_renewal_at", 0L), prefs(context).getLong("referral_bonus_until", 0L))

    fun hasPro(context: Context, now: Long = TrustedClock.nowMs(context)): Boolean =
        isSuperAdmin(context) || renewalAt(context) > now
}

/**
 * Tamper-resistant clock anchored to Firestore/Google HTTP server `Date` headers
 * and monotonic `SystemClock.elapsedRealtime()`, plus a server-only high-water mark.
 * Rolling the phone's date/time backward cannot extend an expired Pro subscription.
 */
object TrustedClock {
    private const val PREFS = "tf_auth"
    private const val KEY_ANCHOR_SERVER = "trusted_anchor_server_ms"
    private const val KEY_ANCHOR_ELAPSED = "trusted_anchor_elapsed_ms"
    private const val KEY_HIGH_WATER = "trusted_high_water_ms"

    @Volatile private var initialized = false
    @Volatile private var anchorServerMs = 0L
    @Volatile private var anchorElapsedMs = -1L
    @Volatile private var highWaterMs = 0L
    @Volatile private var appContext: Context? = null

    private fun safeElapsedRealtime(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        -1L
    }

    @Synchronized
    fun init(context: Context?) {
        val ctx = context?.applicationContext ?: return
        appContext = ctx
        if (initialized) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        anchorServerMs = p.getLong(KEY_ANCHOR_SERVER, 0L)
        anchorElapsedMs = p.getLong(KEY_ANCHOR_ELAPSED, -1L)
        highWaterMs = p.getLong(KEY_HIGH_WATER, 0L)
        initialized = true
    }

    @Synchronized
    fun recordFromConnection(conn: HttpURLConnection?) {
        val serverMs = runCatching { conn?.date ?: 0L }.getOrDefault(0L)
        if (serverMs > 1_700_000_000_000L) {
            recordServerTime(appContext, serverMs)
        }
    }

    @Synchronized
    fun recordServerTime(context: Context?, serverMs: Long) {
        if (serverMs <= 1_700_000_000_000L) return
        if (context != null) init(context)
        val elapsed = safeElapsedRealtime()
        anchorServerMs = serverMs
        anchorElapsedMs = elapsed
        if (serverMs > highWaterMs) highWaterMs = serverMs
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putLong(KEY_ANCHOR_SERVER, anchorServerMs)
            ?.putLong(KEY_ANCHOR_ELAPSED, anchorElapsedMs)
            ?.putLong(KEY_HIGH_WATER, highWaterMs)
            ?.apply()
    }

    fun nowMs(context: Context? = null): Long {
        if (context != null) init(context)
        val elapsed = safeElapsedRealtime()
        val aServer = anchorServerMs
        val aElapsed = anchorElapsedMs
        val hw = highWaterMs
        if (aServer > 0L && aElapsed >= 0L && elapsed >= aElapsed) {
            return maxOf(aServer + (elapsed - aElapsed), hw)
        }
        return maxOf(hw, System.currentTimeMillis())
    }

    @Synchronized
    internal fun resetForTest() {
        initialized = false
        anchorServerMs = 0L
        anchorElapsedMs = -1L
        highWaterMs = 0L
    }
}

/**
 * Cloud Firestore REST client authenticated with the user's Firebase Auth ID token.
 * Stores registered users under `projects/ride-helper-41df9/databases/(default)/documents/users/{email}`.
 */
object FirebaseUserRepo {
    private const val PROJECT_ID = "ride-helper-41df9"
    private const val BASE_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/users"
    private const val ANNOUNCEMENT_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/config/announcement"
    private const val SPEED_CONFIG_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/config/speed_tuning"
    private const val BOOKINGS_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/bookings"
    private const val TELEMETRY_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/telemetry"
    private const val TRAINING_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/training_samples"
    private const val RECHARGE_REQUESTS_URL = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents/recharge_requests"
    private const val RTDB_ROOT = "https://ride-helper-41df9-default-rtdb.asia-southeast1.firebasedatabase.app"
    private val bookingIo = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "RideHelper-booking-sync").apply { isDaemon = true } }

    /**
     * Sends one privacy-filtered learning sample to Firestore without blocking the
     * accessibility/accept thread. Addresses, names, ride IDs and auth tokens are
     * deliberately not part of [sample].
     */
    fun uploadTrainingSample(context: Context, sample: JSONObject) {
        val appCtx = context.applicationContext
        if (!AuthSession.isLoggedIn(appCtx)) return
        val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull() ?: return
        user.getIdToken(false)
            .addOnSuccessListener { result ->
                val token = result.token.orEmpty()
                if (token.isBlank()) return@addOnSuccessListener
                bookingIo.execute {
                    runCatching {
                        val now = System.currentTimeMillis()
                        val docId = "${AuthSession.deviceId(appCtx)}_${now}_${java.util.UUID.randomUUID().toString().take(8)}"
                        val fields = JSONObject()
                            .put("driverKey", strField(AuthSession.deviceId(appCtx)))
                            .put("ts", JSONObject().put("integerValue", sample.optLong("ts", now).toString()))
                            .put("uploadedAt", JSONObject().put("integerValue", now.toString()))
                        fun s(name: String) { fields.put(name, strField(sample.optString(name, "").take(500))) }
                        fun i(name: String) { fields.put(name, JSONObject().put("integerValue", sample.optLong(name, 0L).toString())) }
                        fun d(name: String) { fields.put(name, JSONObject().put("doubleValue", sample.optDouble(name, 0.0))) }
                        fun b(name: String) { fields.put(name, JSONObject().put("booleanValue", sample.optBoolean(name, false))) }
                        listOf("app", "package", "vehicleType", "outcome", "reason", "tapVia", "buttonId", "buttonText", "buttonBounds", "device").forEach(::s)
                        listOf("hour", "queueMs", "scanMs", "dispatchMs", "api").forEach(::i)
                        listOf("fare", "pickupKm", "tripKm").forEach(::d)
                        b("helperAvailable")
                        val payload = JSONObject().put("fields", fields).toString()
                        val conn = (URL("$TRAINING_URL?documentId=$docId").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 10_000
                            readTimeout = 10_000
                            setRequestProperty("Authorization", "Bearer $token")
                            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        }
                        try {
                            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                android.util.Log.w("ServiceCore", "Training upload failed: $code")
                            }
                        } finally {
                            conn.disconnect()
                        }
                    }.onFailure { android.util.Log.w("ServiceCore", "Training upload skipped", it) }
                }
            }
            .addOnFailureListener { android.util.Log.w("ServiceCore", "Training token unavailable", it) }
    }

    data class Announcement(
        val message: String = "",
        val active: Boolean = false,
        val showAlert: Boolean = false,
        val updatedAt: Long = 0L,
        val mandatoryUpdate: Boolean = false,
        val minAppVersion: String = ""
    )
    data class BookingSummary(
        val id: String,
        val driverEmail: String,
        val app: String,
        val fare: Double,
        val bookedAt: Long,
        val pickupAddr: String = "",
        val dropAddr: String = "",
        val pickupKm: Double = -1.0,
        val tripKm: Double = -1.0,
        val speedMs: Long = 0L
    )
    data class GlobalArchiveTotals(
        val unattributedRides: Long = 0L,
        val unattributedEarnings: Double = 0.0
    )
    data class ArchiveCleanupResult(
        val deletedDocs: Int = 0,
        val archivedRides: Int = 0,
        val archivedEarnings: Double = 0.0,
        val remainingEstimate: Int = 0,
        val error: String? = null
    )
    data class RechargeRequest(
        val id: String,
        val email: String,
        val username: String,
        val mobile: String,
        val vehicleNo: String,
        val planDays: Int,
        val planLabel: String,
        val priceRs: Int,
        val utr: String,
        val status: String,
        val requestedAt: Long,
        val updatedAt: Long
    )
    data class TelemetryEvent(
        val ts: Long,
        val app: String,
        val fare: Int,
        val reason: String,
        val queueMs: Long,
        val scanMs: Long,
        val dispatchMs: Long,
        val helperReady: Boolean,
        val driverEmail: String = "",
        val appVersion: String = "",
        val deviceModel: String = "",
        val androidSdk: Int = 0
    )

    fun freshIdToken(onResult: (String?) -> Unit) {
        val user = FirebaseAuth.getInstance().currentUser
        if (user == null) {
            onResult(null)
            return
        }
        user.getIdToken(false)
            .addOnSuccessListener { res -> onResult(res.token) }
            .addOnFailureListener {
                user.getIdToken(true)
                    .addOnSuccessListener { res -> onResult(res.token) }
                    .addOnFailureListener { onResult(null) }
            }
    }

    fun verifyAndBindLogin(
        idToken: String,
        rawEmail: String,
        googleName: String,
        enteredMobile: String,
        currentDeviceId: String
    ): LoginOutcome {
        val email = AuthValidator.normalizeEmail(rawEmail)
        val superAdmin = AuthValidator.isSuperAdmin(email)
        val fetched = fetchUser(idToken, email)
        if (fetched.error != null) {
            val isQuota = fetched.error.contains("429") || fetched.error.contains("Quota", ignoreCase = true)
            if (isQuota && superAdmin) {
                val adminMobile = AuthValidator.normalizeMobile10(enteredMobile)
                    .takeIf { it.length == 10 } ?: AuthValidator.ADMIN_CONTACT
                return LoginOutcome.Success(
                    RegisteredUser(
                        email = email,
                        username = googleName.ifBlank { "Garje Vasant" },
                        mobile = adminMobile,
                        deviceId = currentDeviceId,
                        role = "superadmin",
                        active = true
                    )
                )
            }
            if (isQuota) {
                return LoginOutcome.Error("Server busy (Firebase daily quota reached). Please try again shortly.")
            }
            return LoginOutcome.Error(fetched.error)
        }

        val existing = fetched.user
        if (existing == null) {
            if (!superAdmin) {
                return LoginOutcome.NeedsRegistration(email, googleName)
            }
            val adminMobile = AuthValidator.normalizeMobile10(enteredMobile)
                .takeIf { it.length == 10 } ?: AuthValidator.ADMIN_CONTACT
            val adminUser = RegisteredUser(
                email = email,
                username = googleName.ifBlank { "Garje Vasant" },
                mobile = adminMobile,
                deviceId = currentDeviceId,
                role = "superadmin",
                active = true
            )
            val saveErr = writeUser(idToken, adminUser, email)
            return if (saveErr == null) LoginOutcome.Success(adminUser) else LoginOutcome.Error(saveErr)
        }

        if (!existing.active) {
            return LoginOutcome.Unregistered(email, "Your account is deactivated. Please contact admin.")
        }

        if (!superAdmin) {
            val registered10 = AuthValidator.normalizeMobile10(existing.mobile)
            if (registered10.length != 10) {
                return LoginOutcome.Unregistered(email, "Your registered mobile number is missing in Firebase. Contact Admin: ${AuthValidator.ADMIN_CONTACT}")
            }
            val entered10 = AuthValidator.normalizeMobile10(enteredMobile)
            if (entered10.isNotEmpty() && entered10 != registered10) {
                return LoginOutcome.MobileMismatch(email)
            }
        }

        val bound = existing.copy(
            deviceId = currentDeviceId,
            role = if (superAdmin) "superadmin" else existing.role.ifBlank { "driver" }
        )
        val patchErr = if (existing.deviceId.isBlank()) bindFirstDevice(idToken, email, currentDeviceId) else null
        return if (patchErr == null) LoginOutcome.Success(bound) else LoginOutcome.Error(patchErr)
    }

    fun upsertUserBySuperAdmin(
        idToken: String,
        actingEmail: String,
        targetEmailRaw: String,
        usernameRaw: String,
        mobileRaw: String,
        resetDeviceLock: Boolean
    ): Result<RegisteredUser> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) {
            return Result.failure(IllegalAccessException("Only superadmin can create users."))
        }
        val targetEmail = AuthValidator.normalizeEmail(targetEmailRaw)
        if (!targetEmail.contains("@") || !targetEmail.contains(".")) {
            return Result.failure(IllegalArgumentException("Enter a valid Gmail / email ID."))
        }
        val username = usernameRaw.trim()
        if (username.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter username."))
        }
        val mobile = AuthValidator.normalizeMobile10(mobileRaw)
        if (mobile.length != 10) {
            return Result.failure(IllegalArgumentException("Enter a valid 10-digit mobile number."))
        }

        val existingRes = fetchUser(idToken, targetEmail)
        if (existingRes.error != null) {
            return Result.failure(IllegalStateException(existingRes.error))
        }
        val keptDevice = if (resetDeviceLock) "" else existingRes.user?.deviceId.orEmpty()
        val role = if (AuthValidator.isSuperAdmin(targetEmail)) "superadmin" else "driver"
        val user = RegisteredUser(
            email = targetEmail,
            username = username,
            mobile = mobile,
            vehicleNo = existingRes.user?.vehicleNo.orEmpty(),
            deviceId = keptDevice,
            role = role,
            active = existingRes.user?.active ?: true,
            subscriptionStartAt = existingRes.user?.subscriptionStartAt ?: 0L,
            renewalAt = existingRes.user?.renewalAt ?: 0L,
            registeredAt = existingRes.user?.registeredAt?.takeIf { it > 0L } ?: System.currentTimeMillis(),
            lastSeenAt = existingRes.user?.lastSeenAt ?: 0L,
            appVersion = existingRes.user?.appVersion.orEmpty(),
            forceUpdateVersion = existingRes.user?.forceUpdateVersion.orEmpty(),
            photoUrl = existingRes.user?.photoUrl.orEmpty(),
            archivedRides = existingRes.user?.archivedRides ?: 0L,
            archivedEarnings = existingRes.user?.archivedEarnings ?: 0.0
        )
        val writeErr = writeUser(idToken, user, actingEmail)
        return if (writeErr == null) Result.success(user) else Result.failure(IllegalStateException(writeErr))
    }

    fun deleteUser(idToken: String, actingEmail: String, targetEmail: String): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can delete users."
        if (AuthValidator.normalizeEmail(targetEmail) == AuthValidator.SUPERADMIN_EMAIL) return "Superadmin account cannot be deleted here."
        // Preserve deleted driver's archived all-time totals in global archive before deleting user doc
        val existing = fetchUser(idToken, targetEmail).user
        if (existing != null && (existing.archivedRides > 0L || existing.archivedEarnings > 0.0)) {
            rollOverOrphanArchive(idToken, existing.archivedRides, existing.archivedEarnings)
        }
        val id = AuthValidator.docIdForEmail(targetEmail)
        val conn = (URL("$BASE_URL/$id").openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299 || code == 404) null else parseFirestoreError(code, readBody(conn.errorStream))
        } catch (t: Throwable) { readableNetworkFailure(t) }
        finally { conn.disconnect() }
    }

    fun listUsers(idToken: String, actingEmail: String): Result<List<RegisteredUser>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can list users."))
        val conn = (URL("$BASE_URL?pageSize=1000").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            TrustedClock.recordFromConnection(conn)
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            else {
                val rtdbPhotos = fetchDriverPhotosMap()
                val rtdbHealth = fetchDriverHealthMap()
                val docs = JSONObject(body).optJSONArray("documents") ?: org.json.JSONArray()
                Result.success((0 until docs.length()).mapNotNull { i ->
                    val doc = docs.optJSONObject(i) ?: return@mapNotNull null
                    val email = doc.optString("name").substringAfterLast('/').replace("_", ".")
                    runCatching {
                        val u = parseDoc(doc.toString(), email)
                        val normEmail = AuthValidator.normalizeEmail(u.email)
                        val photo = if (u.photoUrl.isBlank()) rtdbPhotos[normEmail].orEmpty() else u.photoUrl
                        val health = rtdbHealth[normEmail]
                        u.copy(photoUrl = photo, health = health)
                    }.getOrNull()
                }.sortedBy { it.email })
            }
        } catch (t: Throwable) { Result.failure(IllegalStateException(readableNetworkFailure(t), t)) } finally { conn.disconnect() }
    }

    fun setSubscription(idToken: String, actingEmail: String, targetEmail: String, startAt: Long, renewalAt: Long): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can change Pro membership."
        if (startAt <= 0 || renewalAt <= startAt) return "Choose a valid Pro start and renewal date."
        return patchFields(idToken, targetEmail, JSONObject()
            .put("subscriptionStartAt", JSONObject().put("integerValue", startAt.toString()))
            .put("renewalAt", JSONObject().put("integerValue", renewalAt.toString()))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actingEmail)))
            .put("adminUpdatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString())))
    }

    fun registerSelf(
        idToken: String,
        emailRaw: String,
        usernameRaw: String,
        mobileRaw: String,
        vehicleNoRaw: String,
        deviceId: String,
        appVersion: String = ""
    ): Result<RegisteredUser> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (AuthValidator.isSuperAdmin(email)) {
            return Result.failure(IllegalArgumentException("Use the superadmin account flow."))
        }
        if (!email.contains("@") || !email.contains(".")) {
            return Result.failure(IllegalArgumentException("Google email is invalid."))
        }
        val username = usernameRaw.trim()
        if (username.length !in 2..80) {
            return Result.failure(IllegalArgumentException("Enter your name (2–80 characters)."))
        }
        val mobile = AuthValidator.normalizeMobile10(mobileRaw)
        if (mobile.length != 10) {
            return Result.failure(IllegalArgumentException("Enter a valid 10-digit mobile number."))
        }
        val vehicleNo = vehicleNoRaw.trim().uppercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        if (!vehicleNo.matches(Regex("[A-Z0-9 -]{4,16}"))) {
            return Result.failure(IllegalArgumentException("Enter a valid vehicle number (4–16 letters/numbers)."))
        }
        if (!deviceId.matches(Regex("[a-f0-9]{24}"))) {
            return Result.failure(IllegalArgumentException("Could not verify this device. Please sign in again."))
        }

        val fetched = fetchUser(idToken, email)
        if (fetched.error != null) return Result.failure(IllegalStateException(fetched.error))
        if (fetched.user != null) {
            return Result.failure(IllegalStateException("This Google account is already registered. Sign in again."))
        }

        val user = RegisteredUser(
            email = email,
            username = username,
            mobile = mobile,
            vehicleNo = vehicleNo,
            deviceId = deviceId,
            role = "driver",
            active = true,
            subscriptionStartAt = 0L,
            renewalAt = 0L,
            registeredAt = System.currentTimeMillis(),
            appVersion = appVersion.trim()
        )
        val error = writeUser(idToken, user, email)
        return if (error == null) Result.success(user)
        else Result.failure(IllegalStateException(error))
    }

    fun sendMandatoryUpdate(idToken: String, actingEmail: String, targetEmail: String, targetVersion: String): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can send update prompts."
        val cleanVer = targetVersion.trim()
        if (cleanVer.isBlank()) return "Target version is empty."
        val fields = JSONObject()
            .put("forceUpdateVersion", strField(cleanVer))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actingEmail)))
            .put("adminUpdatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchFields(idToken, AuthValidator.normalizeEmail(targetEmail), fields)
    }

    fun updateAppVersion(idToken: String, email: String, appVersion: String): String? {
        val cleanVer = appVersion.trim()
        if (cleanVer.isBlank()) return null
        val fields = JSONObject()
            .put("appVersion", strField(cleanVer))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchFields(idToken, AuthValidator.normalizeEmail(email), fields)
    }

    /**
     * Syncs the driver's Gmail profile photo URL to Firestore (best-effort) and RTDB mirror
     * so Admin Drivers, Bookings, and Revenue always show Gmail profile pictures even before rules deploy.
     */
    fun syncDriverPhoto(
        context: Context,
        idToken: String?,
        emailRaw: String,
        localPhotoUrl: String,
        remotePhotoUrl: String = ""
    ) {
        val normEmail = AuthValidator.normalizeEmail(emailRaw)
        val cleanUrl = localPhotoUrl.trim().take(400)
        if (normEmail.isBlank() || !cleanUrl.startsWith("http")) return
        val prefs = context.applicationContext.getSharedPreferences("tf_photo_sync", Context.MODE_PRIVATE)
        val syncedKey = "rtdb_$normEmail"
        val rtdbAlreadySynced = prefs.getString(syncedKey, "") == cleanUrl
        if (rtdbAlreadySynced && (remotePhotoUrl == cleanUrl || idToken.isNullOrBlank())) return
        if (!idToken.isNullOrBlank() && remotePhotoUrl != cleanUrl) {
            val fields = JSONObject()
                .put("photoUrl", strField(cleanUrl))
                .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
            runCatching { patchFields(idToken, normEmail, fields) }
        }
        if (!rtdbAlreadySynced) {
            val payload = JSONObject()
                .put("email", normEmail)
                .put("photoUrl", cleanUrl)
                .put("updatedAt", System.currentTimeMillis())
                .toString()
            if (rtdbPutJson("$RTDB_ROOT/driver_photos/${ReferralRepo.rtdbKey(normEmail)}.json", payload)) {
                prefs.edit().putString(syncedKey, cleanUrl).apply()
            }
        }
    }

    /** Records app version & active install heartbeat at most once every 6h (or immediately on version change). */
    fun sendAppHeartbeatIfDue(
        context: Context,
        idToken: String,
        email: String,
        appVersion: String,
        remoteVersion: String
    ): Boolean {
        val cleanVer = appVersion.trim()
        if (cleanVer.isBlank() || AuthValidator.isSuperAdmin(email)) return false
        val sp = context.getSharedPreferences("tf_heartbeat", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastAt = sp.getLong("last_hb_at", 0L)
        val versionChanged = remoteVersion.isNotBlank() && remoteVersion != cleanVer
        if (!versionChanged && now - lastAt < TimeUnit.HOURS.toMillis(6)) return false
        val err = updateAppVersion(idToken, email, cleanVer)
        if (err == null) {
            sp.edit().putLong("last_hb_at", now).putString("last_hb_ver", cleanVer).apply()
            return true
        }
        return false
    }

    fun setUserActive(idToken: String, actingEmail: String, targetEmail: String, active: Boolean): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can block users."
        val fields = JSONObject().put("active", JSONObject().put("booleanValue", active))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actingEmail)))
            .put("adminUpdatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchFields(idToken, targetEmail, fields)
    }

    fun setAnnouncement(
        idToken: String,
        actingEmail: String,
        message: String,
        active: Boolean,
        showAlert: Boolean = false,
        mandatoryUpdate: Boolean = false,
        minAppVersion: String = ""
    ): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can edit the announcement."
        val fields = JSONObject().put("message", strField(message.trim().take(500)))
            .put("active", JSONObject().put("booleanValue", active))
            .put("showAlert", JSONObject().put("booleanValue", active && showAlert))
            .put("mandatoryUpdate", JSONObject().put("booleanValue", active && mandatoryUpdate))
            .put("minAppVersion", strField(if (active) minAppVersion.trim().take(32) else ""))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        val mask = "updateMask.fieldPaths=message&updateMask.fieldPaths=active&updateMask.fieldPaths=showAlert" +
            "&updateMask.fieldPaths=mandatoryUpdate&updateMask.fieldPaths=minAppVersion&updateMask.fieldPaths=updatedAt"
        return patchDocument(idToken, "$ANNOUNCEMENT_URL?$mask", fields)
    }

    fun fetchAnnouncement(idToken: String): Result<Announcement> {
        val conn = (URL(ANNOUNCEMENT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            TrustedClock.recordFromConnection(conn)
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code == 404) Result.success(Announcement())
            else if (code !in 200..299) Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            else {
                val f = JSONObject(body).optJSONObject("fields") ?: JSONObject()
                Result.success(Announcement(
                    f.optJSONObject("message")?.optString("stringValue", "").orEmpty(),
                    f.optJSONObject("active")?.optBoolean("booleanValue", false) ?: false,
                    f.optJSONObject("showAlert")?.optBoolean("booleanValue", false) ?: false,
                    f.optJSONObject("updatedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L,
                    f.optJSONObject("mandatoryUpdate")?.optBoolean("booleanValue", false) ?: false,
                    f.optJSONObject("minAppVersion")?.optString("stringValue", "").orEmpty()
                ))
            }
        } catch (t: Throwable) { Result.failure(IllegalStateException(readableNetworkFailure(t), t)) } finally { conn.disconnect() }
    }

    fun setSpeedConfig(idToken: String, actingEmail: String, cfg: com.vasant.cab.RemoteSpeedConfig): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can edit speed tuning."
        val safe = cfg.clamped()
        val json = JSONObject()
            .put("uberGapMs", safe.uberGapMs)
            .put("uberHoldMs", safe.uberHoldMs)
            .put("uberMaxTaps", safe.uberMaxTaps)
            .put("uberBackup1Ms", safe.uberBackup1Ms)
            .put("olaGapMs", safe.olaGapMs)
            .put("olaHoldMs", safe.olaHoldMs)
            .put("olaMaxTaps", safe.olaMaxTaps)
            .put("rapidoGapMs", safe.rapidoGapMs)
            .put("rapidoHoldMs", safe.rapidoHoldMs)
            .put("rapidoMaxTaps", safe.rapidoMaxTaps)
            .put("btGapMs", safe.btGapMs)
            .put("btHoldMs", safe.btHoldMs)
            .put("btMaxTaps", safe.btMaxTaps)
            .put("updatedAt", System.currentTimeMillis())
            .toString()
        val fields = JSONObject().put("speedTuningJson", strField(json))
        return patchDocument(idToken, "$ANNOUNCEMENT_URL?updateMask.fieldPaths=speedTuningJson", fields)
    }

    fun fetchSpeedConfig(idToken: String): Result<com.vasant.cab.RemoteSpeedConfig> {
        val conn = (URL(ANNOUNCEMENT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code == 404) Result.success(com.vasant.cab.RemoteSpeedConfig.defaults())
            else if (code !in 200..299) Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            else {
                val f = JSONObject(body).optJSONObject("fields") ?: JSONObject()
                val rawJson = f.optJSONObject("speedTuningJson")?.optString("stringValue", "").orEmpty()
                if (rawJson.isBlank()) {
                    Result.success(com.vasant.cab.RemoteSpeedConfig.defaults())
                } else {
                    val obj = JSONObject(rawJson)
                    Result.success(
                        com.vasant.cab.RemoteSpeedConfig(
                            uberGapMs = obj.optLong("uberGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_GAP_MS),
                            uberHoldMs = obj.optInt("uberHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_HOLD_MS),
                            uberMaxTaps = obj.optInt("uberMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_MAX_TAPS),
                            uberBackup1Ms = obj.optLong("uberBackup1Ms", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_BACKUP1_MS),
                            olaGapMs = obj.optLong("olaGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_GAP_MS),
                            olaHoldMs = obj.optInt("olaHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_HOLD_MS),
                            olaMaxTaps = obj.optInt("olaMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_MAX_TAPS),
                            rapidoGapMs = obj.optLong("rapidoGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_GAP_MS),
                            rapidoHoldMs = obj.optInt("rapidoHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_HOLD_MS),
                            rapidoMaxTaps = obj.optInt("rapidoMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_MAX_TAPS),
                            btGapMs = obj.optLong("btGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_GAP_MS),
                            btHoldMs = obj.optInt("btHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_HOLD_MS),
                            btMaxTaps = obj.optInt("btMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_MAX_TAPS),
                            updatedAt = obj.optLong("updatedAt", 0L)
                        ).clamped()
                    )
                }
            }
        } catch (t: Throwable) { Result.failure(IllegalStateException(readableNetworkFailure(t), t)) } finally { conn.disconnect() }
    }

    /** Upload confirmed ride booking details (app, fare, confirmation time, and optional route info) to Firestore. */
    fun publishConfirmedBooking(
        context: Context,
        localRideId: Long,
        app: String,
        fare: Double,
        bookedAt: Long,
        pickupAddr: String? = null,
        dropAddr: String? = null,
        pickupKm: Double = -1.0,
        tripKm: Double = -1.0,
        speedMs: Long = 0L
    ) {
        val email = AuthSession.email(context)
        if (!AuthSession.isLoggedIn(context) || email.isBlank() || AuthValidator.isSuperAdmin(email) || localRideId <= 0L) return
        val appCtx = context.applicationContext
        val syncPrefs = appCtx.getSharedPreferences("rf_synced_bookings", Context.MODE_PRIVATE)
        val stable = "$email|${AuthSession.deviceId(appCtx)}|$localRideId"
        val id = MessageDigest.getInstance("SHA-256").digest(stable.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val safePickup = pickupAddr?.trim()?.take(160).orEmpty()
        val safeDrop = dropAddr?.trim()?.take(160).orEmpty()
        val safeSpeedMs = speedMs.coerceIn(0L, 600_000L)
        val routeSig = "$safePickup|$safeDrop|$pickupKm|$tripKm|$safeSpeedMs"
        val alreadySynced = syncPrefs.getBoolean(id, false)
        val syncedRouteKey = "route_$id"
        val hadRouteSynced = syncPrefs.getString(syncedRouteKey, "") == routeSig
        val hasNewRoute = safePickup.isNotEmpty() || safeDrop.isNotEmpty() || pickupKm >= 0.0 || tripKm >= 0.0 || safeSpeedMs > 0L
        if (alreadySynced && (!hasNewRoute || hadRouteSynced)) return
        freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            bookingIo.execute {
                val safeApp = AdminAnalytics.canonicalApp(app).ifBlank { app }.trim().take(32)
                val safeBookedAt = if (bookedAt > 0L) bookedAt else TrustedClock.nowMs(appCtx)
                val lastKey = "last_booking_$safeApp"
                val prev = syncPrefs.getString(lastKey, null)?.split('|')
                val prevFare = prev?.getOrNull(0)?.toIntOrNull()
                val prevAt = prev?.getOrNull(1)?.toLongOrNull() ?: 0L
                if (!alreadySynced && prevFare == fare.toInt() && prevAt > 0L && kotlin.math.abs(safeBookedAt - prevAt) < 360_000L) {
                    syncPrefs.edit().putBoolean(id, true).apply()
                    return@execute
                }
                val fields = JSONObject()
                    .put("bookingId", strField(id))
                    .put("driverEmail", strField(AuthValidator.normalizeEmail(email)))
                    .put("app", strField(safeApp))
                    .put("fare", JSONObject().put("doubleValue", fare))
                    .put("bookedAt", JSONObject().put("integerValue", safeBookedAt.toString()))
                if (safePickup.isNotEmpty()) fields.put("pickupAddr", strField(safePickup))
                if (safeDrop.isNotEmpty()) fields.put("dropAddr", strField(safeDrop))
                if (pickupKm.isFinite() && pickupKm >= 0.0 && pickupKm <= 500.0) {
                    fields.put("pickupKm", JSONObject().put("doubleValue", pickupKm))
                }
                if (tripKm.isFinite() && tripKm >= 0.0 && tripKm <= 2000.0) {
                    fields.put("tripKm", JSONObject().put("doubleValue", tripKm))
                }
                if (safeSpeedMs > 0L) {
                    fields.put("speedMs", JSONObject().put("integerValue", safeSpeedMs.toString()))
                }
                var err = patchDocument(token, "$BOOKINGS_URL/$id", fields)
                if (err != null && safeSpeedMs > 0L && err.contains("permission", ignoreCase = true)) {
                    fields.remove("speedMs")
                    err = patchDocument(token, "$BOOKINGS_URL/$id", fields)
                }
                if (err == null) {
                    if (safeSpeedMs > 0L) {
                        val meta = JSONObject()
                            .put("speedMs", safeSpeedMs)
                            .put("updatedAt", System.currentTimeMillis())
                            .toString()
                        rtdbPutJson("$RTDB_ROOT/booking_meta/$id.json", meta)
                    }
                    syncPrefs.edit()
                        .putBoolean(id, true)
                        .putString(syncedRouteKey, routeSig)
                        .putString(lastKey, "${fare.toInt()}|$safeBookedAt")
                        .apply()
                }
            }
        }
    }

    fun syncPendingBookings(context: Context, entries: List<com.vasant.cab.RideEntry>) {
        if (!AuthSession.isLoggedIn(context) || AuthSession.isSuperAdmin(context)) return
        val cutoff7dMs = AdminTime.retentionCutoff7d(TrustedClock.nowMs(context))
        for (entry in entries) {
            if (entry.state == "ACCEPTED" && entry.fare > 0.0 && entry.id > 0L &&
                entry.ts >= cutoff7dMs &&
                entry.reason != "Synced from Firebase"
            ) {
                publishConfirmedBooking(
                    context,
                    entry.id,
                    entry.app,
                    entry.fare,
                    entry.ts,
                    entry.pickupAddr,
                    entry.dropAddr,
                    entry.pickupKm,
                    entry.tripKm,
                    entry.speedMs
                )
            }
        }
    }

    private fun parseBookingSummary(doc: JSONObject): BookingSummary? {
        val f = doc.optJSONObject("fields") ?: JSONObject()
        fun string(name: String) = f.optJSONObject(name)?.optString("stringValue", "").orEmpty()
        fun number(name: String, fallback: Double = -1.0): Double {
            val obj = f.optJSONObject(name) ?: return fallback
            return obj.optString("doubleValue").toDoubleOrNull()
                ?: obj.optString("integerValue").toDoubleOrNull()
                ?: fallback
        }
        val bookedAt = f.optJSONObject("bookedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L
        val fare = number("fare", 0.0)
        if (bookedAt <= 0L || fare < 0.0) return null
        return BookingSummary(
            id = doc.optString("name").substringAfterLast('/'),
            driverEmail = string("driverEmail"),
            app = string("app"),
            fare = fare,
            bookedAt = bookedAt,
            pickupAddr = string("pickupAddr"),
            dropAddr = string("dropAddr"),
            pickupKm = number("pickupKm"),
            tripKm = number("tripKm"),
            speedMs = f.optJSONObject("speedMs")?.optString("integerValue")?.toLongOrNull() ?: 0L
        )
    }

    /** Restores this driver's confirmed bookings from Firestore so revenue survives uninstall/clear-data. */
    fun fetchDriverBookings(context: Context, onComplete: (List<BookingSummary>) -> Unit) {
        val email = AuthValidator.normalizeEmail(AuthSession.email(context))
        if (!AuthSession.isLoggedIn(context) || email.isBlank() || AuthValidator.isSuperAdmin(email)) {
            onComplete(emptyList())
            return
        }
        freshIdToken { token ->
            if (token.isNullOrBlank()) {
                onComplete(emptyList())
                return@freshIdToken
            }
            bookingIo.execute {
                val out = ArrayList<BookingSummary>()
                val queryUrl = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents:runQuery"
                val payload = JSONObject().put(
                    "structuredQuery",
                    JSONObject()
                        .put("from", org.json.JSONArray().put(JSONObject().put("collectionId", "bookings")))
                        .put(
                            "where",
                            JSONObject().put(
                                "fieldFilter",
                                JSONObject()
                                    .put("field", JSONObject().put("fieldPath", "driverEmail"))
                                    .put("op", "EQUAL")
                                    .put("value", strField(email))
                            )
                        )
                ).toString()
                val conn = (URL(queryUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                try {
                    conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
                    if (conn.responseCode in 200..299) {
                        val arr = org.json.JSONArray(readBody(conn.inputStream))
                        for (i in 0 until arr.length()) {
                            val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                            parseBookingSummary(doc)?.let(out::add)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    conn.disconnect()
                }
                onComplete(out)
            }
        }
    }

    /** Fetches global archived totals (unattributed/deleted drivers) stored on config/announcement. */
    fun fetchGlobalArchiveTotals(idToken: String): GlobalArchiveTotals {
        val conn = (URL(ANNOUNCEMENT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) {
                GlobalArchiveTotals()
            } else {
                val f = JSONObject(body).optJSONObject("fields") ?: JSONObject()
                val rides = f.optJSONObject("archivedOrphanRides")?.let { obj ->
                    obj.optString("integerValue").toLongOrNull()
                        ?: obj.optString("doubleValue").toDoubleOrNull()?.toLong()
                } ?: 0L
                val earnings = f.optJSONObject("archivedOrphanEarnings")?.let { obj ->
                    obj.optString("doubleValue").toDoubleOrNull()
                        ?: obj.optString("integerValue").toDoubleOrNull()
                } ?: 0.0
                GlobalArchiveTotals(
                    unattributedRides = rides.coerceAtLeast(0L),
                    unattributedEarnings = earnings.coerceAtLeast(0.0)
                )
            }
        } catch (_: Throwable) {
            GlobalArchiveTotals()
        } finally {
            conn.disconnect()
        }
    }

    private fun rollOverOrphanArchive(idToken: String, ridesCount: Long, fareSum: Double): String? {
        if (ridesCount <= 0L && fareSum <= 0.0) return null
        val dbRoot = "projects/$PROJECT_ID/databases/(default)/documents"
        val commitUrl = "https://firestore.googleapis.com/v1/$dbRoot:commit"
        val transforms = org.json.JSONArray()
        if (ridesCount > 0L) {
            transforms.put(
                JSONObject()
                    .put("fieldPath", "archivedOrphanRides")
                    .put("increment", JSONObject().put("integerValue", ridesCount.toString()))
            )
        }
        if (fareSum > 0.0) {
            transforms.put(
                JSONObject()
                    .put("fieldPath", "archivedOrphanEarnings")
                    .put("increment", JSONObject().put("doubleValue", fareSum))
            )
        }
        val writes = org.json.JSONArray().put(
            JSONObject().put(
                "transform",
                JSONObject()
                    .put("document", "$dbRoot/config/announcement")
                    .put("fieldTransforms", transforms)
            )
        )
        val payload = JSONObject().put("writes", writes).toString()
        val conn = (URL(commitUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code in 200..299) null else parseFirestoreError(code, body)
        } catch (t: Throwable) {
            readableNetworkFailure(t)
        } finally {
            conn.disconnect()
        }
    }

    /** Fetches all bookings from [sinceMs] onward with automatic cursor pagination (never truncates at 1000). */
    fun listBookings(idToken: String, actingEmail: String, sinceMs: Long = 0L): Result<List<BookingSummary>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can view bookings."))
        if (sinceMs > 0L) {
            return runBookingsQueryPaginated(idToken, minInclusiveMs = sinceMs, maxExclusiveMs = Long.MAX_VALUE)
                .map { list -> mergeBookingSpeedMeta(list.sortedByDescending { it.bookedAt }) }
        }
        val all = mutableListOf<BookingSummary>()
        var pageToken = ""
        return try {
            for (page in 0 until 25) {
                val urlStr = if (pageToken.isBlank()) {
                    "$BOOKINGS_URL?pageSize=300&orderBy=bookedAt%20desc"
                } else {
                    "$BOOKINGS_URL?pageSize=300&orderBy=bookedAt%20desc&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
                }
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 10_000
                    setRequestProperty("Authorization", "Bearer $idToken")
                }
                val (code, body) = try {
                    val c = conn.responseCode
                    val b = readBody(if (c in 200..299) conn.inputStream else conn.errorStream)
                    c to b
                } finally {
                    conn.disconnect()
                }
                if (code !in 200..299) return Result.failure(IllegalStateException(parseFirestoreError(code, body)))
                val json = JSONObject(body)
                val docs = json.optJSONArray("documents") ?: org.json.JSONArray()
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    parseBookingSummary(doc)?.let(all::add)
                }
                pageToken = json.optString("nextPageToken", "").trim()
                if (pageToken.isBlank()) break
            }
            Result.success(mergeBookingSpeedMeta(all.sortedByDescending { it.bookedAt }))
        } catch (t: Throwable) { Result.failure(IllegalStateException(readableNetworkFailure(t), t)) }
    }

    /** Returns true only for crashes, logic/parser/button errors, misses, and >80ms bottlenecks (never user-filter skips). */
    internal fun isActionableTelemetryReason(rawReason: String): Boolean {
        val reason = rawReason.trim()
        if (reason.isBlank()) return false
        val low = reason.lowercase(Locale.ROOT)
        if (low.startsWith("skipped") ||
            low.contains("below minimum fare") ||
            low.contains("above maximum fare") ||
            low.contains("outside go-to") ||
            low.contains("outside working") ||
            low.contains("daily trip limit") ||
            low.contains("below min ₹/km") ||
            low.contains("long trips only") ||
            low.contains("airport trips only") ||
            low.contains("surge trips only") ||
            low.contains("dry run") ||
            low.contains("manual confirm") ||
            low.contains("filtered out by rule") ||
            low.contains("auto-mode disabled") ||
            low.contains("engine paused") ||
            low.contains("pro plan expired") ||
            (low.startsWith("pickup ") && low.contains("> max")) ||
            (low.startsWith("drop ") && low.contains("> max"))
        ) {
            return false
        }
        return true
    }

    /** Fetches actionable driver telemetry (crashes, logic errors, misses, slow >80ms) and auto-deletes >2-day docs. */
    fun listTelemetryEvents(idToken: String, actingEmail: String): Result<List<TelemetryEvent>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can view telemetry."))
        val events = mutableListOf<TelemetryEvent>()
        val staleDocPaths = ArrayList<String>()
        val nowMs = System.currentTimeMillis()
        val cutoffMs = nowMs - TimeUnit.DAYS.toMillis(2)
        var pageToken = ""
        return try {
            for (page in 0 until 3) {
                val urlStr = if (pageToken.isBlank()) {
                    "$TELEMETRY_URL?pageSize=200"
                } else {
                    "$TELEMETRY_URL?pageSize=200&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
                }
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 10_000
                    setRequestProperty("Authorization", "Bearer $idToken")
                }
                val (code, body) = try {
                    val c = conn.responseCode
                    val b = readBody(if (c in 200..299) conn.inputStream else conn.errorStream)
                    c to b
                } finally {
                    conn.disconnect()
                }
                if (code !in 200..299) return Result.failure(IllegalStateException(parseFirestoreError(code, body)))
                val json = JSONObject(body)
                val docs = json.optJSONArray("documents") ?: org.json.JSONArray()
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    val docName = doc.optString("name", "").trim()
                    val fields = doc.optJSONObject("fields") ?: continue
                    val driverEmail = fields.optJSONObject("driverEmail")?.optString("stringValue", "").orEmpty()
                    val appVersion = fields.optJSONObject("appVersion")?.optString("stringValue", "").orEmpty()
                    val deviceModel = fields.optJSONObject("deviceModel")?.optString("stringValue", "").orEmpty()
                    val androidSdk = fields.optJSONObject("androidSdk")?.optString("integerValue", "0")?.toIntOrNull() ?: 0
                    val updatedAt = fields.optJSONObject("updatedAt")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
                    val rawEvents = fields.optJSONObject("eventsJson")?.optString("stringValue", "[]").orEmpty()
                    val arr = runCatching { JSONArray(rawEvents) }.getOrNull()
                    if (arr == null || arr.length() == 0) {
                        if (docName.isNotBlank() && updatedAt in 1L until cutoffMs) staleDocPaths.add(docName)
                        continue
                    }
                    var docHasRetainedEvent = false
                    for (j in 0 until arr.length()) {
                        val obj = arr.optJSONObject(j) ?: continue
                        val reason = obj.optString("reason", "").trim()
                        val ts = obj.optLong("ts", updatedAt)
                        if (ts in 1L until cutoffMs) continue
                        if (!isActionableTelemetryReason(reason)) continue
                        docHasRetainedEvent = true
                        events.add(
                            TelemetryEvent(
                                ts = ts,
                                app = obj.optString("app", "App").ifBlank { "App" },
                                fare = obj.optInt("fare", 0),
                                reason = reason,
                                queueMs = obj.optLong("qMs", 0L),
                                scanMs = obj.optLong("sMs", 0L),
                                dispatchMs = obj.optLong("dMs", 0L),
                                helperReady = obj.optBoolean("helper", true),
                                driverEmail = driverEmail,
                                appVersion = appVersion,
                                deviceModel = deviceModel,
                                androidSdk = androidSdk
                            )
                        )
                    }
                    val docTooOld = updatedAt in 1L until cutoffMs
                    val onlyNoiseOldDoc = !docHasRetainedEvent && (docTooOld || updatedAt < nowMs - TimeUnit.MINUTES.toMillis(5))
                    if (docName.isNotBlank() && (docTooOld || onlyNoiseOldDoc)) {
                        staleDocPaths.add(docName)
                    }
                }
                pageToken = json.optString("nextPageToken", "").trim()
                if (pageToken.isBlank()) break
            }
            if (staleDocPaths.isNotEmpty()) {
                bookingIo.execute { deleteStaleTelemetryDocs(idToken, staleDocPaths.take(40)) }
            }
            Result.success(events.sortedByDescending { it.ts })
        } catch (t: Throwable) { Result.failure(IllegalStateException(readableNetworkFailure(t), t)) }
    }

    private fun deleteStaleTelemetryDocs(idToken: String, docNames: List<String>) {
        for (docName in docNames) {
            val clean = docName.trimStart('/')
            if (!clean.startsWith("projects/$PROJECT_ID/databases/(default)/documents/telemetry/")) continue
            runCatching {
                val conn = (URL("https://firestore.googleapis.com/v1/$clean").openConnection() as HttpURLConnection).apply {
                    requestMethod = "DELETE"; connectTimeout = 8_000; readTimeout = 8_000
                    setRequestProperty("Authorization", "Bearer $idToken")
                }
                try {
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    /**
     * Fetches unarchived bookings strictly older than [beforeMs] (paginated).
     * When everything older than 7 days has already been archived, the first query returns 0 docs (<=1 read).
     */
    fun listBookingsBefore(idToken: String, actingEmail: String, beforeMs: Long): Result<List<BookingSummary>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can view bookings."))
        return runBookingsQueryPaginated(idToken, minInclusiveMs = 1L, maxExclusiveMs = beforeMs)
            .map { list -> list.sortedByDescending { it.bookedAt } }
    }

    private fun runBookingsQueryPaginated(
        idToken: String,
        minInclusiveMs: Long,
        maxExclusiveMs: Long
    ): Result<List<BookingSummary>> {
        val pageSize = 500
        val out = ArrayList<BookingSummary>()
        val seenIds = HashSet<String>()
        var upperBoundExclusive = maxExclusiveMs
        for (page in 0 until 25) {
            val batchRes = runBookingsQueryRange(
                idToken = idToken,
                minInclusiveMs = minInclusiveMs,
                maxExclusiveMs = upperBoundExclusive,
                ascending = false,
                limit = pageSize
            )
            val batch = batchRes.getOrElse { return Result.failure(it) }
            if (batch.isEmpty()) break
            var addedOnPage = 0
            var minBookedAtOnPage = Long.MAX_VALUE
            for (b in batch) {
                if (b.bookedAt > 0L && b.bookedAt < minBookedAtOnPage) {
                    minBookedAtOnPage = b.bookedAt
                }
                if (seenIds.add(b.id)) {
                    out.add(b)
                    addedOnPage++
                }
            }
            if (batch.size < pageSize || addedOnPage == 0 || minBookedAtOnPage == Long.MAX_VALUE || minBookedAtOnPage <= minInclusiveMs) {
                break
            }
            // Include exact boundary timestamp via seenIds dedup so millisecond ties are never skipped.
            upperBoundExclusive = minBookedAtOnPage + 1L
        }
        return Result.success(out)
    }

    private fun runBookingsQueryRange(
        idToken: String,
        minInclusiveMs: Long,
        maxExclusiveMs: Long,
        ascending: Boolean,
        limit: Int
    ): Result<List<BookingSummary>> {
        val filters = org.json.JSONArray()
        if (minInclusiveMs > 0L) {
            filters.put(
                JSONObject().put(
                    "fieldFilter",
                    JSONObject()
                        .put("field", JSONObject().put("fieldPath", "bookedAt"))
                        .put("op", "GREATER_THAN_OR_EQUAL")
                        .put("value", JSONObject().put("integerValue", minInclusiveMs.toString()))
                )
            )
        }
        if (maxExclusiveMs < Long.MAX_VALUE) {
            filters.put(
                JSONObject().put(
                    "fieldFilter",
                    JSONObject()
                        .put("field", JSONObject().put("fieldPath", "bookedAt"))
                        .put("op", "LESS_THAN")
                        .put("value", JSONObject().put("integerValue", maxExclusiveMs.toString()))
                )
            )
        }
        val whereClause = when {
            filters.length() == 1 -> filters.getJSONObject(0)
            filters.length() >= 2 -> JSONObject().put(
                "compositeFilter",
                JSONObject()
                    .put("op", "AND")
                    .put("filters", filters)
            )
            else -> null
        }
        val queryUrl = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents:runQuery"
        val structured = JSONObject()
            .put("from", org.json.JSONArray().put(JSONObject().put("collectionId", "bookings")))
            .put(
                "orderBy",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("field", JSONObject().put("fieldPath", "bookedAt"))
                        .put("direction", if (ascending) "ASCENDING" else "DESCENDING")
                )
            )
            .put("limit", limit)
        if (whereClause != null) {
            structured.put("where", whereClause)
        }
        val payload = JSONObject().put("structuredQuery", structured).toString()
        val conn = (URL(queryUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15_000; readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) return Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            val arr = org.json.JSONArray(body)
            val out = ArrayList<BookingSummary>(arr.length())
            for (i in 0 until arr.length()) {
                val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                val id = doc.optString("name").substringAfterLast('/')
                if (id.isBlank()) continue
                val parsed = parseBookingSummary(doc)
                if (parsed != null) {
                    out.add(parsed)
                } else {
                    val f = doc.optJSONObject("fields") ?: JSONObject()
                    val bookedAt = f.optJSONObject("bookedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L
                    val fare = f.optJSONObject("fare")?.let {
                        it.optString("doubleValue").toDoubleOrNull() ?: it.optString("integerValue").toDoubleOrNull()
                    } ?: 0.0
                    val email = f.optJSONObject("driverEmail")?.optString("stringValue", "").orEmpty()
                    val appName = f.optJSONObject("app")?.optString("stringValue", "").orEmpty()
                    out.add(BookingSummary(id = id, driverEmail = email, app = appName, fare = fare, bookedAt = bookedAt))
                }
            }
            Result.success(out)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(readableNetworkFailure(t), t))
        } finally {
            conn.disconnect()
        }
    }

    private fun runBookingsQuery(
        idToken: String,
        op: String,
        valueMs: Long,
        ascending: Boolean,
        limit: Int
    ): Result<List<BookingSummary>> {
        val queryUrl = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents:runQuery"
        val structured = JSONObject()
            .put("from", org.json.JSONArray().put(JSONObject().put("collectionId", "bookings")))
            .put(
                "where",
                JSONObject().put(
                    "fieldFilter",
                    JSONObject()
                        .put("field", JSONObject().put("fieldPath", "bookedAt"))
                        .put("op", op)
                        .put("value", JSONObject().put("integerValue", valueMs.toString()))
                )
            )
            .put(
                "orderBy",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("field", JSONObject().put("fieldPath", "bookedAt"))
                        .put("direction", if (ascending) "ASCENDING" else "DESCENDING")
                )
            )
            .put("limit", limit)
        val payload = JSONObject().put("structuredQuery", structured).toString()
        val conn = (URL(queryUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15_000; readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) return Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            val arr = org.json.JSONArray(body)
            val out = ArrayList<BookingSummary>(arr.length())
            for (i in 0 until arr.length()) {
                val doc = arr.optJSONObject(i)?.optJSONObject("document") ?: continue
                val id = doc.optString("name").substringAfterLast('/')
                if (id.isBlank()) continue
                val parsed = parseBookingSummary(doc)
                if (parsed != null) {
                    out.add(parsed)
                } else {
                    val f = doc.optJSONObject("fields") ?: JSONObject()
                    val bookedAt = f.optJSONObject("bookedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L
                    val fare = f.optJSONObject("fare")?.let {
                        it.optString("doubleValue").toDoubleOrNull() ?: it.optString("integerValue").toDoubleOrNull()
                    } ?: 0.0
                    val email = f.optJSONObject("driverEmail")?.optString("stringValue", "").orEmpty()
                    val appName = f.optJSONObject("app")?.optString("stringValue", "").orEmpty()
                    out.add(BookingSummary(id = id, driverEmail = email, app = appName, fare = fare, bookedAt = bookedAt))
                }
            }
            Result.success(out)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(readableNetworkFailure(t), t))
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Rolls up confirmed bookings older than [beforeMs] into per-driver all-time totals on `users/{email}`
     * (`archivedRides`, `archivedEarnings`) and deletes those old booking docs atomically in batches.
     */
    fun archiveAndDeleteOldBookings(
        idToken: String,
        actingEmail: String,
        beforeMs: Long,
        knownUserEmails: Set<String>
    ): ArchiveCleanupResult {
        if (!AuthValidator.isSuperAdmin(actingEmail)) {
            return ArchiveCleanupResult(error = "Only superadmin can archive old bookings.")
        }
        val normalizedKnown = knownUserEmails.map { AuthValidator.normalizeEmail(it) }.filter { it.isNotBlank() }.toHashSet()
        var totalDeleted = 0
        var totalArchivedRides = 0
        var totalArchivedEarnings = 0.0

        // Bounded passes so huge backlogs never spin infinitely; each pass fetches up to 300 old docs.
        for (pass in 0 until 25) {
            val batchRes = runBookingsQuery(idToken, op = "LESS_THAN", valueMs = beforeMs, ascending = true, limit = 300)
            val batch = batchRes.getOrElse { err ->
                return ArchiveCleanupResult(
                    deletedDocs = totalDeleted,
                    archivedRides = totalArchivedRides,
                    archivedEarnings = totalArchivedEarnings,
                    error = err.message ?: "Could not load old bookings."
                )
            }
            if (batch.isEmpty()) break

            // Apply the exact same fare-validity & 6-minute duplicate guard before rolling into All-Time counters.
            val sortedBatch = batch.sortedBy { it.bookedAt }
            val lastSeenByKey = HashMap<String, Long>()
            val countableIds = HashSet<String>()
            for (b in sortedBatch) {
                if (b.fare <= 0.0 || b.fare >= 10_000.0) continue
                val key = "${AuthValidator.normalizeEmail(b.driverEmail)}|${AdminAnalytics.canonicalApp(b.app)}|${b.fare.toInt()}"
                val prevAt = lastSeenByKey[key]
                if (prevAt != null && b.bookedAt > 0L && (b.bookedAt - prevAt) < 360_000L) continue
                if (b.bookedAt > 0L) lastSeenByKey[key] = b.bookedAt
                countableIds.add(b.id)
            }

            // Commit in chunks <= 100 deletes so Firestore's 500-write transaction limit has huge headroom.
            for (chunk in sortedBatch.chunked(100)) {
                val perDriver = LinkedHashMap<String, Pair<Int, Double>>()
                var orphanRides = 0
                var orphanEarnings = 0.0
                for (b in chunk) {
                    if (b.id !in countableIds) continue
                    val email = AuthValidator.normalizeEmail(b.driverEmail)
                    if (email.isBlank() || email !in normalizedKnown) {
                        // Preserve unattributed or deleted-driver bookings inside global All-Time counters.
                        orphanRides += 1
                        orphanEarnings += b.fare
                    } else {
                        val prev = perDriver[email] ?: (0 to 0.0)
                        perDriver[email] = (prev.first + 1) to (prev.second + b.fare)
                    }
                }

                val commitErr = commitArchiveChunk(idToken, chunk, perDriver, orphanRides, orphanEarnings)
                if (commitErr != null) {
                    return ArchiveCleanupResult(
                        deletedDocs = totalDeleted,
                        archivedRides = totalArchivedRides,
                        archivedEarnings = totalArchivedEarnings,
                        error = commitErr
                    )
                }
                totalDeleted += chunk.size
                totalArchivedRides += orphanRides
                totalArchivedEarnings += orphanEarnings
                for ((_, stats) in perDriver) {
                    totalArchivedRides += stats.first
                    totalArchivedEarnings += stats.second
                }
            }
            if (batch.size < 300) break
        }

        return ArchiveCleanupResult(
            deletedDocs = totalDeleted,
            archivedRides = totalArchivedRides,
            archivedEarnings = totalArchivedEarnings
        )
    }

    private fun commitArchiveChunk(
        idToken: String,
        chunk: List<BookingSummary>,
        perDriver: Map<String, Pair<Int, Double>>,
        orphanRides: Int = 0,
        orphanEarnings: Double = 0.0
    ): String? {
        val dbRoot = "projects/$PROJECT_ID/databases/(default)/documents"
        val beginUrl = "https://firestore.googleapis.com/v1/$dbRoot:beginTransaction"
        val commitUrl = "https://firestore.googleapis.com/v1/$dbRoot:commit"

        val beginConn = (URL(beginUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        val txId = try {
            beginConn.outputStream.use { it.write("{}".toByteArray(StandardCharsets.UTF_8)) }
            val c = beginConn.responseCode
            val b = readBody(if (c in 200..299) beginConn.inputStream else beginConn.errorStream)
            if (c !in 200..299) return parseFirestoreError(c, b)
            JSONObject(b).optString("transaction", "")
        } catch (t: Throwable) {
            return readableNetworkFailure(t)
        } finally {
            beginConn.disconnect()
        }
        if (txId.isBlank()) return "Could not start Firestore archive transaction."

        val writes = org.json.JSONArray()
        for ((email, stats) in perDriver) {
            val (ridesCount, fareSum) = stats
            if (ridesCount <= 0 && fareSum <= 0.0) continue
            val docId = AuthValidator.docIdForEmail(email)
            val transforms = org.json.JSONArray()
            if (ridesCount > 0) {
                transforms.put(
                    JSONObject()
                        .put("fieldPath", "archivedRides")
                        .put("increment", JSONObject().put("integerValue", ridesCount.toString()))
                )
            }
            if (fareSum > 0.0) {
                transforms.put(
                    JSONObject()
                        .put("fieldPath", "archivedEarnings")
                        .put("increment", JSONObject().put("doubleValue", fareSum))
                )
            }
            writes.put(
                JSONObject().put(
                    "transform",
                    JSONObject()
                        .put("document", "$dbRoot/users/$docId")
                        .put("fieldTransforms", transforms)
                )
            )
        }
        if (orphanRides > 0 || orphanEarnings > 0.0) {
            val orphanTransforms = org.json.JSONArray()
            if (orphanRides > 0) {
                orphanTransforms.put(
                    JSONObject()
                        .put("fieldPath", "archivedOrphanRides")
                        .put("increment", JSONObject().put("integerValue", orphanRides.toString()))
                )
            }
            if (orphanEarnings > 0.0) {
                orphanTransforms.put(
                    JSONObject()
                        .put("fieldPath", "archivedOrphanEarnings")
                        .put("increment", JSONObject().put("doubleValue", orphanEarnings))
                )
            }
            writes.put(
                JSONObject().put(
                    "transform",
                    JSONObject()
                        .put("document", "$dbRoot/config/announcement")
                        .put("fieldTransforms", orphanTransforms)
                )
            )
        }
        for (b in chunk) {
            writes.put(
                JSONObject()
                    .put("delete", "$dbRoot/bookings/${b.id}")
                    .put("currentDocument", JSONObject().put("exists", true))
            )
        }

        val commitPayload = JSONObject()
            .put("transaction", txId)
            .put("writes", writes)
            .toString()

        val commitConn = (URL(commitUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 20_000; readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            commitConn.outputStream.use { it.write(commitPayload.toByteArray(StandardCharsets.UTF_8)) }
            val c = commitConn.responseCode
            val b = readBody(if (c in 200..299) commitConn.inputStream else commitConn.errorStream)
            if (c in 200..299) null else parseFirestoreError(c, b)
        } catch (t: Throwable) {
            readableNetworkFailure(t)
        } finally {
            commitConn.disconnect()
        }
    }

    fun deleteBooking(idToken: String, actingEmail: String, bookingId: String): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can remove bookings."
        if (!bookingId.matches(Regex("[A-Fa-f0-9]{64}"))) return "Invalid booking record ID."
        val conn = (URL("$BOOKINGS_URL/$bookingId").openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299 || code == 404) null else parseFirestoreError(code, readBody(conn.errorStream))
        } catch (t: Throwable) { readableNetworkFailure(t) }
        finally { conn.disconnect() }
    }

    fun submitRechargeRequest(
        idToken: String,
        emailRaw: String,
        usernameRaw: String,
        mobileRaw: String,
        vehicleNoRaw: String,
        plan: ProPlan,
        utrRaw: String
    ): Result<RechargeRequest> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return Result.failure(IllegalArgumentException("Email is missing."))
        val docId = AuthValidator.docIdForEmail(email)
        val now = System.currentTimeMillis()
        val username = usernameRaw.trim().ifBlank { email.substringBefore('@') }.take(80)
        val mobile = AuthValidator.normalizeMobile10(mobileRaw).ifBlank { mobileRaw.trim() }.take(20)
        val vehicleNo = vehicleNoRaw.trim().uppercase(Locale.ROOT).take(24)
        val utr = utrRaw.trim().take(40)
        val fields = JSONObject()
            .put("email", strField(email))
            .put("username", strField(username))
            .put("mobile", strField(mobile))
            .put("vehicleNo", strField(vehicleNo))
            .put("planDays", JSONObject().put("integerValue", plan.days.toString()))
            .put("planLabel", strField(plan.label.take(40)))
            .put("priceRs", JSONObject().put("integerValue", plan.priceRs.toString()))
            .put("utr", strField(utr))
            .put("status", strField("PENDING"))
            .put("requestedAt", JSONObject().put("integerValue", now.toString()))
            .put("updatedAt", JSONObject().put("integerValue", now.toString()))
        val err = patchDocument(token = idToken, endpoint = "$RECHARGE_REQUESTS_URL/$docId", fields = fields)
        return if (err == null) {
            Result.success(
                RechargeRequest(
                    id = docId,
                    email = email,
                    username = username,
                    mobile = mobile,
                    vehicleNo = vehicleNo,
                    planDays = plan.days,
                    planLabel = plan.label,
                    priceRs = plan.priceRs,
                    utr = utr,
                    status = "PENDING",
                    requestedAt = now,
                    updatedAt = now
                )
            )
        } else {
            Result.failure(IllegalStateException(err))
        }
    }

    fun fetchMyRechargeRequest(idToken: String, emailRaw: String): Result<RechargeRequest?> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return Result.success(null)
        val docId = AuthValidator.docIdForEmail(email)
        val conn = (URL("$RECHARGE_REQUESTS_URL/$docId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            when (code) {
                200 -> Result.success(parseRechargeRequestDoc(JSONObject(body)))
                404 -> Result.success(null)
                else -> Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            }
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(readableNetworkFailure(t), t))
        } finally {
            conn.disconnect()
        }
    }

    fun listPendingRechargeRequests(idToken: String, actingEmail: String): Result<List<RechargeRequest>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can view requests."))
        val conn = (URL("$RECHARGE_REQUESTS_URL?pageSize=200").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) {
                Result.failure(IllegalStateException(parseFirestoreError(code, body)))
            } else {
                val docs = JSONObject(body).optJSONArray("documents") ?: JSONArray()
                val list = (0 until docs.length()).mapNotNull { i ->
                    val doc = docs.optJSONObject(i) ?: return@mapNotNull null
                    runCatching { parseRechargeRequestDoc(doc) }.getOrNull()
                }.filter { it.status.equals("PENDING", ignoreCase = true) }
                    .sortedByDescending { it.requestedAt }
                Result.success(list)
            }
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(readableNetworkFailure(t), t))
        } finally {
            conn.disconnect()
        }
    }

    fun resolveRechargeRequest(idToken: String, actingEmail: String, requestId: String, status: String): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can update requests."
        val safeId = requestId.trim()
        if (safeId.isBlank()) return "Invalid request ID."
        val fields = JSONObject()
            .put("status", strField(status))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        val mask = "updateMask.fieldPaths=status&updateMask.fieldPaths=updatedAt"
        return patchDocument(idToken, "$RECHARGE_REQUESTS_URL/$safeId?$mask", fields)
    }

    private fun parseRechargeRequestDoc(doc: JSONObject): RechargeRequest {
        val f = doc.optJSONObject("fields") ?: JSONObject()
        fun str(key: String) = f.optJSONObject(key)?.optString("stringValue", "").orEmpty()
        fun lng(key: String) = f.optJSONObject(key)?.optString("integerValue")?.toLongOrNull() ?: 0L
        val id = doc.optString("name").substringAfterLast('/')
        return RechargeRequest(
            id = id,
            email = str("email").ifBlank { id },
            username = str("username"),
            mobile = str("mobile"),
            vehicleNo = str("vehicleNo"),
            planDays = lng("planDays").toInt().coerceAtLeast(1),
            planLabel = str("planLabel"),
            priceRs = lng("priceRs").toInt().coerceAtLeast(0),
            utr = str("utr"),
            status = str("status").ifBlank { "PENDING" },
            requestedAt = lng("requestedAt"),
            updatedAt = lng("updatedAt")
        )
    }

    private fun bindFirstDevice(token: String, email: String, deviceId: String): String? {
        val fields = JSONObject().put("deviceId", strField(deviceId))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchFields(token, email, fields)
    }

    private fun patchFields(token: String, email: String, fields: JSONObject): String? {
        val id = AuthValidator.docIdForEmail(email)
        val names = fields.keys().asSequence().joinToString("&") { "updateMask.fieldPaths=${java.net.URLEncoder.encode(it, "UTF-8")}" }
        return patchDocument(token, "$BASE_URL/$id?$names", fields)
    }

    private fun patchDocument(token: String, endpoint: String, fields: JSONObject): String? {
        val payload = JSONObject().put("fields", fields).toString()
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "PATCH"; connectTimeout = 10_000; readTimeout = 10_000; doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) null else parseFirestoreError(code, readBody(conn.errorStream))
        } catch (t: Throwable) { readableNetworkFailure(t) }
        finally { conn.disconnect() }
    }

    private data class FetchResult(val user: RegisteredUser? = null, val error: String? = null)

    private fun fetchUser(idToken: String, email: String): FetchResult {
        val docId = AuthValidator.docIdForEmail(email)
        val conn = (URL("$BASE_URL/$docId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            TrustedClock.recordFromConnection(conn)
            val body = readBody(if (code in 200..299) conn.inputStream else conn.errorStream)
            when (code) {
                200 -> FetchResult(user = parseDoc(body, email))
                404 -> FetchResult(user = null)
                else -> FetchResult(error = parseFirestoreError(code, body))
            }
        } catch (t: Throwable) {
            FetchResult(error = readableNetworkFailure(t))
        } finally {
            conn.disconnect()
        }
    }

    private fun writeUser(idToken: String, user: RegisteredUser, actorEmail: String): String? {
        val docId = AuthValidator.docIdForEmail(user.email)
        val preservedHeartbeatAt = if (AuthValidator.isSuperAdmin(actorEmail) && user.lastSeenAt > 0L) {
            user.lastSeenAt
        } else if (AuthValidator.isSuperAdmin(actorEmail)) {
            0L
        } else {
            System.currentTimeMillis()
        }
        val fields = JSONObject()
            .put("email", strField(AuthValidator.normalizeEmail(user.email)))
            .put("username", strField(user.username.trim()))
            .put("mobile", strField(AuthValidator.normalizeMobile10(user.mobile)))
            .put("vehicleNo", strField(user.vehicleNo.trim().uppercase(Locale.ROOT)))
            .put("deviceId", strField(user.deviceId))
            .put("role", strField(user.role))
            .put("active", JSONObject().put("booleanValue", user.active))
            .put("subscriptionStartAt", JSONObject().put("integerValue", user.subscriptionStartAt.toString()))
            .put("renewalAt", JSONObject().put("integerValue", user.renewalAt.toString()))
            .put("registeredAt", JSONObject().put("integerValue", user.registeredAt.toString()))
            .put("appVersion", strField(user.appVersion.trim()))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actorEmail)))
            .put("updatedAt", JSONObject().put("integerValue", preservedHeartbeatAt.toString()))
        if (AuthValidator.isSuperAdmin(actorEmail)) {
            fields.put("adminUpdatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
            if (user.archivedRides > 0L) {
                fields.put("archivedRides", JSONObject().put("integerValue", user.archivedRides.toString()))
            }
            if (user.archivedEarnings > 0.0) {
                fields.put("archivedEarnings", JSONObject().put("doubleValue", user.archivedEarnings))
            }
        }
        // Self-registration rules allow only the profile fields above. The
        // force-update flag is an admin-only patch and must not be sent as an
        // empty field during registration.
        if (user.forceUpdateVersion.trim().isNotBlank()) {
            fields.put("forceUpdateVersion", strField(user.forceUpdateVersion.trim()))
        }
        if (user.photoUrl.trim().startsWith("http")) {
            fields.put("photoUrl", strField(user.photoUrl.trim().take(400)))
        }
        val payload = JSONObject().put("fields", fields).toString()

        val conn = (URL("$BASE_URL/$docId").openConnection() as HttpURLConnection).apply {
            requestMethod = "PATCH"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $idToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        return try {
            conn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                null
            } else {
                parseFirestoreError(code, readBody(conn.errorStream))
            }
        } catch (t: Throwable) {
            readableNetworkFailure(t)
        } finally {
            conn.disconnect()
        }
    }

    private fun readableNetworkFailure(t: Throwable): String {
        val raw = t.message.orEmpty()
        return if (ConnectivityMonitor.isNetworkThrowable(t) || ConnectivityMonitor.isTechnicalNetworkMessage(raw)) {
            "No internet connection. Please check Mobile Data or Wi-Fi and try again."
        } else {
            "Connection error. Please try again."
        }
    }

    private fun strField(value: String): JSONObject = JSONObject().put("stringValue", value)

    private fun parseDoc(json: String, fallbackEmail: String): RegisteredUser {
        val root = JSONObject(json)
        val f = root.optJSONObject("fields") ?: JSONObject()
        fun str(key: String): String = f.optJSONObject(key)?.optString("stringValue", "").orEmpty()
        val activeObj = f.optJSONObject("active")
        val active = activeObj?.optBoolean("booleanValue", true) ?: true
        fun long(key: String): Long = f.optJSONObject(key)?.let { field ->
            field.optString("integerValue").toLongOrNull() ?: field.optString("doubleValue").toDoubleOrNull()?.toLong()
                ?: field.optString("timestampValue").let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        } ?: 0L
        fun dbl(key: String): Double = f.optJSONObject(key)?.let { field ->
            field.optString("doubleValue").toDoubleOrNull()
                ?: field.optString("integerValue").toDoubleOrNull()
        } ?: 0.0
        val mobile = str("mobile").ifBlank { str("phone") }
        return RegisteredUser(
            email = str("email").ifBlank { fallbackEmail },
            username = str("username").ifBlank { str("name").ifBlank { fallbackEmail.substringBefore('@') } },
            mobile = mobile,
            vehicleNo = str("vehicleNo"),
            deviceId = str("deviceId"),
            role = str("role").ifBlank { "driver" },
            active = active,
            subscriptionStartAt = long("subscriptionStartAt"),
            renewalAt = long("renewalAt"),
            registeredAt = long("registeredAt").takeIf { it > 0L } ?: long("updatedAt"),
            lastSeenAt = long("updatedAt"),
            appVersion = str("appVersion"),
            forceUpdateVersion = str("forceUpdateVersion"),
            photoUrl = str("photoUrl"),
            archivedRides = long("archivedRides"),
            archivedEarnings = dbl("archivedEarnings")
        )
    }

    private fun parseFirestoreError(code: Int, body: String): String {
        val msg = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        return when {
            code == 403 -> "Firebase Firestore permission denied (check Firestore Rules)."
            msg.isNotBlank() -> "Firebase ($code): $msg"
            else -> "Firebase request failed ($code)"
        }
    }

    private val telemetryFlushLock = Any()
    @Volatile private var pendingTelemetryFlush = false

    /**
     * Records MISSED / failed / error events per day and syncs continuously in quota-safe
     * intervals (within 0–10s) without overwriting earlier same-day events in Firestore.
     */
    fun recordDiagnosticEvent(
        context: Context,
        app: String,
        fare: Double,
        reason: String,
        queueMs: Long = 0L,
        scanMs: Long = 0L,
        dispatchMs: Long = 0L,
        helperReady: Boolean = false
    ) {
        // Missed/slow/vanished diagnostics stay on the driver's device. Only a
        // confirmed booking diagnostic is allowed to leave the device.
        if (!reason.trimStart().startsWith("Accepted:", ignoreCase = true)) return
        if (!isActionableTelemetryReason(reason)) return
        val email = AuthSession.email(context)
        if (!AuthSession.isLoggedIn(context) || email.isBlank()) {
            android.util.Log.w("ServiceCore", "Telemetry skipped: not logged in")
            return
        }
        val appCtx = context.applicationContext
        bookingIo.execute {
            runCatching {
                val now = System.currentTimeMillis()
                val cutoffMs = now - TimeUnit.DAYS.toMillis(2)
                val dayKey = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                    .format(java.util.Date(now))
                val prefs = appCtx.getSharedPreferences("rf_diag_telemetry", Context.MODE_PRIVATE)
                val trimmed: JSONArray
                val lastUploadAt: Long
                val isCrash = reason.startsWith("CRASH:", ignoreCase = true)
                val isHighPriority = isCrash || !reason.startsWith("Accepted", ignoreCase = true)
                val throttleMs = when {
                    isCrash -> 0L
                    isHighPriority -> 10_000L
                    else -> 30_000L
                }

                synchronized(telemetryFlushLock) {
                    val savedDay = prefs.getString("events_day", "").orEmpty()
                    val existing = if (savedDay == dayKey) {
                        runCatching { JSONArray(prefs.getString("events", "[]")) }.getOrDefault(JSONArray())
                    } else {
                        JSONArray()
                    }
                    val item = JSONObject()
                        .put("ts", now)
                        .put("app", AdminAnalytics.canonicalApp(app).ifBlank { app }.take(24))
                        .put("fare", fare.toInt())
                        .put("reason", reason.take(520))
                        .put("qMs", queueMs)
                        .put("sMs", scanMs)
                        .put("dMs", dispatchMs)
                        .put("helper", helperReady)
                    existing.put(item)

                    trimmed = trimTelemetryEvents(existing, cutoffMs)

                    lastUploadAt = prefs.getLong("last_upload_at", 0L)
                    prefs.edit()
                        .putString("events_day", dayKey)
                        .putString("events", trimmed.toString())
                        .putBoolean("dirty", true)
                        .apply()
                    android.util.Log.i("ServiceCore", "Telemetry queued: ${item.optString("app")} ₹${item.optInt("fare")} ${item.optString("reason")} (dayCount=${trimmed.length()})")
                }

                val elapsed = now - lastUploadAt
                if (elapsed < throttleMs) {
                    if (!pendingTelemetryFlush) {
                        pendingTelemetryFlush = true
                        val waitMs = (throttleMs - elapsed).coerceIn(1_000L, throttleMs)
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            pendingTelemetryFlush = false
                            flushDiagnosticTelemetry(appCtx, email)
                        }, waitMs)
                    }
                    return@runCatching
                }

                flushDiagnosticTelemetry(appCtx, email)
            }
        }
    }

    internal fun trimTelemetryEvents(
        existing: JSONArray,
        cutoffMs: Long,
        maxEvents: Int = 60,
        maxChars: Int = 23_500
    ): JSONArray {
        val nowFallback = System.currentTimeMillis()
        val kept = ArrayList<JSONObject>(maxEvents + 4)
        for (i in 0 until existing.length()) {
            val obj = existing.optJSONObject(i) ?: continue
            val ts = obj.optLong("ts", nowFallback)
            val reason = obj.optString("reason", "")
            if (ts >= cutoffMs && isActionableTelemetryReason(reason)) {
                kept.add(obj)
            }
        }
        val keptIndices = retainTelemetryIndices(
            kept.map { it.optString("reason", "") },
            maxEvents
        )
        val filtered = ArrayList<JSONObject>(keptIndices.size)
        for (idx in keptIndices) filtered.add(kept[idx])
        while (filtered.size > 1 && JSONArray(filtered).toString().length > maxChars) {
            val routineIdx = filtered.indexOfFirst {
                it.optString("reason", "").startsWith("Accepted", ignoreCase = true)
            }
            filtered.removeAt(if (routineIdx >= 0) routineIdx else 0)
        }
        return JSONArray().apply {
            for (obj in filtered) put(obj)
        }
    }

    /** Returns indices to retain up to [maxEvents], evicting oldest routine Accepted rows before Missed/Errors. */
    internal fun retainTelemetryIndices(reasons: List<String>, maxEvents: Int = 60): List<Int> {
        val indices = reasons.indices.toMutableList()
        while (indices.size > maxEvents) {
            val routinePos = indices.indexOfFirst {
                reasons[it].startsWith("Accepted", ignoreCase = true)
            }
            indices.removeAt(if (routinePos >= 0) routinePos else 0)
        }
        return indices
    }

    private fun flushDiagnosticTelemetry(appCtx: Context, rawEmail: String) {
        freshIdToken { token ->
            if (token.isNullOrBlank()) {
                android.util.Log.w("ServiceCore", "Telemetry skipped upload: no auth token")
                return@freshIdToken
            }
            bookingIo.execute {
                runCatching {
                    val prefs = appCtx.getSharedPreferences("rf_diag_telemetry", Context.MODE_PRIVATE)
                    val snapshotJson: String
                    val dayKey: String
                    val count: Int
                    val now = System.currentTimeMillis()
                    synchronized(telemetryFlushLock) {
                        if (!prefs.getBoolean("dirty", false)) return@runCatching
                        dayKey = prefs.getString("events_day", "").orEmpty().ifBlank {
                            java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date(now))
                        }
                        snapshotJson = prefs.getString("events", "[]").orEmpty()
                        count = runCatching { JSONArray(snapshotJson).length() }.getOrDefault(0)
                        if (count <= 0) {
                            prefs.edit().putBoolean("dirty", false).apply()
                            return@runCatching
                        }
                    }

                    val normEmail = AuthValidator.normalizeEmail(rawEmail)
                    val docHash = MessageDigest.getInstance("SHA-256")
                        .digest("$normEmail|$dayKey".toByteArray(StandardCharsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }.take(24)
                    val appVer = runCatching {
                        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName.orEmpty()
                    }.getOrDefault("")
                    val fields = JSONObject()
                        .put("driverEmail", strField(normEmail))
                        .put("appVersion", strField(appVer.take(32)))
                        .put("deviceModel", strField("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".take(64)))
                        .put("androidSdk", JSONObject().put("integerValue", android.os.Build.VERSION.SDK_INT.toString()))
                        .put("updatedAt", JSONObject().put("integerValue", now.toString()))
                        .put("eventsJson", strField(snapshotJson.take(24_000)))
                    val err = patchDocument(token, "$TELEMETRY_URL/${docHash}_$dayKey", fields)
                    if (err == null) {
                        synchronized(telemetryFlushLock) {
                            val latestJson = prefs.getString("events", "[]").orEmpty()
                            prefs.edit()
                                .putLong("last_upload_at", now)
                                .putBoolean("dirty", latestJson != snapshotJson)
                                .apply()
                        }
                        android.util.Log.i("ServiceCore", "Telemetry uploaded $count events to Firebase")
                    } else {
                        android.util.Log.w("ServiceCore", "Telemetry upload failed: $err")
                    }
                }
            }
        }
    }

    private fun readBody(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
    }

    private fun rtdbGetObject(urlStr: String): JSONObject? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6_000
            readTimeout = 6_000
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val raw = readBody(conn.inputStream).trim()
            if (raw.isEmpty() || raw == "null") null else JSONObject(raw)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun rtdbPutJson(urlStr: String, body: String): Boolean = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 6_000
            readTimeout = 6_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun fetchDriverPhotosMap(): Map<String, String> {
        val obj = rtdbGetObject("$RTDB_ROOT/driver_photos.json") ?: return emptyMap()
        val out = HashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = obj.optJSONObject(k) ?: continue
            val email = AuthValidator.normalizeEmail(item.optString("email"))
            val url = item.optString("photoUrl").trim()
            if (email.isNotBlank() && url.startsWith("http")) {
                out[email] = url
            }
        }
        return out
    }

    fun collectDriverHealth(context: Context): DriverHealthStatus {
        val ctx = context.applicationContext
        val rtPaired = runCatching { Helper.paired() }.getOrDefault(false)
        val rtActive = runCatching { HelperTap.available() }.getOrDefault(false)
        val rtStatus = runCatching { Helper.statusSummary() }.getOrDefault("")
        val accessibilityOn = AccessibilityAlertManager.isAccessibilityEnabled(ctx)
        val devOptionsOn = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val overlayOk = android.os.Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
        val notifAccessOk = AccessibilityAlertManager.isNotificationAccessEnabled(ctx)
        val batteryOk = AccessibilityAlertManager.isBatteryExemptSatisfied(ctx)
        val advice = runCatching { Helper.oemSecurityAdvice(ctx) }.getOrNull()
        val oemBlocked = advice?.blocked == true
        val oemSetting = if (oemBlocked) advice?.settingName.orEmpty() else ""
        val model = listOf(android.os.Build.MANUFACTURER.orEmpty(), android.os.Build.MODEL.orEmpty())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        return DriverHealthStatus(
            engineEnabled = TurboRuntime.enabled,
            rtActive = rtActive,
            rtPaired = rtPaired,
            rtStatus = rtStatus,
            accessibilityOn = accessibilityOn,
            devOptionsOn = devOptionsOn,
            overlayOk = overlayOk,
            notifAccessOk = notifAccessOk,
            batteryOk = batteryOk,
            oemSecurityBlocked = oemBlocked,
            oemSettingName = oemSetting,
            deviceModel = model,
            updatedAt = System.currentTimeMillis()
        )
    }

    /** Syncs compact driver device/settings health status to RTDB when state changes or every 15 min. */
    fun syncDriverHealthIfDue(context: Context, emailRaw: String, force: Boolean = false): Boolean {
        val normEmail = AuthValidator.normalizeEmail(emailRaw)
        if (normEmail.isBlank() || AuthValidator.isSuperAdmin(normEmail)) return false
        val status = collectDriverHealth(context)
        val fp = status.fingerprint()
        val sp = context.applicationContext.getSharedPreferences("tf_health_sync", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val prevFp = sp.getString("fp_$normEmail", "").orEmpty()
        val prevAt = sp.getLong("at_$normEmail", 0L)
        if (!force && fp == prevFp && now - prevAt < TimeUnit.MINUTES.toMillis(15)) {
            return false
        }
        val payload = status.toJson().put("email", normEmail).toString()
        val ok = rtdbPutJson("$RTDB_ROOT/driver_health/${ReferralRepo.rtdbKey(normEmail)}.json", payload)
        if (ok) {
            sp.edit().putString("fp_$normEmail", fp).putLong("at_$normEmail", now).apply()
        }
        return ok
    }

    private fun fetchDriverHealthMap(): Map<String, DriverHealthStatus> {
        val obj = rtdbGetObject("$RTDB_ROOT/driver_health.json") ?: return emptyMap()
        val out = HashMap<String, DriverHealthStatus>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = obj.optJSONObject(k) ?: continue
            val email = AuthValidator.normalizeEmail(item.optString("email"))
            val parsed = DriverHealthStatus.fromJson(item)
            if (email.isNotBlank() && parsed != null) {
                out[email] = parsed
            }
        }
        return out
    }

    private fun mergeBookingSpeedMeta(list: List<BookingSummary>): List<BookingSummary> {
        if (list.isEmpty() || list.all { it.speedMs > 0L }) return list
        val metaObj = rtdbGetObject("$RTDB_ROOT/booking_meta.json") ?: return list
        return list.map { b ->
            if (b.speedMs > 0L) b
            else {
                val ms = metaObj.optJSONObject(b.id)?.optLong("speedMs", 0L) ?: 0L
                if (ms > 0L) b.copy(speedMs = ms) else b
            }
        }
    }
}
