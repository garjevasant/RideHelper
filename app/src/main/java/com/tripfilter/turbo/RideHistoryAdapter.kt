package com.vasant.cab

import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.vasant.cab.databinding.ItemRideHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RideHistoryAdapter : RecyclerView.Adapter<RideHistoryAdapter.Holder>() {
    private val items = ArrayList<RideEntry>(64)

    fun replace(values: List<RideEntry>) {
        items.clear()
        items.addAll(values)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemRideHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    class Holder(private val b: ItemRideHistoryBinding) : RecyclerView.ViewHolder(b.root) {
        private val fmt = SimpleDateFormat("dd MMM · hh:mm:ss a", Locale.US)

        fun bind(item: RideEntry) {
            val ctx = b.root.context
            b.rideTime.text = fmt.format(Date(item.ts))
            val appDisplay = item.app.trim().ifBlank { "Driver" }
            b.rideApp.text = if (appDisplay.contains("ride", ignoreCase = true)) appDisplay else "$appDisplay Ride"
            b.rideFare.text = if (item.fare >= 0) String.format(Locale.US, "₹%.0f", item.fare) else "₹—"

            val lowerApp = appDisplay.lowercase(Locale.ROOT)
            b.rideAppIcon.setImageResource(
                when (lowerApp) {
                    "uber" -> R.drawable.ic_app_uber
                    "rapido" -> R.drawable.ic_app_rapido
                    "bharattaxi" -> R.drawable.ic_app_bharattaxi
                    else -> R.drawable.ic_app_ola
                }
            )
            b.rideStripe.setBackgroundResource(
                when (lowerApp) {
                    "uber" -> R.drawable.bg_stripe_uber
                    "rapido" -> R.drawable.bg_stripe_rapido
                    "bharattaxi" -> R.drawable.bg_stripe_bharattaxi
                    else -> R.drawable.bg_stripe_ola
                }
            )

            val (badgeLabel, badgeColor) = when (item.state) {
                "ACCEPTED" -> ctx.getString(R.string.state_accepted) to R.color.turbo_accent
                "TAPPED" -> ctx.getString(R.string.state_tapped) to R.color.turbo_blue
                "MISSED" -> ctx.getString(R.string.state_missed) to R.color.turbo_pink
                else -> ctx.getString(R.string.state_skipped) to R.color.turbo_warning
            }
            b.rideStateBadge.text = badgeLabel
            b.rideStateBadge.setTextColor(ContextCompat.getColor(ctx, badgeColor))

            val pAddr = item.pickupAddr?.takeIf { it.isNotBlank() }
            val dAddr = item.dropAddr?.takeIf { it.isNotBlank() }
            val hasRouteDetails = pAddr != null || dAddr != null || item.pickupKm >= 0.0 || item.tripKm >= 0.0
            if (hasRouteDetails) {
                b.routeBox.visibility = View.VISIBLE
                b.pickupRow.visibility = View.VISIBLE
                b.pickupAddr.text = pAddr ?: ctx.getString(R.string.pickup_location_default)
                val pickupMetaParts = ArrayList<String>()
                pickupMetaParts.add("PICKUP")
                if (item.pickupKm >= 0.0) pickupMetaParts.add("${fmtKm(item.pickupKm)} km away")
                if (item.pickupMin > 0) pickupMetaParts.add("${item.pickupMin} min")
                b.pickupMeta.text = pickupMetaParts.joinToString(" · ")

                b.dropRow.visibility = View.VISIBLE
                b.dropAddr.text = dAddr ?: ctx.getString(R.string.drop_location_default)
                val dropMetaParts = ArrayList<String>()
                dropMetaParts.add("DROP")
                if (item.tripKm >= 0.0) dropMetaParts.add("${fmtKm(item.tripKm)} km")
                if (item.tripMin > 0) dropMetaParts.add("${item.tripMin} min")
                b.dropMeta.text = dropMetaParts.joinToString(" · ")
            } else {
                b.routeBox.visibility = View.GONE
            }

            val chips = ArrayList<String>()
            if (item.pickupKm >= 0.0) chips.add("${fmtKm(item.pickupKm)} km pickup")
            if (item.tripKm >= 0.0) chips.add("${fmtKm(item.tripKm)} km trip")
            val perKm = item.effectivePerKm
            if (perKm > 0.0) chips.add(String.format(Locale.US, "₹%.0f/km", perKm))
            if (item.speedMs > 0L) chips.add("⚡ ${item.speedMs}ms")
            if (chips.isNotEmpty()) {
                b.rideChips.visibility = View.VISIBLE
                b.rideChips.text = chips.joinToString("   •   ")
            } else {
                b.rideChips.visibility = View.GONE
            }

            val cleanReason = item.reason.trim()
            if (cleanReason.isNotBlank() &&
                !cleanReason.equals("Synced from Firebase", ignoreCase = true) &&
                !cleanReason.equals("Confirmed by driver app", ignoreCase = true)
            ) {
                b.rideReason.visibility = View.VISIBLE
                if (item.state == "MISSED") {
                    b.rideReason.text = ctx.getString(R.string.missed_reason_label, friendlyMissedReason(ctx, cleanReason))
                    b.rideReason.setTextColor(ContextCompat.getColor(ctx, R.color.turbo_pink))
                    b.rideReason.setBackgroundResource(R.drawable.bg_badge)
                    b.rideReason.backgroundTintList = android.content.res.ColorStateList.valueOf(0x33224455)
                    b.rideReason.setPadding(10, 7, 10, 7)
                } else {
                    b.rideReason.text = cleanReason
                    b.rideReason.background = null
                    b.rideReason.setPadding(0, 0, 0, 0)
                }
            } else {
                b.rideReason.visibility = View.GONE
            }

            if (pAddr != null || dAddr != null) {
                b.viewMapButton.visibility = View.VISIBLE
                b.viewMapButton.setOnClickListener {
                    val uri = if (pAddr != null && dAddr != null) {
                        Uri.parse(
                            "https://www.google.com/maps/dir/?api=1&origin=${Uri.encode(pAddr)}&destination=${Uri.encode(dAddr)}"
                        )
                    } else {
                        Uri.parse("geo:0,0?q=${Uri.encode(dAddr ?: pAddr)}")
                    }
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
            } else {
                b.viewMapButton.visibility = View.GONE
            }
        }

        private fun fmtKm(value: Double): String =
            if (value == kotlin.math.floor(value)) value.toInt().toString()
            else String.format(Locale.US, "%.1f", value)

        private fun friendlyMissedReason(ctx: android.content.Context, reason: String): String {
            val r = reason.lowercase(Locale.ROOT)
            return when {
                r.contains("ride unavailable") || r.contains("accepted by another") ||
                    r.contains("another driver") -> ctx.getString(R.string.missed_reason_other_driver)
                r.contains("countdown") || r.contains("before tap") || r.contains("disappeared") ->
                    ctx.getString(R.string.missed_reason_countdown)
                r.contains("disabled") || r.contains("invisible") || r.contains("not enabled") ->
                    ctx.getString(R.string.missed_reason_button_not_ready)
                r.contains("dispatch failed") || r.contains("no coords") || r.contains("gesture busy") ->
                    ctx.getString(R.string.missed_reason_tap_failed)
                r.contains("slow") || r.contains("scan") || r.contains("queue") ->
                    ctx.getString(R.string.missed_reason_phone_busy)
                r.contains("server") || r.contains("network") || r.contains("timeout") ->
                    ctx.getString(R.string.missed_reason_server)
                else -> ctx.getString(R.string.missed_reason_expired)
            }
        }
    }
}
