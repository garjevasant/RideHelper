package com.vasant.cab

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** Handles "I took it" and "Skip" quick actions on offer alert notifications. */
class RideActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 7201)
        val rideId = intent.getLongExtra(EXTRA_RIDE_ID, -1L)
        val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
        val appLabel = intent.getStringExtra(EXTRA_APP).orEmpty().ifBlank { TurboRuntime.appName(pkg) }
        val fare = intent.getDoubleExtra(EXTRA_FARE, 0.0)

        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(notifId)
        }

        when (action) {
            ACTION_TOOK -> {
                if (rideId > 0L) {
                    RideStore.get(context).updateState(rideId, "ACCEPTED", "Confirmed via alert action", 0L)
                }
                if (pkg.isNotBlank()) {
                    TurboRuntime.confirmPendingAcceptance(pkg, context)
                }
                FloatingOverlayController.notifyRideAccepted()
                Toast.makeText(context, "$appLabel ₹${fare.toInt()} marked accepted", Toast.LENGTH_SHORT).show()
            }
            ACTION_SKIP -> {
                if (rideId > 0L) {
                    RideStore.get(context).updateState(rideId, "SKIPPED", "Skipped via alert action", 0L)
                }
                if (pkg.isNotBlank()) {
                    TurboRuntime.clearPendingAcceptance(pkg)
                }
                TurboRuntime.clearTripClaim()
                Toast.makeText(context, "$appLabel offer skipped", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val ACTION_TOOK = "com.vasant.cab.ACTION_TOOK_RIDE"
        const val ACTION_SKIP = "com.vasant.cab.ACTION_SKIP_RIDE"
        const val EXTRA_NOTIF_ID = "notif_id"
        const val EXTRA_RIDE_ID = "ride_id"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_APP = "app"
        const val EXTRA_FARE = "fare"
    }
}
