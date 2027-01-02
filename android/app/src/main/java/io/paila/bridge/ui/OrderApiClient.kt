package io.paila.bridge.ui

import android.os.Handler
import android.os.Looper
import io.paila.bridge.capabilities.SherpaVoiceManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

data class OrderStep(val ts: Long, val label: String, val ok: Boolean)

data class OrderMessage(val role: String, val text: String, val ts: Long, val draft: Boolean = false)

data class UploadedAttachment(
    val path: String,
    val filename: String,
    val mimeType: String,
    val bytes: Long
)

data class PailaOrder(
    val id: String,
    val source: String,
    val title: String,
    val prompt: String,
    val status: String,
    val summary: String,
    val steps: List<OrderStep>,
    val messages: List<OrderMessage>,
    val createdAt: Long,
    val updatedAt: Long
)

data class PailaProposal(
    val id: String,
    val helperName: String,
    val draftAction: String,
    val status: String,
    val orderId: String = "",
    val summary: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L
)

data class ProposalDecisionResult(
    val ok: Boolean,
    val error: String = "",
    val orderId: String = ""
)

data class PailaFact(
    val id: String,
    val text: String,
    val status: String,
    val createdAtMs: Long
)

data class FactActionResult(
    val ok: Boolean,
    val error: String? = null
)

data class CompanionSetupStatus(
    val reachable: Boolean,
    val agyInstalled: Boolean,
    val agyLoggedIn: Boolean,
    val telegramConfigured: Boolean,
    val telegramPaired: Boolean,
    val telegramPairingCode: String,
    val telegramBotUsername: String = "",
    val telegramPairingUrl: String = "",
    val llmConfigured: Boolean = false,
    val llmProvider: String = "",
    val runnerActive: String = "",
    val lanSetupUrl: String = "",
    val googleConnected: Boolean = false,
    val googleEmail: String = "",
    val googleOauthConfigured: Boolean = false,
    val brainApi: Int = 0
)

data class HubSupportResponse(
    val ok: Boolean,
    val summary: String,
    val model: String = "",
    val tunnelConnected: Boolean = false,
    val error: String = ""
)

data class VoiceSuggestionsResult(
    val ok: Boolean,
    val lang: String = "",
    val abi: String = "",
    val source: String = "",
    val slots: Map<String, SherpaVoiceManager.VoiceCandidate> = emptyMap(),
    val rejectedIds: List<String> = emptyList(),
    val remaining: Map<String, Int> = emptyMap(),
    val wrapped: Boolean = false,
    val error: String = ""
)

data class RemoteUiProfile(
    val profile: UiProfile,
    val theme: String,
    val pinnedActions: List<PinnedAction>,
    val updatedAt: Long
)

data class LiveVoiceToken(
    val token: String,
    val model: String,
    val wsUrl: String,
    val expiresAt: String,
    val systemInstruction: String,
    val voiceName: String = "Aoede",
    val speakingRate: Float = 1.0f,
    val toolJson: JSONObject? = null
)

/**
 * Lightweight dependency-free HTTP client for the local PAILA Brain Companion API (127.0.0.1:8780).
 */
