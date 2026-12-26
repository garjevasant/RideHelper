package com.vasant.cab

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/** Identifies supported driver and navigation apps from Android package names. */
object DriverApps {
    private val NAV_PKGS = setOf("com.google.android.apps.maps", "com.waze")
    private val learnedUber = ConcurrentHashMap.newKeySet<String>()

    fun learnUber(packageName: String?) {
        if (!packageName.isNullOrBlank()) learnedUber.add(packageName.lowercase(Locale.ROOT))
    }

    fun isLearnedUber(packageName: String?): Boolean =
        !packageName.isNullOrBlank() && learnedUber.contains(packageName.lowercase(Locale.ROOT))

    fun nameOf(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        val lower = packageName.lowercase(Locale.ROOT)
        if (lower.contains("rapido") && !lower.contains("passenger") && !lower.contains("customer")) {
            return "Rapido"
        }
        if (lower.contains("bharattaxi") &&
            !lower.contains("passenger") && !lower.contains("customer") && !lower.contains("rider")
        ) {
            return "BharatTaxi"
        }
        if ((lower.contains("olacabs") || lower.contains("oladriver") || lower.startsWith("com.ola.")) &&
            !lower.contains("customer")
        ) {
            return "Ola"
        }
        if (isLearnedUber(lower) ||
            lower == TurboRuntime.UBER ||
            (lower.contains("uber") && (lower.contains("driver") || lower.contains("partner")) &&
                !lower.contains("eats") && !lower.contains("rider"))
        ) {
            return "Uber"
        }
        return when (lower) {
            TurboRuntime.OLA -> "Ola"
            TurboRuntime.UBER -> "Uber"
            TurboRuntime.RAPIDO -> "Rapido"
            TurboRuntime.BHARAT_TAXI, TurboRuntime.BHARAT_TAXI_LEGACY -> "BharatTaxi"
            else -> null
        }
    }

    fun isNavApp(packageName: String?): Boolean = packageName != null && packageName in NAV_PKGS
}

/** Normalizes English and Devanagari button labels to distinguish accept vs decline actions. */
object ButtonText {
    private val DECLINE = arrayOf(
        "decline", "reject", "cancel", "skip", "close", "ignore", "dismiss", "no thanks",
        "नाकार", "अस्वीकार", "इनकार", "नहीं", "रद्द", "बंद", "वगळा", "नको", "सोडा"
    )
    private val DECLINE_FOLDED = DECLINE.map { fold(it) }

    fun fold(value: String?): String {
        if (value == null) return ""
        val nfc = Normalizer.normalize(value, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        var lastSpace = false
        for (i in 0 until nfc.length) {
            var ch = nfc[i]
            val code = ch.code
            if (code == 8204 || code == 8205 || code == 173 || code == 8203 || code == 65279 || code == 2364) {
                continue
            }
            if (Character.isWhitespace(ch) || code == 160) {
                if (!lastSpace && sb.isNotEmpty()) sb.append(' ')
                lastSpace = true
            } else {
                ch = when (code) {
                    2373, 2374, 2376, 2377, 2378 -> 2375.toChar()
                    2305 -> 2306.toChar()
                    2312 -> 2311.toChar()
                    2368 -> 2367.toChar()
                    2370 -> 2369.toChar()
                    else -> ch
                }
                sb.append(ch.lowercaseChar())
                lastSpace = false
            }
        }
        return sb.toString().trimEnd()
    }

    fun matches(text: String?, keyword: String?): Boolean {
        val needle = fold(keyword)
        return needle.isNotEmpty() && fold(text).contains(needle)
    }

    fun isDecline(text: String?): Boolean {
        val folded = fold(text)
        if (folded.isEmpty()) return false
        return DECLINE_FOLDED.any { folded.contains(it) }
    }

    fun isNonButtonLabel(text: String?): Boolean {
        val folded = fold(text)
        if (folded.isEmpty()) return false
        return folded.startsWith("matched") ||
            folded.contains(" matched") ||
            folded.contains("accept bookings in") ||
            folded.contains("accept booking in") ||
            folded.contains("bookings in") ||
            folded.contains("booking in") ||
            folded.contains("accepting") ||
            folded.contains("acceptance") ||
            folded.contains("acceptable") ||
            folded.contains("accepted") ||
            folded.contains("matching") ||
            folded.contains("request matching") ||
            folded.contains("requests matching") ||
            folded.contains("auto accept") ||
            folded.contains("auto-accept") ||
            folded.contains("unable to") ||
            folded.contains("we are unable") ||
            folded.contains("something went wrong") ||
            folded.contains("confirmed") ||
            folded.contains("confirming") ||
            folded.contains("confirm cancel") ||
            folded.contains("cancel confirm") ||
            NON_BUTTON_INDIC_FOLDED.any { folded.contains(it) } ||
            folded == "view" ||
            folded.startsWith("view ") ||
            folded == "details" ||
            folded == "todo" ||
            folded.contains("customer fare") ||
            folded.contains("see more") ||
            folded.contains("see details") ||
            folded.contains("show more") ||
            folded.contains("show details") ||
            folded.contains("terms") ||
            folded.contains("policy") ||
            folded.contains("conditions")
    }

    private val NON_BUTTON_INDIC_FOLDED = arrayOf(
        "स्वीकारत", "स्वीकार करत", "स्वीकार होत", "स्वीकार हो रहा", "स्वीकार किया जा रहा",
        "स्वीकारली", "स्वीकारले", "स्वीकार किया", "स्वीकृत झाले", "स्वीकृत हुआ",
        "मॅच झाले", "मॅच होत", "मैच हो गया", "मैच हो रहा",
        "पुष्टी झाली", "पुष्टी करत", "पुष्टि हुई", "पुष्टि हो रही",
        "जुळत आहे", "जुळवत आहे", "कन्फर्म होत", "कन्फर्म झाले",
        "बुकिंग्स त्वरितपणे", "त्वरितपणे",
        "तुम्हाला कॅश ट्रिप", "कॅश ट्रिप"
    ).map { fold(it) }

    private val DIALOG_ACK_FOLDED = arrayOf(
        "ok", "okay", "got it", "done", "enable", "turn on", "settings", "allow", "retry",
        "ठीक आहे", "ठीक है", "होय", "हां", "सक्षम करा", "सक्षम करें", "चालू करा", "चालू करें",
        "समजले", "समझ गया", "सेटिंग्ज", "सेटिंग्स",
        "more options", "choose plan", "select plan", "renew plan", "recharge", "subscribe", "know more", "learn more"
    ).map { fold(it) }

    private val NON_OFFER_CTA_SUBSTRINGS_FOLDED = arrayOf(
        "योजना", "चुन", "निवडा", "चयन", "रिचार्ज", "recharge", "subscribe", "renew",
        "more options", "choose plan", "select plan", "know more", "learn more"
    ).map { fold(it) }

    fun isDialogAck(text: String?): Boolean {
        val folded = fold(text)
        if (folded.isEmpty()) return false
        if (DIALOG_ACK_FOLDED.any { folded == it }) return true
        if (NON_OFFER_CTA_SUBSTRINGS_FOLDED.any { folded.contains(it) }) return true
        return folded.startsWith("pay ") || folded.startsWith("pay ₹") || folded.contains("pay ₹")
    }

    fun isAccept(text: String?, acceptWords: Array<String>?): Boolean {
        if (acceptWords == null || isDecline(text) || isNonButtonLabel(text)) return false
        return acceptWords.any { matches(text, it) }
    }
}

/** Detects Ola's pre-accept countdown state ("ACCEPT IN 1") so taps wait until the button goes live. */
object OlaCountdown {
    const val BURST_BEFORE_NS = 20_000_000L
    const val BURST_AFTER_NS = 40_000_000L
    const val ONE_AFTER_NAP_NS = 5_000_000L
    const val ONE_CALM_NS = 8_000_000L
    // If the first accessibility snapshot is already "ACCEPT IN 1", do not wait
    // another 700ms: Ola may remove the card before the next snapshot arrives.
    const val ONE_CLOSE_AFTER_FIRST_NS = 250_000_000L
    // Dispatch slightly before the visible countdown boundary. Android/Ola can remove
    // the card between the last accessibility snapshot and the enabled-state update.
    const val ONE_CLOSE_BEFORE_NS = 400_000_000L
    const val ONE_CLOSE_NS = 500_000L
    const val ONE_WATCH_AFTER_NS = 15_000_000_000L
    const val LAST_NUMBER_NS = 1_000_000_000L
    val ONE_BACKUP_GAP_NS = longArrayOf(18_000_000L, 35_000_000L, 80_000_000L)

