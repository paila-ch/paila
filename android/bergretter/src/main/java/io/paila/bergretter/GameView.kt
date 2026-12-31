package io.paila.bergretter

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

@SuppressLint("ViewConstructor")
class GameView(context: Context, game: Game, private val onAction: (Action) -> Unit) : View(context) {
    private val pen = CanvasPen()
    private val screens = Screens(pen)
    private var hits: List<Hit> = emptyList()
    private var pressed: Hit? = null
    private var scale = 1f
    private var left = 0f
    private var top = 0f
    private var black = false
    private val showPage = Runnable {
        black = false
        invalidate()
    }

    var game: Game = game
        set(value) {
            if (value == field) return
            val newPage = value.phase != field.phase
            field = value
            hits = emptyList()
            if (newPage) {
                // E-Ink keeps a faint trace of the last page, which could give a secret clue away.
                black = true
                removeCallbacks(showPage)
                postDelayed(showPage, BLACK_MS)
            }
            invalidate()
        }

    override fun onDetachedFromWindow() {
        removeCallbacks(showPage)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (black) Color.BLACK else Color.WHITE)
        if (black) return
        scale = minOf(width / Screens.WIDTH, height / Screens.HEIGHT)
        left = (width - Screens.WIDTH * scale) / 2
        top = (height - Screens.HEIGHT * scale) / 2
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        pen.canvas = canvas
        hits = screens.draw(game)
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val hit = hits.firstOrNull { it.contains((event.x - left) / scale, (event.y - top) / scale) }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> pressed = hit
            MotionEvent.ACTION_UP -> {
                if (hit != null && hit == pressed) onAction(hit.action)
                pressed = null
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        return true
    }

    private class CanvasPen : Pen {
        lateinit var canvas: Canvas
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val letters = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val path = Path()

        private fun color(ink: Ink) = when (ink) {
            Ink.BLACK -> Color.BLACK
            Ink.WHITE -> Color.WHITE
            Ink.GRAY -> Color.rgb(0xA0, 0xA0, 0xA0)
        }

        override fun rect(x: Float, y: Float, w: Float, h: Float, ink: Ink) {
            fill.color = color(ink)
            canvas.drawRect(x, y, x + w, y + h, fill)
        }

        override fun circle(x: Float, y: Float, r: Float, ink: Ink) {
            fill.color = color(ink)
            canvas.drawCircle(x, y, r, fill)
        }

        override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, ink: Ink) {
            stroke.color = color(ink)
            stroke.strokeWidth = width
            canvas.drawLine(x1, y1, x2, y2, stroke)
        }

        override fun shape(ink: Ink, vararg xy: Float) {
            path.rewind()
            path.moveTo(xy[0], xy[1])
            for (i in 2 until xy.size step 2) path.lineTo(xy[i], xy[i + 1])
            path.close()
            fill.color = color(ink)
            canvas.drawPath(path, fill)
        }

        override fun text(text: String, x: Float, y: Float, size: Float, ink: Ink, bold: Boolean) {
            style(size, bold)
            letters.color = color(ink)
            canvas.drawText(text, x, y, letters)
        }

        override fun textWidth(text: String, size: Float, bold: Boolean): Float {
            style(size, bold)
            return letters.measureText(text)
        }

        private fun style(size: Float, bold: Boolean) {
            letters.textSize = size
            letters.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private companion object {
        const val BLACK_MS = 350L
    }
}
