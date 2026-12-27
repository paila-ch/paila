package io.paila.tolino.core

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlowAndAudioTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /** 10 characters per line, 10 px per line for headline and text. */
    private val breaker = LineBreaker { text, _, _ ->
        (text.indices step 10).map { Line(it, minOf(it + 10, text.length), 10) }
    }

    private fun article(n: Int, lines: Int) =
        Article("derbund-%012x".format(n), "Titel $n", null, listOf("$n".repeat(lines * 10)))

    private fun navigator(vararg lineCounts: Int): ReadingNavigator {
        val paper = Paper("derbund", "Bund", "2026-12-26", lineCounts.mapIndexed { i, l -> article(i + 1, l) })
        return ReadingNavigator(
            Paginator(breaker), paper, widthPx = 100, heightPx = 100,
            paragraphGapPx = 0, titleGapPx = 0, flowGapPx = 10
        )
    }

    /** Every text line in the order it is shown while paging forward, tails included. */
    private fun readForward(nav: ReadingNavigator): List<Triple<String, Int, Int>> {
        val seen = ArrayList<Triple<String, Int, Int>>()
        fun add(id: String, page: Page) = page.slices.forEach { s ->
            for (l in s.firstLine until s.lastLineExclusive) seen.add(Triple(id, s.block, l))
        }
        var guard = 0
        while (!nav.isEndPage && guard++ < 100) {
            add(nav.currentArticle!!.id, nav.currentPage()!!)
            nav.currentTail()?.let { t -> if (t.article != null) add(t.article.id, t.page!!) }
            nav.warmNeighbours()
            assertTrue(nav.cachedArticleCount <= 3)
            nav.next()
        }
        assertTrue(nav.isEndPage)
        return seen
    }

    @Test
    fun flowingArticlesShowEveryLineExactlyOnce() {
        for (counts in listOf(intArrayOf(12, 25, 7), intArrayOf(3, 2, 14, 1), intArrayOf(9, 9, 9), intArrayOf(8, 1, 1, 1))) {
            val expected = counts.flatMapIndexed { i, lines ->
                val id = article(i + 1, lines).id
                listOf(Triple(id, -1, 0)) + (0 until lines).map { Triple(id, 0, it) }
            }
            assertEquals(expected, readForward(navigator(*counts)))
        }
    }

    @Test
    fun goingBackFromFlowedArticleReturnsToThePageItStartedOn() {
        val nav = navigator(12, 25)
        nav.next()
        val tail = nav.currentTail()
        assertEquals("derbund-000000000002", tail?.article?.id)
        nav.next()
        assertEquals(1, nav.articleIndex)
        assertEquals(1, nav.pageIndex)
        nav.prev()
        assertEquals(0, nav.articleIndex)
        assertEquals(1, nav.pageIndex)
        assertEquals(tail, nav.currentTail())
    }

    @Test
    fun captionFollowsLastArticleAndNoTailWithoutRoom() {
        assertEquals("Das war «Bund».", navigator(3).currentTail()?.caption)
        // Headline plus nine lines fill the page.
        assertNull(navigator(9, 5).currentTail())
        assertNull(navigator(9).currentTail())
    }

    @Test
    fun audioKeyMatchesServer() {
        val a = Article("derbund-9c1e44a07b2d", "Zürich – «Test»", null, listOf("Erster Absatz.", "Zweiter Absatz."))
        assertEquals("derbund-9c1e44a07b2d-20cec4bdacdf", AudioKey.of(a))
        assertTrue(AudioKey.REGEX.matches(AudioKey.of(a)))
    }

    @Test
    fun audioIsStoredOnceWithOffsetsAndPruned() {
        val dir = File(tempFolder.root, "audio")
        val store = AudioStore(dir)
        var status = 202
        var offsets = "0,4000,9000"
        val urls = ArrayList<String>()
        val transport = FileTransport { url, _, dest, _ ->
            urls.add(url)
            if (status == 200) dest.writeBytes(ByteArray(8))
            HttpResponse(status, ByteArray(0), mapOf("x-paila-offsets" to offsets))
        }
        val sync = AudioSync(transport, store)
        val key = "derbund-9c1e44a07b2d-aaaaaaaaaaaa"
        val base = "http://192.168.1.10:8782"
        val token = "t".repeat(32)

        assertEquals(AudioFetch.PENDING, sync.fetch(base, token, key, urgent = true))
        assertEquals("$base/audio/$key?now=1", urls.last())
        assertFalse(store.has(key))

        status = 200
        offsets = "0,x"
        assertEquals(AudioFetch.UNREACHABLE, sync.fetch(base, token, key, urgent = false))
        assertFalse(store.has(key))

        offsets = "0,4000,9000"
        assertEquals(AudioFetch.STORED, sync.fetch(base, token, key, urgent = false))
        val calls = urls.size
        assertEquals(AudioFetch.STORED, sync.fetch(base, token, key, urgent = false))
        assertEquals(calls, urls.size)
        assertEquals(0, store.startMs(key, 0))
        assertEquals(9000, store.startMs(key, 2))
        assertEquals(0, store.startMs(key, 7))
        assertEquals(1, store.savedCount())

        store.prune(setOf(key))
        assertTrue(store.has(key))
        store.prune(emptySet())
        assertFalse(store.has(key))
        assertEquals(0, dir.listFiles()!!.count { it.name.endsWith(".idx") })
    }

    @Test
    fun audioFailureKeepsNothing() {
        val store = AudioStore(File(tempFolder.root, "broken"))
        val sync = AudioSync(FileTransport { _, _, _, _ -> throw IOException("offline") }, store)
        val key = "20min-9c1e44a07b2d-aaaaaaaaaaaa"
        assertEquals(AudioFetch.UNREACHABLE, sync.fetch("http://192.168.1.10:8782", "t", key, false))
        assertFalse(store.has(key))
        assertNotNull(store.tempFile())
    }

    @Test
    fun lightStepsRoundTripAndStayInRange() {
        for (level in 0..FrontLight.MAX_LEVEL) {
            assertEquals(level, FrontLight.levelFor(FrontLight.valueFor(level)))
        }
        assertEquals(0, FrontLight.valueFor(-1))
        assertEquals(100, FrontLight.valueFor(99))
    }

    @Test
    fun swipesInAllDirectionsAndTapZones() {
        fun step(x0: Int, y0: Int, x1: Int, y1: Int) =
            PageGesture.step(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(), 1000, 100f)
        // Start on either side: the swipe decides, not the tap zone.
        for (x in listOf(50, 900)) {
            assertEquals(1, step(x, 800, x + 40, 300))
            assertEquals(-1, step(x, 300, x + 40, 800))
        }
        assertEquals(1, step(800, 500, 400, 550))
        assertEquals(-1, step(400, 500, 800, 550))
        assertEquals(-1, step(100, 500, 120, 520))
        assertEquals(1, step(600, 500, 620, 480))
    }

    @Test
    fun overallProgressOnlyGrowsAndEndsFull() {
        val nav = navigator(12, 25, 3, 14)
        var last = 0f
        while (!nav.isEndPage) {
            assertTrue(nav.overallProgress > last)
            last = nav.overallProgress
            nav.next()
        }
        assertEquals(1f, nav.overallProgress, 0f)
    }
}
