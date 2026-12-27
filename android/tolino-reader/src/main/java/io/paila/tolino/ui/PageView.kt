package io.paila.tolino.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import io.paila.tolino.core.Article
import io.paila.tolino.core.BlockStyle
import io.paila.tolino.core.Line
import io.paila.tolino.core.LineBreaker
import io.paila.tolino.core.Page
import io.paila.tolino.core.PageTail
import io.paila.tolino.core.Paginator
import java.util.Locale

class PageView(context: Context) : View(context) {

    private val titlePaint = TextPaint().apply {
        color = Color.BLACK
        isAntiAlias = true
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textLocale = Locale.GERMAN
    }

    private val bodyPaint = TextPaint().apply {
        color = Color.BLACK
        isAntiAlias = true
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        textLocale = Locale.GERMAN
    }

    private var article: Article? = null
    private var page: Page? = null
    private var tail: PageTail? = null
    private var fontSizeSp: Int = Paginator.DEFAULT_FONT_SP
    private var endMessage: String? = null

    val lineBreaker: LineBreaker = LineBreaker { text, block, widthPx ->
        val layout = buildStaticLayout(text, block, widthPx)
        val lines = ArrayList<Line>(layout.lineCount)
        for (i in 0 until layout.lineCount) {
            lines.add(
                Line(
                    start = layout.getLineStart(i),
                    end = layout.getLineEnd(i),
                    heightPx = layout.getLineBottom(i) - layout.getLineTop(i)
                )
            )
        }
        lines
    }

    init {
        setBackgroundColor(Color.WHITE)
        overScrollMode = OVER_SCROLL_NEVER
    }

    fun showPage(article: Article, page: Page, fontSizeSp: Int, tail: PageTail? = null) {
        this.endMessage = null
        this.article = article
        this.page = page
        this.tail = tail
        this.fontSizeSp = fontSizeSp
        invalidate()
    }

    fun showEndMessage(message: String) {
        this.article = null
        this.page = null
        this.tail = null
        this.endMessage = message
        invalidate()
    }

    fun paragraphGapPx(): Int = UiStyle.dp(context, 14)
    fun titleGapPx(): Int = UiStyle.dp(context, 14)

    /** Space between the end of one article and the headline of the next, with a rule in the middle. */
    fun flowGapPx(): Int = UiStyle.dp(context, 44)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.WHITE)

        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val end = endMessage
        if (end != null) {
            val endLayout = buildStaticLayout(end, BlockStyle(isTitle = true, fontSizeSp = 28), contentWidth)
            canvas.save()
            val topY = paddingTop + ((height - paddingTop - paddingBottom - endLayout.height) / 3f).coerceAtLeast(0f)
            canvas.translate(paddingLeft.toFloat(), topY)
            endLayout.draw(canvas)
            canvas.restore()
            return
        }

        val currentArticle = article ?: return
        val currentPage = page ?: return
        val endY = drawSlices(canvas, currentArticle, currentPage, paddingTop.toFloat(), contentWidth)

        val below = tail ?: return
        val ruleY = endY + flowGapPx() / 2f
        canvas.drawRect(
            paddingLeft.toFloat(),
            ruleY,
            (paddingLeft + contentWidth).toFloat(),
            ruleY + UiStyle.dp(context, 3),
            titlePaint
        )
        val tailY = endY + flowGapPx()
        val nextArticle = below.article
        val nextPage = below.page
        if (nextArticle != null && nextPage != null) {
            drawSlices(canvas, nextArticle, nextPage, tailY, contentWidth)
        } else if (below.caption != null) {
            canvas.save()
            canvas.translate(paddingLeft.toFloat(), tailY)
            buildStaticLayout(below.caption, BlockStyle(isTitle = true, fontSizeSp = fontSizeSp), contentWidth).draw(canvas)
            canvas.restore()
        }
    }

    /** Draws one page of [currentArticle] from [startY] and returns the y position below it. */
    private fun drawSlices(
        canvas: Canvas,
        currentArticle: Article,
        currentPage: Page,
        startY: Float,
        contentWidth: Int
    ): Float {
        val pGap = paragraphGapPx()
        val tGap = titleGapPx()

        var y = startY
        for (idx in currentPage.slices.indices) {
            val slice = currentPage.slices[idx]
            if (idx > 0) {
                val prev = currentPage.slices[idx - 1]
                y += if (prev.block == -1) tGap else pGap
            }
            val isTitle = slice.block < 0
            val text = if (isTitle) {
                currentArticle.title
            } else {
                currentArticle.paragraphs.getOrNull(slice.block) ?: continue
            }
            val layout = buildStaticLayout(text, BlockStyle(isTitle = isTitle, fontSizeSp = fontSizeSp), contentWidth)
            if (slice.firstLine >= layout.lineCount) continue
            val lastLineIdx = (slice.lastLineExclusive - 1).coerceIn(slice.firstLine, layout.lineCount - 1)
            val sliceTop = layout.getLineTop(slice.firstLine)
            val sliceBottom = layout.getLineBottom(lastLineIdx)
            val sliceHeight = sliceBottom - sliceTop

            canvas.save()
            canvas.clipRect(
                paddingLeft.toFloat(),
                y,
                (paddingLeft + contentWidth).toFloat(),
                y + sliceHeight.toFloat()
            )
            canvas.translate(paddingLeft.toFloat(), y - sliceTop.toFloat())
            layout.draw(canvas)
            canvas.restore()

            y += sliceHeight.toFloat()
        }
        return y
    }

    private fun buildStaticLayout(text: String, block: BlockStyle, widthPx: Int): StaticLayout {
        val paint = if (block.isTitle) titlePaint else bodyPaint
        val spSize = if (block.isTitle) (block.fontSizeSp + 4).toFloat() else block.fontSizeSp.toFloat()
        paint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            spSize,
            resources.displayMetrics
        )
        val lineMult = if (block.isTitle) 1.08f else 1.22f
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
            .setLineSpacing(0f, lineMult)
            .build()
    }
}
