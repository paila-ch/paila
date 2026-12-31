package io.paila.bergretter

enum class Ink { BLACK, WHITE, GRAY }

/** What the screens need to draw; Android's Canvas in the app, Java2D in the tests. */
interface Pen {
    fun rect(x: Float, y: Float, w: Float, h: Float, ink: Ink)
    fun circle(x: Float, y: Float, r: Float, ink: Ink)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, ink: Ink)
    /** Filled shape through x/y pairs. */
    fun shape(ink: Ink, vararg xy: Float)
    /** Centred on [x]; [y] is the baseline. */
    fun text(text: String, x: Float, y: Float, size: Float, ink: Ink, bold: Boolean)
    fun textWidth(text: String, size: Float, bold: Boolean): Float
}