    fun counting(label: String?): Boolean {
        if (label == null || label.length > 40) return false
        val trimmed = label.trim()
        if (!trimmed.any { it.isDigit() }) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if ('₹' in trimmed || lower.contains("rs") || lower.contains("inr") ||
            lower.contains("km") || lower.contains("min") || lower.contains("hr") ||
            lower.contains("किमी") || lower.contains("मि") || '.' in trimmed
        ) {
            return false
        }
        val num = secondsLeft(trimmed)
        return num in 0..30
    }

    fun secondsLeft(label: String?): Int {
        if (label == null) return -1
        var value = -1
        for (ch in label) {
            val digit = Character.digit(ch, 10)
            if (digit >= 0) {
                value = if (value < 0) digit else value * 10 + digit
            } else if (value >= 0) {
                break
            }
        }
        return value
    }

    fun live(label: String?, acceptWords: Array<String>): Boolean {
        if (label == null) return false
        val trimmed = label.trim()
        if (trimmed.isEmpty() || trimmed.length > 40 || counting(trimmed)) return false
        if (trimmed.lowercase(Locale.ROOT).contains("accepting")) return false
        return ButtonText.isAccept(trimmed, acceptWords)
    }

    fun predictedLiveNs(previousSeconds: Int, currentSeconds: Int, seenNs: Long): Long {
        return if (previousSeconds == 2 && currentSeconds == 1) seenNs + LAST_NUMBER_NS else 0L
    }

    /**
     * When the first usable accessibility snapshot is already "ACCEPT IN 1",
     * there is no 2 -> 1 transition from which to predict the live boundary.
     * Ola's final countdown window is still treated conservatively: the normal
     * 700ms first-seen delay and existing HelperTap/safety gates remain in force.
     */
    fun predictedLiveFromFirstOneNs(seenNs: Long): Long =
        if (seenNs > 0L) seenNs + ONE_CLOSE_AFTER_FIRST_NS else 0L

    fun oneTapNap(secondsLeft: Int, nowNs: Long, oneSeenNs: Long, predictedLiveNs: Long): Long {
        if (secondsLeft >= 3) return 30_000_000L
        if (secondsLeft == 2) return ONE_AFTER_NAP_NS
        if (secondsLeft != 1) return ONE_CLOSE_NS
        val closeAt = when {
            predictedLiveNs != 0L -> predictedLiveNs - ONE_CLOSE_BEFORE_NS
            oneSeenNs != 0L -> oneSeenNs + ONE_CLOSE_AFTER_FIRST_NS
            else -> 0L
        }
        return if (closeAt == 0L || nowNs >= closeAt) ONE_CLOSE_NS else minOf(ONE_CALM_NS, closeAt - nowNs)
    }

    fun oneTapBackupDue(backupIndex: Int, nowNs: Long, lastTapNs: Long): Boolean {
        return backupIndex in 0 until ONE_BACKUP_GAP_NS.size && nowNs - lastTapNs >= ONE_BACKUP_GAP_NS[backupIndex]
    }

    fun napNanos(secondsLeft: Int, elapsedMs: Long): Long = when {
        secondsLeft >= 3 -> 30_000_000L
        secondsLeft == 2 -> ONE_AFTER_NAP_NS
        secondsLeft >= 0 -> 0L
        elapsedMs < 3000L -> 1_000_000L
        else -> 4_000_000L
    }

    fun inBurst(nowNs: Long, predictedLiveNs: Long): Boolean =
        predictedLiveNs != 0L && nowNs >= predictedLiveNs - BURST_BEFORE_NS && nowNs <= predictedLiveNs + BURST_AFTER_NS

    fun zeroHold(rapidMode: Boolean, isFinalLive: Boolean, fireIdx: Int): Boolean =
        !rapidMode || isFinalLive || (fireIdx % 6 != 1)
}

/** Scores Uber Driver UI nodes by resource ID and visibility to pick the true Accept/Match button. */
object UberIds {
    private const val DISPATCH = "dispatch_accept_tap"
    private const val JOB_BOARD = "job_board_offer_accept_tap"
    private val REJECT = arrayOf(
        "32e5d85e-7c76", "32e5d85e", "dispatch_reject_tap",
        "dispatch_decline_button", "uda_details_reject_button", "uda_details_cancel_button",
        "ub__collection_custom_amount_selector_co", "custom_amount_selector"
    )
    private val TIMED = arrayOf("6e4e9f88-fb9c", "6e4e9f88")
    private val UPFRONT = arrayOf("9ab7a07a-5e61", "10f0a3a5-05e9", "9ab7a07a", "10f0a3a5")

    fun isReject(id: String?, text: String?, desc: String?): Boolean {
        val joined = join(id, text, desc)
        return REJECT.any { joined.contains(it) }
    }

    fun kindScore(id: String?, text: String?, desc: String?): Int {
        val joined = join(id, text, desc)
        if (REJECT.any { joined.contains(it) } || joined.contains(JOB_BOARD)) return 0
        if (joined.contains(DISPATCH) || TIMED.any { joined.contains(it) }) return 80
        return if (UPFRONT.any { joined.contains(it) }) 70 else 0
    }

    fun score(id: String?, text: String?, desc: String?, enabled: Boolean, visible: Boolean, clickable: Boolean): Int {
        val base = kindScore(id, text, desc)
        if (base == 0) return -1
        return base + (if (enabled) 1000 else 0) + (if (visible) 500 else 0) + (if (clickable) 50 else 0)
    }

