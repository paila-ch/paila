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

    fun postJson(url: String, headers: Map<String, String>, json: String): HttpResponse =
        throw IOException("POST is not supported")
}

fun interface FileTransport {
    /** Streams a 200 response body to [dest]; other statuses leave [dest] untouched. */
    fun download(url: String, headers: Map<String, String>, dest: java.io.File, maxBytes: Long): HttpResponse
}

data class SyncResult(
    val ok: Boolean,
    val editionUpdated: Boolean,
    val notModified: Boolean,
    val handoff: Handoff?,
    val message: String,
    val timestampMs: Long,
    /** The server was unreachable or refused; worth another sync once it answers again. */
    val retryWhenReachable: Boolean = false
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

        val headers = mapOf("Authorization" to "Bearer $token")
        var editionUpdated = false
        var ok = true
        var retryLater = false
        var message = "Verbunden, Zeitungen sind aktuell"

        try {
            val index = transport.get("$validatedUrl/editions", headers)
            if (index.status == 401) return SyncResult(false, false, false, null, "Token falsch", now)
            if (index.status != 200) {
                ok = false
                retryLater = true
                message = "Serverfehler (${index.status})"
            } else {
                val available = EditionParser.parseIndex(String(index.body, StandardCharsets.UTF_8))
                if (available.isEmpty()) message = "Verbunden, noch keine Zeitungen"
                // Only editions this device does not hold yet are downloaded.
                for ((slot, editionId) in available) {
                    if (repository.has(slot, editionId)) continue
                    val resp = transport.get("$validatedUrl/edition/${slot.id}", headers)
                    val stored = if (resp.status == 200) repository.store(slot, resp.body) else null
                    if (stored?.isSuccess == true) {
                        editionUpdated = true
                        if (ok) message = "Verbunden, neue Zeitungen geladen"
                    } else {
                        ok = false
                        // A broken edition would only be downloaded again, so it does not count.
                        if (stored == null) retryLater = true
                        message = if (stored == null) {
                            "Serverfehler (${resp.status})"
                        } else {
                            "Ausgabe ungültig (${stored.exceptionOrNull()?.javaClass?.simpleName ?: "Fehler"})"
                        }
                    }
                }
            }
        } catch (_: IOException) {
            return SyncResult(false, editionUpdated, false, null, "Nicht erreichbar", now, retryWhenReachable = true)
        } catch (_: Exception) {
            return SyncResult(false, editionUpdated, false, null, "Synchronisation fehlgeschlagen", now)
        }

        val handoff = pollHandoffInternal(validatedUrl, token)
        return SyncResult(ok, editionUpdated, ok && !editionUpdated, handoff, message, now, retryLater)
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

    /** Returns false if PAILA did not store them, also when it is an older version without this route. */
    fun uploadUsage(baseUrl: String, token: String, json: String): Boolean {
        val url = (ServerUrl.validate(baseUrl) as? ServerUrl.ValidationResult.Ok)?.normalized ?: return false
        if (token.isBlank()) return false
        return try {
            transport.postJson("$url/usage", mapOf("Authorization" to "Bearer $token"), json).status == 200
        } catch (_: IOException) {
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
    }
}
