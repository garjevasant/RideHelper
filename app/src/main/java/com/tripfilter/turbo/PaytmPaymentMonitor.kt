package com.vasant.cab

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Kotlin parser and local store for **Admin-only PhonePe incoming payment notifications**.
 *
 * Strictly ignores every non-PhonePe package and never parses outgoing payments, promos,
 * cashback alerts, OTPs, or failed transactions. Used exclusively in Admin mode to speed up
 * Pro recharge request verification and 1-tap approval.
 */
data class PaytmCreditEvent(
    val id: String,
    val amountRs: Int,
    val rawAmount: Double,
    val payerName: String,
    val summary: String,
    val packageName: String,
    val receivedAt: Long,
    val matchedRequestEmail: String = "",
    val matchedAt: Long = 0L
) {
    fun appLabel(): String = if (packageName == PaytmNotificationParser.PKG_PHONEPE_BUSINESS) {
        "PhonePe Business"
    } else {
        "PhonePe"
    }
}

object PaytmNotificationParser {
    const val PKG_PHONEPE = "com.phonepe.app"
    const val PKG_PHONEPE_BUSINESS = "com.phonepe.app.business"
    private val PHONEPE_PACKAGES = setOf(PKG_PHONEPE, PKG_PHONEPE_BUSINESS)

    private val OUTGOING_OR_REJECT_RE = Pattern.compile(
        "\\b(you\\s+paid|paid\\s+to|you\\s+sent|sent\\s+to|debited|transferred\\s+to|transfer\\s+to|" +
            "withdrawn|autopay|mandate|bill\\s+payment|payment\\s+to|recharge\\s+of|" +
            "settlement|settled|payout|transferred\\s+to\\s+your\\s+bank|" +
            "failed|declined|unsuccessful|expired|cancelled|canceled|requested|requesting|" +
            "collect\\s+request|cashback|scratch\\s*card|win\\s+up\\s*to|up\\s*to\\s*[₹rs]|" +
            "get\\s+flat|discount|offer|loan|credit\\s+card|emi\\s+due|due\\s+on|reminder|otp)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val INCOMING_CUE_RE = Pattern.compile(
        "\\b(received|credited|paid\\s+you|sent\\s+you|money\\s+received|payment\\s+received|deposited)\\b|" +
            "(?:has\\s+)?sent\\s+(?:₹|rs\\.?|inr)[^\\n]*?\\bto\\s+you\\b|" +
            "(प्राप्त|मिळाले|मिले|जमा)",
        Pattern.CASE_INSENSITIVE
    )

    private val AMOUNT_AFTER_CUE_RE = Pattern.compile(
        "(?:received|credited|paid\\s+you|sent\\s+you|has\\s+sent|sent|payment\\s+of|money\\s+received(?:\\s+of)?)\\s*(?:of\\s*)?(?:₹|rs\\.?|inr)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE
    )

    private val AMOUNT_BEFORE_CUE_RE = Pattern.compile(
        "(?:₹|rs\\.?|inr)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*(?:has\\s+been\\s+|is\\s+)?(?:received|credited|प्राप्त|मिळाले|मिले|जमा)",
        Pattern.CASE_INSENSITIVE
    )

    private val GENERIC_CURRENCY_RE = Pattern.compile(
        "(?:₹|rs\\.?|inr)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)",
        Pattern.CASE_INSENSITIVE
    )

    private val FROM_PAYER_RE = Pattern.compile(
        "(?:\\bfrom|\\bby)\\s+([A-Za-z0-9\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F .&'-]{1,42}?)(?=\\s+(?:on|via|to|in|for|using|with|ref|upi|at|phonepe|paytm)\\b|[.,!|(\\n]|$)",
        Pattern.CASE_INSENSITIVE
    )

