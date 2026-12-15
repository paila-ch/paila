package io.paila.bridge.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * PAILA's calm concentric emblem.
 *
 * - Animated palettes ([PailaPalette.animate], Night): a slow breathing halo (plus gentle
 *   1-minute pixel shift to prevent OLED burn-in) driven by one [ValueAnimator] that only runs
 *   while attached, visible and in an active state (LIVE, WORKING, WAITING_APPROVAL).
 * - Static palettes (Paper / E-Ink): crisp, opaque concentric rings drawn once — no alpha,
 *   no animation, so nothing ghosts or flickers.
 *
 * State is encoded by shape as well as colour so monochrome E-Ink stays unmistakable:
 * ring = LIVE, segmented arc + orbiting dot = WORKING, solid dot = WAITING_APPROVAL,
 * two bars = PAUSED, dashed outer ring + horizontal dash = OFFLINE.
 */
class PailaHaloView(context: Context) : View(context) {

    var palette: PailaPalette = PailaPalette.NIGHT
        set(value) {
            if (field == value) return
            field = value
            updateAnimation()
            invalidate()
        }

    var state: CompanionState = CompanionState.LIVE
        set(value) {
            if (field == value) return
            field = value
            contentDescription = describe(value)
            updateAnimation()
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)
    }
    private val arcRect = RectF()

    /** 0..1 breathing/orbit phase; frozen at [REST_PHASE] whenever the animator is not running. */
    private var phase = REST_PHASE

    private val breathing = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = BREATH_DURATION_MS
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    private var visibleToUser = false

    init {
        contentDescription = describe(state)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        breathing.cancel()
        phase = REST_PHASE
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visibleToUser = isVisible
        updateAnimation()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (DEFAULT_SIZE_DP * density).toInt()
        val size = min(resolveSize(desired, widthMeasureSpec), resolveSize(desired, heightMeasureSpec))
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val shiftPx = if (palette.animate) burnInShiftPx() else Pair(0f, 0f)
        val cx = width / 2f + shiftPx.first
        val cy = height / 2f + shiftPx.second
        val radius = min(width, height) / 2f - 5f * density
        if (radius <= 0f) return
        val color = stateColor()

        when {
            state == CompanionState.OFFLINE -> drawOfflineRings(canvas, cx, cy, radius, color)
            palette.animate -> drawBreathingHalo(canvas, cx, cy, radius, color)
            else -> drawPaperRings(canvas, cx, cy, radius, color)
        }

        if (state == CompanionState.WORKING) {
            drawWorkingOrbit(canvas, cx, cy, radius * 0.80f, color)
        }

        fillPaint.color = color
        canvas.drawCircle(cx, cy, radius * CORE_RATIO, fillPaint)
        drawEmblem(canvas, cx, cy, radius * CORE_RATIO)
    }

    /** Gentle +/-2.5dp minute-by-minute pixel shift to prevent OLED burn-in on desk mounts. */
    private fun burnInShiftPx(): Pair<Float, Float> {
        val minuteSlot = ((System.currentTimeMillis() / 60_000L) % 8L).toInt()
        val angle = minuteSlot * (PI / 4.0)
        val amp = 2.5f * density
        return (cos(angle).toFloat() * amp) to (sin(angle).toFloat() * amp)
    }

    private fun drawBreathingHalo(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        val p = if (state == CompanionState.PAUSED) REST_PHASE else phase
        fillPaint.color = PailaTheme.withAlpha(color, 0.08f + 0.10f * p)
        canvas.drawCircle(cx, cy, radius * (0.82f + 0.18f * p), fillPaint)
        fillPaint.color = PailaTheme.withAlpha(color, 0.14f + 0.08f * p)
        canvas.drawCircle(cx, cy, radius * (0.64f + 0.10f * p), fillPaint)
        strokePaint.strokeWidth = 1.5f * density
        strokePaint.color = PailaTheme.withAlpha(color, 0.45f + 0.25f * p)
        canvas.drawCircle(cx, cy, radius * (0.72f + 0.14f * p), strokePaint)
    }

    private fun drawPaperRings(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2f * density
        canvas.drawCircle(cx, cy, radius * 0.96f, strokePaint)
        strokePaint.color = palette.textPrimary
        strokePaint.strokeWidth = 1.5f * density
        canvas.drawCircle(cx, cy, radius * 0.78f, strokePaint)
        strokePaint.color = color
        strokePaint.strokeWidth = 3f * density
        canvas.drawCircle(cx, cy, radius * 0.62f, strokePaint)
    }

    private fun drawOfflineRings(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        dashedPaint.color = color
        dashedPaint.strokeWidth = 2.5f * density
        canvas.drawCircle(cx, cy, radius * 0.88f, dashedPaint)
        dashedPaint.strokeWidth = 2f * density
        canvas.drawCircle(cx, cy, radius * 0.66f, dashedPaint)
    }

    private fun drawWorkingOrbit(canvas: Canvas, cx: Float, cy: Float, orbitR: Float, color: Int) {
        if (palette.animate) {
            val angle = (phase * 2.0 * PI) - PI / 2.0
            val ox = cx + (cos(angle) * orbitR).toFloat()
            val oy = cy + (sin(angle) * orbitR).toFloat()
            fillPaint.color = color
            canvas.drawCircle(ox, oy, 5.5f * density, fillPaint)
        } else {
            // Static 3-segment arc for crisp monochrome E-Ink readability
            strokePaint.color = palette.textPrimary
            strokePaint.strokeWidth = 3.5f * density
            arcRect.set(cx - orbitR, cy - orbitR, cx + orbitR, cy + orbitR)
            canvas.drawArc(arcRect, -60f, 80f, false, strokePaint)
            canvas.drawArc(arcRect, 60f, 80f, false, strokePaint)
            canvas.drawArc(arcRect, 180f, 80f, false, strokePaint)
        }
    }

    private fun drawEmblem(canvas: Canvas, cx: Float, cy: Float, coreRadius: Float) {
        val ink = palette.bg
        when (state) {
            CompanionState.LIVE -> {
                strokePaint.color = ink
                strokePaint.strokeWidth = 3f * density
                canvas.drawCircle(cx, cy, coreRadius * 0.42f, strokePaint)
            }
            CompanionState.WORKING -> {
                strokePaint.color = ink
                strokePaint.strokeWidth = 3.5f * density
                val r = coreRadius * 0.42f
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcRect, -90f, 250f, false, strokePaint)
            }
            CompanionState.WAITING_APPROVAL -> {
                fillPaint.color = ink
                canvas.drawCircle(cx, cy, coreRadius * 0.22f, fillPaint)
            }
            CompanionState.PAUSED -> {
                strokePaint.color = ink
                strokePaint.strokeWidth = 4f * density
                val dx = coreRadius * 0.2f
                val dy = coreRadius * 0.36f
                canvas.drawLine(cx - dx, cy - dy, cx - dx, cy + dy, strokePaint)
                canvas.drawLine(cx + dx, cy - dy, cx + dx, cy + dy, strokePaint)
            }
            CompanionState.OFFLINE -> {
                strokePaint.color = ink
                strokePaint.strokeWidth = 3.5f * density
                val dx = coreRadius * 0.34f
                canvas.drawLine(cx - dx, cy, cx + dx, cy, strokePaint)
            }
        }
    }

    private fun stateColor(): Int = when (state) {
        CompanionState.LIVE -> palette.live
        CompanionState.WORKING -> palette.accent
        CompanionState.WAITING_APPROVAL -> palette.amber
        CompanionState.PAUSED -> palette.paused
        CompanionState.OFFLINE -> palette.paused
    }

    private fun updateAnimation() {
        val activeState = state != CompanionState.PAUSED && state != CompanionState.OFFLINE
        val shouldRun = palette.animate && activeState && isAttachedToWindow && visibleToUser
        if (shouldRun && !breathing.isStarted) {
            breathing.start()
        } else if (!shouldRun && breathing.isStarted) {
            breathing.cancel()
            phase = REST_PHASE
            invalidate()
        }
    }

    private fun describe(state: CompanionState): String = when (state) {
        CompanionState.LIVE -> "PAILA live"
        CompanionState.WORKING -> "PAILA working"
        CompanionState.WAITING_APPROVAL -> "PAILA waiting for approval"
        CompanionState.PAUSED -> "PAILA paused"
        CompanionState.OFFLINE -> "PAILA offline"
    }

    private companion object {
        const val DEFAULT_SIZE_DP = 152
        const val BREATH_DURATION_MS = 3600L
        const val CORE_RATIO = 0.46f
        const val REST_PHASE = 0.5f
    }
}
