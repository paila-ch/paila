package io.paila.bridge

import io.paila.bridge.voice.CancelTaskRequest
import io.paila.bridge.voice.GeminiLiveProtocol
import io.paila.bridge.voice.GeminiLiveServerEvent
import io.paila.bridge.voice.HandOffRequest
import io.paila.bridge.voice.SteerTaskRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiLiveProtocolTest {

    @Test
    fun parseToolCallExtractsValidHandOffRequests() {
        val raw = """
            {
              "toolCall": {
                "functionCalls": [
                  {
                    "id": "call_1",
                    "name": "hand_off_to_brain",
                    "args": {
                      "request": "Prüfe meine neuen E-Mails von heute.",
                      "kind": "mail"
                    }
                  },
                  {
                    "id": "call_2",
                    "name": "unrelated_tool",
                    "args": { "request": "ignore me", "kind": "mail" }
                  },
                  {
                    "id": "call_3",
                    "name": "hand_off_to_brain",
                    "args": {
                      "request": "Was steht morgen im Kalender?",
                      "kind": "CALENDAR"
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val parsed = GeminiLiveProtocol.parseToolCall(raw)
        assertEquals(
            listOf(
                HandOffRequest(
                    request = "Prüfe meine neuen E-Mails von heute.",
                    kind = "mail",
                    callId = "call_1"
                ),
                HandOffRequest(
                    request = "Was steht morgen im Kalender?",
                    kind = "calendar",
                    callId = "call_3"
                )
            ),
            parsed
        )
    }

    @Test
    fun parseToolCallNormalizesUnknownKindAndSkipsBlankRequest() {
        val raw = """
            {
              "toolCall": {
                "functionCalls": [
                  {
                    "id": "call_blank",
                    "name": "hand_off_to_brain",
                    "args": { "request": "   ", "kind": "files" }
                  },
                  {
                    "id": "call_unknown",
                    "name": "hand_off_to_brain",
                    "args": { "request": "Mach ein Foto.", "kind": "camera" }
                  }
                ]
              }
            }
        """.trimIndent()

        val parsed = GeminiLiveProtocol.parseToolCall(raw)
        assertEquals(1, parsed.size)
        assertEquals(HandOffRequest(request = "Mach ein Foto.", kind = "other", callId = "call_unknown"), parsed[0])
        assertTrue(GeminiLiveProtocol.parseToolCall("not-valid-json").isEmpty())
        assertTrue(GeminiLiveProtocol.parseToolCall("").isEmpty())
    }

    @Test
    fun buildSetupMessageIncludesHandOffToolWhenEnabled() {
        val withTool = GeminiLiveProtocol.buildSetupMessage(
            model = "gemini-4-live",
            systemInstruction = "Sprich ruhig.",
            voiceName = "Charon",
            includeBrainHandoff = true
        )
        val setup = withTool.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup.getString("model"))
        val decl = setup
            .getJSONArray("tools")
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")
            .getJSONObject(0)
        assertEquals("hand_off_to_brain", decl.getString("name"))
        val kindEnum = decl
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("kind")
            .getJSONArray("enum")
        assertEquals(listOf("mail", "calendar", "hardware", "files", "other"), (0 until kindEnum.length()).map { kindEnum.getString(it) })

        val withoutTool = GeminiLiveProtocol.buildSetupMessage(includeBrainHandoff = false)
        assertFalse(withoutTool.getJSONObject("setup").has("tools"))
    }

    @Test
    fun parseServerMessageDecodesAudioTranscriptsAndToolCall() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val pcmB64 = Base64.getEncoder().encodeToString(pcm)
        val raw = """
            {
              "setupComplete": {},
              "toolCall": {
                "functionCalls": [
                  {
                    "id": "fc_9",
                    "name": "hand_off_to_brain",
                    "args": { "request": "Schalte die Taschenlampe ein", "kind": "hardware" }
                  }
                ]
              },
              "serverContent": {
                "inputTranscription": { "text": "Mach das Licht an" },
                "outputTranscription": { "text": "Ich schaue das kurz nach." },
                "modelTurn": {
                  "parts": [
                    {
                      "inlineData": {
                        "mimeType": "audio/pcm;rate=24000",
                        "data": "$pcmB64"
                      }
                    }
                  ]
                },
                "turnComplete": true
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(raw)
        assertTrue(events.any { it is GeminiLiveServerEvent.SetupComplete })
        assertEquals(
            HandOffRequest(request = "Schalte die Taschenlampe ein", kind = "hardware", callId = "fc_9"),
            events.filterIsInstance<GeminiLiveServerEvent.HandOff>().single().request
        )
        assertEquals("Mach das Licht an", events.filterIsInstance<GeminiLiveServerEvent.InputTranscript>().single().text)
        assertEquals("Ich schaue das kurz nach.", events.filterIsInstance<GeminiLiveServerEvent.OutputTranscript>().single().text)
        val audio = events.filterIsInstance<GeminiLiveServerEvent.AudioChunk>().single()
        assertArrayEquals(pcm, audio.pcmBytes)
        assertEquals(24_000, audio.sampleRateHz)
        assertTrue(events.any { it is GeminiLiveServerEvent.TurnComplete })
    }

    @Test
    fun calmOfflineNoticesAvoidTechnicalJargon() {
        val forbidden = listOf("API", "WLAN", "Termux", "Fehler", "Error")
        val de = GeminiLiveProtocol.calmOfflineNotice(isGerman = true)
        val en = GeminiLiveProtocol.calmOfflineNotice(isGerman = false)
        for (word in forbidden) {
            assertFalse("German notice must not contain $word", de.contains(word, ignoreCase = true))
            assertFalse("English notice must not contain $word", en.contains(word, ignoreCase = true))
        }

        val toolResp = GeminiLiveProtocol.buildToolResponseMessage("fc_9", de, ok = false)
        val fnResp = toolResp.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("fc_9", fnResp.getString("id"))
        assertEquals("hand_off_to_brain", fnResp.getString("name"))
        assertEquals("WHEN_IDLE", fnResp.getString("scheduling"))
        assertFalse(fnResp.getJSONObject("response").getBoolean("ok"))
        assertEquals(de, fnResp.getJSONObject("response").getString("result"))

        val decl = GeminiLiveProtocol.handOffToolDeclarationJson()
        assertEquals("NON_BLOCKING", decl.getString("behavior"))
    }

    @Test
    fun parsesToolCallCancellationIds() {
        val raw = """{"toolCallCancellation":{"ids":["call_1","call_2","",null,"   "]}}"""
        val events = GeminiLiveProtocol.parseServerMessage(raw)
        val cancel = events.filterIsInstance<GeminiLiveServerEvent.ToolCallCancellation>().single()
        assertEquals(listOf("call_1", "call_2"), cancel.ids)

        assertTrue(GeminiLiveProtocol.parseServerMessage("""{"toolCallCancellation":{"ids":["",null]}}""").isEmpty())
        assertTrue(GeminiLiveProtocol.parseServerMessage("""{"toolCallCancellation":{}}""").isEmpty())
    }

    @Test
    fun buildsViewOnlyVideoFrameAndEnforcesOneFpsThrottle() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val msg = GeminiLiveProtocol.buildVideoFrameMessage(bytes)
        val video = msg.getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", video.getString("mimeType"))
        assertArrayEquals(bytes, Base64.getDecoder().decode(video.getString("data")))

        assertTrue(GeminiLiveProtocol.shouldSendVideoFrame(lastSentMs = 0L, nowMs = 100L))
        assertFalse(GeminiLiveProtocol.shouldSendVideoFrame(lastSentMs = 1000L, nowMs = 1500L))
        assertTrue(GeminiLiveProtocol.shouldSendVideoFrame(lastSentMs = 1000L, nowMs = 2000L))
    }

    @Test
    fun setupAndParserSupportExplicitCancelAndSteerTaskTools() {
        val setup = GeminiLiveProtocol.buildSetupMessage(
            includeBrainHandoff = true,
            includeTaskControls = true
        ).getJSONObject("setup")
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }
        assertEquals(listOf("hand_off_to_brain", "cancel_task", "steer_task"), names)

        val raw = """
            {
              "toolCall": {
                "functionCalls": [
                  {
                    "id": "fc_cancel",
                    "name": "cancel_task",
                    "args": { "orderId": "ord_1", "reason": "user said stop" }
                  },
                  {
                    "id": "fc_steer",
                    "name": "steer_task",
                    "args": { "orderId": "ord_2", "instruction": "only check unread mails" }
                  }
                ]
              }
            }
        """.trimIndent()
        val events = GeminiLiveProtocol.parseServerMessage(raw)
        val cancel = events.filterIsInstance<GeminiLiveServerEvent.CancelTask>().single()
        val steer = events.filterIsInstance<GeminiLiveServerEvent.SteerTask>().single()
        assertEquals(CancelTaskRequest(orderId = "ord_1", reason = "user said stop", callId = "fc_cancel"), cancel.request)
        assertEquals(SteerTaskRequest(instruction = "only check unread mails", orderId = "ord_2", callId = "fc_steer"), steer.request)
    }
}
