package com.vasant.cab

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Monitors live internet availability across Foreground activities and maps raw DNS/socket
 * errors into friendly localized Hindi/Marathi/English messages without technical hostnames.
 */
object ConnectivityMonitor {

    private val TECHNICAL_PATTERNS = listOf(
        "unable to resolve host",
        "no address associated with hostname",
        "failed to connect",
        "connectexception",
        "unknownhostexception",
        "sockettimeoutexception",
        "econnrefused",
        "enetunreach",
        "ehostunreach",
        "network is unreachable",
        "broken pipe",
        "eofexception",
        "software caused connection abort",
        "connection reset",
        "sslhandshake",
        "firestore.googleapis.com",
        "firebasedatabase.app",
        "github.com",
        "network error:"
    )

    fun isTechnicalNetworkMessage(raw: String?): Boolean {
        val msg = raw.orEmpty().trim().lowercase()
        if (msg.isEmpty()) return false
        return TECHNICAL_PATTERNS.any { msg.contains(it) }
    }

    fun isNetworkThrowable(t: Throwable?): Boolean = when (t) {
        null -> false
        is UnknownHostException, is SocketTimeoutException, is ConnectException, is SSLException, is IOException -> true
        else -> isTechnicalNetworkMessage(t.message) || isNetworkThrowable(t.cause)
    }

    fun isOnline(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun friendlyNetworkError(
        context: Context,
        error: Throwable? = null,
        rawMessage: String? = null
    ): String {
        val localized = LocaleHelper.wrapContext(context.applicationContext)
        val raw = (rawMessage ?: error?.message).orEmpty().trim()
        val offlineOrNet = !isOnline(context) || isNetworkThrowable(error) || isTechnicalNetworkMessage(raw)
        if (offlineOrNet) {
            return localized.getString(R.string.net_offline_friendly_msg)
        }
        return raw.ifBlank { localized.getString(R.string.net_offline_friendly_msg) }
    }

    /** Tracks internet transitions for one resumed Activity and displays offline -> connected popups. */
    class Session(
        private val activity: Activity,
        private val onReconnected: () -> Unit
    ) {
        private val main = Handler(Looper.getMainLooper())
        private val cm = activity.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        private var callback: ConnectivityManager.NetworkCallback? = null
        private var dialog: Dialog? = null
        private var wasOffline = false
        private var dismissedForCurrentOutage = false
        private var started = false

        private val pendingOfflineCheck = Runnable {
            if (!started || activity.isFinishing || activity.isDestroyed) return@Runnable
            if (!isOnline(activity)) {
                handleWentOffline()
            }
        }

        private val autoCloseRunnable = Runnable {
            runCatching { dialog?.dismiss() }
            dialog = null
        }

        fun start() {
            if (started) return
            started = true
            if (!isOnline(activity)) {
                handleWentOffline()
            } else if (wasOffline) {
                handleBackOnline()
            }
            val netCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    main.removeCallbacks(pendingOfflineCheck)
                    main.postDelayed({
                        if (started && !activity.isFinishing && !activity.isDestroyed && isOnline(activity)) {
                            handleBackOnline()
                        }
                    }, 350L)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val valid = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (valid) {
                        main.removeCallbacks(pendingOfflineCheck)
                        main.post {
                            if (started && !activity.isFinishing && !activity.isDestroyed) {
                                handleBackOnline()
                            }
                        }
                    }
                }

                override fun onLost(network: Network) {
                    main.removeCallbacks(pendingOfflineCheck)
                    main.postDelayed(pendingOfflineCheck, 600L)
                }

                override fun onUnavailable() {
                    main.removeCallbacks(pendingOfflineCheck)
                    main.postDelayed(pendingOfflineCheck, 300L)
                }
            }
            callback = netCb
            runCatching { cm?.registerDefaultNetworkCallback(netCb) }
        }

        fun stop() {
            started = false
            main.removeCallbacks(pendingOfflineCheck)
            main.removeCallbacks(autoCloseRunnable)
            callback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
            callback = null
            runCatching { dialog?.dismiss() }
            dialog = null
        }

