package io.paila.tolino.core

/** Maps eleven easy light steps to the Tolino's 0..100 brightness; steps are finer at the dark end. */
object FrontLight {
    const val MAX_LEVEL = 10
    private val VALUES = intArrayOf(0, 1, 3, 6, 11, 18, 28, 41, 57, 77, 100)

    fun valueFor(level: Int): Int = VALUES[level.coerceIn(0, MAX_LEVEL)]

    fun levelFor(value: Int): Int = VALUES.indices.minByOrNull { kotlin.math.abs(VALUES[it] - value) } ?: 0
}