    private fun join(id: String?, text: String?, desc: String?): String =
        "${id.orEmpty()} ${text.orEmpty()} ${desc.orEmpty()}".lowercase(Locale.ROOT)
}

/** Parses ride card lines across Ola, Uber, Rapido, and BharatTaxi including split tokens and addresses. */
object RideParser {
    private const val AMT = "(?:\\u20B9|(?<![\\p{L}\\p{N}])(?:rs\\.?|inr))\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)"
    private val PRICE = Pattern.compile(AMT, Pattern.CASE_INSENSITIVE)
    private val PLUS_ANY = Pattern.compile("\\+\\s*(?:\\u20B9|(?<![\\p{L}\\p{N}])(?:rs\\.?|inr))\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)", Pattern.CASE_INSENSITIVE)
    private val PLUS_START = Pattern.compile("^\\s*\\+\\s*(?:\\u20B9|(?<![\\p{L}\\p{N}])(?:rs\\.?|inr))\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)", Pattern.CASE_INSENSITIVE)
    private val AMT_START = Pattern.compile("^\\s*(?:\\u20B9|(?<![\\p{L}\\p{N}])(?:rs\\.?|inr))\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)", Pattern.CASE_INSENSITIVE)
    private val FARE_PER_KM = Pattern.compile("(?:\\u20B9|(?<![\\p{L}\\p{N}])(?:rs\\.?|inr))\\s*([0-9,]+(?:\\.[0-9]{1,2})?)\\s*(?:/|per\\s+)\\s*(?:km|kilometre|kilometer)", Pattern.CASE_INSENSITIVE)
    private val RATE_AFTER = Pattern.compile("^\\s*(?:/|per\\s+)\\s*(?:km|kilometre|kilometer)\\b.*", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
    private val DIST = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE)
    private val DIST_START = Pattern.compile("^\\s*[0-9.]+\\s*(?:km|m|min|mins|hr|hrs)\\b.*", Pattern.CASE_INSENSITIVE)
    private val HOURS = Pattern.compile("([0-9]+)\\s*(?:hrs?|hours?)\\b", Pattern.CASE_INSENSITIVE)
    private val MINS = Pattern.compile("([0-9]+)\\s*(?:mins?|minutes?)\\b", Pattern.CASE_INSENSITIVE)
    private val NUMBER = Pattern.compile("^[0-9.]+$")
    private val TRIP_CHIP = Pattern.compile(".*\\(\\s*[0-9]+\\+?\\s*(?:min|mins|hr|hrs)\\s*\\).*|.*[0-9]+\\+?\\s*(?:min|mins)\\b.*", Pattern.CASE_INSENSITIVE)
    private val CHIP = Pattern.compile("^(?:long trip|short trip|cash|online|upi|wallet|prime|auto|bike|cab|sedan|suv|premium|mini|micro)\\b.*", Pattern.CASE_INSENSITIVE)
    private val CURRENCY_ONLY = Pattern.compile("^(?:\\u20B9|Rs\\.?|INR)$", Pattern.CASE_INSENSITIVE)
    private val NUMBER_ONLY = Pattern.compile("^[0-9\\u0966-\\u096F]+(?:\\.[0-9\\u0966-\\u096F]+)?$")
    private val NUMBER_RATE = Pattern.compile("^[0-9\\u0966-\\u096F]+(?:\\.[0-9\\u0966-\\u096F]+)?\\s*/\\s*km$", Pattern.CASE_INSENSITIVE)
    private val RATE_ONLY = Pattern.compile("^/\\s*km$", Pattern.CASE_INSENSITIVE)
    private val OPEN_NUMBER = Pattern.compile(".*\\(\\s*[0-9]+(?:\\.[0-9]+)?\\s*$")
    private val UNIT_CLOSE = Pattern.compile("^\\s*(?:km|m)\\s*\\).*", Pattern.CASE_INSENSITIVE)
    private val CHIP_LEAD = Pattern.compile("^([0-9]+\\s*(?:hrs?|mins?|minutes?)(?:\\s*[0-9]+\\s*mins?)?\\s*\\(\\s*[0-9.]+\\s*(?:km|m)\\s*\\))\\s+(\\S.{5,})$", Pattern.CASE_INSENSITIVE)
    private val STOPS = Pattern.compile("^\\s*[0-9]+\\s*(?:stops?|थांबा|थांबे|स्टॉप)\\b.*", Pattern.CASE_INSENSITIVE)
    private val AIRPORT = Pattern.compile("\\bt[1-3]\\b", Pattern.CASE_INSENSITIVE)
    private val LONG_TRIP = Pattern.compile("\\b([2-9][0-9]|[1-9][0-9]{2,})\\s*(?:km|kilometer)", Pattern.CASE_INSENSITIVE)
    private val SURGE = Pattern.compile("surge|bonus|boost|peak", Pattern.CASE_INSENSITIVE)
    private val NON_TRIP_PROMO = Pattern.compile(
        "\\b(?:earn\\s+up\\s+to|get\\s+up\\s+to|up\\s+to\\s*(?:₹|rs\\.?|inr)|win\\s*(?:up\\s+to\\s*)?(?:₹|rs\\.?|inr)|save\\s*(?:₹|rs\\.?|inr)|pay\\s*(?:₹|rs\\.?|inr)|more\\s+options|choose\\s+(?:a\\s+)?plan|select\\s+(?:a\\s+)?plan|(?:validity|plan)\\s+expired|(?:ad\\s+choices|exchange|deal|sponsored|advertisement|refer(?:ral)?|subscription|expire[sd]?|wallet|loan|emi|cashback|recharge|credit\\s+card|bill\\s+due|per\\s+(?:week|month)|weekly|monthly|incentive|deposit|penalty|simulator|leaderboard|insurance|challan|install|prize|jackpot|voucher|quest|guarantee)\\b)|कमाएं|कमाए|कमाई|बोनस|इंसेंटिव|वॉलेट|लक्ष्य|प्रोत्साहन|गारंटी|रिफर|वाउचर|कालबाह्य|वैधता|योजना|रिचार्ज|निवडा|चुन|चयन",
        Pattern.CASE_INSENSITIVE
    )
    private val HARD_AD_PROMO = Pattern.compile(
        "\\b(?:earn\\s+up\\s+to|get\\s+up\\s+to|ad\\s+choices|sponsored|advertisement|refer(?:ral)?\\s*&?\\s*earn|loan|emi\\b|credit\\s+card|leaderboard|install\\s+now|jackpot|exchange\\s+bike)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val HEADER_NON_FARE = Pattern.compile(
        "\\b(?:today(?:'s)?(?:\\s+earn(?:ing|ings)?)?|total\\s+earn(?:ing|ings)?|net\\s+earn(?:ing|ings)?|earnings?|balance|collected|payout|cash\\s+limit|due\\s+amount|withdraw|(?:wallet\\s+(?:balance|amount|cash|top\\s*-?\\s*up|limit)|(?:my|add\\s+to)\\s+wallet)|quest|target|bonus|incentive|guarantee)\\b|आजची\\s+कमाई|आज\\s+की\\s+कमाई|एकूण\\s+कमाई|कुल\\s+कमाई|बॅलन्स|बैलेंस|वॉलेट",
        Pattern.CASE_INSENSITIVE
    )
    private val CUSTOMER_EXTRA_BANNER = Pattern.compile(
        "\\b(?:customer\\s+added|added\\s+by\\s+customer|extra\\s+from\\s+customer)\\b",
        Pattern.CASE_INSENSITIVE
    )
    private val NOT_PLACE_WORD = Pattern.compile(
        "\\b(?:payment|exclusive|trip|away|fare|rating|verified|surge|included|toll|bonus|incentive|match|confirm|accept|decline|online|offline|per\\s+km|view\\s+all|bharattaxi|rapido|uber|ola|captain|bike|auto|cab|parcel|cash|upi|wallet|otp|recommended|sort\\s+by|old\\s+to\\s+new|new\\s+to\\s+old|high\\s+to\\s+low|low\\s+to\\s+high)\\b|/km",
        Pattern.CASE_INSENSITIVE
    )
    private val NON_PLACE_COUNT_BADGE = Pattern.compile(
        "^\\s*(?:[0-9]+\\s*(?:rides?|orders?|trips?)|(?:live|available|missed)\\s+[0-9]+)\\s*$",
        Pattern.CASE_INSENSITIVE
    )
    private val DATE_TIME_LINE = Pattern.compile(
        "^\\s*[0-9]{1,2}\\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\s+[0-9]{2,4}\\b.*|.*\\b[0-9]{1,2}:[0-9]{2}\\s*(?:am|pm)\\b.*",
        Pattern.CASE_INSENSITIVE
    )
    private val PICKUP_HEADER = Pattern.compile(
        "^(?:pick\\s*-?\\s*up|pickup\\s+location|pickup\\s+point|पिकअप)\\s*:?\\s*(.*)$",
        Pattern.CASE_INSENSITIVE
    )
    private val DROP_HEADER = Pattern.compile(
        "^(?:drop(?:\\s*-?\\s*(?:off|location|point))?|ड्रॉप)\\s*:?\\s*(.*)$",
        Pattern.CASE_INSENSITIVE
    )

    data class Trip(
        val fare: Double = -1.0,
        val displayedFarePerKm: Double = -1.0,
        val pickupKm: Double = -1.0,
        val tripKm: Double = -1.0,
        val pickupMin: Int = -1,
        val tripMin: Int = -1,
        val pickupAddr: String? = null,
        val dropAddr: String? = null,
        val airport: Boolean = false,
        val longTrip: Boolean = false,
        val surge: Boolean = false
    ) {
        val hasDistances: Boolean get() = pickupKm >= 0.0 && tripKm >= 0.0
    }

    fun isNonTripPromo(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return NON_TRIP_PROMO.matcher(text).find()
    }

    /** Matches explicit ad/loan/referral banners while allowing real trip cards that say Wallet/Bonus/Insured. */
    fun isHardAdPromo(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return HARD_AD_PROMO.matcher(text).find()
    }

    fun isHeaderNonFare(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return HEADER_NON_FARE.matcher(text).find()
    }

    fun normalize(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        var sb: StringBuilder? = null
        for (i in raw.indices) {
            val c = raw[i]
            if (c in '\u0966'..'\u096F') {
                if (sb == null) sb = StringBuilder(raw)
                sb.setCharAt(i, ('0'.code + (c.code - 0x0966)).toChar())
            }
        }
        val asciiDigits = sb?.toString() ?: raw
        if (!hasDevanagari(asciiDigits)) return asciiDigits
        return asciiDigits
            .replace(Regex("कि\\.?मी\\.?"), "km")
            .replace("किलोमीटर", "km")
            .replace(Regex("मिनिट(?:े|ं)?|मिनट|मिनटों|मिनीट"), "min")
            .replace(Regex("(?<=[0-9])(\\s*)(?:मि\\.?)(?![\\p{L}\\p{M}])"), "$1min")
            .replace(Regex("(?<=[0-9])(\\s*)(?:मीटर|मी\\.?)(?![\\p{L}\\p{M}])"), "$1m")
            .replace(Regex("(?<=[0-9])(\\s*)(?:तास|घंटा|घंटे|घण्टा|घण्टे)(?![\\p{L}\\p{M}])"), "$1hr")
    }

    private fun hasDevanagari(value: String): Boolean = value.any { it.code in 0x0900..0x097F }

