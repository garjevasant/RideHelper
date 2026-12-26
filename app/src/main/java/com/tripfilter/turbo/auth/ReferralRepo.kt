package com.vasant.cab

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Firebase Realtime Database client for the Refer & Earn system.
 * Uses the project's RTDB endpoint so referral profiles, unique 6-character codes,
 * pending-recharge invite tracking, and celebration events work without changing Firestore Rules.
 */
object ReferralRepo {
    private const val RTDB_BASE = "https://ride-helper-41df9-default-rtdb.asia-southeast1.firebasedatabase.app/referrals"
    private const val CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val CODE_DIGITS = "23456789"
    const val REFEREE_WELCOME_DAYS = 1
    const val NEW_MEMBER_BONUS_HOURS = 4
    const val REFERRAL_BONUS_DAYS = 3
    private val rng = SecureRandom()

    const val EVENT_REF_REGISTERED = "REF_REGISTERED"
    const val EVENT_REF_REWARD_ADDED = "REF_REWARD_ADDED"

    data class CodeOwner(
        val code: String,
        val email: String,
        val username: String
    )

    data class ReferralInvite(
        val key: String,
        val refereeEmail: String,
        val refereeName: String,
        val registeredAt: Long,
        val status: String,
        val rewardedAt: Long = 0L,
        val oldRenewalAt: Long = 0L,
        val newRenewalAt: Long = 0L
    )

    data class ReferralEvent(
        val id: String,
        val type: String,
        val refereeEmail: String,
        val refereeName: String,
        val daysAdded: Int,
        val oldRenewalAt: Long,
        val newRenewalAt: Long,
        val createdAt: Long,
        val seen: Boolean
    )

    data class ReferralProfile(
        val email: String,
        val username: String,
        val code: String,
        val referredByCode: String = "",
        val referredByEmail: String = "",
        val welcomeBonusUntil: Long = 0L,
        val firstActivationRewarded: Boolean = false,
        val invites: List<ReferralInvite> = emptyList()
    )

    data class RewardGrantResult(
        val referrerEmail: String = "",
        val referrerName: String = "",
        val refereeName: String = "",
        val oldRenewalAt: Long = 0L,
        val newRenewalAt: Long = 0L,
        val daysAdded: Int = REFERRAL_BONUS_DAYS,
        val error: String? = null
    )

    fun rtdbKey(emailRaw: String): String =
        AuthValidator.normalizeEmail(emailRaw)
            .replace("@", "_at_")
            .replace(".", "_dot_")
            .replace(Regex("[#$\\[\\]/\\s]"), "_")

