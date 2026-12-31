package io.paila.bridge.ui

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import io.paila.usage.TapUsage
import io.paila.usage.UsageLog
import io.paila.usage.VisitUsage
import java.io.File
import kotlin.math.abs

/**
 * Counts how the screens are used, to find what does not work well: taps without effect, visits without a
 * result, voice attempts nobody was heard in. Counts per day only, never what was said, typed or shown.
 */
class AppUsage(context: Context) {
    val log = UsageLog(File(context.filesDir, "app-usage.txt"))
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val taps = TapUsage(log, nearPx = 40 * density)
    private val visits = VisitUsage(log, SystemClock::elapsedRealtime)
    private var downX = 0f
    private var downY = 0f
    private var target = Target.NOTHING
    private var lastUploadAt = 0L

    private enum class Target { NOTHING, DISABLED, ENABLED }

    fun touch(event: MotionEvent, root: View, screen: String) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                visits.touch()
                downX = event.x
                downY = event.y
                target = targetAt(root, event.rawX.toInt(), event.rawY.toInt())
            }
            MotionEvent.ACTION_UP -> {
                val isTap = event.eventTime - event.downTime < MAX_TAP_MS &&
                    abs(event.x - downX) <= slop && abs(event.y - downY) <= slop
                if (!isTap) return
                log.add("tap")
                taps.tap(event.x, event.y, event.eventTime, didSomething = target == Target.ENABLED)
                if (target != Target.ENABLED) log.add("dead.$screen")
                if (target == Target.DISABLED) log.add("quirk.disabled")
            }
        }
    }

    fun count(name: String) = log.add(name)

    /** Something the person came for, so the visit was not in vain. */
    fun reached(name: String) = visits.reached(name)

    fun screen(name: String) = if (name in RESULT_SCREENS) reached("screen.$name") else count("screen.$name")

    /** Called with every poll; true once per [UPLOAD_EVERY_MS]. */
    fun isUploadDue(): Boolean {
        visits.closeIfOver()
        val now = SystemClock.elapsedRealtime()
        if (lastUploadAt != 0L && now - lastUploadAt < UPLOAD_EVERY_MS) return false
        lastUploadAt = now
        return true
    }

    /** The topmost thing under the finger that reacts to taps. A disabled button hides what is behind it. */
    private fun targetAt(view: View, x: Int, y: Int): Target {
        if (view.visibility != View.VISIBLE) return Target.NOTHING
        val at = IntArray(2).also(view::getLocationOnScreen)
        if (x < at[0] || y < at[1] || x >= at[0] + view.width || y >= at[1] + view.height) return Target.NOTHING
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val inner = targetAt(view.getChildAt(i), x, y)
                if (inner != Target.NOTHING) return inner
            }
        }
        if (!view.isClickable && !view.isLongClickable) return Target.NOTHING
        return if (view.isEnabled) Target.ENABLED else Target.DISABLED
    }

    private companion object {
        const val MAX_TAP_MS = 500L
        const val UPLOAD_EVERY_MS = 10 * 60_000L
        val RESULT_SCREENS = setOf("order_detail", "all_today", "live_chat", "support", "settings")
    }
}
