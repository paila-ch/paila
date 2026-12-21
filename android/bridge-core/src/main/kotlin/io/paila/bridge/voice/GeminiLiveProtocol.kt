package io.paila.bridge.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Structured request emitted by Gemini Live 4 when escalating a stateful or hardware task
 * to the local PAILA Brain (`POST /orders`).
 */
data class HandOffRequest(
    val request: String,
    val kind: String,
    val callId: String = ""
)

/**
 * Typed server events decoded from a Gemini `BidiGenerateContent` JSON frame.
 */
sealed class GeminiLiveServerEvent {
    object SetupComplete : GeminiLiveServerEvent()
    data class InputTranscript(val text: String) : GeminiLiveServerEvent()
    data class OutputTranscript(val text: String) : GeminiLiveServerEvent()
    data class AudioChunk(val pcmBytes: ByteArray, val sampleRateHz: Int) : GeminiLiveServerEvent()
    data class HandOff(val request: HandOffRequest) : GeminiLiveServerEvent()
    data class ToolCallCancellation(val ids: List<String>) : GeminiLiveServerEvent()
    object Interrupted : GeminiLiveServerEvent()
    object TurnComplete : GeminiLiveServerEvent()
}

/**
 * Pure Kotlin/JVM protocol builders and parsers for Direct Gemini Live 4 + `hand_off_to_brain`.
 */
object GeminiLiveProtocol {
    const val TOOL_NAME = "hand_off_to_brain"
    const val DEFAULT_MODEL = "gemini-4-live"
    const val DEFAULT_OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_INPUT_SAMPLE_RATE_HZ = 16_000

    val ALLOWED_KINDS: Set<String> = setOf("mail", "calendar", "hardware", "files", "other")

    private val RATE_REGEX = Regex("""rate\s*=\s*(\d{4,6})""", RegexOption.IGNORE_CASE)

