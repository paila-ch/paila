package io.paila.bergretter

import io.paila.bergretter.Ink.BLACK
import io.paila.bergretter.Ink.GRAY
import io.paila.bergretter.Ink.WHITE

/** Pictures in a square of side [s] around ([cx], [cy]), in plain black and white for E-Ink. */
class Pictures(private val pen: Pen) {
    private var faded = false

    private inner class Box(val cx: Float, val cy: Float, val s: Float) {
        private fun tone(ink: Ink) = if (faded && ink == BLACK) GRAY else ink
        fun x(v: Float) = cx + (v - 50f) * s / 100f
        fun y(v: Float) = cy + (v - 50f) * s / 100f
        fun rect(x: Float, y: Float, w: Float, h: Float, ink: Ink = BLACK) =
            pen.rect(x(x), y(y), w * s / 100f, h * s / 100f, tone(ink))
        fun circle(x: Float, y: Float, r: Float, ink: Ink = BLACK) = pen.circle(x(x), y(y), r * s / 100f, tone(ink))
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, w: Float = 5f, ink: Ink = BLACK) =
            pen.line(x(x1), y(y1), x(x2), y(y2), w * s / 100f, tone(ink))
        fun shape(ink: Ink, vararg xy: Float) =
            pen.shape(tone(ink), *FloatArray(xy.size) { if (it % 2 == 0) x(xy[it]) else y(xy[it]) })
    }

    /** Crossed-out fields stay readable, because the radio clue is about the neighbours. */
    fun fadedTerrain(terrain: Terrain, cx: Float, cy: Float, s: Float) {
        faded = true
        terrain(terrain, cx, cy, s)
        faded = false
    }

    fun terrain(terrain: Terrain, cx: Float, cy: Float, s: Float) = with(Box(cx, cy, s)) {
        when (terrain) {
            Terrain.WALD -> for ((x, top) in listOf(30f to 22f, 68f to 10f)) {
                rect(x - 4f, 74f, 8f, 16f)
                shape(BLACK, x, top, x - 16f, top + 28f, x + 16f, top + 28f)
                shape(BLACK, x, top + 14f, x - 21f, top + 50f, x + 21f, top + 50f)
                shape(BLACK, x, top + 30f, x - 25f, 78f, x + 25f, 78f)
            }
            Terrain.SEE -> for (y in listOf(28f, 50f, 72f)) {
                for (i in 0 until 4) {
                    val x = 10f + i * 20f
                    line(x, y + 6f, x + 10f, y - 6f, 6f)
                    line(x + 10f, y - 6f, x + 20f, y + 6f, 6f)
                }
            }
            Terrain.FELS -> {
                shape(BLACK, 6f, 86f, 40f, 14f, 60f, 48f, 70f, 34f, 94f, 86f)
                shape(WHITE, 40f, 24f, 31f, 44f, 38f, 40f, 43f, 47f, 49f, 41f)
                line(58f, 80f, 68f, 56f, 4f, WHITE)
            }
            Terrain.ALP -> {
                shape(BLACK, 8f, 48f, 50f, 14f, 92f, 48f)
                rect(18f, 48f, 64f, 38f)
                rect(43f, 60f, 16f, 26f, WHITE)
                rect(25f, 56f, 11f, 11f, WHITE)
                rect(66f, 56f, 11f, 11f, WHITE)
            }
            Terrain.EIS -> {
                line(50f, 10f, 50f, 90f, 6f)
                line(15f, 30f, 85f, 70f, 6f)
                line(15f, 70f, 85f, 30f, 6f)
                line(50f, 26f, 38f, 14f); line(50f, 26f, 62f, 14f)
                line(50f, 74f, 38f, 86f); line(50f, 74f, 62f, 86f)
                line(29f, 38f, 14f, 43f); line(29f, 38f, 25f, 22f)
                line(71f, 62f, 86f, 57f); line(71f, 62f, 75f, 78f)
                line(29f, 62f, 14f, 57f); line(29f, 62f, 25f, 78f)
                line(71f, 38f, 86f, 43f); line(71f, 38f, 75f, 22f)
            }
        }
    }

    fun camp(cx: Float, cy: Float, s: Float) = with(Box(cx, cy, s)) {
        shape(BLACK, 50f, 22f, 8f, 86f, 92f, 86f)
        shape(WHITE, 50f, 34f, 19f, 80f, 81f, 80f)
        shape(BLACK, 50f, 46f, 36f, 80f, 64f, 80f)
        line(50f, 24f, 50f, 6f, 4f)
        shape(BLACK, 50f, 5f, 72f, 11f, 50f, 18f)
    }

    fun role(role: Role, cx: Float, cy: Float, s: Float) = when (role) {
        Role.DOG -> dog(cx, cy, s)
        Role.GUIDE -> guide(cx, cy, s)
        Role.RADIO -> radio(cx, cy, s)
    }

    private fun dog(cx: Float, cy: Float, s: Float) = with(Box(cx, cy, s)) {
        shape(BLACK, 24f, 16f, 6f, 26f, 4f, 60f, 16f, 68f, 28f, 46f)
        shape(BLACK, 76f, 16f, 94f, 26f, 96f, 60f, 84f, 68f, 72f, 46f)
        circle(50f, 42f, 32f)
        circle(50f, 42f, 28f, WHITE)
        shape(BLACK, 24f, 34f, 40f, 15f, 45f, 38f, 36f, 52f, 25f, 50f)
        shape(BLACK, 76f, 34f, 60f, 15f, 55f, 38f, 64f, 52f, 75f, 50f)
        circle(37f, 38f, 5f, WHITE); circle(37f, 39f, 3f)
        circle(63f, 38f, 5f, WHITE); circle(63f, 39f, 3f)
        circle(50f, 58f, 19f)
        circle(50f, 58f, 16f, WHITE)
        shape(BLACK, 41f, 49f, 59f, 49f, 50f, 59f)
        line(50f, 58f, 50f, 65f, 3f)
        line(50f, 65f, 42f, 68f, 3f); line(50f, 65f, 58f, 68f, 3f)
        // The little barrel.
        rect(26f, 78f, 48f, 5f)
        rect(37f, 80f, 26f, 18f)
        rect(47f, 84f, 6f, 10f, WHITE); rect(44f, 86.5f, 12f, 5f, WHITE)
    }

    private fun guide(cx: Float, cy: Float, s: Float) = with(Box(cx, cy, s)) {
        shape(BLACK, 14f, 98f, 24f, 78f, 50f, 70f, 76f, 78f, 86f, 98f)
        circle(50f, 50f, 25f)
        circle(50f, 50f, 21f, WHITE)
        shape(BLACK, 27f, 32f, 34f, 6f, 60f, 10f, 73f, 32f)
        rect(14f, 30f, 72f, 7f)
        line(68f, 28f, 82f, 4f, 5f)
        circle(42f, 47f, 3f); circle(58f, 47f, 3f)
        shape(BLACK, 34f, 60f, 50f, 53f, 66f, 60f, 58f, 62f, 50f, 59f, 42f, 62f)
        line(28f, 82f, 66f, 97f, 4f, WHITE)
    }

    private fun radio(cx: Float, cy: Float, s: Float) = with(Box(cx, cy, s)) {
        line(34f, 36f, 34f, 4f, 5f)
        circle(34f, 6f, 5f)
        rect(24f, 32f, 52f, 64f)
        rect(31f, 40f, 38f, 16f, WHITE)
        for (y in listOf(63f, 71f, 79f)) rect(31f, y, 24f, 4f, WHITE)
        circle(64f, 72f, 6f, WHITE)
        line(46f, 22f, 52f, 14f, 4f); line(52f, 14f, 46f, 6f, 4f)
        line(58f, 26f, 67f, 14f, 4f); line(67f, 14f, 58f, 2f, 4f)
    }

    fun hiker(cx: Float, cy: Float, s: Float, ink: Ink = BLACK) = with(Box(cx, cy, s)) {
        circle(50f, 20f, 13f, ink)
        line(50f, 34f, 50f, 62f, 15f, ink)
        line(50f, 62f, 36f, 94f, 8f, ink); line(50f, 62f, 64f, 94f, 8f, ink)
        line(50f, 40f, 24f, 22f, 7f, ink); line(50f, 40f, 76f, 22f, 7f, ink)
    }

    fun storm(cx: Float, cy: Float, s: Float, ink: Ink) = with(Box(cx, cy, s)) {
        circle(32f, 42f, 17f, ink); circle(54f, 32f, 21f, ink); circle(74f, 44f, 15f, ink)
        rect(32f, 42f, 42f, 17f, ink)
        shape(ink, 54f, 62f, 38f, 82f, 49f, 82f, 43f, 98f, 64f, 76f, 53f, 76f, 60f, 62f)
    }

    fun cross(cx: Float, cy: Float, s: Float, width: Float) = with(Box(cx, cy, s)) {
        line(14f, 14f, 86f, 86f, width); line(86f, 14f, 14f, 86f, width)
    }

    fun mountain(cx: Float, cy: Float, w: Float) {
        val h = w * 0.42f
        fun p(x: Float, y: Float) = floatArrayOf(cx + (x - 0.5f) * w, cy + (y - 0.5f) * h)
        fun shape(ink: Ink, vararg points: FloatArray) = pen.shape(ink, *points.flatMap { it.asList() }.toFloatArray())
        shape(GRAY, p(0.42f, 1f), p(0.72f, 0.22f), p(1f, 1f))
        shape(BLACK, p(0f, 1f), p(0.4f, 0f), p(0.78f, 1f))
        shape(WHITE, p(0.4f, 0.06f), p(0.29f, 0.36f), p(0.36f, 0.3f), p(0.41f, 0.42f), p(0.46f, 0.3f), p(0.515f, 0.36f))
    }
}