class OrderApiClient(
    private val baseUrl: String = "http://127.0.0.1:8780",
    private val tokenProvider: () -> String
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "paila-order-api").apply { isDaemon = true }
    }
    // Separate lane: a Support Hub check can take up to ~70 s and must not block local order/setup polling.
    private val supportExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "paila-support-hub").apply { isDaemon = true }
    }
    // Separate lane: LLM-assisted voice curation must not block order/setup polling.
    private val voiceExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "paila-voice-api").apply { isDaemon = true }
    }
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    fun listOrders(limit: Int = 20): List<PailaOrder>? {
        val safeLimit = limit.coerceIn(1, 200)
        val res = request("GET", "/orders?limit=$safeLimit") ?: return null
        if (res.code !in 200..299) return null
        val trimmed = res.body.trim()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            if (trimmed.startsWith("[")) {
                parseOrderArray(JSONArray(trimmed))
            } else {
                val obj = JSONObject(trimmed)
                val arr = obj.optJSONArray("orders")
                    ?: obj.optJSONArray("items")
                    ?: obj.optJSONArray("data")
                when {
                    arr != null -> parseOrderArray(arr)
                    obj.optBoolean("ok", false) -> emptyList()
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getOrder(id: String): PailaOrder? {
        if (id.isBlank()) return null
        val encoded = encodePathSegment(id)
        val res = request("GET", "/orders/$encoded") ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun uploadFile(filename: String, mimeType: String, rawBytes: ByteArray): UploadedAttachment? {
        if (rawBytes.isEmpty()) return null
        val body = JSONObject()
            .put("filename", filename)
            .put("mimeType", mimeType)
            .put("dataBase64", Base64.getEncoder().encodeToString(rawBytes))
        val res = request("POST", "/uploads", body, timeoutMs = 20_000) ?: return null
        if (res.code !in 200..299) return null
        return try {
            val obj = JSONObject(res.body)
            if (!obj.optBoolean("ok", false)) return null
            val savedPath = obj.optString("path", "").trim()
            if (savedPath.isEmpty()) return null
            UploadedAttachment(
                path = savedPath,
                filename = obj.optString("filename", filename),
                mimeType = obj.optString("mimeType", mimeType),
                bytes = obj.optLong("bytes", rawBytes.size.toLong())
            )
        } catch (_: Exception) {
            null
        }
    }

    fun createOrder(
        prompt: String,
        source: String,
        attachments: List<UploadedAttachment> = emptyList()
    ): PailaOrder? {
        val body = JSONObject()
            .put("prompt", prompt)
            .put("source", source)
        if (attachments.isNotEmpty()) {
            body.put("attachments", attachmentsToJson(attachments))
        }
        val res = request("POST", "/orders", body) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun editLastOrder(
        id: String,
        text: String,
        attachments: List<UploadedAttachment> = emptyList()
    ): PailaOrder? {
        if (id.isBlank()) return null
        val encoded = encodePathSegment(id)
        val body = JSONObject().put("text", text)
        if (attachments.isNotEmpty()) {
            body.put("attachments", attachmentsToJson(attachments))
        }
        val res = request("POST", "/orders/$encoded/edit-last", body) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun replyOrder(
        id: String,
        text: String,
        attachments: List<UploadedAttachment> = emptyList()
    ): PailaOrder? {
        if (id.isBlank()) return null
        val encoded = encodePathSegment(id)
        val body = JSONObject().put("text", text)
        if (attachments.isNotEmpty()) {
            body.put("attachments", attachmentsToJson(attachments))
        }
        val res = request("POST", "/orders/$encoded/reply", body) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun cancelOrder(id: String): PailaOrder? {
        if (id.isBlank()) return null
        val encoded = encodePathSegment(id)
        val res = request("POST", "/orders/$encoded/cancel", JSONObject()) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun retryOrder(id: String): PailaOrder? {
        if (id.isBlank()) return null
        val encoded = encodePathSegment(id)
        val res = request("POST", "/orders/$encoded/retry", JSONObject()) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun saveLiveTranscript(messages: List<Pair<String, String>>): PailaOrder? {
        if (messages.isEmpty()) return null
        val arr = JSONArray()
        messages.forEach { (role, text) ->
            if ((role == "user" || role == "assistant") && text.isNotBlank()) {
                arr.put(JSONObject().put("role", role).put("text", text.trim()))
            }
        }
        if (arr.length() == 0) return null
        val res = request("POST", "/orders/live-transcript", JSONObject().put("messages", arr)) ?: return null
        if (res.code !in 200..299) return null
        return parseOrderResponse(res.body)
    }

    fun getSetupStatus(): CompanionSetupStatus {
        val res = request("GET", "/setup/status") ?: return unreachableSetupStatus()
        if (res.code !in 200..299) return unreachableSetupStatus()
        return parseSetupStatus(res.body) ?: unreachableSetupStatus()
    }

    fun configureTelegram(botToken: String): CompanionSetupStatus? {
        val body = JSONObject().put("botToken", botToken)
        val res = request("POST", "/setup/telegram", body) ?: return null
        if (res.code !in 200..299) return null
        return parseSetupStatus(res.body)
    }

    fun configureLlm(apiKey: String, provider: String = "gemini"): CompanionSetupStatus? {
        val body = JSONObject()
            .put("provider", provider)
            .put("apiKey", apiKey)
        val res = request("POST", "/setup/llm", body) ?: return null
        if (res.code !in 200..299) return null
        return parseSetupStatus(res.body)
    }

    fun startLanSetupSession(): String? {
        val res = request("POST", "/setup/lan-session", JSONObject()) ?: return null
        if (res.code !in 200..299) return null
        return try {
            val root = JSONObject(res.body.trim())
            if (!root.optBoolean("ok", true)) return null
            val lanObj = root.optJSONObject("lanSetup") ?: return null
            optCleanString(lanObj, "url").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun startGoogleAuth(): String? {
        val res = request("POST", "/setup/google/start", JSONObject()) ?: return null
        if (res.code !in 200..299) return null
        return try {
            val root = JSONObject(res.body.trim())
            if (!root.optBoolean("ok", true)) return null
            val authObj = root.optJSONObject("googleAuth") ?: return null
            optCleanString(authObj, "authUrl").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun listOrdersAsync(limit: Int = 20, callback: (List<PailaOrder>?) -> Unit) {
        runAsync({ listOrders(limit) }, callback)
    }

    fun listProposals(status: String = "pending", limit: Int = 20): List<PailaProposal>? {
        val safeLimit = limit.coerceIn(1, 100)
        val query = if (status.isNotBlank()) "?status=${URLEncoder.encode(status, "UTF-8")}&limit=$safeLimit" else "?limit=$safeLimit"
        val res = request("GET", "/proposals$query") ?: return null
        if (res.code !in 200..299) return null
        return try {
            val obj = JSONObject(res.body.trim())
            val arr = obj.optJSONArray("proposals") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = optCleanString(item, "id")
                    val draft = optCleanString(item, "draftAction")
                    if (id.isBlank() || draft.isBlank()) continue
                    add(
                        PailaProposal(
                            id = id,
                            helperName = optCleanString(item, "helperName").ifBlank { "Helper" },
                            draftAction = draft,
                            status = optCleanString(item, "status").ifBlank { "pending" },
                            orderId = optCleanString(item, "orderId"),
                            summary = optCleanString(item, "summary"),
                            createdAt = item.optLong("createdAt", 0L),
                            expiresAt = item.optLong("expiresAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun decideProposal(id: String, approve: Boolean): ProposalDecisionResult {
        if (id.isBlank()) return ProposalDecisionResult(ok = false, error = "Invalid proposal ID")
        val encoded = encodePathSegment(id)
        val body = JSONObject().put("approve", approve)
        val res = request("POST", "/proposals/$encoded/decide", body, timeoutMs = 10_000)
            ?: return ProposalDecisionResult(ok = false, error = "Brain unreachable")
        return try {
            val obj = JSONObject(res.body.trim())
            val ok = res.code in 200..299 && obj.optBoolean("ok", true)
            val orderId = obj.optJSONObject("order")?.let { optCleanString(it, "id") }.orEmpty()
            ProposalDecisionResult(
                ok = ok,
                error = if (ok) "" else optCleanString(obj, "error").ifBlank { "HTTP ${res.code}" },
                orderId = orderId
            )
        } catch (_: Exception) {
            ProposalDecisionResult(ok = res.code in 200..299, error = if (res.code in 200..299) "" else "HTTP ${res.code}")
        }
    }

    fun listProposalsAsync(status: String = "pending", limit: Int = 20, callback: (List<PailaProposal>?) -> Unit) {
        runAsync({ listProposals(status, limit) }, callback)
    }

    fun decideProposalAsync(id: String, approve: Boolean, callback: (ProposalDecisionResult) -> Unit) {
        runAsync({ decideProposal(id, approve) }, callback)
    }

    fun listFacts(): List<PailaFact>? {
        val res = request("GET", "/memory/facts") ?: return null
        if (res.code !in 200..299) return null
        return parseFacts(res.body)
    }

    fun listFactsAsync(callback: (List<PailaFact>?) -> Unit) {
        runAsync({ listFacts() }, callback)
    }

    fun decideFact(id: String, approve: Boolean): FactActionResult {
        if (id.isBlank()) return FactActionResult(ok = false, error = "Invalid fact ID")
        val encoded = encodePathSegment(id)
        val body = JSONObject().put("approve", approve)
        val res = request("POST", "/memory/facts/$encoded/decide", body, timeoutMs = 10_000)
            ?: return FactActionResult(ok = false, error = "Brain unreachable")
        return parseFactActionResult(res)
    }

    fun decideFactAsync(id: String, approve: Boolean, callback: (FactActionResult) -> Unit) {
        runAsync({ decideFact(id, approve) }, callback)
    }

    fun deleteFact(id: String): FactActionResult {
        if (id.isBlank()) return FactActionResult(ok = false, error = "Invalid fact ID")
        val encoded = encodePathSegment(id)
        val res = request("DELETE", "/memory/facts/$encoded", timeoutMs = 10_000)
            ?: return FactActionResult(ok = false, error = "Brain unreachable")
        return parseFactActionResult(res)
    }

    fun deleteFactAsync(id: String, callback: (FactActionResult) -> Unit) {
        runAsync({ deleteFact(id) }, callback)
    }

    private fun parseFactActionResult(res: HttpResponse): FactActionResult {
        return try {
            val trimmed = res.body.trim()
            if (trimmed.isEmpty()) {
                return FactActionResult(
                    ok = res.code in 200..299,
                    error = if (res.code in 200..299) null else "HTTP ${res.code}"
                )
            }
            val obj = JSONObject(trimmed)
            val ok = res.code in 200..299 && obj.optBoolean("ok", true)
            FactActionResult(
                ok = ok,
                error = if (ok) null else optCleanString(obj, "error").ifBlank { "HTTP ${res.code}" }
            )
        } catch (_: Exception) {
            FactActionResult(
                ok = res.code in 200..299,
                error = if (res.code in 200..299) null else "HTTP ${res.code}"
            )
        }
    }

    /** Returns null cleanly on 404/network/parse error so older brains never break. */
    /** Sends the daily counters; they stay on the device, in the Brain's state folder. */
    fun uploadUsageAsync(log: io.paila.usage.UsageLog) {
        runAsync({
            log.upload { json -> request("POST", "/usage", JSONObject(json))?.code in 200..299 }
            log.save()
        }, {})
    }

    fun getUiProfile(): RemoteUiProfile? {
        val res = request("GET", "/ui-profile") ?: return null
        if (res.code !in 200..299) return null
        return parseUiProfileResponse(res.body)
    }

    fun updateUiProfile(
        profile: String? = null,
        theme: String? = null,
        pinnedActions: List<PinnedAction>? = null
    ): RemoteUiProfile? {
        val body = JSONObject()
        if (profile != null) body.put("profile", profile)
        if (theme != null) body.put("theme", theme)
        if (pinnedActions != null) {
            val arr = JSONArray()
            PailaHumanFormatter.sanitizePinnedActions(pinnedActions).forEach { a ->
                arr.put(JSONObject().put("label", a.label).put("prompt", a.prompt))
            }
            body.put("pinnedActions", arr)
        }
        if (body.length() == 0) return null
        val res = request("POST", "/ui-profile", body) ?: return null
        if (res.code !in 200..299) return null
        return parseUiProfileResponse(res.body)
    }

    fun getUiProfileAsync(callback: (RemoteUiProfile?) -> Unit) {
        runAsync({ getUiProfile() }, callback)
    }

    /** Returns empty list cleanly on 404/network/parse error so older brains never break. */
    fun getUpcomingEvents(limit: Int = 3): List<UpcomingCalendarEvent> {
        val safeLimit = limit.coerceIn(1, 10)
        val res = request("GET", "/upcoming-events?limit=$safeLimit") ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        return parseUpcomingEventsResponse(res.body)
    }

    fun getUpcomingEventsAsync(limit: Int = 3, callback: (List<UpcomingCalendarEvent>) -> Unit) {
        runAsync({ getUpcomingEvents(limit) }, callback)
    }

    private fun parseUpcomingEventsResponse(body: String): List<UpcomingCalendarEvent> {
        return try {
            val root = JSONObject(body)
            val arr = root.optJSONArray("events") ?: return emptyList()
            val out = ArrayList<UpcomingCalendarEvent>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val start = obj.optString("start", "").trim()
                val summary = obj.optString("summary", "").trim()
                if (start.isEmpty() || summary.isEmpty()) continue
                out.add(
                    UpcomingCalendarEvent(
                        id = obj.optString("id", "$i:$start"),
                        summary = summary,
                        start = start,
                        end = obj.optString("end", ""),
                        allDay = obj.optBoolean("allDay", false),
                        calendarName = obj.optString("calendarName", "").trim(),
                        primary = obj.optBoolean("primary", false)
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun updateUiProfileAsync(
        profile: String? = null,
        theme: String? = null,
        pinnedActions: List<PinnedAction>? = null,
        callback: (RemoteUiProfile?) -> Unit = {}
    ) {
        runAsync({ updateUiProfile(profile, theme, pinnedActions) }, callback)
    }

    private fun parseUiProfileResponse(rawBody: String): RemoteUiProfile? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = JSONObject(trimmed)
            if (!root.optBoolean("ok", true)) return null
            val nested = root.optJSONObject("uiProfile")
            val obj = nested ?: root
            if (nested == null && !obj.has("profile") && !obj.has("theme") && !obj.has("updatedAt")) {
                return null
            }
            val profile = PailaHumanFormatter.normalizeUiProfile(optCleanString(obj, "profile"))
            val theme = PailaHumanFormatter.normalizeThemePreference(optCleanString(obj, "theme"))
            val arr = obj.optJSONArray("pinnedActions")
            val rawActions = if (arr != null) {
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        add(PinnedAction(optCleanString(item, "label"), optCleanString(item, "prompt")))
                    }
                }
            } else {
                emptyList()
            }
            RemoteUiProfile(
                profile = profile,
                theme = theme,
                pinnedActions = PailaHumanFormatter.sanitizePinnedActions(rawActions),
                updatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getOrderAsync(id: String, callback: (PailaOrder?) -> Unit) {
        runAsync({ getOrder(id) }, callback)
    }

    fun uploadFileAsync(
        filename: String,
        mimeType: String,
        rawBytes: ByteArray,
        callback: (UploadedAttachment?) -> Unit
    ) {
        runAsync({ uploadFile(filename, mimeType, rawBytes) }, callback)
    }

    fun createOrderAsync(
        prompt: String,
        source: String,
        attachments: List<UploadedAttachment> = emptyList(),
        callback: (PailaOrder?) -> Unit
    ) {
        runAsync({ createOrder(prompt, source, attachments) }, callback)
    }

    fun editLastOrderAsync(
        id: String,
        text: String,
        attachments: List<UploadedAttachment> = emptyList(),
        callback: (PailaOrder?) -> Unit
    ) {
        runAsync({ editLastOrder(id, text, attachments) }, callback)
    }

    fun replyOrderAsync(
        id: String,
        text: String,
        attachments: List<UploadedAttachment> = emptyList(),
        callback: (PailaOrder?) -> Unit
    ) {
        runAsync({ replyOrder(id, text, attachments) }, callback)
    }

    fun cancelOrderAsync(id: String, callback: (PailaOrder?) -> Unit) {
        runAsync({ cancelOrder(id) }, callback)
    }

    fun retryOrderAsync(id: String, callback: (PailaOrder?) -> Unit) {
        runAsync({ retryOrder(id) }, callback)
    }

    fun saveLiveTranscriptAsync(messages: List<Pair<String, String>>, callback: (PailaOrder?) -> Unit = {}) {
        runAsync({ saveLiveTranscript(messages) }, callback)
    }

    private fun attachmentsToJson(attachments: List<UploadedAttachment>): JSONArray {
        val arr = JSONArray()
        attachments.forEach { a ->
            arr.put(
                JSONObject()
                    .put("path", a.path)
                    .put("filename", a.filename)
                    .put("mimeType", a.mimeType)
                    .put("bytes", a.bytes)
            )
        }
        return arr
    }

    fun getSetupStatusAsync(callback: (CompanionSetupStatus) -> Unit) {
        runAsync({ getSetupStatus() }, callback)
    }

    fun configureTelegramAsync(botToken: String, callback: (CompanionSetupStatus?) -> Unit) {
        runAsync({ configureTelegram(botToken) }, callback)
    }

    fun configureLlmAsync(apiKey: String, provider: String = "gemini", callback: (CompanionSetupStatus?) -> Unit) {
        runAsync({ configureLlm(apiKey, provider) }, callback)
    }

    fun startLanSetupSessionAsync(callback: (String?) -> Unit) {
        runAsync({ startLanSetupSession() }, callback)
    }

    fun startGoogleAuthAsync(callback: (String?) -> Unit) {
        runAsync({ startGoogleAuth() }, callback)
    }

    fun requestHubSupport(
        hubUrl: String,
        supportToken: String,
        deviceModel: String,
        appVersion: String,
        note: String,
        history: List<Pair<String, String>> = emptyList(),
        localSnapshot: JSONObject? = null
    ): HubSupportResponse {
        val cleanBase = hubUrl.trim().trimEnd('/')
        if (!cleanBase.startsWith("https://") && !cleanBase.startsWith("http://")) {
            return HubSupportResponse(ok = false, summary = "", error = "Invalid Support Hub URL")
        }
        val cleanToken = supportToken.trim()
        if (cleanToken.isEmpty()) {
            return HubSupportResponse(ok = false, summary = "", error = "Support token not configured")
        }
        val historyArr = JSONArray()
        for ((role, text) in history.takeLast(6)) {
            historyArr.put(JSONObject().put("role", role).put("text", text))
        }
        val body = JSONObject()
            .put("channel", "app")
            .put("deviceModel", deviceModel)
            .put("appVersion", appVersion)
            .put("note", note)
            .put("history", historyArr)
        if (localSnapshot != null) {
            body.put("localSnapshot", localSnapshot)
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$cleanBase/api/paila/support")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 70_000
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $cleanToken")
            }
            val payload = body.toString().toByteArray(StandardCharsets.UTF_8)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            val root = try { JSONObject(text) } catch (_: Exception) { null }
            if (code in 200..299 && root != null && root.optBoolean("ok", false)) {
                HubSupportResponse(
                    ok = true,
                    summary = optCleanString(root, "summary"),
                    model = optCleanString(root, "model"),
                    tunnelConnected = root.optBoolean("tunnelConnected", root.optInt("tunnelPort", 0) > 0)
                )
            } else {
                HubSupportResponse(
                    ok = false,
                    summary = "",
                    error = root?.let { optCleanString(it, "error") }.orEmpty().ifBlank { "HTTP $code" }
                )
            }
        } catch (e: Exception) {
            HubSupportResponse(ok = false, summary = "", error = e.message ?: "Hub unreachable")
        } finally {
            conn?.disconnect()
        }
    }

    fun requestHubSupportAsync(
        hubUrl: String,
        supportToken: String,
        deviceModel: String,
        appVersion: String,
        note: String,
        history: List<Pair<String, String>> = emptyList(),
        localSnapshot: JSONObject? = null,
        callback: (HubSupportResponse) -> Unit
    ) {
        runAsync({ requestHubSupport(hubUrl, supportToken, deviceModel, appVersion, note, history, localSnapshot) }, callback, supportExecutor)
    }

    /**
     * Requests a short-lived Gemini Live 4 ephemeral session token from the local Brain (`POST /voice/live/token`).
     * Returns null cleanly on 404/503/network/parse error so older brains or offline setups never break.
     */
    fun requestLiveToken(
        profile: String? = null,
        language: String = "de",
        sherpaVoice: String = "",
        model: String = "",
        orderId: String? = null
    ): LiveVoiceToken? {
        val body = JSONObject()
        if (!profile.isNullOrBlank()) body.put("profile", profile.trim())
        if (language.isNotBlank()) body.put("language", language.trim())
        if (sherpaVoice.isNotBlank()) body.put("sherpaVoice", sherpaVoice.trim())
        if (model.isNotBlank()) body.put("model", model.trim())
        if (!orderId.isNullOrBlank()) body.put("orderId", orderId)
        val res = request("POST", "/voice/live/token", body, timeoutMs = 8_000) ?: return null
        if (res.code !in 200..299) return null
        val trimmed = res.body.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = JSONObject(trimmed)
            if (!root.optBoolean("ok", false)) return null
            val token = optCleanString(root, "token").trim()
            val wsUrl = optCleanString(root, "wsUrl").trim()
            if (token.isEmpty() || wsUrl.isEmpty()) return null
            val rate = root.optDouble("speakingRate", 1.0)
            LiveVoiceToken(
                token = token,
                model = optCleanString(root, "model").trim().ifBlank { "gemini-4-live" },
                wsUrl = wsUrl,
                expiresAt = optCleanString(root, "expiresAt").trim(),
                systemInstruction = optCleanString(root, "systemInstruction").trim(),
                voiceName = optCleanString(root, "voiceName").trim().ifBlank { "Aoede" },
                speakingRate = if (rate.isFinite() && rate > 0.0) rate.toFloat() else 1.0f,
                toolJson = root.optJSONObject("tool")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun requestLiveTokenAsync(
        profile: String? = null,
        language: String = "de",
        sherpaVoice: String = "",
        model: String = "",
        orderId: String? = null,
        callback: (LiveVoiceToken?) -> Unit
    ) {
        runAsync({ requestLiveToken(profile, language, sherpaVoice, model, orderId) }, callback, voiceExecutor)
    }

    fun shutdown() {
        executor.shutdownNow()
        supportExecutor.shutdownNow()
        voiceExecutor.shutdownNow()
    }

    private fun <T> runAsync(work: () -> T, callback: (T) -> Unit, on: ExecutorService = executor) {
        try {
            on.execute {
                val result = work()
                mainHandler.post { callback(result) }
            }
        } catch (_: RejectedExecutionException) {
            // Executor already shut down during teardown.
        }
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun request(
        method: String,
        path: String,
        jsonBody: JSONObject? = null,
        timeoutMs: Int = TIMEOUT_MS
    ): HttpResponse? {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$cleanBase$cleanPath")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                val token = tokenProvider().trim()
                if (token.isNotEmpty()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (jsonBody != null) {
                val payload = jsonBody.toString().toByteArray(StandardCharsets.UTF_8)
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchVoiceSuggestionsAsync(
        lang: String,
        abi: String,
        ramMb: Int,
        cores: Int,
        model: String,
        useLlm: Boolean = false,
        onDone: (VoiceSuggestionsResult) -> Unit
    ) {
        val qs = buildString {
            append("lang=").append(encodePathSegment(lang))
            append("&abi=").append(encodePathSegment(abi))
            append("&ramMb=").append(ramMb)
            append("&cores=").append(cores)
            append("&model=").append(encodePathSegment(model))
            append("&llm=").append(if (useLlm) "1" else "0")
        }
        val timeout = if (useLlm) 30_000 else 6_000
        try {
            voiceExecutor.execute {
                val res = request("GET", "/voices/suggest?$qs", timeoutMs = timeout)
                val parsed = parseVoiceSuggestions(res)
                mainHandler.post { onDone(parsed) }
            }
        } catch (_: RejectedExecutionException) {
            mainHandler.post { onDone(VoiceSuggestionsResult(ok = false, error = "unavailable")) }
        }
    }

    fun nextVoiceSuggestionAsync(
        lang: String,
        abi: String,
        ramMb: Int,
        cores: Int,
        model: String,
        slot: String,
        currentIds: Map<String, String>,
        rejectedIds: List<String>,
        useLlm: Boolean = true,
        onDone: (VoiceSuggestionsResult) -> Unit
    ) {
        val currentObj = JSONObject()
        currentIds.forEach { (k, v) -> currentObj.put(k, v) }
        val rejectedArr = JSONArray()
        rejectedIds.forEach { rejectedArr.put(it) }
        val body = JSONObject()
            .put("lang", lang)
            .put("abi", abi)
            .put("ramMb", ramMb)
            .put("cores", cores)
            .put("model", model)
            .put("slot", slot)
            .put("current", currentObj)
            .put("rejectedIds", rejectedArr)
            .put("useLlm", useLlm)
        try {
            voiceExecutor.execute {
                val res = request("POST", "/voices/next", jsonBody = body, timeoutMs = if (useLlm) 30_000 else 8_000)
                val parsed = parseVoiceSuggestions(res)
                mainHandler.post { onDone(parsed) }
            }
        } catch (_: RejectedExecutionException) {
            mainHandler.post { onDone(VoiceSuggestionsResult(ok = false, error = "unavailable")) }
        }
    }

    private fun parseVoiceSuggestions(res: HttpResponse?): VoiceSuggestionsResult {
        if (res == null) return VoiceSuggestionsResult(ok = false, error = "Brain unreachable")
        val trimmed = res.body.trim()
        if (trimmed.isEmpty()) return VoiceSuggestionsResult(ok = false, error = "Empty response")
        return try {
            val root = JSONObject(trimmed)
            if (res.code !in 200..299 || !root.optBoolean("ok", false)) {
                return VoiceSuggestionsResult(ok = false, error = optCleanString(root, "error").ifBlank { "HTTP ${res.code}" })
            }
            val slotsObj = root.optJSONObject("slots") ?: JSONObject()
            val slots = LinkedHashMap<String, SherpaVoiceManager.VoiceCandidate>()
            for (key in listOf("low_power", "female", "male")) {
                val c = slotsObj.optJSONObject(key) ?: continue
                val id = optCleanString(c, "id")
                val lang3 = optCleanString(c, "lang3")
                val modelDir = optCleanString(c, "modelDirPrefix").ifBlank { id }
                val suffix = optCleanString(c, "apkArtifactSuffix").ifBlank { id }
                if (id.isBlank() || lang3.isBlank()) continue
                slots[key] = SherpaVoiceManager.VoiceCandidate(
                    id = id,
                    displayName = optCleanString(c, "displayName").ifBlank { id },
                    lang3 = lang3,
                    modelDirPrefix = modelDir,
                    apkArtifactSuffix = suffix,
                    sizeMb = c.optDouble("sizeMb", 0.0).let { if (it.isFinite()) it else 0.0 },
                    gender = optCleanString(c, "gender").ifBlank { "unknown" },
                    qualityTier = optCleanString(c, "qualityTier").ifBlank { "medium" },
                    slot = key,
                    reason = optCleanString(c, "reason")
                )
            }
            val rejectedArr = root.optJSONArray("rejectedIds")
            val rejected = if (rejectedArr != null) {
                (0 until rejectedArr.length()).mapNotNull { rejectedArr.optString(it, "").takeIf(String::isNotBlank) }
            } else emptyList()
            val remObj = root.optJSONObject("remaining")
            val remaining = LinkedHashMap<String, Int>()
            if (remObj != null) {
                for (key in listOf("low_power", "female", "male")) {
                    if (remObj.has(key)) remaining[key] = remObj.optInt(key, 0)
                }
            }
            VoiceSuggestionsResult(
                ok = slots.isNotEmpty(),
                lang = optCleanString(root, "lang"),
                abi = optCleanString(root, "abi"),
                source = optCleanString(root, "source"),
                slots = slots,
                rejectedIds = rejected,
                remaining = remaining,
                wrapped = root.optBoolean("wrapped", false)
            )
        } catch (_: Exception) {
            VoiceSuggestionsResult(ok = false, error = "Invalid response")
        }
    }

    private fun parseOrderResponse(rawBody: String): PailaOrder? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = JSONObject(trimmed)
            val orderObj = root.optJSONObject("order") ?: root
            if (!orderObj.has("id") && root.optBoolean("ok", true).not()) {
                return null
            }
            if (optCleanString(orderObj, "id").isEmpty()) return null
            parseOrder(orderObj)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseOrderArray(arr: JSONArray): List<PailaOrder> {
        val out = ArrayList<PailaOrder>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val parsed = parseOrder(obj)
            if (parsed.id.isNotEmpty()) out.add(parsed)
        }
        return out
    }

    private fun parseOrder(obj: JSONObject): PailaOrder {
        val prompt = optCleanString(obj, "prompt")
        val title = optCleanString(obj, "title").ifBlank {
            prompt.lineSequence().firstOrNull().orEmpty().trim().take(60)
        }
        val createdAt = obj.optLong("createdAt", 0L)
        val updatedAt = obj.optLong("updatedAt", createdAt)

        val stepsArr = obj.optJSONArray("steps")
        val steps = if (stepsArr != null) {
            ArrayList<OrderStep>(stepsArr.length()).apply {
                for (i in 0 until stepsArr.length()) {
                    val s = stepsArr.optJSONObject(i) ?: continue
                    add(
                        OrderStep(
                            ts = s.optLong("ts", 0L),
                            label = optCleanString(s, "label"),
                            ok = s.optBoolean("ok", true)
                        )
                    )
                }
            }
        } else {
            emptyList()
        }

        val msgsArr = obj.optJSONArray("messages")
        val messages = if (msgsArr != null) {
            ArrayList<OrderMessage>(msgsArr.length()).apply {
                for (i in 0 until msgsArr.length()) {
                    val m = msgsArr.optJSONObject(i) ?: continue
                    add(
                        OrderMessage(
                            role = optCleanString(m, "role").ifBlank { "assistant" },
                            text = optCleanString(m, "text"),
                            ts = m.optLong("ts", 0L),
                            draft = m.optBoolean("draft", false)
                        )
                    )
                }
            }
        } else {
            emptyList()
        }

        return PailaOrder(
            id = optCleanString(obj, "id"),
            source = optCleanString(obj, "source").ifBlank { "app" },
            title = title,
            prompt = prompt,
            status = optCleanString(obj, "status").ifBlank { "pending" },
            summary = optCleanString(obj, "summary"),
            steps = steps,
            messages = messages,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun parseSetupStatus(rawBody: String): CompanionSetupStatus? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val root = JSONObject(trimmed)
            if (!root.optBoolean("ok", true)) return null
            val obj = root.optJSONObject("status") ?: root
            val agyObj = obj.optJSONObject("agy")
            val tgObj = obj.optJSONObject("telegram")
            val llmObj = obj.optJSONObject("llm")
            val runnerObj = obj.optJSONObject("runner")
            val lanObj = obj.optJSONObject("lanSetup")
            val googleObj = obj.optJSONObject("googleAccount")
            val compatObj = obj.optJSONObject("compat")
            val brainApi = (compatObj?.optInt("brainApi", 0) ?: obj.optInt("brainApi", 0)).coerceAtLeast(0)
            CompanionSetupStatus(
                reachable = obj.optBoolean("reachable", true),
                agyInstalled = agyObj?.optBoolean("installed", false)
                    ?: obj.optBoolean("agyInstalled", false),
                agyLoggedIn = agyObj?.optBoolean("loggedIn", false)
                    ?: obj.optBoolean("agyLoggedIn", false),
                telegramConfigured = tgObj?.optBoolean("configured", false)
                    ?: obj.optBoolean("telegramConfigured", false),
                telegramPaired = tgObj?.optBoolean("paired", false)
                    ?: obj.optBoolean("telegramPaired", false),
                telegramPairingCode = if (tgObj != null) {
                    optCleanString(tgObj, "pairingCode")
                } else {
                    optCleanString(obj, "telegramPairingCode")
                },
                telegramBotUsername = if (tgObj != null) {
                    optCleanString(tgObj, "botUsername")
                } else {
                    optCleanString(obj, "telegramBotUsername")
                },
                telegramPairingUrl = if (tgObj != null) {
                    optCleanString(tgObj, "pairingUrl")
                } else {
                    optCleanString(obj, "telegramPairingUrl")
                },
                llmConfigured = llmObj?.optBoolean("configured", false)
                    ?: obj.optBoolean("llmConfigured", false),
                llmProvider = if (llmObj != null) {
                    optCleanString(llmObj, "provider")
                } else {
                    optCleanString(obj, "llmProvider")
                },
                runnerActive = if (runnerObj != null) {
                    optCleanString(runnerObj, "active")
                } else {
                    optCleanString(obj, "runnerActive")
                },
                lanSetupUrl = if (lanObj != null) {
                    optCleanString(lanObj, "url")
                } else {
                    optCleanString(obj, "lanSetupUrl")
                },
                googleConnected = googleObj?.optBoolean("connected", false)
                    ?: obj.optBoolean("googleConnected", false),
                googleEmail = if (googleObj != null) {
                    optCleanString(googleObj, "email")
                } else {
                    optCleanString(obj, "googleEmail")
                },
                googleOauthConfigured = googleObj?.optBoolean("oauthConfigured", false)
                    ?: obj.optBoolean("googleOauthConfigured", false),
                brainApi = brainApi
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun unreachableSetupStatus(): CompanionSetupStatus = CompanionSetupStatus(
        reachable = false,
        agyInstalled = false,
        agyLoggedIn = false,
        telegramConfigured = false,
        telegramPaired = false,
        telegramPairingCode = ""
    )

    private fun optCleanString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "")

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    internal companion object {
        const val TIMEOUT_MS = 4000

        internal fun parseFacts(json: String): List<PailaFact>? {
            val trimmed = json.trim()
            if (trimmed.isEmpty()) return null
            return try {
                val root = JSONObject(trimmed)
                if (!root.optBoolean("ok", false)) return null
                val arr = root.optJSONArray("facts") ?: return null
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = if (item.isNull("id")) "" else item.optString("id", "").trim()
                        val text = if (item.isNull("text")) "" else item.optString("text", "").trim()
                        if (id.isBlank() || text.isBlank()) continue
                        val status = if (item.isNull("status")) "approved" else item.optString("status", "approved").trim().ifBlank { "approved" }
                        val createdAtMs = item.optLong("createdAt", item.optLong("createdAtMs", 0L))
                        add(PailaFact(id = id, text = text, status = status, createdAtMs = createdAtMs))
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
