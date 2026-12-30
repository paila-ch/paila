package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

internal object UiStyle {
    const val MIN_TOUCH_DP = 72
    const val BORDER_DP = 2
    val DISABLED_GRAY: Int = Color.rgb(0xA0, 0xA0, 0xA0)

    fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    fun borderedBox(context: Context, bgColor: Int = Color.WHITE, borderDp: Int = BORDER_DP, borderColor: Int = Color.BLACK): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            setStroke(dp(context, borderDp).coerceAtLeast(1), borderColor)
        }
    }

    fun plainButton(context: Context, label: String, textSizeSp: Float = 20f, bold: Boolean = true): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = borderedBox(context)
            minHeight = dp(context, MIN_TOUCH_DP)
            val padH = dp(context, 16)
            val padV = dp(context, 8)
            setPadding(padH, padV, padH, padV)
            isClickable = true
            isFocusable = false
            overScrollMode = View.OVER_SCROLL_NEVER
            stateListAnimator = null
        }
    }

    fun plainLabel(context: Context, label: String, textSizeSp: Float = 20f, bold: Boolean = false): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
    }

    /** Button with a large drawn arrow, and optionally a label after it. */
    fun arrowButton(
        context: Context,
        pointsRight: Boolean,
        arrowDp: Int,
        label: String = "",
        textSizeSp: Float = 30f
    ): TextView = plainButton(context, label, textSizeSp).apply {
        val arrow = ArrowDrawable(pointsRight, dp(context, arrowDp))
        if (label.isEmpty()) {
            foreground = arrow
            foregroundGravity = Gravity.CENTER
            contentDescription = if (pointsRight) "Nächste Seite" else "Vorherige Seite"
        } else {
            setCompoundDrawablesWithIntrinsicBounds(arrow, null, null, null)
            compoundDrawablePadding = dp(context, 12)
        }
    }

    /**
     * Shared top bar used by Home, Overview, and Reader so A- and A+ sit at the
     * exact same top-right pixel coordinates on every screen.
     */
    fun topBarWithFontButtons(
        context: Context,
        leftView: View,
        leftFillWeight: Boolean,
        onFontSmaller: () -> Unit,
        onFontLarger: () -> Unit
    ): LinearLayout {
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(context, 12)
            val padV = dp(context, 8)
            setPadding(padH, padV, padH, padV)
        }
        val fontBtnWidth = dp(context, 104)
        val gap = dp(context, 10)
        val smallerBtn = plainButton(context, "A−", textSizeSp = 34f).apply {
            setOnClickListener { onFontSmaller() }
        }
        val largerBtn = plainButton(context, "A+", textSizeSp = 40f).apply {
            setOnClickListener { onFontLarger() }
        }

        if (leftFillWeight) {
            topBar.addView(
                leftView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = gap
                }
            )
        } else {
            topBar.addView(
                leftView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            topBar.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        }
        topBar.addView(
            smallerBtn,
            LinearLayout.LayoutParams(fontBtnWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        topBar.addView(
            largerBtn,
            LinearLayout.LayoutParams(fontBtnWidth, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = gap
            }
        )
        return topBar
    }
}
