package io.paila.tolino.core

import io.paila.usage.TapUsage
import io.paila.usage.UsageLog
import java.io.File
import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var date = LocalDate.of(2026, 12, 31)
    private val file by lazy { File(folder.root, "usage.txt") }
    private fun log() = UsageLog(file) { date }

    private fun UsageLog.sent(): JSONObject {
        var json = ""
        upload { json = it; true }
        return JSONObject(json).getJSONObject("days")
    }

    @Test
    fun countsSurviveARestartAndOnlyAWeekIsKept() {
        for (day in 1..9) {
            date = LocalDate.of(2026, 12, day)
            log().apply { add("sync.ok", day); save() }
        }
        val days = log().sent()
        assertEquals((3..9).map { "2026-12-0$it" }.toSet(), days.keys().asSequence().toSet())
        assertEquals(9, days.getJSONObject("2026-12-09").getInt("sync.ok"))
    }

    @Test
    fun uploadsOnlyChangesAndTriesAgainAfterAFailure() {
        val log = log()
        log.add("sync.ok")
        var calls = 0
        assertFalse(log.upload { calls++; false })
        assertTrue(log.upload { calls++; true })
        assertTrue(log.upload { calls++; true })
        assertEquals(2, calls)
        // Counted while the upload is running: must go out with the next one.
        log.add("sync.ok")
        log.upload { log.add("sync.ok"); true }
        assertEquals(3, log.sent().getJSONObject("2026-12-31").getInt("sync.ok"))
    }

    @Test
    fun damagedLinesAreSkipped() {
        file.writeText("2026-12-31 sync.ok 4\nrubbish\n2026-12-31 sync.fail x\n")
        assertEquals("""{"sync.ok":4}""", log().sent().getJSONObject("2026-12-31").toString())
    }

    @Test
    fun readingCountsArticlesOnceAndSendsNoIds() {
        var now = 0L
        val log = log()
        val reading = ReadingUsage(log) { now }
        reading.articleOpened()
        reading.pageShown("derbund", Slot.values().first(), "derbund-9c1e44a07b2d", lastPage = false)
        now += 60_000
        reading.pageShown("derbund", Slot.values().first(), "derbund-9c1e44a07b2d", lastPage = true)
        now += 3_600_000
        reading.pause()
        reading.pause()
        reading.pageShown("neu", null, "neu-1", lastPage = false)
        reading.articleOpened()
        now += 2_000
        reading.backToOverview()

        val counts = log.sent().getJSONObject("2026-12-31")
        assertEquals(1, counts.getInt("open.derbund"))
        assertEquals(1, counts.getInt("finished.derbund"))
        assertEquals(60 + 300, counts.getInt("read.seconds"))
        assertEquals(1, counts.getInt("open.other"))
        assertEquals(1, counts.getInt("quirk.bounce"))
        assertFalse(counts.toString().contains("9c1e44a07b2d"))
    }

    @Test
    fun deadAndImpatientTapsAreCounted() {
        val log = log()
        val taps = TapUsage(log, nearPx = 50f)
        for (i in 0..3) taps.tap(100f, 100f + i, i * 300L, didSomething = false)
        for (i in 0..3) taps.tap(100f, 100f, 10_000L + i * 2_000L, didSomething = true)
        val counts = log.sent().getJSONObject("2026-12-31")
        assertEquals(4, counts.getInt("quirk.dead"))
        assertEquals(1, counts.getInt("quirk.repeat"))
    }
}
