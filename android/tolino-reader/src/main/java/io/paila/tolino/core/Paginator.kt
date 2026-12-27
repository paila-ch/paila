package io.paila.tolino.core

data class BlockStyle(val isTitle: Boolean, val fontSizeSp: Int)
data class Line(val start: Int, val end: Int, val heightPx: Int)
fun interface LineBreaker { fun breakLines(text: String, block: BlockStyle, widthPx: Int): List<Line> }
data class Slice(val block: Int, val firstLine: Int, val lastLineExclusive: Int)  // block -1 = title
data class Anchor(val articleId: String, val paragraph: Int, val charOffset: Int)
data class Page(val slices: List<Slice>, val anchor: Anchor) {
    /** First paragraph index visible on this page, or 0 if only the title is shown. */
    fun firstVisibleParagraph(): Int {
        for (slice in slices) {
            if (slice.block >= 0) return slice.block
        }
        return 0
    }
}

data class ArticlePagination(
    val articleId: String,
    val fontSizeSp: Int,
    val widthPx: Int,
    val heightPx: Int,
    val titleLines: List<Line>,
    val paragraphLines: List<List<Line>>,
    val pages: List<Page>,
    /** Height available to the first page; smaller than [heightPx] when it continues below another article. */
    val firstPageHeightPx: Int = heightPx
) {
    fun linesForBlock(block: Int): List<Line> =
        if (block < 0) titleLines else paragraphLines[block]
}

class Paginator(private val lineBreaker: LineBreaker) {

    fun paginate(
        article: Article,
        fontSizeSp: Int,
        widthPx: Int,
        heightPx: Int,
        paragraphGapPx: Int,
        titleGapPx: Int,
        firstPageHeightPx: Int = heightPx,
        reuseLines: ArticlePagination? = null
    ): ArticlePagination {
        val safeWidth = widthPx.coerceAtLeast(1)
        val fullHeight = heightPx.coerceAtLeast(1)
        val firstHeight = firstPageHeightPx.coerceIn(1, fullHeight)

        val titleStyle = BlockStyle(isTitle = true, fontSizeSp = fontSizeSp)
        val bodyStyle = BlockStyle(isTitle = false, fontSizeSp = fontSizeSp)

        // Line breaking is the expensive part and does not depend on the page height.
        val reusable = reuseLines?.takeIf {
            it.articleId == article.id && it.fontSizeSp == fontSizeSp && it.widthPx == safeWidth
        }
        val titleLines = reusable?.titleLines
            ?: lineBreaker.breakLines(article.title, titleStyle, safeWidth)
        val paragraphLines = reusable?.paragraphLines ?: article.paragraphs.map { text ->
            lineBreaker.breakLines(text, bodyStyle, safeWidth)
        }

        val pages = ArrayList<Page>()
        var currentSlices = ArrayList<Slice>()
        var usedHeight = 0
        var safeHeight = firstHeight

        fun flushPage() {
            if (currentSlices.isEmpty()) return
            val first = currentSlices.first()
            val anchor = if (first.block < 0) {
                Anchor(article.id, -1, 0)
            } else {
                val lines = paragraphLines[first.block]
                val charOffset = if (first.firstLine < lines.size) lines[first.firstLine].start else 0
                Anchor(article.id, first.block, charOffset)
            }
            pages.add(Page(currentSlices, anchor))
            currentSlices = ArrayList()
            usedHeight = 0
            safeHeight = fullHeight
        }

        fun placeBlock(blockIndex: Int, lines: List<Line>, gapBeforePx: Int) {
            if (lines.isEmpty()) return
            var lineIdx = 0
            var needsGap = currentSlices.isNotEmpty() && gapBeforePx > 0
            while (lineIdx < lines.size) {
                val gap = if (needsGap) gapBeforePx else 0
                val available = safeHeight - usedHeight - gap
                if (available < lines[lineIdx].heightPx && currentSlices.isNotEmpty()) {
                    flushPage()
                    needsGap = false
                    continue
                }
                if (needsGap) {
                    usedHeight += gapBeforePx
                    needsGap = false
                }
                val sliceStart = lineIdx
                while (lineIdx < lines.size) {
                    val h = lines[lineIdx].heightPx.coerceAtLeast(0)
                    if (usedHeight + h > safeHeight && lineIdx > sliceStart) {
                        break
                    }
                    usedHeight += h
                    lineIdx++
                    if (usedHeight >= safeHeight) {
                        break
                    }
                }
                currentSlices.add(Slice(blockIndex, sliceStart, lineIdx))
                if (lineIdx < lines.size) {
                    flushPage()
                }
            }
        }

        placeBlock(-1, titleLines, gapBeforePx = 0)
        for (pIdx in paragraphLines.indices) {
            val gap = if (pIdx == 0) titleGapPx else paragraphGapPx
            placeBlock(pIdx, paragraphLines[pIdx], gapBeforePx = gap)
        }
        flushPage()

        if (pages.isEmpty()) {
            pages.add(Page(emptyList(), Anchor(article.id, -1, 0)))
        }

        return ArticlePagination(
            articleId = article.id,
            fontSizeSp = fontSizeSp,
            widthPx = safeWidth,
            heightPx = fullHeight,
            titleLines = titleLines,
            paragraphLines = paragraphLines,
            pages = pages,
            firstPageHeightPx = firstHeight
        )
    }

