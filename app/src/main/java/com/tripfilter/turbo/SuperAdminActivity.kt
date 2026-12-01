package com.vasant.cab

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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

class SuperAdminActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private lateinit var b: ActivitySuperadminBinding
    private val io = Executors.newSingleThreadExecutor()
    private var users: List<RegisteredUser> = emptyList()
    private var editingUser: RegisteredUser? = null
    private var selectedProDays: Int = 30
    private var selectedProStartAt: Long = midnightNow()
    private var selectedProExpiryAt: Long = ProPlans.expiryFrom(selectedProStartAt, 30)
    private var selectedTab = R.id.admin_nav_dashboard
    private var changingTab = false
    private var confirmedBookings: List<FirebaseUserRepo.BookingSummary> = emptyList()
    private var bookingsArchiveExpanded = false
    private var revenueArchiveExpanded = false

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
        b.adminAppVersionText.text = appVersionLabel()
        updateProStartText()
        bindActions()
        showTab(R.id.admin_nav_dashboard)
        refreshUsers()
        refreshBookings()
        loadAnnouncement()
        b.adminUpdateStatusPill.text = appVersionLabel()
        checkAdminAppUpdate(autoPrompt = true)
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
        b.adminGoRevenue.setOnClickListener { showTab(R.id.admin_nav_revenue) }
        b.adminRefreshUsers.setOnClickListener { refreshUsers() }
        b.adminUserSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderUsers()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        b.adminRefreshBookings.setOnClickListener { refreshBookings(userTriggered = true) }
        b.adminRefreshRevenue.setOnClickListener { refreshBookings(userTriggered = true) }
        b.adminBookingsArchiveToggle.setOnClickListener {
            bookingsArchiveExpanded = !bookingsArchiveExpanded
            renderBookingLists()
        }
        b.adminRevenueArchiveToggle.setOnClickListener {
            revenueArchiveExpanded = !revenueArchiveExpanded
            renderDriverRevenue(confirmedBookings)
        }
        b.adminProStartButton.setOnClickListener {
            chooseDate(selectedProStartAt) {
                selectedProStartAt = it
                selectedProExpiryAt = ProPlans.expiryFrom(it, selectedProDays)
                updateProStartText()
            }
        }
        renderAdminPlanChips()
        b.adminProExpiryButton.setOnClickListener {
            chooseDate(selectedProExpiryAt) {
                selectedProExpiryAt = endOfDay(it)
                updateProStartText()
            }
        }
        b.adminSaveUser.setOnClickListener { saveUser() }
        b.adminCancelEdit.setOnClickListener { clearForm() }
        b.adminSendMessage.setOnClickListener { saveMessage(true) }
        b.adminRemovePublishedMessage.setOnClickListener { saveMessage(false) }
        b.adminCheckUpdateButton.setOnClickListener { checkAdminAppUpdate(autoPrompt = false) }
        b.adminLogout.setOnClickListener {
            LogoutDialog.show(this, AuthSession.email(this)) {
                AuthSession.clear(this)
                startActivity(Intent(this, LoginActivity::class.java))
                finish()
            }
        }
    }

    private fun showTab(id: Int) {
        selectedTab = id
        b.adminDashboardPanel.visibility = if (id == R.id.admin_nav_dashboard) View.VISIBLE else View.GONE
        b.adminUsersPanel.visibility = if (id == R.id.admin_nav_users) View.VISIBLE else View.GONE
        b.adminBookingsPanel.visibility = if (id == R.id.admin_nav_bookings) View.VISIBLE else View.GONE
        b.adminRevenuePanel.visibility = if (id == R.id.admin_nav_revenue) View.VISIBLE else View.GONE
        b.adminMessagesPanel.visibility = if (id == R.id.admin_nav_messages) View.VISIBLE else View.GONE
        if (b.adminBottomNav.selectedItemId != id) {
            changingTab = true
            b.adminBottomNav.selectedItemId = id
            changingTab = false
        }
        when (id) {
            R.id.admin_nav_users -> refreshUsers()
            R.id.admin_nav_bookings -> refreshBookings()
            R.id.admin_nav_revenue -> refreshBookings()
            R.id.admin_nav_messages -> loadAnnouncement()
        }
    }

    private fun withToken(action: (String) -> Unit) {
        FirebaseUserRepo.freshIdToken { token ->
            if (token.isNullOrBlank()) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    b.adminRefreshBookings.isEnabled = true
                    b.adminRefreshRevenue.isEnabled = true
                    b.adminRefreshBookings.text = "Refresh bookings"
                    b.adminRefreshRevenue.text = "Refresh revenue"
                    toast("Admin session expired. Sign in again.")
                }
            } else action(token)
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
                    val sevenDaysAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(7)
                    val totalDrivers = users.size
                    val activePro = users.count { it.active && it.renewalAt > now }
                    val new7d = users.count { it.registeredAt >= sevenDaysAgo }
                    val priorDrivers = (totalDrivers - new7d).coerceAtLeast(0)
                    val userGrowthPct = when {
                        priorDrivers > 0 -> (new7d * 100) / priorDrivers
                        new7d > 0 -> 100
                        else -> 0
                    }
                    val proConversionPct = if (totalDrivers > 0) (activePro * 100) / totalDrivers else 0
                    b.adminDriverCount.text = totalDrivers.toString()
                    b.adminProCount.text = activePro.toString()
                    b.adminOverviewUserGrowth.text = "+${userGrowthPct}% (+${new7d} in 7d)"
                    b.adminProRateLabel.text = "Active Pro conversion: $proConversionPct% ($activePro / $totalDrivers)"
                    b.adminProRateBar.progress = proConversionPct.coerceIn(0, 100)
                    if (confirmedBookings.isNotEmpty()) {
                        renderBookingLists()
                        renderDriverRevenue(confirmedBookings)
                    }
                }.onFailure { toast("Could not load users: ${it.message}") }
            }
        } }
    }

    private fun renderUsers() {
        b.adminUsersList.removeAllViews()
        val query = b.adminUserSearch.text?.toString().orEmpty().trim()
        val digitQuery = query.filter(Char::isDigit)
        val visibleUsers = users
            .sortedByDescending { it.registeredAt }
            .filter { user ->
                query.isBlank() || user.username.contains(query, true) ||
                    user.email.contains(query, true) || user.mobile.contains(query, true) ||
                    (digitQuery.isNotBlank() && user.mobile.filter(Char::isDigit).contains(digitQuery))
            }
        if (visibleUsers.isEmpty()) {
            addLabel(b.adminUsersList, if (users.isEmpty()) "No driver accounts registered yet." else "No users match ‘$query’. Try another name or mobile number.")
            return
        }
        visibleUsers.forEach { user ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(15), dp(14), dp(15), dp(12))
                setBackgroundResource(R.drawable.bg_clay_surface)
            }
            val state = when {
                !user.active -> "BLOCKED"
                user.renewalAt > System.currentTimeMillis() -> "PRO · renew ${date(user.renewalAt)}"
                user.renewalAt > 0L -> "PRO EXPIRED"
                else -> "PENDING PRO"
            }
            val heading = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            heading.addView(TextView(this).apply {
                text = "👤"
                textSize = 21f
                gravity = android.view.Gravity.CENTER
                setPadding(dp(9), dp(7), dp(9), dp(7))
                setBackgroundResource(R.drawable.bg_clay_pill)
            })
            heading.addView(TextView(this).apply {
                text = user.username.ifBlank { "Driver" }
                setTextColor(android.graphics.Color.WHITE)
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(10), 0, dp(5), 0)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            heading.addView(TextView(this).apply {
                text = state
                textSize = 10f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(when {
                    !user.active -> android.graphics.Color.rgb(255, 138, 155)
                    user.renewalAt > System.currentTimeMillis() -> android.graphics.Color.rgb(183, 243, 107)
                    else -> android.graphics.Color.rgb(255, 190, 91)
                })
                setPadding(dp(9), dp(6), dp(9), dp(6))
                setBackgroundResource(R.drawable.bg_clay_pill)
            })
            card.addView(heading)
            addUserDetail(card, "✉", user.email, R.color.turbo_blue)
            val mobileRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(1))
            }
            mobileRow.addView(TextView(this).apply {
                text = "☎"
                textSize = 15f
                gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_success))
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            })
            mobileRow.addView(TextView(this).apply {
                text = user.mobile
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text_dim))
                setPadding(dp(7), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            val dialNumber = user.mobile.filter { it.isDigit() || it == '+' }
            if (dialNumber.length >= 6) {
                mobileRow.addView(MaterialButton(this).apply {
                    text = "Call"
                    isAllCaps = false
                    textSize = 11f
                    setTextColor(android.graphics.Color.WHITE)
                    minWidth = 0
                    minHeight = 0
                    setPadding(dp(12), dp(2), dp(12), dp(2))
                    setBackgroundResource(R.drawable.bg_clay_btn_green)
                    backgroundTintList = null
                    setOnClickListener {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$dialNumber")))
                        }.onFailure {
                            toast("No dialer app found")
                        }
                    }
                }, LinearLayout.LayoutParams(-2, dp(32)))
            }
            card.addView(mobileRow)
            addUserDetail(card, "🚘", user.vehicleNo.ifBlank { "Vehicle not added" }, R.color.turbo_warning)
            val registeredLabel = user.registeredAt.takeIf { it > 0L }?.let { "Registered ${date(it)}" }
                ?: "Registration date unavailable"
            addUserDetail(card, "◷", registeredLabel, R.color.turbo_purple)
            val planRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(4))
            }
            val planLabels = ProPlans.ALL.map { "${it.label} · ₹${it.priceRs}" }
            val planSpinner = android.widget.Spinner(this).apply {
                adapter = android.widget.ArrayAdapter(
                    this@SuperAdminActivity,
                    android.R.layout.simple_spinner_dropdown_item,
                    planLabels
                ).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(ProPlans.ALL.lastIndex)
                setBackgroundResource(R.drawable.bg_clay_pill)
                setPadding(dp(8), 0, dp(8), 0)
            }
            planRow.addView(planSpinner, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                rightMargin = dp(6)
            })
            planRow.addView(MaterialButton(this).apply {
                text = "Activate"
                isAllCaps = false
                textSize = 11f
                setTextColor(android.graphics.Color.WHITE)
                minWidth = 0
                setPadding(dp(14), 0, dp(14), 0)
                setBackgroundResource(R.drawable.bg_clay_btn_green)
                backgroundTintList = null
                setOnClickListener {
                    val plan = ProPlans.ALL.getOrElse(planSpinner.selectedItemPosition) { ProPlans.defaultPlan() }
                    activatePlanForUser(user, plan)
                }
            }, LinearLayout.LayoutParams(-2, dp(40)))
            card.addView(planRow)
            val rowOne = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val rowTwo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            addAction(rowOne, "Edit") { beginEdit(user) }
            addAction(rowOne, "Set expiry") {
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

    private fun addUserDetail(parent: LinearLayout, icon: String, value: String, colorRes: Int) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(1))
        }
        row.addView(TextView(this).apply {
            text = icon
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, colorRes))
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        })
        row.addView(TextView(this).apply {
            text = value
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text_dim))
            setPadding(dp(7), 0, 0, 0)
        })
        parent.addView(row)
    }

    private fun addAction(parent: LinearLayout, label: String, danger: Boolean = false, action: () -> Unit) {
        val button = MaterialButton(this).apply {
            text = label
            isAllCaps = false
            textSize = 10f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
            setPadding(dp(4), 0, dp(4), 0)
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
                token, AuthSession.email(this), newUser.email, selectedProStartAt, selectedProExpiryAt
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
        b.adminEditUserForm.visibility = View.VISIBLE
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
        selectedProDays = 30
        selectedProStartAt = midnightNow()
        selectedProExpiryAt = ProPlans.expiryFrom(selectedProStartAt, selectedProDays)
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
        b.adminEditUserForm.visibility = View.GONE
        updateProStartText()
    }

    private fun renderAdminPlanChips() {
        b.adminPlanButtonsRow.removeAllViews()
        ProPlans.ALL.forEach { plan ->
            val selected = plan.days == selectedProDays
            val chip = MaterialButton(this).apply {
                text = "${plan.days}d · ₹${plan.priceRs}"
                isAllCaps = false
                textSize = 11f
                setTextColor(android.graphics.Color.WHITE)
                setPadding(dp(10), 0, dp(10), 0)
                minWidth = 0
                setBackgroundResource(if (selected) R.drawable.bg_clay_btn_green else R.drawable.bg_clay_pill)
                backgroundTintList = null
                setOnClickListener {
                    selectedProDays = plan.days
                    selectedProExpiryAt = ProPlans.expiryFrom(selectedProStartAt, plan.days)
                    renderAdminPlanChips()
                    updateProStartText()
                }
            }
            b.adminPlanButtonsRow.addView(chip, LinearLayout.LayoutParams(-2, dp(36)).apply {
                rightMargin = dp(6)
            })
        }
    }

    private fun activatePlanForUser(user: RegisteredUser, plan: ProPlan) {
        val start = midnightNow()
        val expiry = ProPlans.expiryFrom(start, plan.days)
        withToken { token -> io.execute {
            val error = FirebaseUserRepo.setSubscription(token, AuthSession.email(this), user.email, start, expiry)
            runOnUiThread {
                toast(error ?: "${plan.label} (₹${plan.priceRs}) activated for ${user.email}")
                refreshUsers()
            }
        } }
    }

    private fun updateProStartText() {
        b.adminProStartText.text = "Pro starts ${date(selectedProStartAt)}"
        b.adminProExpiryText.text = "Pro expires ${date(selectedProExpiryAt)} ($selectedProDays days)"
    }

    private fun setMembership(user: RegisteredUser, chosenExpiry: Long?) {
        val start = midnightNow()
        val expiry = chosenExpiry?.let { endOfDay(it) } ?: Calendar.getInstance().apply {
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
                if (error == null) {
                    b.adminMessageInput.setText("")
                    b.adminMessageAlert.isChecked = false
                    showPublishedMessage(if (active) message else "", active)
                }
            }
        } }
    }

    private fun showPublishedMessage(message: String, active: Boolean) {
        b.adminPublishedMessageText.text = message
        b.adminPublishedMessageCard.visibility =
            if (active && message.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun loadAnnouncement() {
        withToken { token -> io.execute {
            FirebaseUserRepo.fetchAnnouncement(token).onSuccess { announcement -> runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    b.adminMessageInput.setText("")
                    b.adminMessageAlert.isChecked = false
                    showPublishedMessage(announcement.message, announcement.active)
                }
            } }
        } }
    }

    private fun refreshBookings(userTriggered: Boolean = false) {
        if (userTriggered) {
            b.adminRefreshBookings.isEnabled = false
            b.adminRefreshRevenue.isEnabled = false
            b.adminRefreshBookings.text = "Refreshing..."
            b.adminRefreshRevenue.text = "Refreshing..."
        }
        withToken { token -> io.execute {
            val result = FirebaseUserRepo.listBookings(token, AuthSession.email(this))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                b.adminRefreshBookings.isEnabled = true
                b.adminRefreshRevenue.isEnabled = true
                b.adminRefreshBookings.text = "Refresh bookings"
                b.adminRefreshRevenue.text = "Refresh revenue"
                result.onSuccess { list ->
                    confirmedBookings = list.sortedByDescending { it.bookedAt }
                    b.adminBookingCount.text = list.size.toString()
                    bookingsArchiveExpanded = false
                    revenueArchiveExpanded = false
                    renderBookingLists()
                    renderDriverRevenue(confirmedBookings)
                    if (userTriggered) {
                        val today = dayStart(System.currentTimeMillis())
                        val todayCount = confirmedBookings.count { it.bookedAt > 0L && dayStart(it.bookedAt) == today }
                        toast("Refreshed: $todayCount today · ${confirmedBookings.size} total bookings")
                    }
                }.onFailure {
                    confirmedBookings = emptyList()
                    b.adminBookingCount.text = "0"
                    bookingsArchiveExpanded = false
                    renderBookingLists()
                    b.adminBookingsEmpty.text = "Could not load bookings: ${it.message}"
                    b.adminBookingsEmpty.visibility = View.VISIBLE
                    renderDriverRevenue(emptyList(), "Could not load revenue: ${it.message}")
                    if (userTriggered) toast("Refresh failed: ${it.message}")
                }
            }
        } }
    }

    private fun renderBookingLists() {
        val today = dayStart(System.currentTimeMillis())
        val todayRows = confirmedBookings.filter { it.bookedAt > 0L && dayStart(it.bookedAt) == today }
        val pastRows = confirmedBookings.filter { it.bookedAt <= 0L || dayStart(it.bookedAt) < today }
        b.adminBookingsList.removeAllViews()
        b.adminBookingsArchiveList.removeAllViews()
        b.adminBookingsEmpty.text = if (pastRows.isNotEmpty()) {
            "No confirmed bookings for today. Earlier bookings are kept in the archive below."
        } else {
            "No confirmed bookings today. Synced confirmations will appear here."
        }
        b.adminBookingsEmpty.visibility = if (todayRows.isEmpty()) View.VISIBLE else View.GONE
        todayRows.forEach { addBookingCard(b.adminBookingsList, it) }

        val dated = pastRows.groupBy { if (it.bookedAt > 0L) dayStart(it.bookedAt) else null }
            .entries.sortedByDescending { it.key ?: Long.MIN_VALUE }
        dated.forEach { (day, rows) ->
            addArchiveDateHeader(b.adminBookingsArchiveList, day?.let(::date) ?: "Date unavailable", rows.size)
            rows.sortedByDescending { it.bookedAt }.forEach { addBookingCard(b.adminBookingsArchiveList, it) }
        }
        b.adminBookingsArchiveToggle.isEnabled = pastRows.isNotEmpty()
        b.adminBookingsArchiveToggle.text = if (bookingsArchiveExpanded) {
            "Hide past bookings · ${pastRows.size}"
        } else {
            "Past bookings archive · ${pastRows.size}"
        }
        b.adminBookingsArchiveList.visibility = if (bookingsArchiveExpanded && pastRows.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun addBookingCard(container: LinearLayout, booking: FirebaseUserRepo.BookingSummary) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundResource(R.drawable.bg_clay_surface)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = money(booking.fare)
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_success))
            textSize = 23f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(TextView(this).apply {
            text = booking.app.uppercase(Locale.getDefault())
            setTextColor(android.graphics.Color.WHITE)
            textSize = 11f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setBackgroundResource(R.drawable.bg_clay_pill)
        })
        card.addView(top)
        card.addView(TextView(this).apply {
            text = driverNameForEmail(booking.driverEmail)
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = if (booking.bookedAt > 0L) {
                "CONFIRMED  ·  ${SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(booking.bookedAt))}"
            } else "CONFIRMED  ·  Time unavailable"
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text_dim))
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
        })
        container.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })
    }

    private fun addArchiveDateHeader(container: LinearLayout, label: String, count: Int) {
        container.addView(TextView(this).apply {
            text = "$label  ·  $count ${if (count == 1) "booking" else "bookings"}"
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_blue))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(4), dp(12), dp(4), dp(8))
        }, LinearLayout.LayoutParams(-1, -2))
    }
    private data class DriverDayTotal(
        val dayStart: Long,
        val email: String,
        val fareTotal: Double,
        val bookingCount: Int
    )

    private fun renderDriverRevenue(bookings: List<FirebaseUserRepo.BookingSummary>, error: String? = null) {
        val now = System.currentTimeMillis()
        val todayStart = dayStart(now)
        val yesterdayStart = Calendar.getInstance().apply { timeInMillis = todayStart; add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
        val weekStart = Calendar.getInstance().apply { timeInMillis = todayStart; add(Calendar.DAY_OF_YEAR, -6) }.timeInMillis
        val monthStart = Calendar.getInstance().apply { timeInMillis = todayStart; set(Calendar.DAY_OF_MONTH, 1) }.timeInMillis
        fun totalBetween(start: Long, end: Long) = bookings.asSequence().filter { it.bookedAt >= start && it.bookedAt < end }.sumOf { it.fare.coerceAtLeast(0.0) }
        fun totalSince(start: Long) = bookings.asSequence().filter { it.bookedAt >= start && it.bookedAt <= now }.sumOf { it.fare.coerceAtLeast(0.0) }
        fun countSince(start: Long) = bookings.count { it.bookedAt >= start && it.bookedAt <= now }

        if (error != null) {
            b.adminRevenueToday.text = "Today · unavailable"
            b.adminRevenueWeek.text = "Last 7 days · unavailable"
            b.adminRevenueMonth.text = "This month · unavailable"
            b.adminRevenueGrowth.text = "Income growth: unavailable"
        } else {
            val todayTotal = totalSince(todayStart)
            val yesterdayTotal = totalBetween(yesterdayStart, todayStart)
            val weekTotal = totalSince(weekStart)
            val monthTotal = totalSince(monthStart)
            val todayCount = countSince(todayStart)
            val weekCount = countSince(weekStart)
            val monthCount = countSince(monthStart)

            val incomeGrowthPct = when {
                yesterdayTotal > 0.0 -> (((todayTotal - yesterdayTotal) / yesterdayTotal) * 100.0).toInt()
                todayTotal > 0.0 -> 100
                else -> 0
            }
            val growthSign = if (incomeGrowthPct >= 0) "+$incomeGrowthPct%" else "$incomeGrowthPct%"
            val overviewIncomeText = when {
                yesterdayTotal > 0.0 && todayTotal == 0.0 -> "-100% (Yest: ${money(yesterdayTotal)})"
                yesterdayTotal > 0.0 -> "$growthSign vs yest. (${money(yesterdayTotal)})"
                todayTotal > 0.0 -> "+100% (Today: ${money(todayTotal)})"
                else -> "₹0 today · ₹0 yest."
            }
            val avgPerRide = if (weekCount > 0) weekTotal / weekCount else 0.0
            val todaySharePct = if (weekCount > 0) ((todayCount * 100) / weekCount).coerceIn(0, 100) else 0

            val sevenDaysAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(7)
            val newUsers7d = users.count { it.registeredAt >= sevenDaysAgo }
            val priorUsers = (users.size - newUsers7d).coerceAtLeast(0)
            val userGrowthPct = when {
                priorUsers > 0 -> (newUsers7d * 100) / priorUsers
                newUsers7d > 0 -> 100
                else -> 0
            }

            b.adminRevenueToday.text = "Today · ${money(todayTotal)} · $todayCount rides"
            b.adminRevenueWeek.text = "Last 7 days · ${money(weekTotal)} · $weekCount rides"
            b.adminRevenueMonth.text = "This month · ${money(monthTotal)} · $monthCount rides"
            b.adminRevenueGrowth.text = "Income: $overviewIncomeText  ·  Users: +$userGrowthPct% (7d)"

            b.adminOverviewIncomeGrowth.text = overviewIncomeText
            b.adminOverviewIncomeGrowth.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (incomeGrowthPct >= 0) R.color.turbo_accent else R.color.turbo_pink
                )
            )
            b.adminOverviewRevenueSummary.text = "Today: ${money(todayTotal)}  ·  Yest: ${money(yesterdayTotal)}  ·  7d: ${money(weekTotal)}  ·  Avg: ${money(avgPerRide)}"
            b.adminTodayShareLabel.text = "Today share of 7d rides: $todaySharePct% ($todayCount / $weekCount)"
            b.adminTodayShareBar.progress = todaySharePct

            val olaCount = bookings.count { it.app.equals("Ola", ignoreCase = true) }
            val uberCount = bookings.count { it.app.equals("Uber", ignoreCase = true) }
            val rapidoCount = bookings.count { it.app.equals("Rapido", ignoreCase = true) }
            val bharatCount = bookings.count { it.app.equals("BharatTaxi", ignoreCase = true) }
            b.adminOverviewAppMix.text = "Ola $olaCount  •  Uber $uberCount  •  Rapido $rapidoCount  •  BharatTaxi $bharatCount"
        }

        val dailyTotals = bookings.asSequence()
            .filter { it.bookedAt > 0L && it.driverEmail.isNotBlank() }
            .groupBy { dayStart(it.bookedAt) to it.driverEmail }
            .map { (key, rows) -> DriverDayTotal(key.first, key.second, rows.sumOf { it.fare.coerceAtLeast(0.0) }, rows.size) }
            .sortedWith(compareByDescending<DriverDayTotal> { it.dayStart }.thenByDescending { it.fareTotal })
        val todayRows = dailyTotals.filter { it.dayStart == todayStart }
        val archiveDays = dailyTotals.filter { it.dayStart < todayStart }.groupBy { it.dayStart }.toSortedMap(compareByDescending { it })

        b.adminDriverRevenueList.removeAllViews()
        b.adminRevenueArchiveList.removeAllViews()
        todayRows.forEach { addRevenueDriverRow(b.adminDriverRevenueList, it, showDate = false) }
        archiveDays.forEach { (day, rows) ->
            val dayFare = rows.sumOf { it.fareTotal }
            val dayCount = rows.sumOf { it.bookingCount }
            b.adminRevenueArchiveList.addView(TextView(this).apply {
                text = "${date(day)}  ·  ${money(dayFare)}  ·  $dayCount rides"
                setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_blue))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(4), dp(14), dp(4), dp(8))
            }, LinearLayout.LayoutParams(-1, -2))
            rows.forEach { addRevenueDriverRow(b.adminRevenueArchiveList, it, showDate = false) }
        }

        b.adminRevenueEmpty.text = error ?: if (archiveDays.isNotEmpty()) {
            "No confirmed rides today. Earlier daily totals are saved in the archive below."
        } else "No confirmed bookings synced yet."
        b.adminRevenueEmpty.visibility = if (todayRows.isEmpty()) View.VISIBLE else View.GONE
        b.adminRevenueArchiveToggle.isEnabled = archiveDays.isNotEmpty()
        b.adminRevenueArchiveToggle.text = if (revenueArchiveExpanded) {
            "Hide past revenue · ${archiveDays.size} days"
        } else {
            "Past revenue archive · ${archiveDays.size} days"
        }
        b.adminRevenueArchiveList.visibility = if (revenueArchiveExpanded && archiveDays.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun driverNameForEmail(email: String): String {
        val norm = AuthValidator.normalizeEmail(email)
        return users.firstOrNull { AuthValidator.normalizeEmail(it.email) == norm }
            ?.username?.trim()?.takeIf { it.isNotBlank() }
            ?: email.substringBefore('@')
    }

    private fun addRevenueDriverRow(container: LinearLayout, daily: DriverDayTotal, showDate: Boolean) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundResource(R.drawable.bg_clay_surface)
        }
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        details.addView(TextView(this).apply {
            text = driverNameForEmail(daily.email)
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        details.addView(TextView(this).apply {
            text = "${if (showDate) "${date(daily.dayStart)} · " else ""}${daily.bookingCount} ${if (daily.bookingCount == 1) "ride" else "rides"}"
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_text_dim))
            textSize = 11f
            setPadding(0, dp(3), 0, 0)
        })
        card.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(TextView(this).apply {
            text = money(daily.fareTotal)
            setTextColor(ContextCompat.getColor(this@SuperAdminActivity, R.color.turbo_success))
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        container.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }
    private fun midnightNow() = dayStart(System.currentTimeMillis())
    private fun defaultProExpiry(start: Long): Long = ProPlans.expiryFrom(start, selectedProDays)
    private fun endOfDay(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = dayStart(time)
        add(Calendar.DAY_OF_YEAR, 1)
        add(Calendar.MILLISECOND, -1)
    }.timeInMillis
    private fun dayStart(time: Long) = Calendar.getInstance().apply {
        timeInMillis = time; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    private fun date(time: Long) = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(time))
    private fun money(value: Double) = String.format(Locale.US, "₹%,.0f", value)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun checkAdminAppUpdate(autoPrompt: Boolean) {
        val current = com.vasant.cab.update.AppUpdater.currentVersionName(this)
        if (!autoPrompt) {
            b.adminCheckUpdateButton.isEnabled = false
            b.adminCheckUpdateButton.text = "Checking..."
            b.adminUpdateMessage.text = "Checking for updates..."
        }
        com.vasant.cab.update.AppUpdater.checkLatest(this) { result ->
            if (isFinishing || isDestroyed) return@checkLatest
            if (!autoPrompt) {
                b.adminCheckUpdateButton.isEnabled = true
                b.adminCheckUpdateButton.text = "Check for Update"
            }
            result.onSuccess { info ->
                if (info.isNewer) {
                    b.adminUpdateStatusPill.text = "NEW ${info.tagName}"
                    b.adminUpdateStatusPill.setTextColor(ContextCompat.getColor(this, R.color.turbo_warning))
                    b.adminUpdateMessage.text = "Update ${info.tagName} is available."
                    b.adminCheckUpdateButton.text = "Download & Install (${info.tagName})"
                    if (!autoPrompt || !com.vasant.cab.update.AppUpdater.isSkipped(this, info.tagName)) {
                        com.vasant.cab.update.AppUpdater.showUpdateDialog(this, info)
                    }
                } else {
                    b.adminUpdateStatusPill.text = "v$current"
                    b.adminUpdateStatusPill.setTextColor(ContextCompat.getColor(this, R.color.turbo_accent))
                    b.adminUpdateMessage.text = "You are on the latest version (v$current)."
                    b.adminCheckUpdateButton.text = "Check for Update"
                    if (!autoPrompt) toast("App is up to date (v$current)")
                }
            }.onFailure { err ->
                if (!autoPrompt) {
                    b.adminUpdateMessage.text = "Could not check update: ${err.message ?: "Network error"}"
                    toast("Update check failed: ${err.message ?: "Network error"}")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun appVersionLabel(): String = runCatching {
        "v${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()}"
    }.getOrDefault("RideHelper")

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }
}
