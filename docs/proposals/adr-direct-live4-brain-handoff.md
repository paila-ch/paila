# ADR: Direct Gemini Live 4 Chat with `hand_off_to_brain` Escalation

Status: proposed (2026-12-20). Relates to: [feat-live4-voice-and-offline-ux.md](feat-live4-voice-and-offline-ux.md).

## Context
Routing every utterance through the Termux Brain + `agy` batch loop adds ~30–45 s latency and makes everyday conversation depend on Termux/Brain uptime. Most casual turns (chitchat, explanations, translations, calming talk, general Q&A) need zero local tools, while mail, calendar, hardware, files, and multi-step actions belong in the Brain.

## Decision
Run everyday interactive voice/text chat **directly between Android and `gemini-4-live`**, and expose **one single function-calling tool** to escalate stateful or hardware requests to the PAILA Brain:

```json
{
  "name": "hand_off_to_brain",
  "description": "Delegate tasks requiring mail, calendar, contacts, camera/hardware, files, Telegram, or multi-step actions to the PAILA Brain.",
  "parameters": {
    "type": "object",
    "properties": {
      "request": { "type": "string", "description": "Clear standalone request in the user's language." },
      "kind": { "type": "string", "enum": ["mail", "calendar", "hardware", "files", "other"] }
    },
    "required": ["request", "kind"]
  }
}
```

## Security (Key Handling)
The APK/repo **never** contains a hardcoded Gemini API key.
1. **Preferred — Ephemeral Session Token:** Brain (or a thin cloud relay) mints a short-lived `gemini-4-live` session token while online; Android connects directly to Gemini WebSocket without ever seeing the master key in `llm.json`.
2. **Fallback — Caregiver-Entered Restricted Key:** During setup, a caregiver may optionally store a restricted Gemini key in Android `EncryptedSharedPreferences` so casual chat survives full Termux/Brain restarts.

## Runtime & UX Flow
- **Direct turn (no Brain):** Sub-second streaming audio + live captions + barge-in at `0.7×` calm German cadence (`UiProfile.SIMPLE`).
- **Handoff turn (online Brain):**
  1. Model calls `hand_off_to_brain({ request, kind })`.
  2. Gemini itself says one short sentence before the tool call (system instruction); the app never speaks local TTS over the session.
  3. App posts `POST /orders` to `127.0.0.1:8780` with the standalone `request`.
  4. When the order finishes, the Brain result is injected back into the Live 4 session (or spoken directly via `MediaProvider.speak`) and rendered cleanly in Chat.
- **Handoff turn (Brain offline):** Casual chat keeps working normally. Only the tool call returns a calm notice (*"Auf deine Mails und Termine kann ich gerade kurz nicht zugreifen."*), with zero `"API"`, `"WLAN"`, `"Termux"`, or `"Fehler"` jargon.

## Rollout Plan
1. **Phase A (Brain):** Add `POST /voice/live/token` (or ephemeral token seam) in `brain/src/live-voice-proxy.mjs` + `brain/src/companion-api.mjs`; keep existing `ws://127.0.0.1:8780/voice/live` proxy as fallback.
2. **Phase B (Android):** Add direct OkHttp WebSocket `GeminiLiveClient` with `hand_off_to_brain` declaration, wired to `POST /orders` and `MediaProvider` streaming `AudioTrack` (`0.7×` default in `SIMPLE`).

## Implementation Status (2026-12-20)
- **Brain:** `POST /voice/live/token` mints a single-use token; every failure returns `fallback: "proxy"`. On the proxy, `/voice/live?handoff=1` declares the tool and clients answer it with `{ "type": "tool_response", "callId", "result", "ok" }`. Opt-in `taskControls=1` (token body: `includeTaskControls: true`) also declares `cancel_task` and `steer_task`; answers then carry the tool's `name`. `{ "type": "video", "dataBase64", "mimeType"? }` relays view-only frames, at most one per second.
- **Android:** `GeminiLiveClient` (raw WebSocket instead of OkHttp, no new dependency) plus `MainActivity.startDirectLiveSession`. When the order finishes, its summary is returned to the session as the tool response.
- **Android Talk button (in-app STT mode):** opens the direct session, streams 16 kHz PCM from `AudioRecord` and plays model audio via `AudioTrack`; a second tap ends it. Without a token or before `setupComplete` it falls back to the old record-and-upload flow. Handoff orders are created with source `app`, so the Brain neither asks for a transcript nor speaks the result itself. Gemini speaks it from the tool response.
- **Live Chat screen (`Screen.LIVE_CHAT`):** the Talk button opens a dedicated screen with the live user/PAILA transcript, handoff requests and Brain results as "Background" cards (last 60 entries), and one Stop/Talk pill. Back and in-app navigation keep the session running (the Face Talk pill becomes "Return to Live Chat"); only the Stop pill, an approval/pause takeover or leaving the app (`onStop`) ends it. On end, the user/PAILA turns are archived via `POST /orders/live-transcript` as a `done` voice order in history. Orders poll at the fast running interval there.
- **Echo handling:** on non-Onyx/Boox devices where `AcousticEchoCanceler.isAvailable()`, the session switches to `MODE_IN_COMMUNICATION` on the built-in speaker, records from `AudioSource.VOICE_COMMUNICATION` with the AEC enabled and plays with `USAGE_VOICE_COMMUNICATION`, so the mic stays open for full-duplex barge-in; the previous audio mode/speakerphone state is restored when the session ends. If any step fails (mode switch, recorder init or AEC enable) it falls back to the echo gate: mic uplink is suppressed while the `AudioTrack` playback head is behind the frames written (per-track counters, reset on flush/recreate) plus 300 ms room decay. The Boox always uses the gate in `MODE_NORMAL` + `AudioSource.MIC` (it mutes mic input in `MODE_IN_COMMUNICATION`).
- **Non-blocking handoff:** `hand_off_to_brain` is declared with `behavior: "NON_BLOCKING"` (Brain proxy and Android), so the user can keep talking while the Brain works; results are sent with `scheduling: "WHEN_IDLE"`. If Gemini sends `toolCallCancellation` for a call id (e.g. after barge-in), the app records it and later delivers that result as a short user text turn ("[Background task finished] …") instead of a tool response for the cancelled id.
- **Background progress:** while a handoff order runs, its "Background" card shows the latest localized Brain step (`⏳ …`); when it finishes the card's text is replaced by the result.
- **Time context:** the Live system instruction includes the Brain's local date, time and timezone (not in `transcribe` mode).
- **Stop:** `POST /orders/:id/cancel` marks a running order `cancelled`; the running turn is aborted (agy process group killed, HTTP request aborted), its reply is dropped and the status stays `cancelled`.
- **Open:** caregiver-entered restricted key.