    fun normalizeCode(raw: String?): String =
        raw.orEmpty().trim().uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "")

    fun isValidCodeFormat(raw: String?): Boolean = normalizeCode(raw).matches(Regex("[A-Z0-9]{6}"))

    /** Generates a 6-character alphanumeric code guaranteed to mix letters and digits. */
    fun generateCodeCandidate(random: java.util.Random = rng): String {
        val chars = CharArray(6)
        chars[0] = CODE_LETTERS[random.nextInt(CODE_LETTERS.length)]
        chars[1] = CODE_LETTERS[random.nextInt(CODE_LETTERS.length)]
        chars[2] = CODE_LETTERS[random.nextInt(CODE_LETTERS.length)]
        chars[3] = CODE_LETTERS[random.nextInt(CODE_LETTERS.length)]
        chars[4] = CODE_DIGITS[random.nextInt(CODE_DIGITS.length)]
        chars[5] = CODE_DIGITS[random.nextInt(CODE_DIGITS.length)]
        for (i in chars.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return String(chars)
    }

    /**
     * Computes auto welcome trial expiry for newly registered drivers:
     * - With valid referral code: 1 day FREE Pro
     * - Direct new registration (New member bonus): 4 hours FREE Pro
     */
    fun computeWelcomeBonusUntil(registeredAtMs: Long, hasReferral: Boolean): Long {
        if (registeredAtMs <= 0L) return 0L
        return if (hasReferral) {
            registeredAtMs + TimeUnit.DAYS.toMillis(REFEREE_WELCOME_DAYS.toLong())
        } else {
            registeredAtMs + TimeUnit.HOURS.toMillis(NEW_MEMBER_BONUS_HOURS.toLong())
        }
    }

    /** Computes updated subscription window when granting [bonusDays] on top of [oldRenewalAt]. */
    fun computeExtendedPlanWindow(
        nowMs: Long,
        oldStartAt: Long,
        oldRenewalAt: Long,
        bonusDays: Int = REFERRAL_BONUS_DAYS
    ): Pair<Long, Long> {
        val base = if (oldRenewalAt > nowMs) oldRenewalAt else nowMs
        val newRenewalAt = base + TimeUnit.DAYS.toMillis(bonusDays.coerceAtLeast(1).toLong())
        val startAt = if (oldStartAt > 0L && oldRenewalAt > nowMs) oldStartAt else nowMs
        return startAt to newRenewalAt
    }

    fun resolveReferralCode(codeRaw: String): Result<CodeOwner?> {
        val code = normalizeCode(codeRaw)
        if (!isValidCodeFormat(code)) {
            return Result.success(null)
        }
        return requestJson("GET", "$RTDB_BASE/codes/$code.json").map { raw ->
            val obj = parseObjectOrNull(raw) ?: return@map null
            val email = AuthValidator.normalizeEmail(obj.optString("email"))
            if (email.isBlank()) return@map null
            CodeOwner(
                code = code,
                email = email,
                username = obj.optString("username").ifBlank { email.substringBefore('@') }
            )
        }
    }

    fun fetchUserProfile(emailRaw: String): Result<ReferralProfile?> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return Result.success(null)
        val key = rtdbKey(email)
        return requestJson("GET", "$RTDB_BASE/users/$key.json").map { raw ->
            val obj = parseObjectOrNull(raw) ?: return@map null
            parseProfile(obj, email)
        }
    }

    fun ensureUserProfile(emailRaw: String, usernameRaw: String): Result<ReferralProfile> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return Result.failure(IllegalArgumentException("Email is blank."))
        val username = usernameRaw.trim().ifBlank { email.substringBefore('@') }
        val key = rtdbKey(email)

        val existingRes = fetchUserProfile(email)
        if (existingRes.isFailure) return Result.failure(existingRes.exceptionOrNull()!!)
        val existing = existingRes.getOrNull()
        if (existing != null && isValidCodeFormat(existing.code)) {
            // Ensure reverse index exists as well for quick lookups
            requestJson(
                "PATCH",
                "$RTDB_BASE/codes/${existing.code}.json",
                JSONObject()
                    .put("email", email)
                    .put("username", username)
                    .put("updatedAt", System.currentTimeMillis())
                    .toString()
            )
            return Result.success(existing)
        }

        val code = claimUniqueCode(email, username).getOrElse { return Result.failure(it) }
        val now = System.currentTimeMillis()
        val patch = JSONObject()
            .put("email", email)
            .put("username", username)
            .put("code", code)
            .put("updatedAt", now)
        if (existing == null) {
            patch.put("referredByCode", "")
                .put("referredByEmail", "")
                .put("welcomeBonusUntil", 0L)
                .put("firstActivationRewarded", false)
                .put("createdAt", now)
        }
        val saveRes = requestJson("PATCH", "$RTDB_BASE/users/$key.json", patch.toString())
        if (saveRes.isFailure) return Result.failure(saveRes.exceptionOrNull()!!)

        return Result.success(
            existing?.copy(code = code, username = username) ?: ReferralProfile(
                email = email,
                username = username,
                code = code
            )
        )
    }

    /**
     * Grants a one-time 4-hour New Member Bonus to a newly registered direct signup (no referral code).
     * Never extends or resets an existing welcomeBonusUntil so reinstalling/re-logging cannot repeat it.
     */
    fun grantNewMemberBonus(
        emailRaw: String,
        usernameRaw: String,
        registeredAtMs: Long = System.currentTimeMillis()
    ): Result<Long> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return Result.success(0L)
        val username = usernameRaw.trim().ifBlank { email.substringBefore('@') }
        val key = rtdbKey(email)

        val existing = fetchUserProfile(email).getOrNull()
        if (existing != null && existing.welcomeBonusUntil > 0L) {
            return Result.success(existing.welcomeBonusUntil)
        }

        val bonusUntil = computeWelcomeBonusUntil(registeredAtMs, hasReferral = false)
        val ownCode = existing?.code?.takeIf { isValidCodeFormat(it) }
            ?: claimUniqueCode(email, username).getOrDefault(generateCodeCandidate())
        val patch = JSONObject()
            .put("email", email)
            .put("username", username)
            .put("code", ownCode)
            .put("welcomeBonusUntil", bonusUntil)
            .put("newMemberBonus", true)
            .put("firstActivationRewarded", existing?.firstActivationRewarded ?: false)
            .put("createdAt", registeredAtMs)
            .put("updatedAt", registeredAtMs)
        val writeRes = requestJson("PATCH", "$RTDB_BASE/users/$key.json", patch.toString())
        if (writeRes.isFailure) return Result.failure(writeRes.exceptionOrNull()!!)
        return Result.success(bonusUntil)
    }

    /**
     * Records a successful new driver registration made with [referrerOwner]'s code, grants
     * a 1-day automatic welcome Pro trial to the new referred driver, and notifies the referrer.
     * The referrer earns +3 days once the new driver's first paid plan activates.
     */
    fun recordReferralRegistration(
        refereeEmailRaw: String,
        refereeNameRaw: String,
        referrerOwner: CodeOwner,
        registeredAtMs: Long = System.currentTimeMillis()
    ): Result<Long> {
        val refereeEmail = AuthValidator.normalizeEmail(refereeEmailRaw)
        val refereeName = refereeNameRaw.trim().ifBlank { refereeEmail.substringBefore('@') }
        if (refereeEmail.isBlank() || refereeEmail == referrerOwner.email) {
            return Result.success(0L)
        }
        val refereeKey = rtdbKey(refereeEmail)
        val referrerKey = rtdbKey(referrerOwner.email)
        val welcomeBonusUntil = computeWelcomeBonusUntil(registeredAtMs, hasReferral = true)
        val ownCode = claimUniqueCode(refereeEmail, refereeName).getOrDefault(generateCodeCandidate())

        val refereeObj = JSONObject()
            .put("email", refereeEmail)
            .put("username", refereeName)
            .put("code", ownCode)
            .put("referredByCode", referrerOwner.code)
            .put("referredByEmail", referrerOwner.email)
            .put("referredByName", referrerOwner.username)
            .put("welcomeBonusUntil", welcomeBonusUntil)
            .put("firstActivationRewarded", false)
            .put("createdAt", registeredAtMs)
            .put("updatedAt", registeredAtMs)

        val userWrite = requestJson("PATCH", "$RTDB_BASE/users/$refereeKey.json", refereeObj.toString())
        if (userWrite.isFailure) return Result.failure(userWrite.exceptionOrNull()!!)

        val inviteObj = JSONObject()
            .put("refereeEmail", refereeEmail)
            .put("refereeName", refereeName)
            .put("registeredAt", registeredAtMs)
            .put("status", "REGISTERED_PENDING_RECHARGE")
            .put("rewardDays", REFERRAL_BONUS_DAYS)
            .put("rewardedAt", 0L)
        requestJson("PUT", "$RTDB_BASE/users/$referrerKey/invites/$refereeKey.json", inviteObj.toString())

        val eventId = "reg_$refereeKey"
        val eventObj = JSONObject()
            .put("type", EVENT_REF_REGISTERED)
            .put("refereeEmail", refereeEmail)
            .put("refereeName", refereeName)
            .put("daysAdded", 0)
            .put("oldRenewalAt", 0L)
            .put("newRenewalAt", 0L)
            .put("createdAt", registeredAtMs)
            .put("seen", false)
        requestJson("PUT", "$RTDB_BASE/events/$referrerKey/$eventId.json", eventObj.toString())

        return Result.success(welcomeBonusUntil)
    }

    /**
     * When a referred driver completes their first plan activation, automatically adds +3 days
     * to the referrer's Firestore Pro expiry and queues a Fireworks celebration popup for the referrer.
     */
    fun grantFirstActivationBonusIfEligible(
        idToken: String,
        adminEmail: String,
        refereeEmailRaw: String,
        refereeNameFallback: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): RewardGrantResult? {
        if (!AuthValidator.isSuperAdmin(adminEmail)) return null
        val refereeEmail = AuthValidator.normalizeEmail(refereeEmailRaw)
        if (refereeEmail.isBlank()) return null
        val refereeProfile = fetchUserProfile(refereeEmail).getOrNull() ?: return null
        val referrerEmail = AuthValidator.normalizeEmail(refereeProfile.referredByEmail)
        if (referrerEmail.isBlank() || referrerEmail == refereeEmail || refereeProfile.firstActivationRewarded) {
            return null
        }

        val outcome = FirebaseUserRepo.verifyAndBindLogin(
            idToken = idToken,
            rawEmail = referrerEmail,
            googleName = "",
            enteredMobile = "",
            currentDeviceId = ""
        )
        val referrerUser = (outcome as? LoginOutcome.Success)?.user ?: return RewardGrantResult(
            referrerEmail = referrerEmail,
            error = "Could not load referrer $referrerEmail from Firebase."
        )

        val oldRenewalAt = referrerUser.renewalAt
        val (startAt, newRenewalAt) = computeExtendedPlanWindow(
            nowMs = nowMs,
            oldStartAt = referrerUser.subscriptionStartAt,
            oldRenewalAt = oldRenewalAt,
            bonusDays = REFERRAL_BONUS_DAYS
        )
        val subErr = FirebaseUserRepo.setSubscription(idToken, adminEmail, referrerEmail, startAt, newRenewalAt)
        if (subErr != null) {
            return RewardGrantResult(referrerEmail = referrerEmail, error = subErr)
        }

        val refereeKey = rtdbKey(refereeEmail)
        val referrerKey = rtdbKey(referrerEmail)
        val refereeDisplay = refereeProfile.username.ifBlank { refereeNameFallback.ifBlank { refereeEmail.substringBefore('@') } }

        requestJson(
            "PATCH",
            "$RTDB_BASE/users/$refereeKey.json",
            JSONObject()
                .put("firstActivationRewarded", true)
                .put("firstActivatedAt", nowMs)
                .put("updatedAt", nowMs)
                .toString()
        )
        requestJson(
            "PATCH",
            "$RTDB_BASE/users/$referrerKey/invites/$refereeKey.json",
            JSONObject()
                .put("refereeEmail", refereeEmail)
                .put("refereeName", refereeDisplay)
                .put("status", "REWARDED")
                .put("rewardDays", REFERRAL_BONUS_DAYS)
                .put("rewardedAt", nowMs)
                .put("oldRenewalAt", oldRenewalAt)
                .put("newRenewalAt", newRenewalAt)
                .toString()
        )
        requestJson(
            "PUT",
            "$RTDB_BASE/events/$referrerKey/act_$refereeKey.json",
            JSONObject()
                .put("type", EVENT_REF_REWARD_ADDED)
                .put("refereeEmail", refereeEmail)
                .put("refereeName", refereeDisplay)
                .put("daysAdded", REFERRAL_BONUS_DAYS)
                .put("oldRenewalAt", oldRenewalAt)
                .put("newRenewalAt", newRenewalAt)
                .put("createdAt", nowMs)
                .put("seen", false)
                .toString()
        )

        return RewardGrantResult(
            referrerEmail = referrerEmail,
            referrerName = referrerUser.username,
            refereeName = refereeDisplay,
            oldRenewalAt = oldRenewalAt,
            newRenewalAt = newRenewalAt,
            daysAdded = REFERRAL_BONUS_DAYS
        )
    }

    fun fetchUnseenEvents(emailRaw: String): List<ReferralEvent> {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank()) return emptyList()
        val key = rtdbKey(email)
        val raw = requestJson("GET", "$RTDB_BASE/events/$key.json").getOrNull() ?: return emptyList()
        val root = parseObjectOrNull(raw) ?: return emptyList()
        val list = ArrayList<ReferralEvent>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val obj = root.optJSONObject(id) ?: continue
            val seen = obj.optBoolean("seen", false)
            if (seen) continue
            list.add(
                ReferralEvent(
                    id = id,
                    type = obj.optString("type"),
                    refereeEmail = obj.optString("refereeEmail"),
                    refereeName = obj.optString("refereeName"),
                    daysAdded = obj.optInt("daysAdded", REFERRAL_BONUS_DAYS),
                    oldRenewalAt = obj.optLong("oldRenewalAt", 0L),
                    newRenewalAt = obj.optLong("newRenewalAt", 0L),
                    createdAt = obj.optLong("createdAt", 0L),
                    seen = seen
                )
            )
        }
        return list.sortedBy { it.createdAt }
    }

    fun markEventSeen(emailRaw: String, eventId: String) {
        val email = AuthValidator.normalizeEmail(emailRaw)
        if (email.isBlank() || eventId.isBlank()) return
        val key = rtdbKey(email)
        requestJson(
            "PATCH",
            "$RTDB_BASE/events/$key/$eventId.json",
            JSONObject().put("seen", true).put("seenAt", System.currentTimeMillis()).toString()
        )
    }

    private fun claimUniqueCode(email: String, username: String): Result<String> {
        var lastError: Throwable? = null
        repeat(8) {
            val candidate = generateCodeCandidate()
            val check = requestJson("GET", "$RTDB_BASE/codes/$candidate.json")
            if (check.isFailure) {
                lastError = check.exceptionOrNull()
                return@repeat
            }
            val obj = parseObjectOrNull(check.getOrNull())
            val existingOwner = AuthValidator.normalizeEmail(obj?.optString("email"))
            if (existingOwner.isBlank() || existingOwner == email) {
                val writeRes = requestJson(
                    "PUT",
                    "$RTDB_BASE/codes/$candidate.json",
                    JSONObject()
                        .put("email", email)
                        .put("username", username)
                        .put("createdAt", System.currentTimeMillis())
                        .toString()
                )
                if (writeRes.isSuccess) return Result.success(candidate)
                lastError = writeRes.exceptionOrNull()
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Could not generate a unique referral code."))
    }

    private fun parseProfile(obj: JSONObject, fallbackEmail: String): ReferralProfile {
        val invitesObj = obj.optJSONObject("invites")
        val invites = ArrayList<ReferralInvite>()
        if (invitesObj != null) {
            val keys = invitesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = invitesObj.optJSONObject(k) ?: continue
                invites.add(
                    ReferralInvite(
                        key = k,
                        refereeEmail = item.optString("refereeEmail"),
                        refereeName = item.optString("refereeName").ifBlank { item.optString("refereeEmail").substringBefore('@') },
                        registeredAt = item.optLong("registeredAt", 0L),
                        status = item.optString("status", "REGISTERED_PENDING_RECHARGE"),
                        rewardedAt = item.optLong("rewardedAt", 0L),
                        oldRenewalAt = item.optLong("oldRenewalAt", 0L),
                        newRenewalAt = item.optLong("newRenewalAt", 0L)
                    )
                )
            }
        }
        return ReferralProfile(
            email = obj.optString("email").ifBlank { fallbackEmail },
            username = obj.optString("username"),
            code = normalizeCode(obj.optString("code")),
            referredByCode = normalizeCode(obj.optString("referredByCode")),
            referredByEmail = AuthValidator.normalizeEmail(obj.optString("referredByEmail")),
            welcomeBonusUntil = obj.optLong("welcomeBonusUntil", 0L),
            firstActivationRewarded = obj.optBoolean("firstActivationRewarded", false),
            invites = invites.sortedByDescending { it.registeredAt }
        )
    }

    private fun parseObjectOrNull(raw: String?): JSONObject? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    private fun requestJson(method: String, urlStr: String, body: String? = null): Result<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 8_000
                readTimeout = 8_000
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else ""
            if (code in 200..299) {
                Result.success(resp)
            } else {
                Result.failure(IllegalStateException("RTDB $method failed ($code): $resp"))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }
}
