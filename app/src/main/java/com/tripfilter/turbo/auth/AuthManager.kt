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
    val appVersion: String = "",
    val forceUpdateVersion: String = "",
    val photoUrl: String = ""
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
    const val ADMIN_CONTACT = "8622006644"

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

    fun checkDeviceBinding(storedDeviceId: String?, currentDeviceId: String): Boolean {
        val stored = storedDeviceId.orEmpty().trim()
        return stored.isEmpty() || stored == currentDeviceId
    }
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
        prefs(context).edit()
            .putBoolean("logged_in", true)
            .putString("email", AuthValidator.normalizeEmail(user.email))
            .putString("username", user.username.ifBlank { user.email.substringBefore('@') })
            .putString("mobile", AuthValidator.normalizeMobile10(user.mobile))
            .putString("vehicle_no", user.vehicleNo)
            .putString("role", user.role)
            .putLong("pro_start_at", user.subscriptionStartAt)
            .putLong("pro_renewal_at", user.renewalAt)
            .putString("device_id", dev)
            .putLong("login_at", System.currentTimeMillis())
            .apply()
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

    fun renewalAt(context: Context): Long = prefs(context).getLong("pro_renewal_at", 0L)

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
    private val bookingIo = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "RideHelper-booking-sync").apply { isDaemon = true } }

    data class Announcement(
        val message: String = "",
        val active: Boolean = false,
        val showAlert: Boolean = false,
        val updatedAt: Long = 0L,
        val mandatoryUpdate: Boolean = false,
        val minAppVersion: String = ""
    )
    data class BookingSummary(val id: String, val driverEmail: String, val app: String, val fare: Double, val bookedAt: Long)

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

        if (!AuthValidator.checkDeviceBinding(existing.deviceId, currentDeviceId)) {
            return LoginOutcome.DeviceLocked(email)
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
            registeredAt = existingRes.user?.registeredAt?.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
        val writeErr = writeUser(idToken, user, actingEmail)
        return if (writeErr == null) Result.success(user) else Result.failure(IllegalStateException(writeErr))
    }

    fun deleteUser(idToken: String, actingEmail: String, targetEmail: String): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can delete users."
        if (AuthValidator.normalizeEmail(targetEmail) == AuthValidator.SUPERADMIN_EMAIL) return "Superadmin account cannot be deleted here."
        val id = AuthValidator.docIdForEmail(targetEmail)
        val conn = (URL("$BASE_URL/$id").openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"; connectTimeout = 10_000; readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299 || code == 404) null else parseFirestoreError(code, readBody(conn.errorStream))
        } catch (t: Throwable) { "Network error: ${t.message ?: t.javaClass.simpleName}" }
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
                val docs = JSONObject(body).optJSONArray("documents") ?: org.json.JSONArray()
                Result.success((0 until docs.length()).mapNotNull { i ->
                    val doc = docs.optJSONObject(i) ?: return@mapNotNull null
                    val email = doc.optString("name").substringAfterLast('/').replace("_", ".")
                    runCatching { parseDoc(doc.toString(), email) }.getOrNull()
                }.sortedBy { it.email })
            }
        } catch (t: Throwable) { Result.failure(t) } finally { conn.disconnect() }
    }

    fun setSubscription(idToken: String, actingEmail: String, targetEmail: String, startAt: Long, renewalAt: Long): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can change Pro membership."
        if (startAt <= 0 || renewalAt <= startAt) return "Choose a valid Pro start and renewal date."
        return patchFields(idToken, targetEmail, JSONObject()
            .put("subscriptionStartAt", JSONObject().put("integerValue", startAt.toString()))
            .put("renewalAt", JSONObject().put("integerValue", renewalAt.toString()))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actingEmail)))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString())))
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
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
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

    fun setUserActive(idToken: String, actingEmail: String, targetEmail: String, active: Boolean): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can block users."
        val fields = JSONObject().put("active", JSONObject().put("booleanValue", active))
            .put("updatedBy", strField(AuthValidator.normalizeEmail(actingEmail)))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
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
            .put("minAppVersion", strField(if (active && mandatoryUpdate) minAppVersion.trim().take(32) else ""))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchDocument(idToken, ANNOUNCEMENT_URL, fields)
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
        } catch (t: Throwable) { Result.failure(t) } finally { conn.disconnect() }
    }

    fun setSpeedConfig(idToken: String, actingEmail: String, cfg: com.vasant.cab.RemoteSpeedConfig): String? {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return "Only superadmin can edit speed tuning."
        val safe = cfg.clamped()
        val fields = JSONObject()
            .put("uberGapMs", JSONObject().put("integerValue", safe.uberGapMs.toString()))
            .put("uberHoldMs", JSONObject().put("integerValue", safe.uberHoldMs.toString()))
            .put("uberMaxTaps", JSONObject().put("integerValue", safe.uberMaxTaps.toString()))
            .put("uberBackup1Ms", JSONObject().put("integerValue", safe.uberBackup1Ms.toString()))
            .put("olaGapMs", JSONObject().put("integerValue", safe.olaGapMs.toString()))
            .put("olaHoldMs", JSONObject().put("integerValue", safe.olaHoldMs.toString()))
            .put("olaMaxTaps", JSONObject().put("integerValue", safe.olaMaxTaps.toString()))
            .put("rapidoGapMs", JSONObject().put("integerValue", safe.rapidoGapMs.toString()))
            .put("rapidoHoldMs", JSONObject().put("integerValue", safe.rapidoHoldMs.toString()))
            .put("rapidoMaxTaps", JSONObject().put("integerValue", safe.rapidoMaxTaps.toString()))
            .put("btGapMs", JSONObject().put("integerValue", safe.btGapMs.toString()))
            .put("btHoldMs", JSONObject().put("integerValue", safe.btHoldMs.toString()))
            .put("btMaxTaps", JSONObject().put("integerValue", safe.btMaxTaps.toString()))
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        return patchDocument(idToken, SPEED_CONFIG_URL, fields)
    }

    fun fetchSpeedConfig(idToken: String): Result<com.vasant.cab.RemoteSpeedConfig> {
        val conn = (URL(SPEED_CONFIG_URL).openConnection() as HttpURLConnection).apply {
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
                fun intVal(k: String, d: Int) = f.optJSONObject(k)?.optString("integerValue")?.toIntOrNull() ?: d
                fun longVal(k: String, d: Long) = f.optJSONObject(k)?.optString("integerValue")?.toLongOrNull() ?: d
                Result.success(
                    com.vasant.cab.RemoteSpeedConfig(
                        uberGapMs = longVal("uberGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_GAP_MS),
                        uberHoldMs = intVal("uberHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_HOLD_MS),
                        uberMaxTaps = intVal("uberMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_MAX_TAPS),
                        uberBackup1Ms = longVal("uberBackup1Ms", com.vasant.cab.RemoteSpeedConfig.DEFAULT_UBER_BACKUP1_MS),
                        olaGapMs = longVal("olaGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_GAP_MS),
                        olaHoldMs = intVal("olaHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_HOLD_MS),
                        olaMaxTaps = intVal("olaMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_OLA_MAX_TAPS),
                        rapidoGapMs = longVal("rapidoGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_GAP_MS),
                        rapidoHoldMs = intVal("rapidoHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_HOLD_MS),
                        rapidoMaxTaps = intVal("rapidoMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_RAPIDO_MAX_TAPS),
                        btGapMs = longVal("btGapMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_GAP_MS),
                        btHoldMs = intVal("btHoldMs", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_HOLD_MS),
                        btMaxTaps = intVal("btMaxTaps", com.vasant.cab.RemoteSpeedConfig.DEFAULT_BT_MAX_TAPS),
                        updatedAt = longVal("updatedAt", 0L)
                    ).clamped()
                )
            }
        } catch (t: Throwable) { Result.failure(t) } finally { conn.disconnect() }
    }

    /** Upload only app, fare, and confirmation time. Trip addresses are deliberately excluded. */
    fun publishConfirmedBooking(context: Context, localRideId: Long, app: String, fare: Double, bookedAt: Long) {
        val email = AuthSession.email(context)
        if (!AuthSession.isLoggedIn(context) || email.isBlank() || AuthValidator.isSuperAdmin(email) || localRideId <= 0L) return
        val appCtx = context.applicationContext
        val syncPrefs = appCtx.getSharedPreferences("rf_synced_bookings", Context.MODE_PRIVATE)
        val stable = "$email|${AuthSession.deviceId(appCtx)}|$localRideId"
        val id = MessageDigest.getInstance("SHA-256").digest(stable.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (syncPrefs.getBoolean(id, false)) return
        freshIdToken { token ->
            if (token.isNullOrBlank()) return@freshIdToken
            bookingIo.execute {
                val safeApp = AdminAnalytics.canonicalApp(app).ifBlank { app }.trim().take(32)
                val safeBookedAt = if (bookedAt > 0L) bookedAt else TrustedClock.nowMs(appCtx)
                val lastKey = "last_booking_$safeApp"
                val prev = syncPrefs.getString(lastKey, null)?.split('|')
                val prevFare = prev?.getOrNull(0)?.toIntOrNull()
                val prevAt = prev?.getOrNull(1)?.toLongOrNull() ?: 0L
                if (prevFare == fare.toInt() && prevAt > 0L && kotlin.math.abs(safeBookedAt - prevAt) < 360_000L) {
                    syncPrefs.edit().putBoolean(id, true).apply()
                    return@execute
                }
                val fields = JSONObject()
                    .put("bookingId", strField(id))
                    .put("driverEmail", strField(AuthValidator.normalizeEmail(email)))
                    .put("app", strField(safeApp))
                    .put("fare", JSONObject().put("doubleValue", fare))
                    .put("bookedAt", JSONObject().put("integerValue", safeBookedAt.toString()))
                val err = patchDocument(token, "$BOOKINGS_URL/$id", fields)
                if (err == null) {
                    syncPrefs.edit()
                        .putBoolean(id, true)
                        .putString(lastKey, "${fare.toInt()}|$safeBookedAt")
                        .apply()
                }
            }
        }
    }

    fun syncPendingBookings(context: Context, entries: List<com.vasant.cab.RideEntry>) {
        if (!AuthSession.isLoggedIn(context) || AuthSession.isSuperAdmin(context)) return
        for (entry in entries) {
            if (entry.state == "ACCEPTED" && entry.fare > 0.0 && entry.id > 0L &&
                entry.reason != "Synced from Firebase"
            ) {
                publishConfirmedBooking(context, entry.id, entry.app, entry.fare, entry.ts)
            }
        }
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
                            val f = doc.optJSONObject("fields") ?: JSONObject()
                            fun string(name: String) = f.optJSONObject(name)?.optString("stringValue", "").orEmpty()
                            val bookedAt = f.optJSONObject("bookedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L
                            val fareField = f.optJSONObject("fare") ?: JSONObject()
                            val fare = fareField.optString("doubleValue").toDoubleOrNull()
                                ?: fareField.optString("integerValue").toDoubleOrNull() ?: 0.0
                            val id = doc.optString("name").substringAfterLast('/')
                            if (bookedAt > 0L && fare >= 0.0) {
                                out.add(BookingSummary(id, string("driverEmail"), string("app"), fare, bookedAt))
                            }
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

    fun listBookings(idToken: String, actingEmail: String): Result<List<BookingSummary>> {
        if (!AuthValidator.isSuperAdmin(actingEmail)) return Result.failure(IllegalAccessException("Only superadmin can view bookings."))
        val all = mutableListOf<BookingSummary>()
        var pageToken = ""
        return try {
            for (page in 0 until 5) {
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
                    val f = doc.optJSONObject("fields") ?: JSONObject()
                    fun string(name: String) = f.optJSONObject(name)?.optString("stringValue", "").orEmpty()
                    val bookedAt = f.optJSONObject("bookedAt")?.optString("integerValue")?.toLongOrNull() ?: 0L
                    val fareField = f.optJSONObject("fare") ?: JSONObject()
                    val fare = fareField.optString("doubleValue").toDoubleOrNull() ?: fareField.optString("integerValue").toDoubleOrNull() ?: 0.0
                    all.add(BookingSummary(doc.optString("name").substringAfterLast('/'), string("driverEmail"), string("app"), fare, bookedAt))
                }
                pageToken = json.optString("nextPageToken", "").trim()
                if (pageToken.isBlank()) break
            }
            Result.success(all.sortedByDescending { it.bookedAt })
        } catch (t: Throwable) { Result.failure(t) }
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
        } catch (t: Throwable) { "Network error: ${t.message ?: t.javaClass.simpleName}" }
        finally { conn.disconnect() }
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
        } catch (t: Throwable) { "Network error: ${t.message ?: t.javaClass.simpleName}" }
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
            FetchResult(error = "Network error: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    private fun writeUser(idToken: String, user: RegisteredUser, actorEmail: String): String? {
        val docId = AuthValidator.docIdForEmail(user.email)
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
            .put("updatedAt", JSONObject().put("integerValue", System.currentTimeMillis().toString()))
        // Self-registration rules allow only the profile fields above. The
        // force-update flag is an admin-only patch and must not be sent as an
        // empty field during registration.
        if (user.forceUpdateVersion.trim().isNotBlank()) {
            fields.put("forceUpdateVersion", strField(user.forceUpdateVersion.trim()))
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
            "Network error: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            conn.disconnect()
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
            appVersion = str("appVersion"),
            forceUpdateVersion = str("forceUpdateVersion"),
            photoUrl = str("photoUrl")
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

    /**
     * Records only MISSED / failed / error events locally and uploads in quota-safe batches
     * (at most once every 30 min or every 10 events) on a background thread.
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
        val email = AuthSession.email(context)
        if (!AuthSession.isLoggedIn(context) || email.isBlank()) return
        val appCtx = context.applicationContext
        bookingIo.execute {
            runCatching {
                val prefs = appCtx.getSharedPreferences("rf_diag_telemetry", Context.MODE_PRIVATE)
                val existing = runCatching { JSONArray(prefs.getString("events", "[]")) }.getOrDefault(JSONArray())
                val item = JSONObject()
                    .put("ts", System.currentTimeMillis())
                    .put("app", AdminAnalytics.canonicalApp(app).ifBlank { app }.take(24))
                    .put("fare", fare.toInt())
                    .put("reason", reason.take(260))
                    .put("qMs", queueMs)
                    .put("sMs", scanMs)
                    .put("dMs", dispatchMs)
                    .put("helper", helperReady)
                existing.put(item)
                val trimmed = JSONArray()
                val startIdx = (existing.length() - 25).coerceAtLeast(0)
                for (i in startIdx until existing.length()) trimmed.put(existing.get(i))

                val now = System.currentTimeMillis()
                val lastUploadAt = prefs.getLong("last_upload_at", 0L)
                val shouldFlush = trimmed.length() >= 5 || (now - lastUploadAt >= TimeUnit.MINUTES.toMillis(15))
                prefs.edit().putString("events", trimmed.toString()).apply()
                android.util.Log.i("ServiceCore", "Telemetry queued: ${item.optString("app")} ₹${item.optInt("fare")} ${item.optString("reason")} (buf=${trimmed.length()})")
                if (!shouldFlush) {
                    return@runCatching
                }

                freshIdToken { token ->
                    if (token.isNullOrBlank()) {
                        android.util.Log.w("ServiceCore", "Telemetry skipped upload: no auth token")
                        return@freshIdToken
                    }
                    bookingIo.execute {
                        val normEmail = AuthValidator.normalizeEmail(email)
                        val dayKey = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                            .format(java.util.Date(now))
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
                            .put("eventsJson", strField(trimmed.toString().take(12_000)))
                        val err = patchDocument(token, "$TELEMETRY_URL/${docHash}_$dayKey", fields)
                        if (err == null) {
                            prefs.edit().putString("events", "[]").putLong("last_upload_at", now).apply()
                            android.util.Log.i("ServiceCore", "Telemetry uploaded ${trimmed.length()} events to Firebase")
                        } else {
                            android.util.Log.w("ServiceCore", "Telemetry upload failed: $err")
                        }
                    }
                }
            }
        }
    }

    private fun readBody(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
    }
}
