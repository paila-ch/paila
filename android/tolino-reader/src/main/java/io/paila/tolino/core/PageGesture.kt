package io.paila.tolino.core

import kotlin.math.abs

/** Turns a finished touch into a page step: swipe left or up is next, right or down is previous. */
object PageGesture {
    private const val PREVIOUS_ZONE = 0.35f

    fun isSwipe(dx: Float, dy: Float, threshold: Float): Boolean = maxOf(abs(dx), abs(dy)) > threshold

    /** Returns 1 for the next page and -1 for the previous one; a tap depends on where it lands. */
    fun step(downX: Float, downY: Float, upX: Float, upY: Float, width: Int, threshold: Float): Int {
        val dx = upX - downX
        val dy = upY - downY
        val forward = when {
            !isSwipe(dx, dy, threshold) -> upX >= width * PREVIOUS_ZONE
            abs(dy) > abs(dx) -> dy < 0
            else -> dx < 0
        }
        return if (forward) 1 else -1
    }
}
