package com.vasant.cab

import android.graphics.Typeface
import android.view.LayoutInflater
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

        val joined = user.registeredAt.takeIf { it > 0L }?.let { "Joined ${AdminFormat.date(it)}" }
            ?: "Join date unavailable"
        val installLine = user.installStatusText(now)
        b.userMeta.text = when (state) {
            UserState.PRO, UserState.EXPIRING ->
                "Renews ${AdminFormat.date(user.renewalAt)} · ${user.daysLeft(now)} days left\n$joined\n$installLine"
            UserState.EXPIRED -> "Expired ${AdminFormat.date(user.renewalAt)}\n$joined\n$installLine"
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
    data class Item(val booking: Booking, val driver: String) : BookingRow()
}

class AdminBookingAdapter : ListAdapter<BookingRow, RecyclerView.ViewHolder>(DIFF) {

    private class HeaderHolder(val b: ItemAdminHeaderBinding) : RecyclerView.ViewHolder(b.root)
    private class ItemHolder(val b: ItemAdminBookingBinding) : RecyclerView.ViewHolder(b.root)

    override fun getItemViewType(position: Int) = if (getItem(position) is BookingRow.Header) TYPE_HEADER else TYPE_ITEM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) HeaderHolder(ItemAdminHeaderBinding.inflate(inflater, parent, false))
        else ItemHolder(ItemAdminBookingBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is BookingRow.Header -> (holder as HeaderHolder).b.apply {
                headerLabel.text = "${row.label}  ·  ${AdminFormat.plural(row.rides, "ride")}"
                headerTotal.text = AdminFormat.money(row.total)
            }
            is BookingRow.Item -> (holder as ItemHolder).b.apply {
                val ctx = root.context
                val booking = row.booking
                bookingFare.text = AdminFormat.money(booking.fare)
                val assetFile = AdminAssetIcons.assetFileFor(booking.app)
                val appBmp = assetFile?.let { AdminAssetIcons.get(ctx, it) }
                if (appBmp != null) {
                    bookingAppIcon.setImageBitmap(appBmp)
                    bookingAppIcon.visibility = android.view.View.VISIBLE
                    bookingApp.visibility = android.view.View.GONE
                } else {
                    bookingAppIcon.visibility = android.view.View.GONE
                    bookingApp.visibility = android.view.View.VISIBLE
                    bookingApp.text = AdminAnalytics.canonicalApp(booking.app)
                    bookingApp.stylePill(AdminPalette.forApp(booking.app))
                }
                bookingDriver.text = row.driver
                bookingTime.text = if (booking.bookedAt > 0L) "Confirmed at ${AdminFormat.time(booking.bookedAt)}"
                else "Confirmed · time unavailable"
                bookingFare.setTextColor(ctx.color(R.color.adm_green))
                bookingFare.setTypeface(bookingFare.typeface, Typeface.BOLD)

                val pAddr = booking.pickupAddr.trim()
                val dAddr = booking.dropAddr.trim()
                val hasRoute = pAddr.isNotEmpty() || dAddr.isNotEmpty() || booking.pickupKm >= 0.0 || booking.tripKm >= 0.0
                if (hasRoute) {
                    bookingRouteBox.visibility = android.view.View.VISIBLE
                    bookingPickup.text = "🟢 Pickup: ${pAddr.ifEmpty { "Not captured" }}"
                    bookingDrop.text = "🔴 Drop: ${dAddr.ifEmpty { "Not captured" }}"
                    val distParts = ArrayList<String>(2)
                    if (booking.pickupKm >= 0.0) {
                        distParts.add("${String.format(java.util.Locale.US, "%.1f", booking.pickupKm)} km pickup")
                    }
                    if (booking.tripKm >= 0.0) {
                        distParts.add("${String.format(java.util.Locale.US, "%.1f", booking.tripKm)} km trip")
                    }
                    if (distParts.isNotEmpty()) {
                        bookingDistanceMeta.visibility = android.view.View.VISIBLE
                        bookingDistanceMeta.text = "📍 ${distParts.joinToString(" · ")}"
                    } else {
                        bookingDistanceMeta.visibility = android.view.View.GONE
                    }
                } else {
                    bookingRouteBox.visibility = android.view.View.GONE
                }
            }
        }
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
