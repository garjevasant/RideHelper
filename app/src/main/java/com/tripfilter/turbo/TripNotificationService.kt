package com.vasant.cab

import android.app.Notification
import android.content.ComponentName
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

open class TripNotificationService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        TurboRuntime.lastError = ""
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        runCatching {
            requestRebind(ComponentName(this, com.core.helper.NoticeBridgeService::class.java))
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!TurboRuntime.enabled || TurboRuntime.pause || TurboRuntime.upiSafetyPaused || !TurboRuntime.isTarget(sbn.packageName)) return
        val extras = sbn.notification.extras ?: return
        val lines = listOf(
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT
        ).mapNotNull { key ->
            extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }
        }
        if (lines.isEmpty()) return

        val keywords = TurboRuntime.effectiveKeywordsFor(sbn.packageName)
        val hasAcceptAction = sbn.notification.actions?.any {
            ButtonText.isAccept(it.title?.toString().orEmpty(), keywords)
        } == true
        val combinedText = lines.joinToString(" ")
        if (!hasAcceptAction && (RideParser.isNonTripPromo(combinedText) ||
                OutcomeText.hasStrongPostAccept(lines) ||
                lines.any { OutcomeText.isPostAccept(it) })
        ) return
        val trip = RideParser.parse(lines, keywords)
        if (!TurboRuntime.shouldAccept(
                sbn.packageName,
                trip.fare,
                trip.pickupKm,
                trip.airport,
                trip.longTrip,
                trip.surge,
                trip.displayedFarePerKm
            )
        ) {
            if (trip.fare >= 0.0 && (hasAcceptAction || trip.hasDistances)) {
                RideStore.get(this).recordOffer(
                    TurboRuntime.appName(sbn.packageName),
                    trip,
                    "SKIPPED",
                    "Notification below minimum fare"
                )
            }
            return
        }

        val started = SystemClock.elapsedRealtime()
        var acceptSent = false
        val actions = sbn.notification.actions.orEmpty()
        for (action in actions) {
            val label = action.title?.toString().orEmpty()
            if (ButtonText.isAccept(label, keywords) &&
                TurboRuntime.tryClaimTrip(sbn.packageName, trip.fare, trip.pickupKm, trip.displayedFarePerKm)) {
                val sent = runCatching {
                    action.actionIntent.send()
                    true
                }.getOrDefault(false)
                if (sent) {
                    acceptSent = true
                    break
                }
                // A failed notification action must not suppress the accessibility fallback.
                TurboRuntime.clearTripClaim()
            }
        }
        if (!acceptSent) {
            // Open first; scanning before this can inspect the previous screen and miss the offer.
            runCatching { sbn.notification.contentIntent?.send() }
            TripAccessibilityService.requestImmediateScan(sbn.packageName)
        }
        if (acceptSent) {
            val elapsed = SystemClock.elapsedRealtime() - started
            RideStore.get(this).recordOffer(
                TurboRuntime.appName(sbn.packageName),
                trip,
                "TAPPED",
                "Notification action dispatch (${elapsed}ms from handler start; confirmation pending)",
                elapsed
            )
            TurboRuntime.lastSpeedMs = elapsed
            TurboRuntime.lastFare = trip.fare
            TurboRuntime.lastEventAt = SystemClock.elapsedRealtime()
            TurboRuntime.armPendingAcceptance(
                sbn.packageName,
                trip.fare,
                trip.pickupKm,
                trip.displayedFarePerKm,
                elapsed
            )
            TurboForegroundService.refreshEnhanced(this)
        }
    }
}
