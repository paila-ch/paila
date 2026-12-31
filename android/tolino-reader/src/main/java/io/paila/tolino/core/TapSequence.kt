package io.paila.tolino.core

/** Recognises [count] taps within [windowMs], few enough to remember and too many to happen by chance. */
class TapSequence(private val count: Int = 5, private val windowMs: Long = 3_000L) {
    private val taps = ArrayDeque<Long>()

    /** Returns true on the tap that completes the sequence. */
    fun tap(nowMs: Long): Boolean {
        while (taps.isNotEmpty() && nowMs - taps.first() !in 0..windowMs) taps.removeFirst()
        taps.addLast(nowMs)
        if (taps.size < count) return false
        taps.clear()
        return true
    }
}
