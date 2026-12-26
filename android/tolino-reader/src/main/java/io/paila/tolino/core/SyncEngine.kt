package io.paila.tolino.core

import java.io.IOException
import java.nio.charset.StandardCharsets

data class HttpResponse(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
)

interface HttpTransport {
    fun get(url: String, headers: Map<String, String>): HttpResponse
    fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse
}

data class SyncResult(
    val ok: Boolean,
    val editionUpdated: Boolean,
    val notModified: Boolean,
    val handoff: Handoff?,
    val message: String,
    val timestampMs: Long
)

data class PollResult(
    val reachable: Boolean,
    val handoff: Handoff?
)

class SyncEngine(
    private val transport: HttpTransport,
    private val repository: EditionRepository,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Volatile
    private var lastSyncMs: Long = Long.MIN_VALUE

    fun sync(baseUrl: String, token: String, force: Boolean = false): SyncResult? {
        val now = clock()
        if (!force && lastSyncMs != Long.MIN_VALUE && (now - lastSyncMs) < MIN_SYNC_INTERVAL_MS) {
            return null
        }
        lastSyncMs = now

        val validatedUrl = when (val v = ServerUrl.validate(baseUrl)) {
            is ServerUrl.ValidationResult.Ok -> v.normalized
            is ServerUrl.ValidationResult.Error -> {
                return SyncResult(false, false, false, null, "Ungültige Server-URL", now)
            }
        }
        if (token.isBlank()) {
            return SyncResult(false, false, false, null, "Kein Token konfiguriert", now)
        }

        val authHeaders = HashMap<String, String>()
        authHeaders["Authorization"] = "Bearer $token"

        val etag = repository.activeEtag()
        val editionHeaders = HashMap<String, String>(authHeaders)
        if (etag != null) {
            editionHeaders["If-None-Match"] = "\"$etag\""
        }

        var editionUpdated = false
        var notModified = false
        var ok = false
        var message: String

        try {
            val resp = transport.get("$validatedUrl/edition/latest", editionHeaders)
            when (resp.status) {
                200 -> {
                    val staged = repository.stageEdition(resp.body)
                    if (staged.isSuccess) {
                        ok = true
                        editionUpdated = true
                        message = "Neue Ausgabe geladen"
                    } else {
                        ok = false
                        message = "Ausgabe ungültig (${staged.exceptionOrNull()?.javaClass?.simpleName ?: "Fehler"})"
                    }
                }
                304 -> {
                    ok = true
                    notModified = true
                    message = "Aktuell (304)"
                }
                404 -> {
                    ok = true
                    message = "Noch keine Ausgabe auf Server"
                }
                401 -> {
                    return SyncResult(false, false, false, null, "Nicht autorisiert (401)", now)
                }
                else -> {
                    message = "Serverfehler (${resp.status})"
                }
            }
        } catch (_: IOException) {
            return SyncResult(false, false, false, null, "Server nicht erreichbar", now)
        } catch (_: Exception) {
            return SyncResult(false, false, false, null, "Synchronisation fehlgeschlagen", now)
        }

        val handoff = pollHandoffInternal(validatedUrl, token)
        return SyncResult(ok, editionUpdated, notModified, handoff, message, now)
    }

    fun pollHandoff(baseUrl: String, token: String): Handoff? {
        return pollHandoffWithStatus(baseUrl, token).handoff
    }

    fun pollHandoffWithStatus(baseUrl: String, token: String): PollResult {
        val validatedUrl = (ServerUrl.validate(baseUrl) as? ServerUrl.ValidationResult.Ok)?.normalized
            ?: return PollResult(reachable = false, handoff = null)
        if (token.isBlank()) return PollResult(reachable = false, handoff = null)
        return pollHandoffInternalWithStatus(validatedUrl, token)
    }

    fun sendReadAloud(
        baseUrl: String,
        token: String,
        editionId: String,
        articleId: String,
        paragraph: Int
    ): Boolean {
        val validatedUrl = (ServerUrl.validate(baseUrl) as? ServerUrl.ValidationResult.Ok)?.normalized
            ?: return false
        if (token.isBlank() || paragraph < 0) return false
        val body = buildReadAloudJson(editionId, articleId, paragraph)
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json"
        )
        return try {
            val resp = transport.postJson("$validatedUrl/handoff/read-aloud", headers, body)
            resp.status == 200
        } catch (_: Exception) {
            false
        }
    }

    private fun pollHandoffInternal(normalizedUrl: String, token: String): Handoff? {
        return pollHandoffInternalWithStatus(normalizedUrl, token).handoff
    }

    private fun pollHandoffInternalWithStatus(normalizedUrl: String, token: String): PollResult {
        return try {
            val resp = transport.get(
                "$normalizedUrl/handoff/pending",
                mapOf("Authorization" to "Bearer $token")
            )
            if (resp.status != 200) return PollResult(reachable = false, handoff = null)
            val text = String(resp.body, StandardCharsets.UTF_8)
            PollResult(reachable = true, handoff = EditionParser.parseHandoffResponse(text))
        } catch (_: Exception) {
            PollResult(reachable = false, handoff = null)
        }
    }

    companion object {
        const val MIN_SYNC_INTERVAL_MS = 10_000L

        internal fun buildReadAloudJson(editionId: String, articleId: String, paragraph: Int): String {
            return "{\"editionId\":\"${escapeJson(editionId)}\",\"articleId\":\"${escapeJson(articleId)}\",\"paragraph\":$paragraph}"
        }

        private fun escapeJson(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }
    }
}