    private val PAID_YOU_PAYER_RE = Pattern.compile(
        "(?:^|·\\s*)([A-Za-z0-9\\u0900-\\u097F][A-Za-z0-9\\u0900-\\u097F .&'()-]{1,44}?)\\s*(?::\\s*(?:·\\s*)?)?(?:has\\s+)?(?:paid|sent)(?:\\s+you|\\s+(?:₹|rs\\.?|inr))\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val NON_PAYER_PREFIX_RE = Regex("^(?:money\\s+received|payment\\s+received|received)\\s*[·:-]*\\s*", RegexOption.IGNORE_CASE)

    private val GENERIC_PAYER_STOPWORDS = setOf(
        "phonepe", "paytm", "upi", "bank", "wallet", "account", "customer", "user", "a/c", "ac",
        "money received", "payment received"
    )

    fun isAdminSessionAuthorized(isLoggedIn: Boolean, isSuperAdmin: Boolean): Boolean =
        isLoggedIn && isSuperAdmin

    fun canReadPaytm(context: Context): Boolean =
        isAdminSessionAuthorized(AuthSession.isLoggedIn(context), AuthSession.isSuperAdmin(context))

    fun isPhonePePackage(pkg: String?): Boolean {
        val clean = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return clean in PHONEPE_PACKAGES
    }

    /**
     * Parses an incoming PhonePe credit notification. Returns null for any non-PhonePe package,
     * outgoing transfer, promotional message, or unparseable alert.
     */
    fun parseIncomingCredit(
        pkg: String,
        lines: List<String>,
        postedAtMs: Long
    ): PaytmCreditEvent? {
        if (!isPhonePePackage(pkg)) return null
        val cleanLines = lines.map { it.replace('\n', ' ').replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }
        if (cleanLines.isEmpty()) return null
        val combined = cleanLines.joinToString(" · ")
        if (OUTGOING_OR_REJECT_RE.matcher(combined).find()) return null
        if (!INCOMING_CUE_RE.matcher(combined).find()) return null

        val rawAmount = extractAmount(cleanLines, combined) ?: return null
        if (rawAmount < 1.0 || rawAmount > 500_000.0) return null
        val amountRs = rawAmount.roundToInt()
        if (amountRs <= 0) return null

        val payerName = extractPayerName(cleanLines, combined)
        return PaytmCreditEvent(
            id = UUID.randomUUID().toString().take(12),
            amountRs = amountRs,
            rawAmount = rawAmount,
            payerName = payerName,
            summary = combined.take(180),
            packageName = pkg.trim().lowercase(Locale.ROOT),
            receivedAt = postedAtMs
        )
    }

    private fun extractAmount(lines: List<String>, combined: String): Double? {
        val candidates = lines + combined
        for (text in candidates) {
            val m1 = AMOUNT_AFTER_CUE_RE.matcher(text)
            if (m1.find()) parseNum(m1.group(1))?.let { return it }
            val m2 = AMOUNT_BEFORE_CUE_RE.matcher(text)
            if (m2.find()) parseNum(m2.group(1))?.let { return it }
        }
        val m3 = GENERIC_CURRENCY_RE.matcher(combined)
        while (m3.find()) {
            val start = m3.start()
            val prefix = combined.substring((start - 24).coerceAtLeast(0), start).lowercase(Locale.ROOT)
            if (prefix.contains("balance") || prefix.contains("bal") || prefix.contains("up to")) continue
            parseNum(m3.group(1))?.let { return it }
        }
        return null
    }

    private fun parseNum(raw: String?): Double? =
        raw?.replace(",", "")?.trim()?.toDoubleOrNull()

    fun extractPayerNameFromSummary(summary: String): String {
        val clean = summary.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return ""
        val parts = clean.split("·").map { it.trim() }.filter { it.isNotEmpty() }
        return extractPayerName(parts, clean)
    }

    private fun extractPayerName(lines: List<String>, combined: String): String {
        for (text in lines + combined) {
            val paidYou = PAID_YOU_PAYER_RE.matcher(text)
            if (paidYou.find()) {
                val clean = sanitizePayer(paidYou.group(1))
                if (clean.isNotEmpty()) return clean
            }
            val fromM = FROM_PAYER_RE.matcher(text)
            if (fromM.find()) {
                val clean = sanitizePayer(fromM.group(1))
                if (clean.isNotEmpty()) return clean
            }
        }
        return ""
    }

    private fun sanitizePayer(raw: String?): String {
        val clean = raw?.replace(NON_PAYER_PREFIX_RE, "")
            ?.trim(' ', '.', '-', ':', '|', '\t')
            ?.replace(Regex("\\s+"), " ")
            .orEmpty()
        if (clean.length < 2) return ""
        if (clean.lowercase(Locale.ROOT) in GENERIC_PAYER_STOPWORDS) return ""
        return clean.take(44)
    }
}

object PaytmPaymentStore {
    private const val PREFS = "tf_admin_paytm_credits"
    private const val KEY_LIST = "credits_json"
    private const val MAX_ITEMS = 100
    private const val DEDUP_WINDOW_MS = 20_000L
    private const val MATCH_WINDOW_MS = 6L * 60L * 60L * 1000L

    private val storeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(PaytmCreditEvent?) -> Unit>()

    fun addListener(listener: (PaytmCreditEvent?) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (PaytmCreditEvent?) -> Unit) {
        listeners.remove(listener)
    }