    /** Pixel height of the text on [page], including the gaps between its blocks. */
    fun usedHeightPx(pagination: ArticlePagination, page: Page, paragraphGapPx: Int, titleGapPx: Int): Int {
        var used = 0
        for ((i, slice) in page.slices.withIndex()) {
            if (i > 0) used += if (page.slices[i - 1].block < 0) titleGapPx else paragraphGapPx
            val lines = pagination.linesForBlock(slice.block)
            for (l in slice.firstLine until slice.lastLineExclusive) used += lines[l].heightPx
        }
        return used
    }

    fun measureTitle(text: String, fontSizeSp: Int, widthPx: Int): Int =
        lineBreaker.breakLines(text, BlockStyle(isTitle = true, fontSizeSp = fontSizeSp), widthPx.coerceAtLeast(1))
            .sumOf { it.heightPx }

    fun pageIndexForAnchor(pagination: ArticlePagination, anchor: Anchor): Int {
        if (pagination.pages.isEmpty()) return 0
        if (anchor.paragraph < 0) return 0

        var lastPageForParagraph = -1
        for (i in pagination.pages.indices) {
            val page = pagination.pages[i]
            for (slice in page.slices) {
                if (slice.block == anchor.paragraph) {
                    lastPageForParagraph = i
                    val lines = pagination.paragraphLines[slice.block]
                    if (lines.isNotEmpty() && slice.firstLine < lines.size && slice.lastLineExclusive > slice.firstLine) {
                        val rangeStart = lines[slice.firstLine].start
                        val rangeEnd = lines[slice.lastLineExclusive - 1].end
                        if (anchor.charOffset in rangeStart until rangeEnd) {
                            return i
                        }
                        if (anchor.charOffset == rangeStart) {
                            return i
                        }
                    }
                }
            }
        }
        if (lastPageForParagraph >= 0) return lastPageForParagraph
        return pageIndexForParagraph(pagination, anchor.paragraph)
    }

    fun pageIndexForParagraph(pagination: ArticlePagination, paragraph: Int): Int {
        if (pagination.pages.isEmpty()) return 0
        val clamped = paragraph.coerceIn(0, (pagination.paragraphLines.size - 1).coerceAtLeast(0))
        for (i in pagination.pages.indices) {
            if (pagination.pages[i].slices.any { it.block == clamped }) {
                return i
            }
        }
        return 0
    }

    companion object {
        val FONT_STEPS_SP = listOf(28, 34, 40, 46, 54, 66, 80)
        const val DEFAULT_FONT_SP = 46
        private val LEGACY_FONT_STEPS = mapOf(
            20 to 28,
            24 to 28,
            32 to 34,
            38 to 40,
            44 to 46,
            48 to 46,
            56 to 54
        )

        fun normalizeFontSize(fontSizeSp: Int): Int {
            if (fontSizeSp in FONT_STEPS_SP) return fontSizeSp
            return LEGACY_FONT_STEPS[fontSizeSp] ?: DEFAULT_FONT_SP
        }

        fun nextFontSize(currentSp: Int): Int {
            val idx = FONT_STEPS_SP.indexOf(normalizeFontSize(currentSp))
            return FONT_STEPS_SP[(idx + 1).coerceAtMost(FONT_STEPS_SP.lastIndex)]
        }

        fun prevFontSize(currentSp: Int): Int {
            val idx = FONT_STEPS_SP.indexOf(normalizeFontSize(currentSp))
            return FONT_STEPS_SP[(idx - 1).coerceAtLeast(0)]
        }
    }
}
