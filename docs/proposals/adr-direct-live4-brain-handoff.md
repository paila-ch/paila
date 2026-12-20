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
  2. App immediately speaks one calm sentence (*"Ich schaue das kurz für dich nach…"*).
  3. App posts `POST /orders` to `127.0.0.1:8780` with the standalone `request`.
  4. When the order finishes, the Brain result is injected back into the Live 4 session (or spoken directly via `MediaProvider.speak`) and rendered cleanly in Chat.
- **Handoff turn (Brain offline):** Casual chat keeps working normally. Only the tool call returns a calm notice (*"Auf deine Mails und Termine kann ich gerade kurz nicht zugreifen."*), with zero `"API"`, `"WLAN"`, `"Termux"`, or `"Fehler"` jargon.

## Rollout Plan
1. **Phase A (Brain):** Add `POST /voice/live/token` (or ephemeral token seam) in `brain/src/live-voice-proxy.mjs` + `brain/src/companion-api.mjs`; keep existing `ws://127.0.0.1:8780/voice/live` proxy as fallback.
2. **Phase B (Android):** Add direct OkHttp WebSocket `GeminiLiveClient` with `hand_off_to_brain` declaration, wired to `POST /orders` and `MediaProvider` streaming `AudioTrack` (`0.7×` default in `SIMPLE`).

## Implementation Status (2026-12-20)
- **Brain:** `POST /voice/live/token` mints a single-use token; every failure returns `fallback: "proxy"`. On the proxy, `/voice/live?handoff=1` declares the tool and clients answer it with `{ "type": "tool_response", "callId", "result", "ok" }`.
- **Android:** `GeminiLiveClient` (raw WebSocket instead of OkHttp, no new dependency) plus `MainActivity.startDirectLiveSession`. When the order finishes, its summary is returned to the session as the tool response.
- **Android Talk button (in-app STT mode):** opens the direct session, streams 16 kHz PCM from `AudioRecord` and plays model audio via `AudioTrack`; a second tap ends it. Without a token or before `setupComplete` it falls back to the old record-and-upload flow. Handoff orders are created with source `app`, so the Brain neither asks for a transcript nor speaks the result itself. Gemini speaks it from the tool response.
- **Stop:** `POST /orders/:id/cancel` marks a running order `cancelled`; the agy turn is not killed, but when it finishes, its reply is dropped and the status stays `cancelled`.
- **Open:** caregiver-entered restricted key.