    fun recordCredit(context: Context, event: PaytmCreditEvent): Boolean {
        val appCtx = context.applicationContext
        val recorded: PaytmCreditEvent
        synchronized(storeLock) {
            val existing = listRecent(appCtx).toMutableList()
            val now = event.receivedAt
            val duplicateIdx = existing.indexOfFirst { prev ->
                prev.amountRs == event.amountRs &&
                    abs(now - prev.receivedAt) <= DEDUP_WINDOW_MS &&
                    (prev.payerName.equals(event.payerName, ignoreCase = true) ||
                        prev.payerName.isBlank() || event.payerName.isBlank())
            }
            if (duplicateIdx >= 0) {
                val prev = existing[duplicateIdx]
                // Preserve any richer payer name or prior match state if Android re-posted BigText update.
                recorded = prev.copy(
                    payerName = event.payerName.ifBlank { prev.payerName },
                    summary = if (event.summary.length > prev.summary.length) event.summary else prev.summary
                )
                existing[duplicateIdx] = recorded
                saveList(appCtx, existing)
                return false
            }
            recorded = event
            existing.add(0, recorded)
            saveList(appCtx, existing)
        }
        AdminSoundBox.onIncomingCredit(appCtx, recorded)
        AdminSoundBoxService.onIncomingCredit(appCtx, recorded)
        notifyListeners(recorded)
        return true
    }

    fun listRecent(context: Context, @Suppress("UNUSED_PARAMETER") nowMs: Long = System.currentTimeMillis()): List<PaytmCreditEvent> {
        synchronized(storeLock) {
            val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LIST, null) ?: return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                val list = ArrayList<PaytmCreditEvent>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val ts = o.optLong("receivedAt", 0L)
                    if (ts <= 0L) continue
                    val amountRs = o.optInt("amountRs", 0)
                    if (amountRs <= 0) continue
                    val summaryStr = o.optString("summary")
                    val rawPayer = o.optString("payerName")
                    val resolvedPayer = rawPayer.ifBlank { PaytmNotificationParser.extractPayerNameFromSummary(summaryStr) }
                    list.add(
                        PaytmCreditEvent(
                            id = o.optString("id"),
                            amountRs = amountRs,
                            rawAmount = o.optDouble("rawAmount", amountRs.toDouble()),
                            payerName = resolvedPayer,
                            summary = summaryStr,
                            packageName = o.optString("packageName", PaytmNotificationParser.PKG_PHONEPE),
                            receivedAt = ts,
                            matchedRequestEmail = o.optString("matchedRequestEmail"),
                            matchedAt = o.optLong("matchedAt", 0L)
                        )
                    )
                }
                list.sortedByDescending { it.receivedAt }.take(MAX_ITEMS)
            }.getOrElse { emptyList() }
        }
    }

    /**
     * Finds the best unmatched Paytm credit whose amount equals [priceRs] near [requestedAt].
     */
    fun findMatchForRequest(
        context: Context,
        priceRs: Int,
        requestedAt: Long,
        nowMs: Long = System.currentTimeMillis()
    ): PaytmCreditEvent? {
        if (priceRs <= 0) return null
        val cutoff = nowMs - MATCH_WINDOW_MS
        val minReqWindow = if (requestedAt > 0L) requestedAt - 45L * 60_000L else cutoff
        val effectiveMin = maxOf(cutoff, minReqWindow)
        return listRecent(context, nowMs)
            .asSequence()
            .filter { it.matchedRequestEmail.isBlank() && it.amountRs == priceRs && it.receivedAt >= effectiveMin }
            .sortedBy { if (requestedAt > 0L) abs(it.receivedAt - requestedAt) else (nowMs - it.receivedAt) }
            .firstOrNull()
    }

    fun latestUnusedCredit(
        context: Context,
        maxAgeMs: Long = 45L * 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ): PaytmCreditEvent? = listRecent(context, nowMs).firstOrNull {
        it.matchedRequestEmail.isBlank() && (nowMs - it.receivedAt) <= maxAgeMs
    }

    fun markMatched(context: Context, creditId: String, driverEmail: String, nowMs: Long = System.currentTimeMillis()) {
        if (creditId.isBlank()) return
        val appCtx = context.applicationContext
        synchronized(storeLock) {
            val list = listRecent(appCtx, nowMs).map { item ->
                if (item.id == creditId) item.copy(matchedRequestEmail = driverEmail, matchedAt = nowMs) else item
            }
            saveList(appCtx, list)
        }
        notifyListeners(null)
    }

    fun clearAll(context: Context) {
        synchronized(storeLock) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_LIST).commit()
        }
        notifyListeners(null)
    }

    private fun saveList(context: Context, items: List<PaytmCreditEvent>) {
        val trimmed = items
            .sortedByDescending { it.receivedAt }
            .take(MAX_ITEMS)
        val arr = JSONArray()
        for (item in trimmed) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("amountRs", item.amountRs)
                    .put("rawAmount", item.rawAmount)
                    .put("payerName", item.payerName)
                    .put("summary", item.summary)
                    .put("packageName", item.packageName)
                    .put("receivedAt", item.receivedAt)
                    .put("matchedRequestEmail", item.matchedRequestEmail)
                    .put("matchedAt", item.matchedAt)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, arr.toString()).commit()
    }

    private fun notifyListeners(latest: PaytmCreditEvent?) {
        mainHandler.post {
            listeners.forEach { listener ->
                runCatching { listener(latest) }
            }
        }
    }
}
