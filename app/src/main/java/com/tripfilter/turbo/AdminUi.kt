package com.vasant.cab

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.vasant.cab.databinding.ItemAdminRowBinding

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
fun Context.color(res: Int): Int = ContextCompat.getColor(this, res)

/** Soft tinted pill: coloured text on a translucent version of the same colour. */
fun TextView.stylePill(color: Int, radiusDp: Int = 12) {
    setTextColor(color)
    background = GradientDrawable().apply {
        cornerRadius = context.dp(radiusDp).toFloat()
        setColor(ColorUtils.setAlphaComponent(color, 40))
    }
    setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
}

fun TextView.styleAvatar(color: Int) {
    setTextColor(color)
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ColorUtils.setAlphaComponent(color, 45))
    }
}

fun UserState.color(ctx: Context): Int = ctx.color(
    when (this) {
        UserState.BLOCKED -> R.color.adm_red
        UserState.PRO -> R.color.adm_green
        UserState.EXPIRING -> R.color.adm_amber
        UserState.EXPIRED -> R.color.adm_red
        UserState.PENDING -> R.color.adm_purple
    }
)

/** Filter chip that looks the same everywhere in the admin panel. */
fun Context.filterChip(label: String, checked: Boolean, onClick: () -> Unit): Chip =
    Chip(this).apply {
        text = label
        isCheckable = true
        isChecked = checked
        isCheckedIconVisible = false
        chipStrokeWidth = 0f
        chipBackgroundColor = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ctx(R.color.adm_blue), ctx(R.color.adm_surface_alt))
        )
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ctx(R.color.adm_bg), ctx(R.color.adm_text_dim))
            )
        )
        setOnClickListener { onClick() }
    }

private fun Context.ctx(res: Int) = color(res)

// ─────────────────────────────────────────────────────────────
//  Bottom action sheet (used for "manage driver" and plan picking)
// ─────────────────────────────────────────────────────────────
data class SheetAction(
    val icon: String,
    val label: String,
    val danger: Boolean = false,
    val onClick: () -> Unit
)

fun Activity.showActionSheet(title: String, subtitle: String?, actions: List<SheetAction>) {
    val dialog = BottomSheetDialog(this)
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
    }
    column.addView(TextView(this).apply {
        text = title
        textSize = 18f
        setTextColor(color(R.color.adm_text))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    })
    if (!subtitle.isNullOrBlank()) {
        column.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(color(R.color.adm_text_dim))
            setPadding(0, dp(3), 0, dp(10))
        })
    }
    val ripple = TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }
    actions.forEach { action ->
        column.addView(TextView(this).apply {
            text = "${action.icon}   ${action.label}"
            textSize = 15f
            setTextColor(color(if (action.danger) R.color.adm_red else R.color.adm_text))
            setPadding(dp(6), dp(14), dp(6), dp(14))
            setBackgroundResource(ripple.resourceId)
            setOnClickListener { dialog.dismiss(); action.onClick() }
        })
    }
    val scroll = ScrollView(this).apply {
        setBackgroundResource(R.drawable.bg_adm_sheet)
        addView(column)
    }
    dialog.setContentView(scroll)
    dialog.setOnShowListener {
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
    }
    dialog.show()
}

// ─────────────────────────────────────────────────────────────
//  Generic "row" model used by leaderboards, expiring list, archive…
// ─────────────────────────────────────────────────────────────
data class AdminRowModel(
    val key: String,
    val rank: String,
    val title: String,
    val subtitle: String,
    val value: String,
    val valueColor: Int,
    val fraction: Int = -1,     // 0..100 draws a thin progress bar, -1 hides it
    val photoUrl: String = "",
    val showAvatar: Boolean = false
)

fun ItemAdminRowBinding.bindRow(m: AdminRowModel) {
    rowRank.text = m.rank
    if (m.showAvatar) {
        rowAvatarBox.visibility = View.VISIBLE
        rowAvatar.text = AdminFormat.initial(m.title)
        rowAvatar.styleAvatar(Color.parseColor("#38BDF8"))
        AdminAvatarLoader.load(m.photoUrl, rowPhoto)
    } else {
        rowAvatarBox.visibility = View.GONE
        rowPhoto.tag = null
        rowPhoto.visibility = View.GONE
    }
    rowTitle.text = m.title
    rowSubtitle.text = m.subtitle
    rowValue.text = m.value
    rowValue.setTextColor(m.valueColor)
    if (m.fraction >= 0) {
        rowBar.visibility = View.VISIBLE
        rowBar.setIndicatorColor(m.valueColor)
        rowBar.setProgressCompat(m.fraction.coerceIn(0, 100), false)
    } else {
        rowBar.visibility = View.GONE
    }
}

/** Fills a small, non-scrolling container (≤ ~10 rows) without a RecyclerView. */
fun LinearLayout.fillRows(rows: List<AdminRowModel>, onClick: ((AdminRowModel) -> Unit)? = null) {
    removeAllViews()
    val inflater = LayoutInflater.from(context)
    rows.forEach { model ->
        val row = ItemAdminRowBinding.inflate(inflater, this, false)
        row.bindRow(model)
        if (onClick != null) row.root.setOnClickListener { onClick(model) }
        addView(row.root)
    }
}

/** Loads and caches circular Google profile pictures for admin lists and podium cards. */
object AdminAvatarLoader {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()
    private val exec = java.util.concurrent.Executors.newFixedThreadPool(3)

    fun load(url: String?, target: android.widget.ImageView) {
        val clean = url.orEmpty().trim()
        target.tag = clean
        if (!clean.startsWith("http")) {
            target.visibility = View.GONE
            return
        }
        cache[clean]?.let {
            target.setImageBitmap(it)
            target.visibility = View.VISIBLE
            return
        }
        target.visibility = View.GONE
        exec.execute {
            val bmp = runCatching {
                val conn = (java.net.URL(clean).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val raw = conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
                        ?: return@runCatching null
                    val size = minOf(raw.width, raw.height).coerceAtLeast(1)
                    val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(out)
                    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    val shader = android.graphics.BitmapShader(
                        raw,
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    val matrix = android.graphics.Matrix()
                    matrix.setTranslate(-((raw.width - size) / 2f), -((raw.height - size) / 2f))
                    shader.setLocalMatrix(matrix)
                    paint.shader = shader
                    val r = size / 2f
                    canvas.drawCircle(r, r, r, paint)
                    out
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@execute
            cache[clean] = bmp
            target.post {
                if (target.tag == clean) {
                    target.setImageBitmap(bmp)
                    target.visibility = View.VISIBLE
                }
            }
        }
    }
}

/** Loads and caches small driver-app icons from app/src/main/assets/. */
object AdminAssetIcons {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()

    fun assetFileFor(app: String?): String? = when (AdminAnalytics.canonicalApp(app.orEmpty()).lowercase()) {
        "ola" -> "ola.webp"
        "uber" -> "uber.webp"
        "rapido" -> "rapido.webp"
        "bharattaxi", "bharat taxi" -> "bharat_taxi.webp"
        else -> null
    }

    fun get(context: Context, fileName: String): android.graphics.Bitmap? {
        cache[fileName]?.let { return it }
        val bmp = runCatching {
            context.assets.open(fileName).use { android.graphics.BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null
        cache[fileName] = bmp
        return bmp
    }
}