    fun mergeSplitTokens(tokens: List<String>): List<String> {
        val merged = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val current = tokens[i].trim()
            if (CURRENCY_ONLY.matcher(current).matches() && i + 1 < tokens.size) {
                val next = tokens[i + 1].trim()
                if (NUMBER_ONLY.matcher(next).matches()) {
                    var combined = "₹$next"
                    if (i + 2 < tokens.size && RATE_ONLY.matcher(tokens[i + 2].trim()).matches()) {
                        combined += "/km"
                        i += 2
                    } else {
                        i += 1
                    }
                    merged.add(combined)
                } else if (NUMBER_RATE.matcher(next).matches()) {
                    merged.add("₹$next")
                    i += 1
                } else {
                    merged.add(tokens[i])
                }
            } else {
                merged.add(tokens[i])
            }
            i++
        }
        return merged
    }

    private fun joinSplitDistance(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val cur = lines[i]
            if (i + 1 < lines.size && OPEN_NUMBER.matcher(cur).matches() && UNIT_CLOSE.matcher(lines[i + 1]).matches()) {
                out.add("${cur.trim()} ${lines[i + 1].trim()}")
                i += 2
            } else {
                out.add(cur)
                i++
            }
        }
        return out
    }

    private fun buildNormalizedLines(rawTokens: List<String>): List<String> {
        val merged = mergeSplitTokens(rawTokens)
        val rawLines = ArrayList<String>(merged.size)
        for (token in merged) {
            val norm = normalize(token)
            for (part in norm.split('\n')) {
                val trimmed = part.trim()
                if (trimmed.isNotEmpty()) {
                    val lead = CHIP_LEAD.matcher(trimmed)
                    if (lead.matches()) {
                        lead.group(1)?.let { rawLines.add(it) }
                        val rest = lead.group(2)?.trim().orEmpty()
                        if (rest.isNotEmpty()) rawLines.add(rest)
                    } else {
                        rawLines.add(trimmed)
                    }
                }
            }
        }
        return joinSplitDistance(rawLines)
    }

    private fun extractLinePrice(lines: List<String>, i: Int): Double? {
        val line = lines[i]
        val prevLine = if (i > 0) lines[i - 1] else ""
        val prevTwoHasPrice = i >= 2 && PRICE.matcher(lines[i - 2]).find()
        val nextLine = if (i + 1 < lines.size) lines[i + 1] else ""
        val customerBanner = CUSTOMER_EXTRA_BANNER.matcher(line).find() ||
            (CUSTOMER_EXTRA_BANNER.matcher(prevLine).find() && !PRICE.matcher(prevLine).find())
        val headerContext = customerBanner ||
            HEADER_NON_FARE.matcher(line).find() ||
            (!prevTwoHasPrice && HEADER_NON_FARE.matcher(prevLine).find() && !PRICE.matcher(prevLine).find()) ||
            (HEADER_NON_FARE.matcher(nextLine).find() && !PRICE.matcher(nextLine).find())
        if (NON_TRIP_PROMO.matcher(line).find() || headerContext || PLUS_START.matcher(line).find()) {
            return null
        }
        val priceMatcher = PRICE.matcher(line)
        while (priceMatcher.find()) {
            if (!RATE_AFTER.matcher(line.substring(priceMatcher.end())).matches()) {
                val base = priceMatcher.group(1)?.replace(",", "")?.toDoubleOrNull()
                if (base != null && base in 5.0..4999.99) {
                    val candidate = base + extras(lines, i, line, priceMatcher.end())
                    return if (candidate < 5000.0) candidate else null
                }
            }
        }
        return null
    }

    /** Returns distinct base trip fares present in [rawTokens] so multi-card containers are detected. */
    fun distinctFares(rawTokens: List<String>): Set<Int> {
        val lines = buildNormalizedLines(rawTokens)
        val out = LinkedHashSet<Int>(4)
        for (i in lines.indices) {
            val candidate = extractLinePrice(lines, i)
            if (candidate != null && candidate >= 10.0) {
                out.add(candidate.toInt())
            }
        }
        return out
    }

    fun hasMultipleDistinctFares(rawTokens: List<String>): Boolean = distinctFares(rawTokens).size >= 2

    fun fareLooksWrong(fare: Double, tripKm: Double = -1.0): Boolean {
        if (!fare.isFinite()) return true
        if (fare > 20_000.0) return true
        if (tripKm <= 0.0) return fare > 5_000.0
        return fare > 1_500.0 && fare > tripKm * 120.0
    }

    fun parse(rawTokens: List<String>, acceptWords: Array<String>? = null): Trip {
        val lines = buildNormalizedLines(rawTokens)

        var fare = -1.0
        var farePerKm = -1.0
        val distances = ArrayList<Double>(2)
        val minutes = ArrayList<Int>(2)
        val distLineIndices = ArrayList<Int>(2)
        var airport = false
        var longTrip = false
        var surge = false

        for (i in lines.indices) {
            val line = lines[i]
            if (farePerKm < 0.0) {
                val rateMatcher = FARE_PER_KM.matcher(line)
                if (rateMatcher.find()) {
                    farePerKm = rateMatcher.group(1)?.replace(",", "")?.toDoubleOrNull() ?: -1.0
                }
            }
            val candidate = extractLinePrice(lines, i)
            if (candidate != null && candidate > fare) {
                fare = candidate
            }
            if (distances.size < 2) {
                val distMatcher = DIST.matcher(line)
                val sameAsPrevDistLine = i > 0 && line.equals(lines[i - 1], ignoreCase = true)
                while (distances.size < 2 && !sameAsPrevDistLine && distMatcher.find()) {
                    val value = distMatcher.group(1)?.toDoubleOrNull()
                    if (value != null) {
                        val km = if ("m".equals(distMatcher.group(2), ignoreCase = true)) value / 1000.0 else value
                        distances.add(km)
                        minutes.add(minutesIn(line))
                        distLineIndices.add(i)
                    }
                }
            }
            if (!airport) airport = line.contains("airport", ignoreCase = true) || AIRPORT.matcher(line).find()
            if (!longTrip) longTrip = LONG_TRIP.matcher(line).find()
            if (!surge) surge = SURGE.matcher(line).find()
        }

        val pickupKm = distances.getOrElse(0) { -1.0 }
        val tripKm = distances.getOrElse(1) { -1.0 }
        val pickupMin = minutes.getOrElse(0) { -1 }
        val tripMin = minutes.getOrElse(1) { -1 }
        if (tripKm >= 20.0) longTrip = true

        var pickupAddr: String? = null
        var dropAddr: String? = null
        if (distLineIndices.size == 2) {
            pickupAddr = extractAddress(lines, distLineIndices[0] + 1, distLineIndices[1], acceptWords)
            if (pickupAddr != null) {
                dropAddr = extractAddress(lines, distLineIndices[1] + 1, lines.size, acceptWords, exclude = pickupAddr)
            }
        }
        if (pickupAddr == null || dropAddr == null) {
            val labeled = extractLabeledPlaces(lines, acceptWords)
            if (pickupAddr == null) pickupAddr = labeled.first
            if (dropAddr == null && (pickupAddr == null || !labeled.second.equals(pickupAddr, ignoreCase = true))) {
                dropAddr = labeled.second
            }
        }
        if (pickupAddr == null && dropAddr == null) {
            val searchLines = if (distLineIndices.size == 2 && distLineIndices[1] + 1 < lines.size) {
                lines.subList(distLineIndices[1] + 1, lines.size)
            } else {
                lines
            }
            val guessed = guessPlaces(searchLines, acceptWords) ?: if (searchLines !== lines) guessPlaces(lines, acceptWords) else null
            if (guessed != null) {
                pickupAddr = guessed.first
                dropAddr = guessed.second
            }
        } else if (pickupAddr != null && dropAddr == null && distLineIndices.size == 2) {
            val tail = lines.subList((distLineIndices[1] + 1).coerceAtMost(lines.size), lines.size)
            val guessedTail = guessPlaces(tail, acceptWords, exclude = pickupAddr)
            if (guessedTail != null) {
                dropAddr = guessedTail.first
            }
        }
        if (pickupAddr != null && dropAddr != null && pickupAddr.equals(dropAddr, ignoreCase = true)) {
            dropAddr = null
        }

        return Trip(
            fare = fare,
            displayedFarePerKm = farePerKm,
            pickupKm = pickupKm,
            tripKm = tripKm,
            pickupMin = pickupMin,
            tripMin = tripMin,
            pickupAddr = pickupAddr,
            dropAddr = dropAddr,
            airport = airport,
            longTrip = longTrip,
            surge = surge
        )
    }

    private fun extractAddress(
        lines: List<String>,
        from: Int,
        to: Int,
        acceptWords: Array<String>?,
        exclude: String? = null
    ): String? {
        val sb = StringBuilder()
        var parts = 0
        var skipped = 0
        var idx = from
        val excludedNorm = exclude?.trim()
        while (idx < to && parts < 3) {
            val line = lines[idx].trim()
            if (excludedNorm != null && parts == 0 && line.equals(excludedNorm, ignoreCase = true)) {
                idx++
                continue
            }
            if (isAddress(line, acceptWords)) {
                if (parts > 0) {
                    sb.append(if (line.startsWith("-") || line.startsWith("–") || sb.last() == ',') " " else ", ")
                }
                sb.append(line)
                parts++
            } else if (parts > 0 || ++skipped > 5) {
                break
            }
            idx++
        }
        val res = sb.toString()
        if (res.isEmpty()) return null
        val clipped = if (res.length > 140) res.substring(0, 140) else res
        return if (excludedNorm != null && clipped.equals(excludedNorm, ignoreCase = true)) null else clipped
    }

    private fun extractLabeledPlaces(lines: List<String>, acceptWords: Array<String>?): Pair<String?, String?> {
        var pickup: String? = null
        var drop: String? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val pm = PICKUP_HEADER.matcher(line)
            if (pickup == null && pm.matches()) {
                val inline = pm.group(1)?.trim().orEmpty()
                pickup = if (inline.isNotEmpty() && isPlaceCandidate(inline, acceptWords, strictSingle = false)) {
                    inline.take(140)
                } else {
                    extractAddress(lines, i + 1, lines.size, acceptWords)
                }
                i++
                continue
            }
            val dm = DROP_HEADER.matcher(line)
            if (drop == null && dm.matches()) {
                val inline = dm.group(1)?.trim().orEmpty()
                drop = if (inline.isNotEmpty() && isPlaceCandidate(inline, acceptWords, strictSingle = false)) {
                    inline.take(140)
                } else {
                    extractAddress(lines, i + 1, lines.size, acceptWords)
                }
                i++
                continue
            }
            i++
        }
        return pickup to drop
    }

    private fun isPlaceCandidate(line: String, acceptWords: Array<String>?, strictSingle: Boolean): Boolean {
        if (!isAddress(line, acceptWords)) return false
        val words = line.split(Regex("\\s+")).size
        val hasComma = line.indexOf(',') >= 0
        if (strictSingle) {
            if (line.length < 10 || (!hasComma && words < 3)) return false
        } else {
            if (line.length < 5 || (!hasComma && words < 2 && line.length < 12)) return false
        }
        val lower = line.lowercase(Locale.ROOT)
        if (NOT_PLACE_WORD.matcher(lower).find()) return false
        if (OutcomeText.isPostAccept(line) || OutcomeText.isPending(line) || OutcomeText.isLost(line) ||
            isNonTripPromo(line) || isHeaderNonFare(line)
        ) {
            return false
        }
        return true
    }

    private fun guessPlaces(
        lines: List<String>,
        acceptWords: Array<String>?,
        exclude: String? = null
    ): Pair<String, String?>? {
        val found = ArrayList<String>(2)
        for (raw in lines) {
            val line = raw.trim()
            if (!isPlaceCandidate(line, acceptWords, strictSingle = false)) continue
            val clipped = if (line.length > 140) line.substring(0, 140) else line
            if (exclude != null && clipped.equals(exclude, ignoreCase = true)) continue
            if (found.any { it.equals(clipped, ignoreCase = true) }) continue
            found.add(clipped)
            if (found.size == 2) return found[0] to found[1]
        }
        if (found.size == 1 && isPlaceCandidate(found[0], acceptWords, strictSingle = true)) {
            return found[0] to null
        }
        return null
    }

    private fun isAddress(line: String, acceptWords: Array<String>?): Boolean {
        if (line.length < 3 || line.contains('₹') || !line.any { it.isLetter() }) return false
        if (STOPS.matcher(line).matches() || TRIP_CHIP.matcher(line).matches() ||
            NUMBER.matcher(line).matches() || DIST_START.matcher(line).matches() ||
            CHIP.matcher(line).matches() || NON_PLACE_COUNT_BADGE.matcher(line).matches() ||
            DATE_TIME_LINE.matcher(line).matches()
        ) {
            return false
        }
        val lower = line.lowercase(Locale.ROOT)
        if (lower == "pick up" || lower == "pickup" || lower == "pickup location" ||
            lower == "drop" || lower == "drop location" || lower.startsWith("drop to be updated") ||
            lower == "google map" || lower == "google maps" || lower == "google नकाशा" ||
            lower == "gmap" || lower == "map" || lower == "navi" || lower == "more options" ||
            lower == "map marker" || lower == "pin location" ||
            lower == "पिक-अप वर जा" || lower == "पिकअप वर जा" ||
            lower == "go to pickup" || lower == "go to drop" ||
            lower == "start ride" || lower == "reached pickup" ||
            lower == "navigate" || lower == "नेव्हिगेट" ||
            lower.contains("कालबाह्य") || lower.contains("वैधता") || lower.contains("योजना") ||
            lower.contains("रिचार्ज") || lower.startsWith("pay ") ||
            lower == "old to new" || lower == "new to old" ||
            lower == "high to low" || lower == "low to high" ||
            lower == "recommended for you" || lower == "nearest first" || lower == "farthest first" ||
            lower == "sort by" || lower == "live rides" || lower == "available rides" ||
            lower == "all rides" || lower == "missed rides" || lower == "no rides" ||
            lower == "जुन्यापासून नवीन" || lower == "नवीन ते जुने" ||
            lower == "ride helper" || lower == "ridehelper" ||
            lower.startsWith("ride helper ") || lower.startsWith("ridehelper ") ||
            lower.contains("another driver") || lower.contains("other driver") ||
            lower.contains("nmatched") || lower.contains("matched to") || lower.contains("matched with") ||
            lower.contains("no longer available") || lower.contains("already accepted") ||
            lower.contains("already taken") || lower.contains("request expired") ||
            lower.contains("offer expired") || lower.contains("finding trips") ||
            lower.contains("finding the best route") || lower.contains("you're online") ||
            lower.contains("you are online") ||
            lower.contains("decline") || lower.contains("reject") || lower.contains("cancel") ||
            lower.contains("category icon") || lower.contains("sub category") ||
            lower.contains("rated for") || lower.contains("ask play") ||
            lower.contains("important reminder") || lower.contains("review items") ||
            lower.contains("review soon") || lower.contains("action required") ||
            lower.contains("verify your") || lower.contains("take a photo") ||
            lower.contains("you're offline") || lower.contains("you are offline") ||
            lower.contains("ways to earn") || lower.contains("see driving") ||
            lower.startsWith("view all") || lower == "view >"
        ) {
            return false
        }
        if (line.length <= 14 && (lower.contains("confirm") || lower.contains("match") || lower.contains("accept"))) {
            return false
        }
        if (line.length <= 25 && acceptWords != null) {
            for (w in acceptWords) {
                val needle = w.trim().lowercase(Locale.ROOT)
                if (needle.isNotEmpty() && lower.contains(needle)) return false
            }
        }
        return true
    }

    private fun minutesIn(line: String): Int {
        var total = 0
        var matched = false
        val hr = HOURS.matcher(line)
        if (hr.find()) {
            total += (hr.group(1)?.toIntOrNull() ?: 0) * 60
            matched = true
        }
        val mn = MINS.matcher(line)
        if (mn.find()) {
            total += (mn.group(1)?.toIntOrNull() ?: 0)
            matched = true
        }
        return if (matched) total else -1
    }

    private fun extras(lines: List<String>, index: Int, line: String, matchEnd: Int): Double {
        var extra = 0.0
        val plusSameLine = PLUS_ANY.matcher(line)
        var pos = matchEnd
        while (plusSameLine.find(pos)) {
            extra += plusSameLine.group(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
            pos = plusSameLine.end()
        }
        var j = index + 1
        while (j < lines.size && j <= index + 4) {
            val next = lines[j].trim()
            val plusStart = PLUS_START.matcher(next)
            if (plusStart.find()) {
                extra += plusStart.group(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
                j++
            } else if (next == "+" && j + 1 < lines.size) {
                val amt = AMT_START.matcher(lines[j + 1])
                if (!amt.find()) break
                extra += amt.group(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
                j += 2
            } else {
                break
            }
        }
        return extra
    }
}

/** Recognizes post-accept confirmation, pending states, and lost/expired offer screens. */
object OutcomeText {
    private val LOST = arrayOf(
        "other driver has accepted", "another driver has accepted",
        "another driver matched", "another driver nmatched",
        "other driver matched", "other driver nmatched",
        "another driver has matched", "other driver has matched",
        "matched to another", "matched with another",
        "nmatched to", "someone else matched", "someone else accepted",
        "already accepted", "already been accepted",
        "already taken", "already been taken",
        "no longer available", "customer has cancelled", "customer has canceled",
        "booking has been cancelled", "booking has been canceled",
        "ride has been cancelled", "ride has been canceled",
        "request has expired", "request expired", "ride request expired",
        "offer expired", "missed this ride", "missed this order", "order missed",
        "unable to match", "didn't match", "did not match",
        "all requests are currently taken",
        "तुमची ऑर्डर चुकली", "ऑर्डर चुकली", "ऑर्डर मिस", "मिस्ड"
    )
    private val LOST_DRIVER_MATCH_RE = Regex(
        "(?:another|other)\\s+driver.*(?:n?match(?:ed)?|accept(?:ed)?|taken)"
    )
    private val PENDING = arrayOf(
        "confirming order", "confirming ride", "please wait", "assigning ride",
        "accepting", "accepting request", "accepting booking", "matching in progress",
        "स्वीकारत", "स्वीकार करत", "स्वीकार होत", "स्वीकार हो रहा", "स्वीकार किया जा रहा", "पुष्टी करत",
        "जुळत आहे", "जुळवत आहे", "मॅच होत आहे", "मैच हो रहा",
        "मैच किया जा रहा", "मिलान हो रहा", "मिलान जारी", "मैचिंग जारी"
    )
    private val POST_ACCEPT = arrayOf(
        "go to pickup", "arrived", "reached", "client located",
        "start ride", "start trip", "enter otp",
        "navigate to pickup", "send message to customer", "message to customer",
        "call customer", "picking up", "pin required", "start auto", "waybill",
        "open external navigation", "ask customer for the otp",
        "customer verified location",
        "ride accepted", "trip accepted", "booking accepted",
        "ride confirmed", "trip confirmed", "booking confirmed",
        "accepted successfully", "confirmed successfully",
        "captain assigned", "driver assigned", "booking success",
        "driver has been assigned", "you have been assigned", "ride has been assigned",
        "complete ride", "complete trip", "end ride", "end trip", "collect cash", "dropping off",
        "reached pickup", "arrived at drop",
        "cancel ride", "cancel trip", "contact customer",
        "heading to", "reached drop",
        "reach pickup", "i've arrived", "slide to arrive", "slide to start", "slide to complete",
        "ask for otp", "share otp", "verify otp", "customer otp", "4-digit otp", "4 digit otp",
        "cancel booking", "call rider", "cash collected", "rate customer", "rate rider",
        "turn right", "turn left", "pickup zone", "please dont cancel", "please don't cancel",
        "पिकअप वर जा", "पिकअपवर जा", "पिक-अप वर जा", "पिक-अपवर जा", "राईड सुरू", "ट्रिप सुरू", "ओटीपी",
        "ग्राहकाला कॉल", "पिकअप पर जाएं", "राइड शुरू", "यात्रा शुरू", "ग्राहक को कॉल",
        "ग्राहक स्थान", "रद्द करा", "डावीकडे वळा", "उजवीकडे वळा",
        "पिकअप पर पहुंचें", "पिकअपवर पोहोचा", "पहुंच गए", "पोहोचलो",
        "ओटीपी दर्ज करें", "ओटीपी टाका", "बुकिंग रद्द करें", "राइड रद्द करा"
    )
    private val ROUTE_WORDS = arrayOf(
        "finding the best route", "finding best route", "best route for you",
        "सर्वोत्तम मार्ग", "रस्ता शोधत"
    )

    fun isLost(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.ROOT)
        return LOST.any { lower.contains(it) } || LOST_DRIVER_MATCH_RE.containsMatchIn(lower)
    }

    fun isPending(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.ROOT)
        return PENDING.any { lower.contains(it) }
    }

    private val STRONG_POST_ACCEPT = arrayOf(
        "client located", "open external navigation", "go to pickup", "start ride", "start trip",
        "enter otp", "ask customer for the otp", "picking up", "pin required", "waybill",
        "slide to arrive", "slide to start", "slide to complete", "cancel ride", "cancel trip",
        "call customer", "call rider", "contact customer", "navigate to pickup", "ride accepted",
        "trip accepted", "booking accepted", "ride confirmed", "trip confirmed", "booking confirmed",
        "driver has been assigned", "you have been assigned", "ride has been assigned",
        "complete ride", "complete trip", "end ride", "end trip", "collect cash", "dropping off",
        "पिकअप वर जा", "पिकअपवर जा", "पिक-अप वर जा", "पिक-अपवर जा", "राईड सुरू", "ट्रिप सुरू", "ओटीपी टाका", "ओटीपी दर्ज करें"
    )

    fun isPostAccept(text: String?): Boolean {
        if (text.isNullOrBlank() || isLost(text)) return false
        val lower = text.lowercase(Locale.ROOT)
        return POST_ACCEPT.any { lower.contains(it) }
    }

    fun hasStrongPostAccept(lines: List<String>): Boolean {
        return lines.any { raw ->
            if (raw.isBlank() || isLost(raw)) false
            else {
                val lower = raw.lowercase(Locale.ROOT)
                STRONG_POST_ACCEPT.any { lower.contains(it) }
            }
        }
    }

    fun isRouteLine(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.ROOT)
        return ROUTE_WORDS.any { lower.contains(it) }
    }

    private val NON_OFFER_SCREEN_PHRASES = arrayOf(
        "booking cancelled", "booking canceled", "booking has been cancelled", "booking has been canceled",
        "why do you want to cancel", "customer asked me to cancel", "unable to contact",
        "select a reason", "cancel reason", "mobile data is off", "mobile data is disabled",
        "enable mobile data", "turn on mobile data", "please enable mobile data",
        "close sheet", "sheet icon", "pune_east_mc", "you are offline", "google map", "google maps",
        "google नकाशा", "गूगल मैप", "गूगल मानचित्र",
        "कालबाह्य", "वैधता संपली", "वैधता", "योजना सम्पूर्ण", "योजना चुन", "प्लान चुन", "संपूर्ण योजना",
        "रिचार्ज", "more options", "choose plan", "select plan", "choose a plan",
        "validity expired", "plan expired", "renew plan", "subscription",
        "keep right to stay", "keep left to stay", "head north", "head south", "head east", "head west",
        "confirming order", "ऑर्डरची पुष्टी करत आहे",
        "शीट बंद करा", "सर्व्हिस बंद करायची", "स्विच ऑफ करू",
        "missed this order", "order missed",
        "take a photo of yourself", "confirm it's your account", "confirm it’s your account",
        "verify your identity", "verify it's you", "selfie check",
        "battery is low", "draining fast", "connect charger", "try killing the apps",
        "battery optimization", "power saving mode", "turn on location", "gps is off",
        "category icon", "ola_logo", "important reminders", "review items soon",
        "तुमची ऑर्डर चुकली", "ऑर्डर चुकली", "मिस्ड",
        "बुकिंग रद्द झाली", "बुकिंग यशस्वीरित्या रद्द", "रद्द का करायचे",
        "बुकिंग रद्द हो गई", "रद्द करने का कारण",
        "मोबाइल डेटा अक्षम", "मोबाइल डेटा सक्षम", "मोबाइल डेटा चालू", "मोबाइल डेटा बंद",
        "कृपया मोबाइल डेटा",
        "मोबाईल डेटा अक्षम", "मोबाईल डेटा सक्षम", "मोबाईल डेटा चालू", "मोबाईल डेटा बंद",
        "मोबाईल डेटा", "कृपया मोबाईल डेटा"
    )

    fun isNonOfferScreen(lines: List<String>): Boolean {
        for (raw in lines) {
            if (raw.isBlank()) continue
            val lower = raw.lowercase(Locale.ROOT)
            if (NON_OFFER_SCREEN_PHRASES.any { lower.contains(it) }) return true
        }
        return false
    }

    fun buttonChangeIsProof(app: String, takenKey: String, key: String): Boolean =
        app != "Ola" && app != "Uber" && key.isNotEmpty() && takenKey == key

    fun placesAreProof(app: String, ageMs: Long): Boolean =
        app != "Uber" && (app != "Ola" || ageMs >= 2500L)

    fun looksLikeOffer(lines: List<String>, acceptWords: Array<String>): Boolean {
        for (raw in lines) {
            if (isPostAccept(raw)) continue
            val lower = raw.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty() || lower.length > 40) continue
            if (lower == "reject" || lower == "decline" || lower == "ignore" ||
                lower == "नाकार" || lower == "नाकारा" || lower == "अस्वीकार" || lower == "इनकार" || lower == "वगळा" ||
                lower.startsWith("accept in")
            ) {
                return true
            }
            for (word in acceptWords) {
                val needle = word.trim().lowercase(Locale.ROOT)
                if (needle.isNotEmpty() && (lower == needle || lower.startsWith("$needle "))) {
                    return true
                }
            }
        }
        return false
    }
}

