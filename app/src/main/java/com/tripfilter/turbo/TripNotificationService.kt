package com.vasant.cab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat

open class TripNotificationService : NotificationListenerService() {
    override fun onCreate() {
        super.onCreate()
        if (PaytmNotificationParser.canReadPaytm(this)) {
            AdminSoundBox.warmUp(this)
            AdminSoundBoxService.sync(this)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        TurboRuntime.lastError = ""
        if (PaytmNotificationParser.canReadPaytm(this)) {
            AdminSoundBox.warmUp(this)
            AdminSoundBoxService.sync(this)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        runCatching {
            requestRebind(ComponentName(this, com.core.helper.NoticeBridgeService::class.java))
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (PaytmNotificationParser.canReadPaytm(this)) {
            handleAdminPaytmNotification(sbn)
            return
        }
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
        if (!hasAcceptAction && (OutcomeText.hasStrongPostAccept(lines) || lines.any { OutcomeText.isPostAccept(it) })) {
            if (TurboRuntime.hasPendingAcceptance(sbn.packageName)) {
                TripAccessibilityService.confirmFromNotification(this, sbn.packageName)
            }
            return
        }
        if (!hasAcceptAction && RideParser.isNonTripPromo(combinedText)) return
        val trip = RideParser.parse(lines, keywords)
        if (!TurboRuntime.shouldAccept(
                sbn.packageName,
                trip.fare,
                trip.pickupKm,
                trip.airport,
                trip.longTrip,
                trip.surge,
                trip.displayedFarePerKm,
                trip.tripKm
            )
        ) {
            if (trip.fare >= 0.0 && (hasAcceptAction || trip.hasDistances)) {
                RideStore.get(this).recordOffer(
                    TurboRuntime.appName(sbn.packageName),
                    trip,
                    "SKIPPED",
                    TurboRuntime.skipReason(sbn.packageName, trip.fare, trip.pickupKm, trip.tripKm, trip.displayedFarePerKm)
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
                TurboRuntime.tryClaimTrip(sbn.packageName, trip)) {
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
            if (trip.fare >= 0.0 && (trip.hasDistances || hasAcceptAction)) {
                val appLabel = TurboRuntime.appName(sbn.packageName)
                val rideId = RideStore.get(this).recordOffer(appLabel, trip, "ALERT", "Offer notification alert")
                postOfferQuickAlert(sbn.packageName, appLabel, trip, rideId)
            }
            // Open first; scanning before this can inspect the previous screen and miss the offer.
            runCatching { sbn.notification.contentIntent?.send() }
            TripAccessibilityService.requestImmediateScan(sbn.packageName)
        }
        if (acceptSent) {
            val elapsed = SystemClock.elapsedRealtime() - started
            val notifRideId = RideStore.get(this).recordOffer(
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
                elapsed,
                rideId = notifRideId,
                pickupAddr = trip.pickupAddr,
                dropAddr = trip.dropAddr
            )
            TurboForegroundService.refreshEnhanced(this)
        }
    }

    private fun postOfferQuickAlert(pkg: String, appLabel: String, trip: RideParser.Trip, rideId: Long) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "ride_offer_alerts"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(channelId, "Ride Offer Alerts", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val tookIntent = Intent(this, RideActionReceiver::class.java).apply {
                action = RideActionReceiver.ACTION_TOOK
                putExtra(RideActionReceiver.EXTRA_NOTIF_ID, 7201)
                putExtra(RideActionReceiver.EXTRA_RIDE_ID, rideId)
                putExtra(RideActionReceiver.EXTRA_PKG, pkg)
                putExtra(RideActionReceiver.EXTRA_APP, appLabel)
                putExtra(RideActionReceiver.EXTRA_FARE, trip.fare)
            }
            val skipIntent = Intent(this, RideActionReceiver::class.java).apply {
                action = RideActionReceiver.ACTION_SKIP
                putExtra(RideActionReceiver.EXTRA_NOTIF_ID, 7201)
                putExtra(RideActionReceiver.EXTRA_RIDE_ID, rideId)
                putExtra(RideActionReceiver.EXTRA_PKG, pkg)
                putExtra(RideActionReceiver.EXTRA_APP, appLabel)
                putExtra(RideActionReceiver.EXTRA_FARE, trip.fare)
            }
            val tookPi = PendingIntent.getBroadcast(this, 7202, tookIntent, flags)
            val skipPi = PendingIntent.getBroadcast(this, 7203, skipIntent, flags)
            val details = buildString {
                if (trip.pickupKm >= 0.0) append("${trip.pickupKm} km pickup")
                if (trip.tripKm > 0.0) {
                    if (isNotEmpty()) append(" · ")
                    append("${trip.tripKm} km trip")
                }
            }.ifBlank { "Tap I took it or Skip" }
            val notif = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_stat_helper)
                .setContentTitle("$appLabel ₹${trip.fare.toInt()} offer")
                .setContentText(details)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .addAction(0, "I took it", tookPi)
                .addAction(0, "Skip", skipPi)
                .build()
            nm.notify(7201, notif)
        }
    }

    private fun handleAdminPaytmNotification(sbn: StatusBarNotification) {
        if (!PaytmNotificationParser.isPhonePePackage(sbn.packageName)) return
        AdminSoundBoxService.sync(this)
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
        val postedAt = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val event = PaytmNotificationParser.parseIncomingCredit(sbn.packageName, lines, postedAt) ?: return
        PaytmPaymentStore.recordCredit(this, event)
    }
}
