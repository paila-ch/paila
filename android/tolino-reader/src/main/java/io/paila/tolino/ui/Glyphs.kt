package io.paila.tolino.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/** Bold arrow, drawn because the font's arrow glyphs are thin and small on E-Ink. */
internal class ArrowDrawable(private val pointsRight: Boolean, private val sizePx: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = sizePx * 0.15f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val r = sizePx * 0.40f
        val d = if (pointsRight) 1f else -1f
        path.reset()
        path.moveTo(cx - d * r, cy)
        path.lineTo(cx + d * r, cy)
        path.moveTo(cx + d * r * 0.1f, cy - r * 0.9f)
        path.lineTo(cx + d * r, cy)
        path.lineTo(cx + d * r * 0.1f, cy + r * 0.9f)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Position within an article or list: one box per page while they stay readable, else a solid bar. */
internal class ProgressBarView(context: Context) : View(context) {
    private var position = 1
    private var total = 1
    private val stroke = UiStyle.dp(context, 2).toFloat()
    private val line = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = stroke
    }
    private val fill = Paint().apply { color = Color.BLACK }

    fun setProgress(position: Int, total: Int) {
        val safeTotal = total.coerceAtLeast(1)
        val safePosition = position.coerceIn(1, safeTotal)
        contentDescription = "Seite $safePosition von $safeTotal"
        if (safeTotal == this.total && safePosition == this.position) return
        this.total = safeTotal
        this.position = safePosition
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft + stroke / 2
        val top = paddingTop + stroke / 2
        val right = width - paddingRight - stroke / 2
        val bottom = height - paddingBottom - stroke / 2
        val step = (right - left) / total
        canvas.drawRect(left, top, left + step * position, bottom, fill)
        canvas.drawRect(left, top, right, bottom, line)
        if (step >= UiStyle.dp(context, 14)) {
            for (i in 1 until total) {
                val x = left + step * i
                line.color = if (i < position) Color.WHITE else Color.BLACK
                canvas.drawLine(x, top + stroke, x, bottom - stroke, line)
            }
            line.color = Color.BLACK
        }
    }
}

/** Slim bar for the position in the whole paper. */
internal class OverallProgressView(context: Context) : View(context) {
    private var fraction = 0f
    private val stroke = UiStyle.dp(context, 2).toFloat()
    private val line = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = stroke
    }
    private val fill = Paint().apply { color = Color.BLACK }

    fun setFraction(value: Float) {
        contentDescription = "${Math.round(value * 100)} Prozent der Zeitung"
        if (value == fraction) return
        fraction = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width * fraction, height.toFloat(), fill)
        canvas.drawRect(stroke / 2, stroke / 2, width - stroke / 2, height - stroke / 2, line)
    }
}

/** Eleven light levels as growing bars. */
internal class LightLevelView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    var level = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val sunSize = height.toFloat()
        val cx = sunSize / 2
        val cy = height / 2f
        val r = sunSize * 0.17f
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = UiStyle.dp(context, 3).toFloat()
        for (i in 0 until 8) {
            val a = Math.PI * i / 4
            val c = cos(a).toFloat()
            val s = sin(a).toFloat()
            canvas.drawLine(cx + c * r * 1.6f, cy + s * r * 1.6f, cx + c * r * 2.5f, cy + s * r * 2.5f, paint)
        }
        val left = sunSize * 1.15f
        val steps = io.paila.tolino.core.FrontLight.MAX_LEVEL
        val slot = (width - left) / steps
        paint.strokeWidth = UiStyle.dp(context, 1).toFloat()
        for (i in 0 until steps) {
            val h = height * (0.3f + 0.6f * (i + 1) / steps)
            val x = left + slot * i
            paint.style = if (i < level) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            canvas.drawRect(x + slot * 0.15f, height * 0.95f - h, x + slot * 0.8f, height * 0.95f, paint)
        }
    }
}

/** Wi-Fi fan with [bars] 0..3 filled; crossed out when [connected] is false. */
internal class WifiView(context: Context) : View(context) {
    private var connected = false
    private var bars = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    fun set(connected: Boolean, bars: Int) {
        contentDescription = if (connected) "WLAN verbunden" else "Kein WLAN"
        if (this.connected == connected && this.bars == bars) return
        this.connected = connected
        this.bars = bars
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val base = height * 0.86f
        val unit = minOf(width / 2f, height * 0.8f)
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        canvas.drawCircle(cx, base, unit * 0.13f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = unit * 0.15f
        for (i in 1..3) {
            val r = unit * (0.08f + 0.27f * i)
            paint.color = if (connected && i <= bars) Color.BLACK else Color.LTGRAY
            oval.set(cx - r, base - r, cx + r, base + r)
            canvas.drawArc(oval, 225f, 90f, false, paint)
        }
        if (!connected) {
            paint.color = Color.BLACK
            canvas.drawLine(cx - unit * 0.6f, height * 0.12f, cx + unit * 0.6f, height * 0.95f, paint)
        }
    }
}

internal class BatteryView(context: Context) : View(context) {
    private var percent = -1
    private var charging = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bolt = Path()

    fun set(percent: Int, charging: Boolean) {
        if (this.percent == percent && this.charging == charging) return
        this.percent = percent
        this.charging = charging
        contentDescription = "Akku $percent Prozent" + if (charging) ", lädt" else ""
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = UiStyle.dp(context, 3).toFloat()
        val w = width - s * 2
        val h = height.toFloat()
        paint.color = Color.BLACK
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = s
        canvas.drawRect(s / 2, s / 2, w - s / 2, h - s / 2, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRect(w, h * 0.3f, w + s * 1.6f, h * 0.7f, paint)
        val inner = w - s * 4
        canvas.drawRect(s * 2, s * 2, s * 2 + inner * percent.coerceIn(0, 100) / 100f, h - s * 2, paint)
        if (charging) {
            bolt.reset()
            bolt.moveTo(w * 0.56f, h * 0.10f)
            bolt.lineTo(w * 0.34f, h * 0.56f)
            bolt.lineTo(w * 0.50f, h * 0.56f)
            bolt.lineTo(w * 0.44f, h * 0.90f)
            bolt.lineTo(w * 0.66f, h * 0.44f)
            bolt.lineTo(w * 0.50f, h * 0.44f)
            bolt.close()
            paint.color = Color.WHITE
            paint.style = Paint.Style.FILL_AND_STROKE
            canvas.drawPath(bolt, paint)
            paint.color = Color.BLACK
            paint.style = Paint.Style.FILL
            canvas.drawPath(bolt, paint)
        }
    }
}