/** Tap timing & retry policy modeled after Xacceptor's per-app behavior. */
object TapPolicy {
    const val GIVE_UP_MS = 12_000L
    const val UBER_BLIND_MS = 0L
    const val UBER_TAP_WINDOW_MS = 8_000L
    const val UBER_ONE_WAIT_MS = 0L
    const val UBER_ONE_BACKUPS = 4
    val UBER_ONE_GAPS_MS = longArrayOf(10L, 26L, 60L, 130L)
    val RAPIDO_SPOTS = arrayOf(
        intArrayOf(0, 0), intArrayOf(-25, 0), intArrayOf(25, 0),
        intArrayOf(-12, -15), intArrayOf(12, 15), intArrayOf(-35, 10),
        intArrayOf(35, -10), intArrayOf(-6, 20), intArrayOf(6, -20)
    )
    val RAPIDO_HOLDS = intArrayOf(12, 18, 12, 30, 15, 12, 40, 18, 12)

    val UBER_SWEEP = intArrayOf(0, -1, 1, 0, -2, 2)

    @Volatile private var remoteCfg = RemoteSpeedConfig.defaults()

    fun applyRemote(cfg: RemoteSpeedConfig) {
        val safe = cfg.clamped()
        remoteCfg = safe
        UBER_ONE_GAPS_MS[0] = safe.uberBackup1Ms
    }

