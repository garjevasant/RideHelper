package com.vasant.cab

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.vasant.cab.databinding.ItemAdminBookingBinding
import com.vasant.cab.databinding.ItemAdminHeaderBinding
import com.vasant.cab.databinding.ItemAdminRowBinding
import com.vasant.cab.databinding.ItemAdminUserBinding

// ─────────────────────────────────────────────────────────────
//  Drivers
// ─────────────────────────────────────────────────────────────
class AdminUserAdapter(
    private val onCall: (RegisteredUser) -> Unit,
    private val onWhatsApp: (RegisteredUser) -> Unit,
    private val onManage: (RegisteredUser) -> Unit,
    private val onSendUpdate: (RegisteredUser) -> Unit
) : ListAdapter<RegisteredUser, AdminUserAdapter.Holder>(DIFF) {

    private var allTimeStatsByEmail: Map<String, DriverTotal> = emptyMap()

    fun updateAllTimeStats(stats: Map<String, DriverTotal>) {
        if (allTimeStatsByEmail == stats) return
        allTimeStatsByEmail = stats
        notifyDataSetChanged()
    }

    class Holder(val b: ItemAdminUserBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemAdminUserBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val user = getItem(position)
        val b = holder.b
        val ctx = b.root.context
        val now = System.currentTimeMillis()
        val state = user.state(now)
        val accent = state.color(ctx)

        b.userAvatar.text = AdminFormat.initial(user.username)
        b.userAvatar.styleAvatar(accent)
        AdminAvatarLoader.load(user.photoUrl, b.userPhoto)
        b.userName.text = user.username.ifBlank { "Driver" }
        b.userEmail.text = user.email
        b.userState.text = state.label
        b.userState.stylePill(accent)
        b.userMobile.text = "☎  ${user.mobile.ifBlank { "—" }}"
        b.userVehicle.text = "🚘  ${user.vehicleNo.ifBlank { "Vehicle not added" }}"

        val latestVer = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        val userVer = user.appVersion.trim()
        when {
            userVer.isBlank() -> {
                b.userAppVersion.text = "App: —"
                b.userAppVersion.stylePill(ctx.color(R.color.adm_text_dim))
            }
            userVer == latestVer || !com.vasant.cab.update.AppUpdater.isNewerVersion(latestVer, userVer) -> {
                b.userAppVersion.text = "📱 v$userVer ✓"
                b.userAppVersion.stylePill(ctx.color(R.color.adm_green))
            }
            else -> {
                b.userAppVersion.text = "📱 v$userVer (Old)"
                b.userAppVersion.stylePill(ctx.color(R.color.adm_amber))
            }
        }

        val stat = allTimeStatsByEmail[AuthValidator.normalizeEmail(user.email)]
        val allRides = stat?.rides ?: user.archivedRides.coerceAtLeast(0L).toInt()
        val allIncome = stat?.total ?: user.archivedEarnings.coerceAtLeast(0.0)
        b.userAllTimeStats.text = "🏁 All-Time: ${AdminFormat.plural(allRides, "ride")} · ${AdminFormat.money(allIncome)}"

        val health = user.health
        when {
            health == null -> {
                b.userHealthPill.text = "⚪ Settings status: Waiting for driver app sync"
                b.userHealthPill.stylePill(ctx.color(R.color.adm_text_dim))
            }
            health.hasCriticalIssue() -> {
                b.userHealthPill.text = health.summaryBadge()
                b.userHealthPill.stylePill(ctx.color(R.color.adm_red))
            }
            health.isHealthy() -> {
                b.userHealthPill.text = health.summaryBadge()
                b.userHealthPill.stylePill(ctx.color(R.color.adm_green))
            }
            else -> {
                b.userHealthPill.text = health.summaryBadge()
                b.userHealthPill.stylePill(ctx.color(R.color.adm_amber))
            }
        }

        val joined = user.registeredAt.takeIf { it > 0L }?.let { "Joined ${AdminFormat.date(it)}" }
            ?: "Join date unavailable"
        val installLine = user.installStatusText(now)
        b.userMeta.text = when (state) {
            UserState.PRO, UserState.EXPIRING ->
                "Expires ${AdminFormat.dateTimeSec(user.renewalAt)} · ${user.daysLeft(now)} days left\n$joined\n$installLine"
            UserState.EXPIRED -> "Expired ${AdminFormat.dateTimeSec(user.renewalAt)}\n$joined\n$installLine"
            UserState.BLOCKED -> "Access blocked by admin\n$joined\n$installLine"
            UserState.PENDING -> "No Pro plan activated yet\n$joined\n$installLine"
        }

        b.root.setOnClickListener { onManage(user) }
        b.userManage.setOnClickListener { onManage(user) }
        b.userCall.setOnClickListener { onCall(user) }
        b.userWhatsapp.setOnClickListener { onWhatsApp(user) }
        b.userAppVersion.setOnClickListener { onSendUpdate(user) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RegisteredUser>() {
            override fun areItemsTheSame(old: RegisteredUser, new: RegisteredUser) = old.email == new.email
            override fun areContentsTheSame(old: RegisteredUser, new: RegisteredUser) = old == new
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  Bookings (day headers + booking cards in one list)
// ─────────────────────────────────────────────────────────────
sealed class BookingRow {
    data class Header(val label: String, val rides: Int, val total: Double) : BookingRow()
    data class Item(val booking: Booking, val driver: String, val photoUrl: String = "") : BookingRow()
}

class AdminBookingAdapter(
    private val onBookingClick: ((Booking, String) -> Unit)? = null
) : ListAdapter<BookingRow, RecyclerView.ViewHolder>(DIFF) {

    private class HeaderHolder(val b: ItemAdminHeaderBinding) : RecyclerView.ViewHolder(b.root)
    private class ItemHolder(val b: ItemAdminBookingBinding) : RecyclerView.ViewHolder(b.root)

    override fun getItemViewType(position: Int) = if (getItem(position) is BookingRow.Header) TYPE_HEADER else TYPE_ITEM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) HeaderHolder(ItemAdminHeaderBinding.inflate(inflater, parent, false))
        else ItemHolder(ItemAdminBookingBinding.inflate(inflater, parent, false))
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationY = 0f
        super.onViewRecycled(holder)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is BookingRow.Header -> (holder as HeaderHolder).b.apply {
                headerLabel.text = "📅  ${row.label}  ·  ${AdminFormat.plural(row.rides, "ride")}"
                headerTotal.text = AdminFormat.money(row.total)
            }
            is BookingRow.Item -> (holder as ItemHolder).b.apply {
                val ctx = root.context
                val booking = row.booking
                val status = AdminBookingsHelper.resolveStatus(booking)

                bookingDriverAvatar.text = AdminFormat.initial(row.driver)
                bookingDriverAvatar.styleAvatar(Color.parseColor("#38BDF8"))
                AdminAvatarLoader.load(row.photoUrl, bookingDriverPhoto)

                bookingDriver.text = row.driver
                bookingTime.text = if (booking.bookedAt > 0L) {
                    "🕒  ${AdminFormat.time(booking.bookedAt)}"
                } else {
                    "🕒  Time unavailable"
                }

                val (statusLabel, statusColor) = when (status) {
                    BookingStatus.CONFIRMED -> "✓ Confirmed" to Color.parseColor("#4ADE80")
                    BookingStatus.COMPLETED -> "✓ Completed" to Color.parseColor("#4ADE80")
                    BookingStatus.CANCELLED -> "✕ Cancelled" to Color.parseColor("#EF4444")
                    BookingStatus.PENDING -> "⏳ Pending" to Color.parseColor("#FACC15")
                }
                bookingStatusPill.text = statusLabel
                bookingStatusPill.stylePill(statusColor, radiusDp = 14)
                if (booking.speedMs > 0L) {
                    bookingSpeedPill.visibility = View.VISIBLE
                    bookingSpeedPill.text = "⚡ ${booking.speedMs} ms"
                    bookingSpeedPill.stylePill(Color.parseColor("#38BDF8"), radiusDp = 10)
                } else {
                    bookingSpeedPill.visibility = View.GONE
                }

                bookingFare.text = AdminFormat.money(booking.fare)
                bookingFare.setTextColor(
                    when (status) {
                        BookingStatus.CANCELLED -> Color.parseColor("#FCA5A5")
                        BookingStatus.PENDING -> Color.parseColor("#FDE047")
                        else -> Color.parseColor("#5CF29B")
                    }
                )

                val assetFile = AdminAssetIcons.assetFileFor(booking.app)
                val appBmp = assetFile?.let { AdminAssetIcons.get(ctx, it) }
                if (appBmp != null) {
                    bookingAppIcon.setImageBitmap(appBmp)
                    bookingAppIcon.visibility = View.VISIBLE
                    bookingApp.visibility = View.GONE
                } else {
                    bookingAppIcon.visibility = View.GONE
                    bookingApp.visibility = View.VISIBLE
                    bookingApp.text = AdminAnalytics.canonicalApp(booking.app)
                    bookingApp.stylePill(AdminPalette.forApp(booking.app))
                }

                val pAddr = booking.pickupAddr.trim().ifEmpty { "Address not captured" }
                val dAddr = booking.dropAddr.trim().ifEmpty { "Address not captured" }
                bookingPickup.text = coloredLabel("Pickup:", Color.parseColor("#4ADE80"), pAddr)
                bookingDrop.text = coloredLabel("Drop:", Color.parseColor("#F87171"), dAddr)

                val distParts = ArrayList<String>(2)
                if (booking.pickupKm >= 0.0) {
                    distParts.add("${String.format(java.util.Locale.US, "%.1f", booking.pickupKm)} km pickup")
                }
                if (booking.tripKm >= 0.0) {
                    distParts.add("${String.format(java.util.Locale.US, "%.1f", booking.tripKm)} km trip")
                }
                bookingDistanceMeta.text = if (distParts.isNotEmpty()) {
                    "🛣  ${distParts.joinToString("  ·  ")}"
                } else {
                    "🚕  ${AdminAnalytics.canonicalApp(booking.app)} Ride"
                }

                val clickAction = View.OnClickListener { onBookingClick?.invoke(booking, row.driver) }
                root.setOnClickListener(clickAction)
                bookingDetailsButton.setOnClickListener(clickAction)

                if (ValueAnimator.areAnimatorsEnabled()) {
                    holder.itemView.animate().cancel()
                    holder.itemView.alpha = 0f
                    holder.itemView.translationY = 16f
                    holder.itemView.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(180L)
                        .setStartDelay((position.coerceAtMost(5) * 18L))
                        .start()
                }
            }
        }
    }

    private fun coloredLabel(prefix: String, prefixColor: Int, value: String): CharSequence {
        val sb = SpannableStringBuilder("$prefix $value")
        sb.setSpan(ForegroundColorSpan(prefixColor), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
        private val DIFF = object : DiffUtil.ItemCallback<BookingRow>() {
            override fun areItemsTheSame(old: BookingRow, new: BookingRow) = old == new
            override fun areContentsTheSame(old: BookingRow, new: BookingRow) = old == new
        }
    }
}

// ─────────────────────────────────────────────────────────────
//  Generic ranking rows (revenue per driver)
// ─────────────────────────────────────────────────────────────
class AdminRowAdapter(
    private val onClick: ((AdminRowModel) -> Unit)? = null
) : ListAdapter<AdminRowModel, AdminRowAdapter.Holder>(DIFF) {

    class Holder(val b: ItemAdminRowBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemAdminRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val model = getItem(position)
        holder.b.bindRow(model)
        if (onClick != null) holder.b.root.setOnClickListener { onClick.invoke(model) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<AdminRowModel>() {
            override fun areItemsTheSame(old: AdminRowModel, new: AdminRowModel) = old.key == new.key
            override fun areContentsTheSame(old: AdminRowModel, new: AdminRowModel) = old == new
        }
    }
}
