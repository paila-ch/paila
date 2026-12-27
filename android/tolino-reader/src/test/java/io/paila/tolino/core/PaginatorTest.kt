package io.paila.tolino.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaginatorTest {

    /**
     * Deterministic test LineBreaker: splits text into fixed-width character chunks,
     * with line height scaled by font size so font changes genuinely re-paginate.
     */
    private fun fakeBreaker(charsPerLineBase: Int = 20): LineBreaker = LineBreaker { text, block, widthPx ->
        val fontScale = block.fontSizeSp.toDouble() / 28.0
        val charsPerLine = ((charsPerLineBase * (widthPx / 100.0)) / fontScale).toInt().coerceAtLeast(1)
        val lineHeight = (20.0 * fontScale * if (block.isTitle) 1.3 else 1.0).toInt().coerceAtLeast(10)
        val lines = ArrayList<Line>()
        var pos = 0
        while (pos < text.length) {
            val end = (pos + charsPerLine).coerceAtMost(text.length)
            lines.add(Line(pos, end, lineHeight))
            pos = end
        }
        lines
    }

    private fun reconstructBlockText(article: Article, pagination: ArticlePagination, blockIndex: Int): String {
        val source = if (blockIndex < 0) article.title else article.paragraphs[blockIndex]
        val lines = pagination.linesForBlock(blockIndex)
        val sb = StringBuilder()
        for (page in pagination.pages) {
            for (slice in page.slices) {
                if (slice.block == blockIndex) {
                    for (lineIdx in slice.firstLine until slice.lastLineExclusive) {
                        val line = lines[lineIdx]
                        sb.append(source.substring(line.start, line.end))
                    }
                }
            }
        }
        return sb.toString()
    }

    @Test
    fun noLostOrDuplicatedTextAcrossPages() {
        val article = Article(
            id = "derbund-111111111111",
            title = "Grosse Neuigkeiten aus der Bundesstadt Bern",
            publishedAt = "2026-12-26T05:00:00Z",
            paragraphs = listOf(
                "Ein kurzer Absatz.",
                "Dies ist ein sehr langer Absatz, der sich über mehrere Seiten erstreckt und dabei niemals Zeichen verlieren oder doppelt darstellen darf. " +
                    "Jedes einzelne Zeichen muss exakt einmal in der korrekten Reihenfolge erscheinen, egal wie oft die Seite umgebrochen wird.",
                "Noch ein letzter kurzer Absatz zum Schluss."
            )
        )
        val paginator = Paginator(fakeBreaker(25))
        val pagination = paginator.paginate(
            article = article,
            fontSizeSp = 28,
            widthPx = 100,
            heightPx = 100,
            paragraphGapPx = 15,
            titleGapPx = 20
        )

        assertTrue("Expected multiple pages", pagination.pages.size >= 3)
        assertEquals(article.title, reconstructBlockText(article, pagination, -1))
        for (i in article.paragraphs.indices) {
            assertEquals(
                "Paragraph $i mismatch",
                article.paragraphs[i],
                reconstructBlockText(article, pagination, i)
            )
        }
    }

    @Test
    fun singleLineAndVeryLongParagraph() {
        val longText = "A".repeat(1200)
        val article = Article(
            id = "20min-222222222222",
            title = "Titel",
            publishedAt = null,
            paragraphs = listOf("K", longText)
        )
        val paginator = Paginator(fakeBreaker(20))
        val pagination = paginator.paginate(article, 28, 100, 80, 10, 10)

        assertTrue(pagination.pages.size > 10)
        assertEquals("Titel", reconstructBlockText(article, pagination, -1))
        assertEquals("K", reconstructBlockText(article, pagination, 0))
        assertEquals(longText, reconstructBlockText(article, pagination, 1))
    }

    @Test
    fun articleTransitionsBothWaysAndEndPage() {
        val a1 = Article("derbund-aaaaaaaaaaaa", "Eins", null, listOf("Text eins erster Teil.", "Text eins zweiter Teil."))
        val a2 = Article("derbund-bbbbbbbbbbbb", "Zwei", null, listOf("Text zwei erster Teil.", "Text zwei zweiter Teil."))
        val paper = Paper("derbund", "Der Bund", "2026-12-26", listOf(a1, a2))

        val nav = ReadingNavigator(
            paginator = Paginator(fakeBreaker(15)),
            paper = paper,
            fontSizeSp = 28,
            widthPx = 100,
            heightPx = 70,
            paragraphGapPx = 10,
            titleGapPx = 15
        )

        assertEquals(0, nav.articleIndex)
        assertEquals(0, nav.pageIndex)
        assertFalse(nav.prev())

        val a1Pages = nav.totalPagesInArticle
        assertTrue(a1Pages >= 1)
        for (p in 1 until a1Pages) {
            assertTrue(nav.next())
            assertEquals(0, nav.articleIndex)
            assertEquals(p, nav.pageIndex)
        }

        // Cross into article 2
        assertTrue(nav.next())
        assertEquals(1, nav.articleIndex)
        assertEquals(0, nav.pageIndex)
        assertFalse(nav.isEndPage)

        val a2Pages = nav.totalPagesInArticle
        for (p in 1 until a2Pages) {
            assertTrue(nav.next())
            assertEquals(1, nav.articleIndex)
            assertEquals(p, nav.pageIndex)
        }

        // End page
        assertTrue(nav.next())
        assertTrue(nav.isEndPage)
        assertEquals("Das war «Der Bund».", nav.endPageText())
        assertFalse(nav.next())

        // Back from end page to last page of article 2
        assertTrue(nav.prev())
        assertFalse(nav.isEndPage)
        assertEquals(1, nav.articleIndex)
        assertEquals(a2Pages - 1, nav.pageIndex)

        // Back to first page of article 2, then last page of article 1
        while (nav.pageIndex > 0) {
            assertTrue(nav.prev())
        }
        assertTrue(nav.prev())
        assertEquals(0, nav.articleIndex)
        assertEquals(a1Pages - 1, nav.pageIndex)
    }

    @Test
    fun anchorKeptAfterFontChange() {
        val longParagraph = (1..40).joinToString(" ") { "Wort$it" }
        val article = Article("derbund-cccccccccccc", "Anker Test", null, listOf("Einleitung.", longParagraph))
        val paper = Paper("derbund", "Der Bund", "2026-12-26", listOf(article))

        val nav = ReadingNavigator(
            paginator = Paginator(fakeBreaker(20)),
            paper = paper,
            fontSizeSp = 28,
            widthPx = 100,
            heightPx = 80,
            paragraphGapPx = 10,
            titleGapPx = 15
        )

        // Advance to middle of article
        val startMid = (nav.totalPagesInArticle / 2).coerceAtLeast(1)
        nav.openArticle(0, startMid)
        val anchorBefore = nav.currentAnchor()
        assertNotNull(anchorBefore)
        val targetParagraph = anchorBefore!!.paragraph
        val targetOffset = anchorBefore.charOffset

        // Change font size larger
        nav.setFontSize(44)
        val pageAfterLarge = nav.currentPage()
        assertNotNull(pageAfterLarge)
        val paginationLarge = nav.currentPagination()!!
        val coversOffset = pageAfterLarge!!.slices.any { slice ->
            if (slice.block != targetParagraph) return@any false
            val lines = paginationLarge.paragraphLines[slice.block]
            val start = lines[slice.firstLine].start
            val end = lines[slice.lastLineExclusive - 1].end
            targetOffset in start until end
        }
        assertTrue("Expected page after font change to contain previous anchor offset $targetOffset", coversOffset)
    }

    @Test
    fun handoffParagraphSurvivesFirstRealLayout() {
        val article = Article(
            "derbund-111111111111", "Titel", null,
            (0 until 12).map { "Absatz $it " + "x".repeat(50) }
        )
        val paper = Paper("derbund", "Der Bund", "2026-12-26", listOf(article))
        val nav = ReadingNavigator(
            Paginator(fakeBreaker(20)), paper,
            widthPx = 100, heightPx = 400, paragraphGapPx = 10, titleGapPx = 10
        )
        for (target in article.paragraphs.indices) {
            nav.setLayout(100, 400, 10, 10)
            assertTrue(nav.openArticleAtParagraph(article.id, target))
            nav.setLayout(100, 130, 10, 10)
            assertTrue(
                "Paragraph $target not visible after layout",
                nav.currentPage()!!.slices.any { it.block == target }
            )
        }
    }

    @Test
    fun legacyFontSizesMigrateToNearestStep() {
        for (step in Paginator.FONT_STEPS_SP) {
            assertEquals(step, Paginator.normalizeFontSize(step))
        }
        assertEquals(28, Paginator.normalizeFontSize(20))
        assertEquals(28, Paginator.normalizeFontSize(24))
        assertEquals(28, Paginator.normalizeFontSize(28))
        assertEquals(34, Paginator.normalizeFontSize(32))
        assertEquals(40, Paginator.normalizeFontSize(38))
        assertEquals(46, Paginator.normalizeFontSize(44))
        assertEquals(46, Paginator.normalizeFontSize(48))
        assertEquals(54, Paginator.normalizeFontSize(56))
        assertEquals(Paginator.DEFAULT_FONT_SP, Paginator.normalizeFontSize(0))
        assertEquals(Paginator.DEFAULT_FONT_SP, Paginator.normalizeFontSize(-1))
        assertEquals(Paginator.DEFAULT_FONT_SP, Paginator.normalizeFontSize(100))
    }

    @Test
    fun cacheContainsOnlyCurrentAndTwoNeighbours() {
        val articles = (1..6).map { i ->
            Article("derbund-00000000000$i", "Artikel $i", null, listOf("Inhalt für Artikel Nummer $i."))
        }
        val paper = Paper("derbund", "Der Bund", "2026-12-26", articles)
        val nav = ReadingNavigator(Paginator(fakeBreaker(20)), paper)

        for (i in articles.indices) {
            nav.openArticle(i, 0)
            nav.warmNeighbours()
            assertTrue("Cache size exceeded 3: ${nav.cachedArticleCount}", nav.cachedArticleCount <= 3)
        }
    }
}