    fun resetDefaults() {
        applyRemote(RemoteSpeedConfig.defaults())
    }

    fun touchApp(app: String): Boolean = app != "Rapido"

    fun gapFor(app: String): Long = when (app) {
        "Uber" -> remoteCfg.uberGapMs
        "Rapido" -> remoteCfg.rapidoGapMs
        "Ola" -> remoteCfg.olaGapMs
        "BharatTaxi" -> remoteCfg.btGapMs
        else -> 400L
    }

    fun maxTaps(app: String): Int = when (app) {
        "Uber" -> remoteCfg.uberMaxTaps
        "Rapido" -> remoteCfg.rapidoMaxTaps
        "Ola" -> remoteCfg.olaMaxTaps
        "BharatTaxi" -> remoteCfg.btMaxTaps
        else -> 6
    }

    fun holdFor(app: String): Int = when (app) {
        "Uber" -> remoteCfg.uberHoldMs
        "Ola" -> remoteCfg.olaHoldMs
        "Rapido" -> remoteCfg.rapidoHoldMs
        "BharatTaxi" -> remoteCfg.btHoldMs
        else -> 35
    }

    private fun words(value: String): String {
        val folded = ButtonText.fold(value)
        val sb = StringBuilder(folded.length)
        var lastSpace = false
        for (c in folded) {
            val mapped = if (c.isDigit() || c in "():·•,.|-") ' ' else c
            if (mapped == ' ') {
                if (!lastSpace && sb.isNotEmpty()) sb.append(' ')
                lastSpace = true
            } else {
                sb.append(mapped)
                lastSpace = false
            }
        }
        return sb.toString().trim()
    }
}