        /** Called when an active network call fails with a DNS/connection failure. */
        fun notifyNetworkFailure(allowReopen: Boolean = false) {
            main.post {
                if (!started || activity.isFinishing || activity.isDestroyed) return@post
                if (!isOnline(activity)) {
                    if (allowReopen) dismissedForCurrentOutage = false
                    handleWentOffline()
                }
            }
        }

        private fun handleWentOffline() {
            if (activity.isFinishing || activity.isDestroyed) return
            wasOffline = true
            if (dismissedForCurrentOutage) return
            showOrUpdateDialog(connected = false)
        }

        private fun handleBackOnline() {
            if (!wasOffline) return
            wasOffline = false
            dismissedForCurrentOutage = false
            showOrUpdateDialog(connected = true)
            onReconnected()
        }

        private fun showOrUpdateDialog(connected: Boolean) {
            if (activity.isFinishing || activity.isDestroyed) return
            val existing = dialog
            val d = if (existing != null && existing.isShowing) {
                existing
            } else {
                Dialog(activity).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    setContentView(R.layout.dialog_no_internet)
                    window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setCancelable(true)
                    setOnCancelListener {
                        if (!isOnline(activity)) dismissedForCurrentOutage = true
                    }
                    show()
                    window?.setLayout(
                        (activity.resources.displayMetrics.widthPixels * 0.90f).toInt(),
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }.also { dialog = it }
            }

            val localized = LocaleHelper.wrapContext(activity)
            val card = d.findViewById<View>(R.id.netDialogCard)
            val badge = d.findViewById<TextView>(R.id.netDialogBadge)
            val icon = d.findViewById<ImageView>(R.id.netDialogIcon)
            val title = d.findViewById<TextView>(R.id.netDialogTitle)
            val msg = d.findViewById<TextView>(R.id.netDialogMessage)
            val hint = d.findViewById<TextView>(R.id.netDialogHint)
            val actions = d.findViewById<View>(R.id.netDialogActions)
            val retryBtn = d.findViewById<MaterialButton>(R.id.netRetryButton)
            val settingsBtn = d.findViewById<MaterialButton>(R.id.netSettingsButton)
            val dismissBtn = d.findViewById<MaterialButton>(R.id.netDismissButton)

            main.removeCallbacks(autoCloseRunnable)
            if (connected) {
                card.setBackgroundResource(R.drawable.bg_connected_card)
                badge.text = localized.getString(R.string.net_connected_badge)
                badge.setTextColor(Color.parseColor("#5CF29B"))
                icon.setImageResource(R.drawable.ic_wifi_connected)
                title.text = localized.getString(R.string.net_connected_title)
                msg.text = localized.getString(R.string.net_connected_msg)
                hint.visibility = View.GONE
                actions.visibility = View.GONE
                icon.animate().cancel()
                icon.scaleX = 0.7f
                icon.scaleY = 0.7f
                icon.animate().scaleX(1.1f).scaleY(1.1f).setDuration(240L).withEndAction {
                    icon.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }.start()
                main.postDelayed(autoCloseRunnable, 1_500L)
            } else {
                card.setBackgroundResource(R.drawable.bg_no_internet_card)
                badge.text = localized.getString(R.string.net_offline_badge)
                badge.setTextColor(Color.parseColor("#FCA5A5"))
                icon.setImageResource(R.drawable.ic_no_internet)
                title.text = localized.getString(R.string.net_offline_title)
                msg.text = localized.getString(R.string.net_offline_msg)
                hint.visibility = View.GONE
                actions.visibility = View.VISIBLE

                retryBtn.setOnClickListener {
                    if (isOnline(activity)) {
                        handleBackOnline()
                    } else {
                        hint.text = localized.getString(R.string.net_still_offline_hint)
                        hint.visibility = View.VISIBLE
                        card.animate().translationX(-12f).setDuration(60L).withEndAction {
                            card.animate().translationX(12f).setDuration(60L).withEndAction {
                                card.animate().translationX(0f).setDuration(60L).start()
                            }.start()
                        }.start()
                    }
                }
                settingsBtn.setOnClickListener {
                    runCatching {
                        activity.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    }.onFailure {
                        runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                    }
                }
                dismissBtn.setOnClickListener {
                    dismissedForCurrentOutage = true
                    d.dismiss()
                    if (dialog === d) dialog = null
                }
            }
        }
    }
}
