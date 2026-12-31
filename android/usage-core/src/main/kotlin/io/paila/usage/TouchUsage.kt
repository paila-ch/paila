package io.paila.usage

/** Finds taps that do nothing and impatient tapping on one spot. */
class TapUsage(private val log: UsageLog, private val nearPx: Float) {
    private var lastX = 0f
    private var lastY = 0f
    private var lastMs = 0L
    private var run = 0

    fun tap(x: Float, y: Float, timeMs: Long, didSomething: Boolean) {
        if (!didSomething) log.add("quirk.dead")
        val sameSpot = run > 0 && timeMs - lastMs in 0..REPEAT_MS &&
            kotlin.math.abs(x - lastX) < nearPx && kotlin.math.abs(y - lastY) < nearPx
        run = if (sameSpot) run + 1 else 1
        if (run == REPEAT_TAPS) log.add("quirk.repeat")
        lastX = x
        lastY = y
        lastMs = timeMs
    }

    private companion object {
        const val REPEAT_MS = 700L
        const val REPEAT_TAPS = 3
    }
}

/**
 * Visits: touches with less than a minute between them. A visit that reaches nothing (no question, no opened
 * chat, no decision) counts as empty, which is the sign of a screen that does not explain itself.
 */
class VisitUsage(private val log: UsageLog, private val clock: () -> Long) {
    private var lastTouch: Long? = null
    private var reached = false

    fun touch() {
        closeIfOver()
        if (lastTouch == null) {
            log.add("visit")
            reached = false
        }
        lastTouch = clock()
    }

    /** Something the person came for; [name] is counted as well. */
    fun reached(name: String) {
        log.add(name)
        reached = true
    }

    /** Also to be called now and then without a touch, so that the last visit of a day is closed. */
    fun closeIfOver() {
        val last = lastTouch ?: return
        if (clock() - last < GAP_MS) return
        if (!reached) log.add("visit.empty")
        lastTouch = null
    }

    private companion object {
        const val GAP_MS = 60_000L
    }
}
