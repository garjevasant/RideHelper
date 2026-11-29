package com.vasant.cab

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vasant.cab.databinding.ActivitySuperadminBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SuperAdminActivity : ComponentActivity() {
    private lateinit var b: ActivitySuperadminBinding
    private val io = Executors.newSingleThreadExecutor()
    private var users: List<RegisteredUser> = emptyList()
    private var editingUser: RegisteredUser? = null
    private var selectedProStartAt: Long = midnightNow()
    private var selectedTab = R.id.admin_nav_dashboard
    private var changingTab = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AuthSession.isLoggedIn(this) || !AuthSession.isSuperAdmin(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        window.navigationBarColor = android.graphics.Color.rgb(16, 22, 42)
        b = ActivitySuperadminBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.adminWelcome.text = "Welcome, ${AuthSession.username(this)}"
        bindActions()
        showTab(R.id.admin_nav_dashboard)
        refreshUsers()
        refreshBookings()
        loadAnnouncement()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedTab != R.id.admin_nav_dashboard) showTab(R.id.admin_nav_dashboard) else finish()
            }
        })
    }

    private fun bindActions() {
        b.adminBottomNav.setOnItemSelectedListener { item ->
            if (!changingTab) showTab(item.itemId)
            true
        }
        b.adminGoUsers.setOnClickListener { showTab(R.id.admin_nav_users) }
        b.adminGoBookings.setOnClickListener { showTab(R.id.admin_nav_bookings) }
        b.adminRefreshUsers.setOnClickListener { refreshUsers() }
        b.adminRefreshBookings.setOnClickListener { refreshBookings() }
        b.adminProStartButton.setOnClickListener { chooseDate(selectedProStartAt) { selectedProStartAt = it; updateProStartText() } }
        b.adminSaveUser.setOnClickListener { saveUser() }
        b.adminCancelEdit.setOnClickListener { clearForm() }
        b.adminSendMessage.setOnClickListener { saveMessage(true) }
        b.adminDeleteMessage.setOnClickListener { saveMessage(false) }
        b.adminLogout.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Sign out of Admin?")
                .setMessage(AuthSession.email(this))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sign out") { _, _ ->
                    AuthSession.clear(this)
                    startActivity(Intent(this, LoginActivity::class.java))
                    finish()
                }.show()
        }
    }

    private fun showTab(id: Int) {
        selectedTab = id
        b.adminDashboardPanel.visibility = if (id == R.id.admin_nav_dashboard) View.VISIBLE else View.GONE
        b.adminUsersPanel.visibility = if (id == R.id.admin_nav_users) View.VISIBLE else View.GONE
        b.adminBookingsPanel.visibility = if (id == R.id.admin_nav_bookings) View.VISIBLE else View.GONE
        b.adminMessagesPanel.visibility = if (id == R.id.admin_nav_messages) View.VISIBLE else View.GONE
        if (b.adminBottomNav.selectedItemId != id) {
            changingTab = true
            b.adminBottomNav.selectedItemId = id
            changingTab = false
        }
        when (id) {
            R.id.admin_nav_users -> refreshUsers()
            R.id.admin_nav_bookings -> refreshBookings()
            R.id.admin_nav_messages -> loadAnnouncement()
        }
    }

    private fun withToken(action: (String) -> Unit) {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) runOnUiThread { toast("Admin session expired. Sign in again.") }
            else action(token)
        }
    }

    private fun refreshUsers() {
        withToken { token -> io.execute {
            val result = FirebaseUserRepo.listUsers(token, AuthSession.email(this))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { list ->
                    users = list.filterNot { AuthValidator.isSuperAdmin(it.email) }
                    renderUsers()
                    val now = System.currentTimeMillis()
                    b.adminDriverCount.text = users.size.toString()
                    b.adminProCount.text = users.count { it.active && it.renewalAt > now }.toString()
                    b.adminBlockedCount.text = users.count { !it.active }.toString()
                }.onFailure { toast("Could not load users: ${it.message}") }
            }
        } }
    }

    private fun renderUsers() {
        b.adminUsersList.removeAllViews()
        if (users.isEmpty()) {
            addLabel(b.adminUsersList, "No driver accounts found yet.")
            return
        }
        users.forEach { user ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(10))
                setBackgroundResource(R.drawable.bg_clay_surface)
            }
            val state = when {
                !user.active -> "BLOCKED"
                user.renewalAt > System.currentTimeMillis() -> "PRO · renew ${date(user.renewalAt)}"
                else -> "PRO EXPIRED"
            }
            card.addView(TextView(this).apply {
                text = "${user.username}  ·  $state\n${user.email}\n${user.mobile}"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 13f
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            val rowOne = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val rowTwo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            addAction(rowOne, "Edit") { beginEdit(user) }
            addAction(rowOne, "Renew 30d") { setMembership(user, null) }
            addAction(rowTwo, "Set expiry") {
                chooseDate(user.renewalAt.takeIf { it > 0 } ?: System.currentTimeMillis()) { setMembership(user, it) }
            }
            addAction(rowTwo, if (user.active) "Block" else "Unblock") { setBlocked(user, !user.active) }
            addAction(rowTwo, "Delete", danger = true) { confirmDelete(user) }
            card.addView(rowOne)
            card.addView(rowTwo)
            val params = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) }
            b.adminUsersList.addView(card, params)
        }
    }

    private fun addAction(parent: LinearLayout, label: String, danger: Boolean = false, action: () -> Unit) {
        val button = MaterialButton(this).apply {
            text = label
            isAllCaps = false
            textSize = 10f
            setPadding(dp(3), 0, dp(3), 0)
            minWidth = 0
            setOnClickListener { action() }
            if (danger) setBackgroundColor(android.graphics.Color.rgb(127, 48, 72))
        }
        parent.addView(button, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            leftMargin = dp(2); rightMargin = dp(2)
        })
    }

    private fun addLabel(parent: LinearLayout, label: String) {
        parent.addView(TextView(this).apply {
            text = label; setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text_dim))
            textSize = 14f; setPadding(dp(10), dp(18), dp(10), dp(18))
        })
    }

    private fun saveUser() {
        val name = b.adminNameInput.text?.toString().orEmpty().trim()
        val email = b.adminEmailInput.text?.toString().orEmpty().trim()
        val mobile = b.adminMobileInput.text?.toString().orEmpty().trim()
        val isNew = editingUser == null
        b.adminSaveUser.isEnabled = false
        b.adminUserStatus.visibility = View.VISIBLE
        b.adminUserStatus.text = if (isNew) "Creating driver account…" else "Saving driver details…"
        val resetLock = b.adminResetDeviceCheck.isChecked
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                runOnUiThread { b.adminSaveUser.isEnabled = true; b.adminUserStatus.text = "Admin session expired. Sign in again." }
                return@freshIdToken
            }
            io.execute {
            val result = FirebaseUserRepo.upsertUserBySuperAdmin(
                token, AuthSession.email(this), email, name, mobile, resetLock
            )
            val newUser = result.getOrNull()
            val membershipError = if (newUser != null && isNew) FirebaseUserRepo.setSubscription(
                token, AuthSession.email(this), newUser.email, selectedProStartAt,
                selectedProStartAt + TimeUnit.DAYS.toMillis(30)
            ) else null
            runOnUiThread {
                b.adminSaveUser.isEnabled = true
                result.onSuccess { saved ->
                    if (membershipError != null) {
                        b.adminUserStatus.text = "Account saved, but Pro activation failed: $membershipError"
                        return@onSuccess
                    }
                    toast(if (isNew) "Driver created with 30-day Pro." else "Driver profile updated.")
                    clearForm()
                    refreshUsers()
                }.onFailure { b.adminUserStatus.text = it.message ?: "Save failed." }
            }
            }
        }
    }

    private fun beginEdit(user: RegisteredUser) {
        editingUser = user
        b.adminUserFormTitle.text = "Edit driver account"
        b.adminNameInput.setText(user.username)
        b.adminEmailInput.setText(user.email)
        b.adminEmailInput.isEnabled = false
        b.adminMobileInput.setText(user.mobile)
        b.adminNewUserOptions.visibility = View.GONE
        b.adminResetDeviceCheck.visibility = View.VISIBLE
        b.adminSaveUser.text = "Save changes"
        b.adminCancelEdit.visibility = View.VISIBLE
        b.adminUserStatus.visibility = View.GONE
        b.adminUsersPanel.smoothScrollTo(0, 0)
    }

    private fun clearForm() {
        editingUser = null
        b.adminUserFormTitle.text = "Create driver account"
        b.adminNameInput.setText("")
        b.adminEmailInput.setText("")
        b.adminEmailInput.isEnabled = true
        b.adminMobileInput.setText("")
        b.adminNewUserOptions.visibility = View.VISIBLE
        b.adminResetDeviceCheck.isChecked = false
        b.adminResetDeviceCheck.visibility = View.VISIBLE
        b.adminSaveUser.text = "Create user"
        b.adminCancelEdit.visibility = View.GONE
        b.adminUserStatus.visibility = View.GONE
    }

    private fun updateProStartText() {
        b.adminProStartText.text = "Pro starts ${date(selectedProStartAt)} · 30 days"
    }

    private fun setMembership(user: RegisteredUser, chosenExpiry: Long?) {
        val start = midnightNow()
        val expiry = chosenExpiry?.let { dayStart(it) } ?: Calendar.getInstance().apply {
            timeInMillis = start; add(Calendar.DAY_OF_YEAR, 30)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        withToken { token -> io.execute {
            val error = FirebaseUserRepo.setSubscription(token, AuthSession.email(this), user.email, start, expiry)
            runOnUiThread { toast(error ?: "Pro expiry updated for ${user.email}"); refreshUsers() }
        } }
    }

    private fun setBlocked(user: RegisteredUser, block: Boolean) {
        MaterialAlertDialogBuilder(this)
            .setTitle(if (block) "Block this driver?" else "Restore driver access?")
            .setMessage("${user.email}\n${if (block) "They will be signed out on the next access check." else "They can sign in again."}")
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (block) "Block" else "Unblock") { _, _ -> withToken { token -> io.execute {
                val error = FirebaseUserRepo.setUserActive(token, AuthSession.email(this), user.email, !block)
                runOnUiThread { toast(error ?: if (block) "Driver blocked." else "Driver access restored."); refreshUsers() }
            } } }.show()
    }

    private fun confirmDelete(user: RegisteredUser) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete driver account?")
            .setMessage("${user.email}\nThis removes their account record and Pro renewal data.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete permanently") { _, _ -> withToken { token -> io.execute {
                val error = FirebaseUserRepo.deleteUser(token, AuthSession.email(this), user.email)
                runOnUiThread { toast(error ?: "Driver account deleted."); refreshUsers() }
            } } }.show()
    }

    private fun chooseDate(initial: Long, chosen: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = initial }
        DatePickerDialog(this, { _, year, month, day ->
            chosen(Calendar.getInstance().apply {
                set(year, month, day, 0, 0, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun saveMessage(active: Boolean) {
        val message = b.adminMessageInput.text?.toString().orEmpty().trim()
        val alert = b.adminMessageAlert.isChecked
        if (active && message.isBlank()) { toast("Enter a message first."); return }
        withToken { token -> io.execute {
            val error = FirebaseUserRepo.setAnnouncement(token, AuthSession.email(this), if (active) message else "", active, alert)
            runOnUiThread {
                toast(error ?: if (active) "Message published." else "Message removed.")
                if (!active) { b.adminMessageInput.setText(""); b.adminMessageAlert.isChecked = false }
            }
        } }
    }

    private fun loadAnnouncement() {
        withToken { token -> io.execute {
            FirebaseUserRepo.fetchAnnouncement(token).onSuccess { announcement -> runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    b.adminMessageInput.setText(if (announcement.active) announcement.message else "")
                    b.adminMessageAlert.isChecked = announcement.active && announcement.showAlert
                }
            } }
        } }
    }

    private fun refreshBookings() {
        withToken { token -> io.execute {
            val result = FirebaseUserRepo.listBookings(token, AuthSession.email(this))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                b.adminBookingsList.removeAllViews()
                result.onSuccess { list ->
                    b.adminBookingCount.text = list.size.toString()
                    b.adminBookingsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    list.forEach { booking ->
                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(10))
                            setBackgroundResource(R.drawable.bg_clay_surface)
                        }
                        val timeText = if (booking.bookedAt > 0) SimpleDateFormat("dd MMM · hh:mm a", Locale.getDefault()).format(Date(booking.bookedAt)) else "Time unavailable"
                        card.addView(TextView(this).apply {
                            text = "₹${booking.fare.toInt()} · ${booking.app}\n${booking.driverEmail}\n$timeText"
                            setTextColor(android.graphics.Color.WHITE); textSize = 13f
                        })
                        val delete = MaterialButton(this).apply {
                            text = "Remove booking record"; isAllCaps = false; textSize = 11f
                            setOnClickListener { deleteBooking(booking) }
                        }
                        card.addView(delete)
                        b.adminBookingsList.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })
                    }
                }.onFailure { b.adminBookingsEmpty.visibility = View.VISIBLE; b.adminBookingsEmpty.text = "Could not load bookings: ${it.message}" }
            }
        } }
    }

    private fun deleteBooking(booking: FirebaseUserRepo.BookingSummary) {
        MaterialAlertDialogBuilder(this).setTitle("Remove booking record?")
            .setMessage("₹${booking.fare.toInt()} · ${booking.app} · ${booking.driverEmail}")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ -> withToken { token -> io.execute {
                val error = FirebaseUserRepo.deleteBooking(token, AuthSession.email(this), booking.id)
                runOnUiThread { toast(error ?: "Booking record removed."); refreshBookings() }
            } } }.show()
    }

    private fun midnightNow() = dayStart(System.currentTimeMillis())
    private fun dayStart(time: Long) = Calendar.getInstance().apply {
        timeInMillis = time; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    private fun date(time: Long) = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(time))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }
}