/** Picks the Reject / Decline / × / − node inside an offer card while avoiding Accept, Cancel, or fare/km text. */
object DeclinePick {
    private val WORDS = arrayOf(
        "reject", "decline", "dismiss", "ignore", "skip", "no thanks", "not interested", "pass",
        "नाकार", "नाकारा", "अस्वीकार", "इनकार", "close", "बंद"
    )
    private val WORD_PATTERNS = WORDS.map { w ->
        w to Regex("(?<![\\p{L}\\p{N}])${Regex.escape(w)}(?![\\p{L}\\p{N}])")
    }
    private val STRICT_CONTROL_WORDS = setOf("pass", "close")

    private fun isDeclineWordMatch(lower: String, clickable: Boolean): Boolean {
        if (lower.isEmpty() || lower.length > 36) return false
        for ((word, pattern) in WORD_PATTERNS) {
            if (lower == word) return true
            if (word in STRICT_CONTROL_WORDS && !clickable) continue
            if (pattern.containsMatchIn(lower)) return true
        }
        return false
    }
    private val ID_WORDS = arrayOf(
        "reject", "decline", "dismiss", "ignore", "skip", "close", "cross", "btn_x", "iv_x",
        "cancel_offer", "32e5d85e", "dispatch_reject_tap"
    )
    private val GLYPHS = arrayOf("×", "✕", "✖", "✗", "✘", "x", "❌", "╳")
    private val MINUS = arrayOf("−", "–", "—", "-", "➖", "⊝", "⊖")

    data class Node(
        val text: String = "",
        val desc: String = "",
        val id: String = "",
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val clickable: Boolean = false,
        val visible: Boolean = true
    ) {
        val w: Int get() = right - left
        val h: Int get() = bottom - top
        val cx: Int get() = (left + right) / 2
        val cy: Int get() = (top + bottom) / 2
    }

