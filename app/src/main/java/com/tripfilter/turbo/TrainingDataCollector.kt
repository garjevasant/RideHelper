package com.vasant.cab

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Privacy-safe, append-only training samples for the local AI lab.
 * Addresses, customer names, ride IDs and tokens are intentionally excluded.
 */
object TrainingDataCollector {
    private const val DIR = "training"
    private const val FILE = "ride_training.jsonl"
    private const val MAX_BYTES = 2L * 1024L * 1024L

    fun append(
        context: Context,
        app: String,
        pkg: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        state: String,
        reason: String,
        queueMs: Long,
        scanMs: Long,
        dispatchMs: Long,
        tapVia: String,
        buttonId: String,
        buttonText: String,
        buttonBounds: String,
        helperAvailable: Boolean
    ) {
        runCatching {
            val dir = File(context.applicationContext.filesDir, DIR)
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, FILE)
            if (out.exists() && out.length() > MAX_BYTES) {
                val old = out.readLines().takeLast(500)
                out.writeText(old.joinToString("\n") + if (old.isNotEmpty()) "\n" else "")
            }
            val json = sample(
                app, pkg, fare, pickupKm, tripKm, state, reason, queueMs, scanMs,
                dispatchMs, tapVia, buttonId, buttonText, buttonBounds, helperAvailable
            )
            out.appendText(json.toString() + "\n")
        }
    }

    /** Builds the same sanitized object used by local JSONL and Firebase upload. */
    fun sample(
        app: String,
        pkg: String,
        fare: Double,
        pickupKm: Double,
        tripKm: Double,
        state: String,
        reason: String,
        queueMs: Long,
        scanMs: Long,
        dispatchMs: Long,
        tapVia: String,
        buttonId: String,
        buttonText: String,
        buttonBounds: String,
        helperAvailable: Boolean
    ): JSONObject {
        val cal = Calendar.getInstance()
        val cleanReason = reason.replace(Regex("\\s+"), " ").trim().take(240)
        val cleanText = buttonText.replace(Regex("\\s+"), " ").trim().take(40)
        return JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("app", app.take(24))
            .put("package", pkg.take(80))
            .put("fare", fare.coerceAtLeast(0.0))
            .put("pickupKm", pickupKm)
            .put("tripKm", tripKm)
            .put("hour", cal.get(Calendar.HOUR_OF_DAY))
            .put("vehicleType", vehicleType(app))
            .put("outcome", state.take(16))
            .put("reason", cleanReason)
            .put("queueMs", queueMs.coerceAtLeast(0L))
            .put("scanMs", scanMs.coerceAtLeast(0L))
            .put("dispatchMs", dispatchMs.coerceAtLeast(0L))
            .put("tapVia", tapVia.take(40))
            .put("buttonId", buttonId.take(80))
            .put("buttonText", cleanText)
            .put("buttonBounds", buttonBounds.take(80))
            .put("helperAvailable", helperAvailable)
            .put("device", Build.MODEL.take(60))
            .put("api", Build.VERSION.SDK_INT)
    }

    private fun vehicleType(app: String): String = when (app) {
        "Rapido" -> "bike_or_auto"
        "Ola" -> "ola_driver"
        "Uber" -> "cab"
        else -> "unknown"
    }
}
