package io.paila.tolino.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun corruptOversizedAndTruncatedDownloadsKeepOldEdition() {
        val repo = EditionRepository(tempFolder.newFolder("editions"))
        val valid = sampleEditionJson().toByteArray(StandardCharsets.UTF_8)
        assertTrue(repo.stageEdition(valid).isSuccess)
        val promoted = repo.promoteStaged()
        assertNotNull(promoted)
        assertEquals("2026-12-26-3fa91c02be77", repo.loadCurrent()?.editionId)

        // Corrupt JSON
        assertTrue(repo.stageEdition("{not valid".toByteArray(StandardCharsets.UTF_8)).isFailure)
        assertEquals("2026-12-26-3fa91c02be77", repo.loadCurrent()?.editionId)
        assertNull(repo.loadStaged())

        // Truncated JSON
        val truncated = valid.copyOf(valid.size / 2)
        assertTrue(repo.stageEdition(truncated).isFailure)
        assertEquals("2026-12-26-3fa91c02be77", repo.loadCurrent()?.editionId)
        assertNull(repo.loadStaged())

        // Oversized payload (> 2 MB)
        val oversized = ByteArray(EditionParser.MAX_EDITION_BYTES + 10) { ' '.code.toByte() }
        assertTrue(repo.stageEdition(oversized).isFailure)
        assertEquals("2026-12-26-3fa91c02be77", repo.loadCurrent()?.editionId)
        assertNull(repo.loadStaged())
    }

    @Test
    fun autoSwapBlockedInReaderUntilFourHours() {
        assertTrue(EditionRepository.canAutoSwap(ScreenKind.COLD_START, 0L))
        assertTrue(EditionRepository.canAutoSwap(ScreenKind.HOME, 0L))
        assertTrue(EditionRepository.canAutoSwap(ScreenKind.OVERVIEW, 0L))
        assertFalse(EditionRepository.canAutoSwap(ScreenKind.READER, 0L))
        assertFalse(EditionRepository.canAutoSwap(ScreenKind.READER, EditionRepository.FOUR_HOURS_MS - 1L))
        assertTrue(EditionRepository.canAutoSwap(ScreenKind.READER, EditionRepository.FOUR_HOURS_MS))
    }

    @Test
    fun syncHandles200And304AndDeduplicatesWithinTenSeconds() {
        val repo = EditionRepository(tempFolder.newFolder("sync"))
        var now = 100_000L
        val calls = ArrayList<Pair<String, Map<String, String>>>()

        val transport = object : HttpTransport {
            var editionStatus = 200
            override fun get(url: String, headers: Map<String, String>): HttpResponse {
                calls.add(url to headers)
                return when {
                    url.endsWith("/edition/latest") -> {
                        if (editionStatus == 200) {
                            HttpResponse(200, sampleEditionJson().toByteArray(StandardCharsets.UTF_8))
                        } else {
                            HttpResponse(304, ByteArray(0))
                        }
                    }
                    url.endsWith("/handoff/pending") -> {
                        HttpResponse(200, """{"ok":true,"handoff":null}""".toByteArray(StandardCharsets.UTF_8))
                    }
                    else -> HttpResponse(404, ByteArray(0))
                }
            }

            override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse {
                return HttpResponse(200, """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
            }
        }

        val engine = SyncEngine(transport, repo, clock = { now })
        val first = engine.sync("http://192.168.1.10:8782", "a".repeat(32))
        assertNotNull(first)
        assertTrue(first!!.ok)
        assertTrue(first.editionUpdated)
        assertNotNull(repo.loadStaged())

        // Deduplicated within 10 s
        now += 5_000L
        assertNull(engine.sync("http://192.168.1.10:8782", "a".repeat(32)))

        // After 10 s, sends If-None-Match with staged editionId and handles 304
        now += 6_000L
        transport.editionStatus = 304
        val second = engine.sync("http://192.168.1.10:8782", "a".repeat(32))
        assertNotNull(second)
        assertTrue(second!!.ok)
        assertTrue(second.notModified)
        assertFalse(second.editionUpdated)
        val editionCallHeaders = calls.last { it.first.endsWith("/edition/latest") }.second
        assertEquals("\"2026-12-26-3fa91c02be77\"", editionCallHeaders["If-None-Match"])
    }

    @Test
    fun readAloudSendsExactlyThreeKeys() {
        val repo = EditionRepository(tempFolder.newFolder("readaloud"))
        var capturedBody = ""
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = HttpResponse(404, ByteArray(0))
            override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse {
                capturedBody = body
                return HttpResponse(200, """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
            }
        }
        val engine = SyncEngine(transport, repo)
        assertTrue(
            engine.sendReadAloud(
                "http://192.168.1.10:8782",
                "t".repeat(32),
                "2026-12-26-3fa91c02be77",
                "derbund-9c1e44a07b2d",
                4
            )
        )
        val parsed = StrictJson.parse(capturedBody) as Map<*, *>
        assertEquals(setOf("editionId", "articleId", "paragraph"), parsed.keys)
        assertEquals("2026-12-26-3fa91c02be77", parsed["editionId"])
        assertEquals("derbund-9c1e44a07b2d", parsed["articleId"])
        assertEquals(4L, parsed["paragraph"])
    }

    @Test
    fun pollReportsReachabilitySeparatelyFromHandoff() {
        val repo = EditionRepository(tempFolder.newFolder("poll"))
        var respond: () -> HttpResponse = {
            HttpResponse(200, """{"ok":true,"handoff":null}""".toByteArray(StandardCharsets.UTF_8))
        }
        val transport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = respond()
            override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse =
                HttpResponse(404, ByteArray(0))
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
}