    fun pick(nodes: List<Node>, accept: Node, density: Float, acceptWords: Array<String>): Int {
        if (nodes.isEmpty()) return -1
        val bounds = cardBounds(accept, nodes, density)
        var bestIdx = -1
        var bestRank = Int.MAX_VALUE
        var bestDist = Long.MAX_VALUE

        for (i in nodes.indices) {
            val n = nodes[i]
            if (!n.visible || n.w <= 0 || n.h <= 0) continue
            if (!inside(n, bounds, (8f * density).toInt()) || overlaps(n, accept)) continue
            val combined = "${n.text} ${n.desc}".trim()
            val lower = combined.lowercase(Locale.ROOT)
            if (lower.contains('₹') || lower.matches(Regex(".*\\d.*km.*"))) continue
            if (acceptWords.any { it.isNotBlank() && ButtonText.matches(combined, it) } ||
                lower.contains("cancel") || lower.contains("रद्द")
            ) continue

            val beside = besideAccept(n, accept, density)
            val rank = when {
                isDeclineWordMatch(lower, n.clickable) -> 0
                ID_WORDS.any { idw -> n.id.lowercase(Locale.ROOT).contains(idw) } -> 1
                GLYPHS.any { g -> n.text.trim().equals(g, true) || n.desc.trim().equals(g, true) } -> 2
                beside && MINUS.any { m -> n.text.trim() == m || n.desc.trim() == m } -> 2
                combined.isEmpty() && beside && n.clickable -> 3
                combined.isEmpty() && beside -> 4
                else -> continue
            }
            if (rank >= 2 && n.w > 120f * density) continue
            val dx = (bounds[2] - n.cx).toLong()
            val dy = (n.cy - bounds[1]).toLong()
            val dist = if (beside) 0L else dx * dx + dy * dy
            if (rank < bestRank || (rank == bestRank && dist < bestDist)) {
                bestRank = rank
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun besideAccept(n: Node, accept: Node, d: Float): Boolean {
        val w = n.w.toFloat()
        val h = n.h.toFloat()
        if (w < 18f * d || h < 18f * d || w > 90f * d || h > 90f * d) return false
        val ratio = w / h
        if (ratio < 0.6f || ratio > 1.67f) return false
        val cy = n.cy.toFloat()
        val pad = 8f * d
        return cy >= accept.top - pad && cy <= accept.bottom + pad &&
            n.right <= accept.left + 4f * d && (accept.left - n.right) <= 140f * d
    }

    private fun cardBounds(accept: Node, nodes: List<Node>, d: Float): IntArray {
        val left = maxOf(0, accept.left - (260f * d).toInt())
        val top = maxOf(0, accept.top - (460f * d).toInt())
        val right = accept.right + (40f * d).toInt()
        val bottom = accept.bottom + (24f * d).toInt()
        var minL = accept.left
        var minT = accept.top
        var maxR = accept.right
        var maxB = accept.bottom
        for (n in nodes) {
            if (!n.visible || n.w <= 0 || n.h <= 0) continue
            if (n.left >= left && n.top >= top && n.right <= right && n.bottom <= bottom &&
                (n.text.isNotBlank() || n.desc.isNotBlank() || n.clickable)
            ) {
                if (n.left < minL) minL = n.left
                if (n.top < minT) minT = n.top
                if (n.right > maxR) maxR = n.right
                if (n.bottom > maxB) maxB = n.bottom
            }
        }
        return intArrayOf(minL, minT, maxR, maxB)
    }

    private fun inside(n: Node, b: IntArray, pad: Int): Boolean =
        n.cx >= b[0] - pad && n.cx <= b[2] + pad && n.cy >= b[1] - pad && n.cy <= b[3] + pad

    private fun overlaps(a: Node, b: Node): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
}

/**
 * Multilingual fuzzy place matcher (English, Hindi, Marathi + 1-edit typo tolerance)
 * for Go-To Area / Drop Location filtering.
 */
object PlaceMatch {
    fun matchesTrip(pickupAddr: String?, dropAddr: String?, lines: List<String>, targets: Array<String>): Boolean {
        if (targets.isEmpty()) return true
        // When drop address is parsed, match strictly against drop only (never pickup).
        if (!dropAddr.isNullOrBlank()) {
            return match(dropAddr, targets) != null
        }
        // If only pickup was parsed (drop missing), never fall back to pickup or full-card lines.
        if (!pickupAddr.isNullOrBlank()) {
            val pickupHead = pickupAddr.split(',').firstOrNull()?.trim().orEmpty()
            val afterPickup = if (pickupHead.length >= 4) {
                val idx = lines.indexOfLast { it.contains(pickupHead, ignoreCase = true) }
                if (idx >= 0 && idx + 1 < lines.size) lines.subList(idx + 1, lines.size) else emptyList()
            } else {
                emptyList()
            }
            for (line in afterPickup) {
                if (line.length >= 4 && !line.equals(pickupAddr, ignoreCase = true) && match(line, targets) != null) {
                    return true
                }
            }
            return false
        }
        for (line in lines) {
            if (line.length >= 4 && match(line, targets) != null) return true
        }
        return false
    }

    fun match(text: String?, targets: Array<String>): String? {
        if (text.isNullOrBlank() || targets.isEmpty()) return null
        val words = skeletonWords(text)
        if (words.isEmpty()) return null
        val plainText = " ${plain(roman(text))} "
        for (target in targets) {
            val t = target.trim()
            if (t.isEmpty()) continue
            val targetSkel = collapse(skeletonWords(t).joinToString(""))
            if (targetSkel.length < 2) {
                val p = plain(roman(t))
                if (p.length >= 3 && plainText.contains(" $p ")) return target
                continue
            }
            for (i in words.indices) {
                val sb = StringBuilder()
                for (j in 0 until 4) {
                    if (i + j >= words.size) break
                    sb.append(words[i + j])
                    val cand = collapse(sb.toString())
                    if (cand == targetSkel) return target
                    if (targetSkel.length >= 4 && cand.length >= 4 && oneEdit(cand, targetSkel)) return target
                    if (cand.length > targetSkel.length + 1) break
                }
            }
        }
        return null
    }

    private fun skeletonWords(raw: String): List<String> {
        val rom = roman(raw.lowercase(Locale.ROOT))
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (c in rom) {
            if (c.isLetterOrDigit()) {
                cur.append(c)
            } else if (cur.isNotEmpty()) {
                out.add(skeleton(cur.toString()))
                cur.setLength(0)
            }
        }
        if (cur.isNotEmpty()) out.add(skeleton(cur.toString()))
        return out.filter { it.isNotEmpty() }
    }

    private fun skeleton(word: String): String {
        val sb = StringBuilder(word.length)
        for (i in word.indices) {
            val c = word[i]
            val mapped = when (c) {
                'q' -> 'k'
                'z' -> 's'
                'w' -> 'v'
                else -> c
            }
            if (i == 0 || mapped !in "aeiouy") {
                if (sb.isEmpty() || sb.last() != mapped) sb.append(mapped)
            }
        }
        return sb.toString()
    }

    private fun collapse(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (sb.isEmpty() || sb.last() != c) sb.append(c)
        }
        return sb.toString()
    }

    private fun plain(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun oneEdit(a: String, b: String): Boolean {
        val la = a.length
        val lb = b.length
        if (kotlin.math.abs(la - lb) > 1) return false
        var i = 0; var j = 0; var diff = 0
        while (i < la && j < lb) {
            if (a[i] == b[j]) {
                i++; j++
            } else {
                if (++diff > 1) return false
                if (la > lb) i++ else if (lb > la) j++ else { i++; j++ }
            }
        }
        if (i < la || j < lb) diff++
        return diff <= 1
    }

    private fun roman(s: String): String {
        if (!s.any { it.code in 0x0900..0x097F }) return s
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(
                when (c) {
                    'अ', 'आ', 'ा' -> "a"
                    'इ', 'ई', 'ि', 'ी' -> "i"
                    'उ', 'ऊ', 'ु', 'ू' -> "u"
                    'ए', 'ऐ', 'े', 'ै' -> "e"
                    'ओ', 'औ', 'ो', 'ौ' -> "o"
                    'क', 'ख' -> "k"
                    'ग', 'घ' -> "g"
                    'च', 'छ' -> "ch"
                    'ज', 'झ' -> "j"
                    'ट', 'ठ', 'त', 'थ' -> "t"
                    'ड', 'ढ', 'द', 'ध' -> "d"
                    'ण', 'न', 'ं' -> "n"
                    'प', 'फ' -> "p"
                    'ब', 'भ' -> "b"
                    'म' -> "m"
                    'य' -> "y"
                    'र' -> "r"
                    'ल', 'ळ' -> "l"
                    'व' -> "v"
                    'श', 'ष', 'स' -> "s"
                    'ह' -> "h"
                    '्' -> ""
                    else -> c.toString()
                }
            )
        }
        return sb.toString()
    }
}

/** Multi-card concurrent offer deduplication keyed by app, fare, distances, and address prefixes. */
object DuplicateDetector {
    private val last = HashMap<String, Long>()

    fun key(
        app: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        pickupAddr: String? = null,
        dropAddr: String? = null
    ): String {
        fun head(s: String?) = s.orEmpty().let { if (it.length > 24) it.substring(0, 24) else it }
        return "$app|${fare.toInt()}|$pickupKm|$tripKm|${head(pickupAddr)}|${head(dropAddr)}"
    }

    @Synchronized
    fun isDuplicate(key: String, nowMs: Long, windowSec: Int = 30): Boolean {
        val it = last.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value > 600_000L) it.remove()
        }
        if (windowSec <= 0) return false
        val prev = last.put(key, nowMs)
        return prev != null && (nowMs - prev) < windowSec * 1000L
    }

    @Synchronized
    fun clear() {
        last.clear()
    }
}

/** Matches pickup/drop address phrases on post-card screens as secondary booking confirmation proof. */
object AddressEvidence {
    fun norm(value: String?): String {
        if (value == null) return ""
        val sb = StringBuilder(value.length)
        var lastSpace = true
        for (ch in value) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch.lowercaseChar())
                lastSpace = false
            } else if (!lastSpace) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trimEnd()
    }

    fun phrases(addr: String?): List<String> {
        val out = ArrayList<String>(2)
        if (addr == null) return out
        val parts = addr.split(',')
        if (parts.isEmpty()) return out
        val first = norm(parts[0])
        if (first.length >= 8) out.add(first)
        if (parts.size >= 2) {
            val pair = norm("${parts[0]} ${parts[1]}")
            if (pair.length >= 14) out.add(pair)
        }
        return out
    }

    fun found(pickupAddr: String?, dropAddr: String?, lines: List<String>?): Boolean {
        if (lines.isNullOrEmpty()) return false
        val targets = ArrayList<String>(4).apply {
            addAll(phrases(pickupAddr))
            addAll(phrases(dropAddr))
        }
        if (targets.isEmpty()) return false
        for (line in lines) {
            val n = norm(line)
            if (n.isEmpty()) continue
            if (targets.any { n.contains(it) }) return true
        }
        return false
    }
}

/** Parses and ranks Rapido multi-order sidebar tabs so eligible higher-fare queued orders are selected automatically. */
object RapidoTabRanker {
    data class TabCandidate(val index: Int, val key: String, val fare: Double)

    fun tabFare(texts: List<String>): Double {
        if (texts.isEmpty() || texts.none { it.contains('₹') || it.contains("rs", ignoreCase = true) }) {
            return -1.0
        }
        return RideParser.parse(texts).fare
    }

    fun pickNext(
        tabs: List<TabCandidate>,
        triedAtMs: Map<String, Long>,
        nowMs: Long,
        minFareOk: (Double) -> Boolean,
        cooldownMs: Long = 1_200L,
        minExclusiveFare: Double = -1.0
    ): TabCandidate? {
        return tabs.asSequence()
            .filter { it.fare >= 10.0 && it.fare > minExclusiveFare && minFareOk(it.fare) }
            .filter {
                val prev = triedAtMs[it.key] ?: 0L
                prev <= 0L || nowMs - prev > cooldownMs
            }
            .maxByOrNull { it.fare }
    }
}