    /** Returns the `hand_off_to_brain` function declaration matching Brain's `HAND_OFF_TO_BRAIN_TOOL`. */
    fun handOffToolDeclarationJson(): JSONObject = JSONObject()
        .put("name", TOOL_NAME)
        .put("behavior", "NON_BLOCKING")
        .put(
            "description",
            "Delegate tasks requiring mail, calendar, contacts, camera/hardware, files, Telegram, or multi-step actions to the PAILA Brain."
        )
        .put(
            "parameters",
            JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "request",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Clear standalone request in the user's language.")
                        )
                        .put(
                            "kind",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray(listOf("mail", "calendar", "hardware", "files", "other")))
                        )
                )
                .put("required", JSONArray(listOf("request", "kind")))
        )

    /** Builds the initial `BidiGenerateContent` `setup` JSON message. */
    fun buildSetupMessage(
        model: String = DEFAULT_MODEL,
        systemInstruction: String = "",
        voiceName: String = "Aoede",
        includeBrainHandoff: Boolean = true,
        customToolDeclaration: JSONObject? = null
    ): JSONObject {
        val cleanModel = model.trim().ifBlank { DEFAULT_MODEL }
        val fullModel = if (cleanModel.startsWith("models/")) cleanModel else "models/$cleanModel"
        val cleanVoice = voiceName.trim().ifBlank { "Aoede" }

        val setup = JSONObject()
            .put("model", fullModel)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray(listOf("AUDIO")))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", cleanVoice)
                            )
                        )
                    )
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        if (systemInstruction.isNotBlank()) {
            setup.put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction.trim()))
                )
            )
        }

        if (includeBrainHandoff) {
            val toolDecl = customToolDeclaration ?: handOffToolDeclarationJson()
            setup.put(
                "tools",
                JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        JSONArray().put(toolDecl)
                    )
                )
            )
        }

        return JSONObject().put("setup", setup)
    }

    /** Builds a `realtimeInput.audio` JSON message for a little-endian PCM16 mono audio chunk. */
    fun buildAudioChunkMessage(
        pcm16Bytes: ByteArray,
        sampleRateHz: Int = DEFAULT_INPUT_SAMPLE_RATE_HZ
    ): JSONObject {
        val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=$safeRate")
                    .put("data", Base64.getEncoder().encodeToString(pcm16Bytes))
            )
        )
    }

    /** Builds a `realtimeInput.audioStreamEnd` JSON message. */
    fun buildAudioStreamEndMessage(): JSONObject = JSONObject().put(
        "realtimeInput",
        JSONObject().put("audioStreamEnd", true)
    )

    /** Builds a `clientContent` user text turn message. */
    fun buildTextTurnMessage(text: String): JSONObject = JSONObject().put(
        "clientContent",
        JSONObject()
            .put(
                "turns",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", text.trim())))
                )
            )
            .put("turnComplete", true)
    )

    /** Builds a `toolResponse` frame injecting a Brain order result (or calm offline notice) back into Live 4. */
    fun buildToolResponseMessage(
        callId: String,
        responseText: String,
        ok: Boolean = true,
        scheduling: String = "WHEN_IDLE"
    ): JSONObject {
        val respObj = JSONObject()
            .put("name", TOOL_NAME)
            .put(
                "response",
                JSONObject()
                    .put("ok", ok)
                    .put("result", responseText.trim())
            )
        if (scheduling.isNotBlank()) {
            respObj.put("scheduling", scheduling.trim())
        }
        if (callId.isNotBlank()) {
            respObj.put("id", callId.trim())
        }
        return JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(respObj))
        )
    }

    /** Extracts valid `hand_off_to_brain` requests from a raw Gemini Live JSON string. */
    fun parseToolCall(rawJson: String): List<HandOffRequest> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val root = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return emptyList()
        }
        return parseToolCall(root)
    }

    /** Extracts valid `hand_off_to_brain` requests from a parsed Gemini Live JSON object. */
    fun parseToolCall(root: JSONObject): List<HandOffRequest> {
        val toolCall = root.optJSONObject("toolCall") ?: root
        val calls = toolCall.optJSONArray("functionCalls")
        if (calls != null) {
            val out = ArrayList<HandOffRequest>(calls.length())
            for (i in 0 until calls.length()) {
                val item = calls.optJSONObject(i) ?: continue
                parseSingleFunctionCall(item)?.let(out::add)
            }
            return out
        }
        val single = parseSingleFunctionCall(toolCall)
        return if (single != null) listOf(single) else emptyList()
    }

    private fun parseSingleFunctionCall(callObj: JSONObject): HandOffRequest? {
        val name = optCleanString(callObj, "name").trim()
        if (name != TOOL_NAME) return null
        val args = callObj.optJSONObject("args") ?: return null
        val requestText = optCleanString(args, "request").trim()
        if (requestText.isEmpty()) return null
        val rawKind = optCleanString(args, "kind").trim().lowercase()
        val normalizedKind = if (rawKind in ALLOWED_KINDS) rawKind else "other"
        val callId = optCleanString(callObj, "id").trim()
        return HandOffRequest(request = requestText, kind = normalizedKind, callId = callId)
    }

    /** Parses a Gemini Live server JSON payload into ordered typed events. */
    fun parseServerMessage(rawJson: String): List<GeminiLiveServerEvent> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val root = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return emptyList()
        }
        return parseServerMessage(root)
    }

    fun parseServerMessage(root: JSONObject): List<GeminiLiveServerEvent> {
        val events = ArrayList<GeminiLiveServerEvent>(4)

        if (root.has("setupComplete")) {
            events.add(GeminiLiveServerEvent.SetupComplete)
        }

        if (root.has("toolCall")) {
            parseToolCall(root).forEach { req ->
                events.add(GeminiLiveServerEvent.HandOff(req))
            }
        }

        val cancelObj = root.optJSONObject("toolCallCancellation")
        if (cancelObj != null) {
            val idsArr = cancelObj.optJSONArray("ids")
            if (idsArr != null && idsArr.length() > 0) {
                val ids = ArrayList<String>(idsArr.length())
                for (i in 0 until idsArr.length()) {
                    val id = if (idsArr.isNull(i)) "" else idsArr.optString(i, "").trim()
                    if (id.isNotEmpty()) ids.add(id)
                }
                if (ids.isNotEmpty()) {
                    events.add(GeminiLiveServerEvent.ToolCallCancellation(ids))
                }
            }
        }

        val sc = root.optJSONObject("serverContent")
        if (sc != null) {
            if (sc.optBoolean("interrupted", false)) {
                events.add(GeminiLiveServerEvent.Interrupted)
            }

            val inText = sc.optJSONObject("inputTranscription")?.let { optCleanString(it, "text") }.orEmpty()
            if (inText.isNotEmpty()) {
                events.add(GeminiLiveServerEvent.InputTranscript(inText))
            }

            val outText = sc.optJSONObject("outputTranscription")?.let { optCleanString(it, "text") }.orEmpty()
            if (outText.isNotEmpty()) {
                events.add(GeminiLiveServerEvent.OutputTranscript(outText))
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = optCleanString(inline, "mimeType").trim().lowercase()
                        val dataB64 = optCleanString(inline, "data").trim()
                        if (mime.startsWith("audio/pcm") && dataB64.isNotEmpty()) {
                            val bytes = try {
                                Base64.getDecoder().decode(dataB64)
                            } catch (_: Exception) {
                                null
                            }
                            if (bytes != null && bytes.isNotEmpty()) {
                                val rate = parseSampleRateHz(mime)
                                events.add(GeminiLiveServerEvent.AudioChunk(bytes, rate))
                            }
                        }
                    } else if (outText.isEmpty()) {
                        val text = optCleanString(part, "text")
                        if (text.isNotEmpty()) {
                            events.add(GeminiLiveServerEvent.OutputTranscript(text))
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                events.add(GeminiLiveServerEvent.TurnComplete)
            }
        }

        return events
    }

    fun parseSampleRateHz(mimeType: String): Int {
        val match = RATE_REGEX.find(mimeType)
        val parsed = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (parsed != null && parsed in 8_000..96_000) parsed else DEFAULT_OUTPUT_SAMPLE_RATE_HZ
    }

    /** Calm single-sentence acknowledgement spoken while a Brain handoff order runs. */
    fun calmHandoffAnnouncement(isGerman: Boolean): String = if (isGerman) {
        "Ich schaue das kurz für dich nach…"
    } else {
        "Let me check that for you…"
    }

    /** Calm jargon-free notice returned to Live 4 when the Brain is unreachable during a handoff. */
    fun calmOfflineNotice(isGerman: Boolean): String = if (isGerman) {
        "Auf deine Mails und Termine kann ich gerade kurz nicht zugreifen."
    } else {
        "I can't reach your mail and calendar for a moment right now."
    }

    private fun optCleanString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "")
}
