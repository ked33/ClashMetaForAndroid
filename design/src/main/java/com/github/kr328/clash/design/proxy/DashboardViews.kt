package com.github.kr328.clash.design.proxy

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.ProxyTypeface
import com.github.kr328.clash.design.util.resolveThemedColor
import com.google.android.material.R as Material
import kotlin.math.roundToInt

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
internal fun View.pad(horizontal: Int, vertical: Int = horizontal) =
    setPadding(context.dp(horizontal), context.dp(vertical), context.dp(horizontal), context.dp(vertical))
internal fun View.visible(show: Boolean) { visibility = if (show) View.VISIBLE else View.GONE }
internal fun stretch() = LinearLayout.LayoutParams(0, WRAP, 1f)
internal fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.recycler() = RecyclerView(this).apply {
    itemAnimator = null
    overScrollMode = View.OVER_SCROLL_NEVER
    isVerticalScrollBarEnabled = false
    layoutTransition = null
}

internal class Palette(val ctx: Context) {
    val primary = ctx.resolveThemedColor(Material.attr.colorPrimary)
    val onPrimary = ctx.resolveThemedColor(Material.attr.colorOnPrimary)
    val surface = ctx.resolveThemedColor(Material.attr.colorSurface)
    val text = ctx.resolveThemedColor(Material.attr.colorOnSurface)
    val error = ContextCompat.getColor(ctx, R.color.color_error)
    val muted = ColorUtils.blendARGB(surface, text, .62f)
    val chip = ColorUtils.blendARGB(surface, text, .065f)
    val face = ProxyTypeface.get(ctx)
    val levels = intArrayOf(primary, muted, error, ColorUtils.blendARGB(surface, text, .24f))
    fun shape(fill: Int, radius: Int = 12) = GradientDrawable().apply {
        cornerRadius = ctx.dp(radius).toFloat()
        setColor(fill)
    }
    fun label(size: Int, color: Int = text) = TextView(ctx).apply {
        setTextColor(color)
        typeface = face
        textSize = size.toFloat()
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
    }
    fun button(title: String, click: () -> Unit) = label(13).apply {
        text = title
        gravity = Gravity.CENTER
        minHeight = ctx.dp(36)
        pad(9, 5)
        background = shape(chip, 9)
        isFocusable = true
        setOnClickListener { click() }
    }
    fun action(icon: Int, description: Int, click: () -> Unit) = ImageView(ctx).apply {
        setImageResource(icon)
        setColorFilter(text)
        contentDescription = ctx.getString(description)
        pad(8)
        layoutParams = LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(36)).apply { marginStart = ctx.dp(4) }
        background = shape(chip, 18)
        isFocusable = true
        setOnClickListener { click() }
    }
    fun field(label: Int) = EditText(ctx).apply {
        setHint(label)
        textSize = 13f
        setTextColor(this@Palette.text)
        setHintTextColor(muted)
        setSingleLine(true)
        background = shape(chip, 8)
        minimumHeight = ctx.dp(36)
        minWidth = 0
        pad(8, 6)
    }
    fun active(view: TextView, selected: Boolean) {
        view.isSelected = selected
        view.setTextColor(if (selected) onPrimary else text)
        (view.background as? GradientDrawable)?.setColor(if (selected) primary else chip)
    }
}

internal fun AlertDialog.Builder.instant(): AlertDialog = create().apply {
    window?.setWindowAnimations(0)
    show()
}
