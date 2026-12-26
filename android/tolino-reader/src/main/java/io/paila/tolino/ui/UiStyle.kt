package io.paila.tolino.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView

internal object UiStyle {
    const val MIN_TOUCH_DP = 72
    const val BORDER_DP = 2

    fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    fun borderedBox(context: Context, bgColor: Int = Color.WHITE, borderDp: Int = BORDER_DP): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            setStroke(dp(context, borderDp).coerceAtLeast(1), Color.BLACK)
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
}
