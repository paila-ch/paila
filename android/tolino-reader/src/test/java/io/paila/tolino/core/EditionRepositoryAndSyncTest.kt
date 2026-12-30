package io.paila.tolino.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

class EditionRepositoryAndSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleEditionJson(editionId: String = "2026-12-26-3fa91c02be77", date: String = "2026-12-26"): String {
        return """
        {
          "schemaVersion": 1,
          "editionId": "$editionId",
          "date": "$date",
          "generatedAt": "${date}T05:16:40.000Z",
          "papers": [
            {
              "id": "derbund",
              "label": "Der Bund",
              "date": "$date",
              "articles": [
                {
                  "id": "derbund-9c1e44a07b2d",
                  "title": "Testartikel",
                  "publishedAt": "${date}T04:00:00.000Z",
                  "paragraphs": ["Erster Absatz.", "Zweiter Absatz."]
                }
              ]
            },
            {
              "id": "20min",
              "label": "20 Minuten",
              "date": "$date",
              "articles": []
            }
          ]
        }
        """.trimIndent()
    }

    private fun bytes(id: String, date: String = "2026-12-26") =
        sampleEditionJson(id, date).toByteArray(StandardCharsets.UTF_8)

    @Test
    fun corruptOversizedAndTruncatedDownloadsKeepOldEdition() {
        val dir = tempFolder.newFolder("editions")
        val repo = EditionRepository(dir)
        val valid = bytes(DAY1_A)
        assertEquals(StoreResult.ADDED, repo.store(Slot.MORGEN, valid).getOrNull())

        val oversized = ByteArray(EditionParser.MAX_EDITION_BYTES + 10) { ' '.code.toByte() }
        for (bad in listOf("{not valid".toByteArray(), valid.copyOf(valid.size / 2), oversized, ByteArray(0))) {
            assertTrue(repo.store(Slot.MITTAG, bad).isFailure)
            assertTrue(repo.store(Slot.MORGEN, bad).isFailure)
        }
        for (r in listOf(repo, EditionRepository(dir))) {
            assertEquals(mapOf(Slot.MORGEN to DAY1_A), r.currentEditions().mapValues { it.value.editionId })
            assertFalse(r.hasStaged())
        }
    }

    @Test
    fun linkedinIsKnownAndUnknownPapersAreSkipped() {
        val json = sampleEditionJson()
        val linkedin = EditionParser.parseEdition(json.replace("20min", "linkedin"))
        assertEquals(listOf("derbund", "linkedin"), linkedin.papers.map { it.id })
        val unknown = EditionParser.parseEdition(json.replace("20min", "neu"))
        assertEquals(listOf("derbund"), unknown.papers.map { it.id })
    }

    @Test
    fun laterEditionsFillTheirSlotWhileChangesWait() {
        val dir = tempFolder.newFolder("slots")
        val repo = EditionRepository(dir)
        repo.store(Slot.MORGEN, bytes(DAY1_A))
        val shown = repo.currentEditions()[Slot.MORGEN]
        assertEquals(StoreResult.ADDED, repo.store(Slot.MITTAG, bytes(DAY1_B)).getOrNull())
        assertTrue(shown === repo.currentEditions()[Slot.MORGEN])

        // A replaced edition of the same day waits, and keeps the day.
        assertEquals(StoreResult.STAGED, repo.store(Slot.MORGEN, bytes(DAY1_C)).getOrNull())
        assertEquals(DAY1_A, repo.currentEditions()[Slot.MORGEN]?.editionId)
        assertTrue(repo.has(Slot.MORGEN, DAY1_C))
        assertFalse(repo.promoteStaged())
        assertEquals(DAY1_C, repo.currentEditions()[Slot.MORGEN]?.editionId)
        assertEquals(DAY1_B, repo.currentEditions()[Slot.MITTAG]?.editionId)

        // A new day waits as a whole, then replaces all slots.
        assertEquals(StoreResult.STAGED, repo.store(Slot.MORGEN, bytes(DAY2_A, "2026-12-27")).getOrNull())
        assertEquals(StoreResult.STAGED, repo.store(Slot.ABEND, bytes(DAY2_B, "2026-12-27")).getOrNull())
        assertEquals(setOf(Slot.MORGEN, Slot.MITTAG), repo.currentEditions().keys)
        val reopened = EditionRepository(dir)
        assertTrue(reopened.promoteStaged())
        assertEquals(listOf(Slot.MORGEN, Slot.ABEND), reopened.currentEditions().keys.toList())
        assertFalse(reopened.hasStaged())
        assertEquals(setOf(Slot.MORGEN, Slot.ABEND), EditionRepository(dir).currentEditions().keys)
    }

    @Test
    fun handoffArticleIsFoundInPreferredSlotThenElsewhere() {
        val repo = EditionRepository(tempFolder.newFolder("find"))
        val article = "derbund-9c1e44a07b2d"
        assertNull(repo.findArticle(article))
        repo.store(Slot.MORGEN, bytes(DAY1_A))
        repo.store(Slot.ABEND, bytes(DAY1_B))
        assertEquals(FoundArticle(Slot.ABEND, false), repo.findArticle(article, Slot.ABEND))
        assertEquals(FoundArticle(Slot.MORGEN, false), repo.findArticle(article, Slot.MITTAG))
    }

    @Test
    fun editionOfAnOlderAppVersionBecomesMorgen() {
        val dir = tempFolder.newFolder("legacy")
        java.io.File(dir, "current.json").writeBytes(bytes(DAY1_A))
        java.io.File(dir, "staged.json").writeBytes(bytes(DAY1_B))
        assertEquals(DAY1_A, EditionRepository(dir).currentEditions()[Slot.MORGEN]?.editionId)
        assertEquals(listOf("current"), dir.list()?.toList())
    }

    @Test
    fun newDayAppearsOnlyWhenWakingUp() {
        val long = EditionRepository.FOUR_HOURS_MS
        for (screen in listOf(ScreenKind.COLD_START, ScreenKind.HOME, ScreenKind.CAREGIVER)) {
            assertTrue(EditionRepository.canAutoSwap(screen, 0L, touchedSinceWake = false))
            assertFalse(EditionRepository.canAutoSwap(screen, long, touchedSinceWake = true))
        }
        for (screen in listOf(ScreenKind.OVERVIEW, ScreenKind.READER, ScreenKind.DEVICE)) {
            assertFalse(EditionRepository.canAutoSwap(screen, long - 1L, touchedSinceWake = false))
            assertTrue(EditionRepository.canAutoSwap(screen, long, touchedSinceWake = false))
            assertFalse(EditionRepository.canAutoSwap(screen, long, touchedSinceWake = true))
        }
    }

    @Test
    fun syncDownloadsOnlyMissingEditionsAndDeduplicatesWithinTenSeconds() {
        val repo = EditionRepository(tempFolder.newFolder("sync"))
        var now = 100_000L
        val calls = ArrayList<String>()
        val served = linkedMapOf(Slot.MORGEN to DAY1_A)
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse {
                val path = url.substringAfter(":8782")
                calls.add(path)
                val body = when {
                    path == "/editions" -> served.entries.joinToString(",", """{"ok":true,"editions":[""", "]}") {
                        """{"slot":"${it.key.id}","editionId":"${it.value}"}"""
                    }
                    path.startsWith("/edition/") ->
                        sampleEditionJson(served.getValue(Slot.fromId(path.substringAfterLast('/'))!!))
                    else -> """{"ok":true,"handoff":null}"""
                }
                return HttpResponse(200, body.toByteArray(StandardCharsets.UTF_8))
            }
        }

        val engine = SyncEngine(transport, repo, clock = { now })
        val url = "http://192.168.1.10:8782"
        val token = "a".repeat(32)
        val first = engine.sync(url, token)!!
        assertTrue(first.ok && first.editionUpdated)
        assertEquals(listOf("/editions", "/edition/morgen", "/handoff/pending"), calls)

        now += 5_000L
        assertNull(engine.sync(url, token))

        now += 6_000L
        calls.clear()
        val second = engine.sync(url, token)!!
        assertTrue(second.ok && second.notModified && !second.editionUpdated)
        assertEquals(listOf("/editions", "/handoff/pending"), calls)

        now += 11_000L
        calls.clear()
        served[Slot.MITTAG] = DAY1_B
        assertTrue(engine.sync(url, token)!!.editionUpdated)
        assertEquals(listOf("/editions", "/edition/mittag", "/handoff/pending"), calls)
        assertEquals(setOf(Slot.MORGEN, Slot.MITTAG), repo.currentEditions().keys)
    }

    @Test
    fun onlyConnectionFailuresAskForAnotherSync() {
        val repo = EditionRepository(tempFolder.newFolder())
        var index: () -> HttpResponse = { throw java.io.IOException("offline") }
        var edition = HttpResponse(500, ByteArray(0))
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse =
                if (url.endsWith("/editions")) index() else edition
        }
        val engine = SyncEngine(transport, repo)
        fun retry() = engine.sync("http://192.168.1.10:8782", "t".repeat(32), force = true)!!.retryWhenReachable
        assertTrue(retry())
        index = { HttpResponse(429, ByteArray(0)) }
        assertTrue(retry())
        index = { HttpResponse(401, ByteArray(0)) }
        assertFalse(retry())
        index = {
            HttpResponse(200, "{\"ok\":true,\"editions\":[{\"slot\":\"morgen\",\"editionId\":\"$DAY1_A\"}]}".toByteArray())
        }
        assertTrue(retry())
        edition = HttpResponse(200, "broken".toByteArray())
        assertFalse(retry())
        edition = HttpResponse(200, bytes(DAY1_A))
        assertFalse(retry())
        assertEquals(setOf(Slot.MORGEN), repo.currentEditions().keys)
    }

    @Test
    fun pollReportsReachabilitySeparatelyFromHandoff() {
        val repo = EditionRepository(tempFolder.newFolder("poll"))
        var respond: () -> HttpResponse = {
            HttpResponse(200, """{"ok":true,"handoff":null}""".toByteArray(StandardCharsets.UTF_8))
        }
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = respond()
        }
        val engine = SyncEngine(transport, repo)
        val url = "http://192.168.1.10:8782"
        val token = "t".repeat(32)
        assertEquals(PollResult(reachable = true, handoff = null), engine.pollHandoffWithStatus(url, token))
        assertFalse(engine.pollHandoffWithStatus(url, "").reachable)
        respond = { HttpResponse(401, ByteArray(0)) }
        assertFalse(engine.pollHandoffWithStatus(url, token).reachable)
        respond = { throw java.io.IOException("offline") }
        assertFalse(engine.pollHandoffWithStatus(url, token).reachable)
    }

    private companion object {
        const val DAY1_A = "2026-12-26-3fa91c02be77"
        const val DAY1_B = "2026-12-26-3fa91c02be78"
        const val DAY1_C = "2026-12-26-3fa91c02be79"
        const val DAY2_A = "2026-12-27-3fa91c02be77"
        const val DAY2_B = "2026-12-27-3fa91c02be78"
    }
}
