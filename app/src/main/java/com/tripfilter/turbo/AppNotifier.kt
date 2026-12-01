package com.vasant.cab

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object AppNotifier {
    private const val CHANNEL_ID = "ridehelper_alerts"
    private const val PREFS_TRANSLATE = "ridehelper_translations"

    fun translateForCurrentLanguage(context: Context, text: String): String {
        val clean = text.trim()
        if (clean.isBlank()) return text
        val targetLang = when (LocaleHelper.currentLanguage(context)) {
            LocaleHelper.LANG_HI -> "hi"
            LocaleHelper.LANG_MR -> "mr"
            else -> "en"
        }
        val prefs = context.getSharedPreferences(PREFS_TRANSLATE, Context.MODE_PRIVATE)
        val cacheKey = "${targetLang}_${clean.hashCode()}"
        prefs.getString(cacheKey, null)?.takeIf { it.isNotBlank() }?.let { return it }

        val translated = runCatching {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONArray(body)
                val sentences = root.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val seg = sentences.optJSONArray(i)?.optString(0).orEmpty()
                    sb.append(seg)
                }
                sb.toString().trim().takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        if (!translated.isNullOrBlank()) {
            prefs.edit().putString(cacheKey, translated).apply()
            return translated
        }
        return clean
    }

    fun showHeadsUpNotification(context: Context, notificationId: Int, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ride Helper Updates & Messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications for admin messages and app updates"
            enableVibration(true)
        }
        nm.createNotificationChannel(channel)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val largeIcon = runCatching { BitmapFactory.decodeResource(context.resources, R.drawable.icon) }.getOrNull()
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_color_bolt)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
        if (largeIcon != null) {
            builder.setLargeIcon(largeIcon)
        }
        nm.notify(notificationId, builder.build())
    }
}
