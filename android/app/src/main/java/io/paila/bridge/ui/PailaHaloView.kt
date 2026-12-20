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
 * - Animated palettes ([PailaPalette.animate], Night): a smooth breathing/orbit halo during
 *   active states (WORKING, WAITING_APPROVAL) driven by one [ValueAnimator] that stops when
 *   detached, hidden, or idle. When idle in LIVE, the halo stays still and uses a 1-minute
 *   pixel-shift ticker against OLED burn-in (~0% idle CPU).
 * - Static palettes (Paper / E-Ink): 0 redraws when idle (LIVE, PAUSED, OFFLINE), and crisp
 *   opaque stepped motion when active — 12-slot Swiss-watch dial at 1.2 s/step for WORKING,
 *   2-state ring toggle at 2.0 s/step for WAITING_APPROVAL (no alpha fades, no ghost trails).
 *
 * State is encoded by shape as well as colour so monochrome E-Ink stays unmistakable:
 * ring = LIVE, orbiting dot (12-slot stepped dial on E-Ink) = WORKING, solid dot = WAITING_APPROVAL,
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
            stopEInkTicker()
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

    /** Discrete step counter for ghost-free E-Ink motion (0..11 for WORKING, 0..1 for WAITING_APPROVAL). */
    private var eInkStep = 0
    private var eInkRunning = false
    private var burnInShiftRunning = false

    private val burnInShiftTicker = object : Runnable {
        override fun run() {
            if (!palette.animate || palette.isEInk || state != CompanionState.LIVE || !isAttachedToWindow || !visibleToUser) {
                burnInShiftRunning = false
                return
            }
            invalidate()
            postDelayed(this, BURN_IN_SHIFT_TICK_MS)
        }
    }

    private val eInkTicker = object : Runnable {
        override fun run() {
            if (!palette.isEInk || !isAttachedToWindow || !visibleToUser) {
                eInkRunning = false
                return
            }
            val delayMs = when (state) {
                CompanionState.WORKING -> {
                    eInkStep = (eInkStep + 1) % EINK_DIAL_SLOTS
                    EINK_WORK_TICK_MS
                }
                CompanionState.WAITING_APPROVAL -> {
                    eInkStep = (eInkStep + 1) % 2
                    EINK_APPROVAL_TICK_MS
                }
                else -> {
                    eInkRunning = false
                    return
                }
            }
            invalidate()
            postDelayed(this, delayMs)
        }
    }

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
        stopBurnInShiftTicker()
        stopEInkTicker()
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
        val shiftPx = if (palette.animate && !palette.isEInk) burnInShiftPx() else Pair(0f, 0f)
        val cx = width / 2f + shiftPx.first
        val cy = height / 2f + shiftPx.second
        val radius = min(width, height) / 2f - 5f * density
        if (radius <= 0f) return
        val color = stateColor()

        when {
            state == CompanionState.OFFLINE -> drawOfflineRings(canvas, cx, cy, radius, color)
            palette.isEInk || !palette.animate -> drawPaperRings(canvas, cx, cy, radius, color)
            else -> drawBreathingHalo(canvas, cx, cy, radius, color)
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
        if (state == CompanionState.WAITING_APPROVAL) {
            val alt = (eInkStep % 2) == 1
            strokePaint.color = if (alt) palette.textPrimary else color
            strokePaint.strokeWidth = (if (alt) 2f else 3.5f) * density
            canvas.drawCircle(cx, cy, radius * 0.96f, strokePaint)
            if (alt) {
                strokePaint.color = color
                strokePaint.strokeWidth = 2.5f * density
                canvas.drawCircle(cx, cy, radius * 0.78f, strokePaint)
            }
            strokePaint.color = color
            strokePaint.strokeWidth = 3f * density
            canvas.drawCircle(cx, cy, radius * 0.62f, strokePaint)
            return
        }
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
        if (palette.animate && !palette.isEInk) {
            val angle = (phase * 2.0 * PI) - PI / 2.0
            val ox = cx + (cos(angle) * orbitR).toFloat()
            val oy = cy + (sin(angle) * orbitR).toFloat()
            fillPaint.color = color
            canvas.drawCircle(ox, oy, 5.5f * density, fillPaint)
        } else {
            // Swiss-watch 12-slot dial for crisp, ghost-free stepped E-Ink motion:
            // inactive slots are explicitly filled with opaque bg to cleanly wipe the previous dot.
            val activeSlot = eInkStep % EINK_DIAL_SLOTS
            val inactiveR = 4.2f * density
            val activeR = 5.8f * density
            for (i in 0 until EINK_DIAL_SLOTS) {
                val angle = (i * (2.0 * PI / EINK_DIAL_SLOTS)) - PI / 2.0
                val ox = cx + (cos(angle) * orbitR).toFloat()
                val oy = cy + (sin(angle) * orbitR).toFloat()
                if (i == activeSlot) {
                    fillPaint.color = color
                    canvas.drawCircle(ox, oy, activeR, fillPaint)
                } else {
                    fillPaint.color = palette.bg
                    canvas.drawCircle(ox, oy, activeR, fillPaint)
                    strokePaint.color = palette.cardBorder
                    strokePaint.strokeWidth = 1.5f * density
                    canvas.drawCircle(ox, oy, inactiveR, strokePaint)
                }
            }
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
        val activeState = state == CompanionState.WORKING || state == CompanionState.WAITING_APPROVAL
        val shouldAnimate = palette.animate && !palette.isEInk && activeState && isAttachedToWindow && visibleToUser
        if (shouldAnimate && !breathing.isStarted) {
            breathing.start()
        } else if (!shouldAnimate && breathing.isStarted) {
            breathing.cancel()
            phase = REST_PHASE
            invalidate()
        }

        val shouldShiftBurnIn = palette.animate && !palette.isEInk && state == CompanionState.LIVE && isAttachedToWindow && visibleToUser
        if (shouldShiftBurnIn) {
            if (!burnInShiftRunning) {
                burnInShiftRunning = true
                removeCallbacks(burnInShiftTicker)
                postDelayed(burnInShiftTicker, BURN_IN_SHIFT_TICK_MS)
            }
        } else if (burnInShiftRunning) {
            stopBurnInShiftTicker()
        }

        val eInkActiveState = state == CompanionState.WORKING || state == CompanionState.WAITING_APPROVAL
        val shouldTickEInk = palette.isEInk && eInkActiveState && isAttachedToWindow && visibleToUser
        if (shouldTickEInk) {
            if (!eInkRunning) {
                eInkRunning = true
                val delayMs = if (state == CompanionState.WORKING) EINK_WORK_TICK_MS else EINK_APPROVAL_TICK_MS
                removeCallbacks(eInkTicker)
                postDelayed(eInkTicker, delayMs)
            }
        } else if (eInkRunning || eInkStep != 0) {
            stopEInkTicker()
            invalidate()
        }
    }

    private fun stopBurnInShiftTicker() {
        removeCallbacks(burnInShiftTicker)
        burnInShiftRunning = false
    }

    private fun stopEInkTicker() {
        removeCallbacks(eInkTicker)
        eInkRunning = false
        eInkStep = 0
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
        const val EINK_DIAL_SLOTS = 12
        const val EINK_WORK_TICK_MS = 1200L
        const val EINK_APPROVAL_TICK_MS = 2000L
        const val BURN_IN_SHIFT_TICK_MS = 60_000L
    }
}
