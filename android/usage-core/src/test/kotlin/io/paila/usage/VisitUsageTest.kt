package io.paila.usage

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VisitUsageTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun visitsWithoutAResultCountAsEmpty() {
        val file = File(folder.root, "usage.txt")
        val log = UsageLog(file)
        var now = 0L
        val visits = VisitUsage(log) { now }

        visits.touch()
        now += 50_000
        visits.touch()
        visits.closeIfOver()
        now += 60_000
        visits.closeIfOver()
        visits.closeIfOver()

        visits.touch()
        visits.reached("pin.1")
        now += 3_600_000
        visits.touch()
        log.save()

        val counts = file.readLines().associate { it.split(' ').let { p -> p[1] to p[2].toInt() } }
        assertEquals(mapOf("pin.1" to 1, "visit" to 3, "visit.empty" to 1), counts)
    }
}
