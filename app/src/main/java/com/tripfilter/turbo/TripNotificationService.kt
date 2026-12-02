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
        sbn.notification.actions?.forEach { action ->
            val label = action.title?.toString().orEmpty()
            if (!acceptSent &&
                ButtonText.isAccept(label, keywords) &&
                TurboRuntime.tryClaimTrip(sbn.packageName, trip.fare, trip.pickupKm, trip.displayedFarePerKm)
            ) {
                runCatching {
                    action.actionIntent.send()
                    acceptSent = true
                }
            }
        }
        if (!acceptSent) {
            // Wake AccessibilityService immediately so the incoming card is filtered & acted on with 0ms wait.
            TripAccessibilityService.requestImmediateScan(sbn.packageName)
            // A content intent only opens the offer; AccessibilityService handles clicking Accept.
            runCatching { sbn.notification.contentIntent?.send() }
        }
        if (acceptSent) {
            val elapsed = SystemClock.elapsedRealtime() - started
            RideStore.get(this).recordOffer(
                TurboRuntime.appName(sbn.packageName),
                trip,
                "TAPPED",
                "Notification Accept triggered (${elapsed}ms)",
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
