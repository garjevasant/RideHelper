package com.vasant.cab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

open class TurboBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TurboRuntime.load(context)
        runCatching { Helper.init(context) }
        if (!TurboRuntime.enabled && !Helper.paired()) return
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, com.core.helper.BackgroundKeepService::class.java))
        }
    }

    companion object { const val ACTION_RECOVER = "com.vasant.cab.RECOVER_TURBO" }
}
