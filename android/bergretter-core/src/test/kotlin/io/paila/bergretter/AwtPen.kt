package io.paila.bergretter

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage

class AwtPen : Pen {
    val image = BufferedImage(Screens.WIDTH.toInt(), Screens.HEIGHT.toInt(), BufferedImage.TYPE_BYTE_GRAY)
    /** Text that would leave the page. */
    val clipped = mutableListOf<String>()
    /** Left, right and baseline of every text drawn. */
    val texts = mutableListOf<Triple<Float, Float, Float>>()
    private val g = image.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    }

    private fun use(ink: Ink) {
        g.color = when (ink) { Ink.BLACK -> Color.BLACK; Ink.WHITE -> Color.WHITE; Ink.GRAY -> Color(0xA0, 0xA0, 0xA0) }
    }

    private fun font(size: Float, bold: Boolean) = Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, 1).deriveFont(size)

    override fun rect(x: Float, y: Float, w: Float, h: Float, ink: Ink) { use(ink); g.fill(Rectangle2D.Float(x, y, w, h)) }
    override fun circle(x: Float, y: Float, r: Float, ink: Ink) { use(ink); g.fill(Ellipse2D.Float(x - r, y - r, 2 * r, 2 * r)) }
    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, ink: Ink) {
        use(ink)
        g.stroke = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(Line2D.Float(x1, y1, x2, y2))
    }
    override fun shape(ink: Ink, vararg xy: Float) {
        use(ink)
        val path = Path2D.Float()
        path.moveTo(xy[0], xy[1])
        for (i in 2 until xy.size step 2) path.lineTo(xy[i], xy[i + 1])
        path.closePath()
        g.fill(path)
    }
    override fun text(text: String, x: Float, y: Float, size: Float, ink: Ink, bold: Boolean) {
        use(ink)
        val w = textWidth(text, size, bold)
        if (x - w / 2 < 0 || x + w / 2 > Screens.WIDTH || y > Screens.HEIGHT) clipped += text
        texts += Triple(x - w / 2, x + w / 2, y)
        g.font = font(size, bold)
        g.drawString(text, x - w / 2, y)
    }
    override fun textWidth(text: String, size: Float, bold: Boolean): Float =
        font(size, bold).getStringBounds(text, g.fontRenderContext).width.toFloat()
}
