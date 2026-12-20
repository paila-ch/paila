package io.paila.bridge.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

enum class PillStyle { PRIMARY, ACCENT, SECONDARY, QUIET }

/**
 * Small, dependency-free view factory for the companion UI so every screen shares the same
 * rounded cards, pill buttons and choice chips. Paper palettes get thicker strokes and no ripples.
 */
class PailaWidgets(private val context: Context, val palette: PailaPalette) {

    private val density = context.resources.displayMetrics.density
    private val strokePx = dp(palette.borderWidthDp)
    /** Larger typography across the companion UI, controlled explicitly per palette. */
    private val fontScale = palette.fontScale

    fun dp(value: Int): Int = if (value <= 0) 0 else (value * density + 0.5f).toInt().coerceAtLeast(1)

    fun text(
        value: CharSequence,
        sizeSp: Float = 16f,
        color: Int = palette.textPrimary,
        bold: Boolean = false
    ): TextView = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp * fontScale)
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setLineSpacing(0f, 1.18f)
    }

    fun card(borderColor: Int = palette.cardBorder): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = PailaTheme.roundedBox(palette.card, borderColor, strokePx, dp(22).toFloat())
        setPadding(dp(20), dp(18), dp(20), dp(18))
        layoutParams = blockParams(bottomMarginDp = 16)
    }

    /** Small rounded status chip, e.g. "Auf dem Pult · 78 %". */
    fun chip(value: CharSequence, color: Int = palette.textMuted): TextView = text(value, 13f, color).apply {
        background = PailaTheme.roundedBox(palette.card, palette.cardBorder, strokePx, dp(14).toFloat())
        setPadding(dp(12), dp(6), dp(12), dp(6))
        maxLines = 1
    }

    /** Full-width warning strip inside a card. */
    fun banner(value: CharSequence, color: Int = palette.amber): TextView = text(value, 14f, color, bold = true).apply {
        val fill = if (!palette.isEInk) PailaTheme.withAlpha(color, 0.12f) else palette.card
        background = PailaTheme.roundedBox(fill, color, strokePx, dp(12).toFloat())
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = blockParams(bottomMarginDp = 12)
    }

    fun pill(label: CharSequence, style: PillStyle = PillStyle.SECONDARY, onClick: () -> Unit): Button =
        Button(context).apply {
            text = label
            isAllCaps = false
            stateListAnimator = null
            val minH = dp(palette.minButtonHeightDp)
            minHeight = minH
            minimumHeight = minH
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * fontScale)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            stylePill(this, style)
            setOnClickListener { onClick() }
        }

    fun stylePill(button: Button, style: PillStyle) {
        val (fill, stroke, textColor) = when (style) {
            PillStyle.PRIMARY -> Triple(palette.btnPrimaryBg, palette.btnPrimaryBg, palette.btnPrimaryText)
            PillStyle.ACCENT -> Triple(palette.accent, palette.accent, palette.btnPrimaryText)
            PillStyle.SECONDARY -> Triple(palette.card, palette.cardBorder, palette.textPrimary)
            PillStyle.QUIET -> Triple(Color.TRANSPARENT, Color.TRANSPARENT, palette.accent)
        }
        button.background = withRipple(PailaTheme.roundedBox(fill, stroke, strokePx, dp(26).toFloat()), textColor)
        button.setTextColor(textColor)
    }

    fun setPillEnabled(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    /** Horizontal row of equally weighted views with a small gap. */
    fun row(vararg children: View, gapDp: Int = 10): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = blockParams(bottomMarginDp = 12)
        children.forEachIndexed { i, child ->
            addView(child, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(gapDp)
            })
        }
    }

    /** Single-choice pill selector; the selected option is filled with the accent colour. */
    fun choiceRow(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit): LinearLayout {
        val compact = options.size >= 4
        val minChoiceSp = if (compact) 9 else 12
        val hPad = dp(if (options.size >= 5) 4 else if (compact) 6 else 8)
        val gapDp = if (options.size >= 5) 4 else if (compact) 6 else 8
        val pills = options.map { (value, label) ->
            pill(label, if (value == selected) PillStyle.ACCENT else PillStyle.SECONDARY) {
                if (value != selected) onSelect(value)
            }.apply {
                val maxChoiceSp = when {
                    palette.isEInk -> 19
                    palette.fontScale >= 1.24f -> 17
                    else -> 16
                }
                minWidth = 0
                minimumWidth = 0
                setTextSize(TypedValue.COMPLEX_UNIT_SP, maxChoiceSp.toFloat())
                setPadding(hPad, dp(8), hPad, dp(8))
                isSingleLine = true
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(minChoiceSp, maxChoiceSp, 1, TypedValue.COMPLEX_UNIT_SP)
                isSelected = value == selected
            }
        }
        return row(*pills.toTypedArray(), gapDp = gapDp)
    }

    fun sectionLabel(value: CharSequence): TextView = text(value, 13f, palette.textMuted, bold = true).apply {
        letterSpacing = 0.06f
        layoutParams = blockParams(topMarginDp = 4, bottomMarginDp = 8)
    }

    fun blockParams(topMarginDp: Int = 0, bottomMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(bottomMarginDp)
        }

    private fun withRipple(content: Drawable, rippleBase: Int): Drawable =
        if (palette.animate) {
            RippleDrawable(ColorStateList.valueOf(PailaTheme.withAlpha(rippleBase, 0.18f)), content, null)
        } else {
            content
        }
}
