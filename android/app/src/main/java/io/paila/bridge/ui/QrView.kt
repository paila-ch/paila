package io.paila.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.min

/**
 * Zero-dependency Canvas QR Code view backed by [SimpleQrEncoder].
 * Always renders crisp solid black modules on a pure white quiet-zone box so cameras scan
 * reliably on both OLED Night and E-Ink Paper displays.
 */
class QrView(context: Context) : View(context) {

    var data: String = ""
        set(value) {
            if (field == value) return
            field = value
            matrix = SimpleQrEncoder.encode(value)
            visibility = if (matrix != null) VISIBLE else GONE
            invalidate()
        }

    private var matrix: QrMatrix? = null
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val modulePaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    init {
        visibility = GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (DEFAULT_SIZE_DP * density).toInt()
        val size = min(resolveSize(desired, widthMeasureSpec), resolveSize(desired, heightMeasureSpec))
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = matrix ?: return
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        val leftOffset = (width - side) / 2f
        val topOffset = (height - side) / 2f
        canvas.drawRect(leftOffset, topOffset, leftOffset + side, topOffset + side, bgPaint)

        val totalModules = m.size + QUIET_MODULES * 2
        val cell = side / totalModules
        for (y in 0 until m.size) {
            val top = topOffset + (y + QUIET_MODULES) * cell
            val bottom = topOffset + (y + QUIET_MODULES + 1) * cell
            for (x in 0 until m.size) {
                if (m.get(x, y)) {
                    val left = leftOffset + (x + QUIET_MODULES) * cell
                    val right = leftOffset + (x + QUIET_MODULES + 1) * cell
                    canvas.drawRect(left, top, right, bottom, modulePaint)
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_SIZE_DP = 220
        const val QUIET_MODULES = 4 // ISO/IEC 18004 minimum quiet zone
    }
}
