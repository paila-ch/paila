# PAILA: Gemini Live 4 Voice I/O & Calm Offline UX (SIMPLE Mode)

Status: proposal (2026-12-20). Repo: `~/paila` (`android/`, `brain/`).

## 1. Goal & Security Invariant

Move PAILA's primary voice I/O toward **`gemini-4-live`** (`BidiGenerateContent` WebSocket streaming for both live speech-to-text and calm voice generation) while making offline, silent, and fallback states calm, honest, and jargon-free for `UiProfile.SIMPLE` users.

**Hard security invariant:**
- The Gemini API key stays **strictly on the Brain** in `~/.paila/state/llm.json` (mode `0600`, managed by `HttpAgentRunner` in `brain/src/http-agent-runner.mjs`).
- **Never** store, embed, or forward the Gemini API key into the Android APK, `SharedPreferences`, or HTTP responses.
- All Live 4 WebSocket streams and REST STT calls are **proxied by the Brain** on loopback (`127.0.0.1:8780` in `brain/src/companion-api.mjs`), authenticated with the existing constant-time Bearer `bridgeToken`.

---

## 2. Voice Input & Fallback Chain

### On-Device Silence / Duration Pre-Check
Currently `MediaProvider.stopInteractiveRecording()` (`android/app/src/main/java/io/paila/bridge/capabilities/MediaProvider.kt`) only drops buffers `< 1600` bytes (~50 ms) with no energy check, allowing accidental taps or background noise to create `"(keine Sprache hörbar)"` junk orders.
- Require **duration `>= 0.4 s`** (`>= 12,800` bytes at 16 kHz mono PCM16) **and** speech energy above an RMS threshold (reusing `MediaProvider.measureAudioLevel()`'s PCM16 RMS calculation; e.g. `rmsDb >= -42 dB` or calibrated active-frame RMS `>= 350`).
- Reject before uploading/creating an order (or before committing a Live turn) with a quiet local whisper (*"Ich habe nichts gehört — versuch es gerne nochmal."*).

### Tiered STT Fallback Chain
| Priority | Path | Transport / Seam | Trigger / Notes |
|---|---|---|---|
| **0 (Primary)** | `gemini-4-live` (full voice) or `gemini-transcribe-live-1` (STT-only) | Android `AudioRecord` PCM16 → Brain WS proxy (`ws://127.0.0.1:8780/voice/live`) → Gemini `bidiGenerateContent` | Default when Brain is online and Gemini key is configured in `llm.json`. Streams incremental captions back to Android. |
| **1 (Fallback 1)** | REST STT on **`gemini-3.5-flash-lite`** (optional `gemini-3.8-flash` on paid Tier 1) | Post-stop WAV → Brain `POST /voice/transcribe` → `generativelanguage.googleapis.com/v1beta` (`x-goog-api-key`) | Used when Live session fails to open, drops mid-utterance, or hits `429`. Avoids `gemini-3.8-flash`'s ~20 RPD free-tier wall. |
| **2 (Fallback 2)** | Existing `agy` WAV-attachment path | `POST /uploads` + `POST /orders` (`source: "voice"`) → `runOrderTurn()` `[TRANSCRIPT]` prefix in `brain/src/index.mjs` | Used when no Gemini API key is configured or Gemini API is unreachable while `agy` is logged in. |
| **3 (Fallback 3 / Offline)** | Local `PAILA_STT_ENDPOINT` (`brain/src/edge-voice.mjs`) or Android `STT_SYSTEM` (`RecognizerIntent`) if available | On-device / local loopback only | If neither is available offline, do not fail silently or queue junk — trigger the calm offline notice (§5). |

---

## 3. Live Transcription Display & User Workflow Variants

Stream partial and committed transcripts from the Brain WS proxy to the Companion UI (`MainActivity.kt`, `PailaFaceView.kt`), tailored to the active `UiProfile`:

1. **Variant 1 — `SIMPLE` (default): Live Caption → Auto-Send on Stop**
   - While recording, render live words directly inside the Hero card (`PailaFaceView.buildSimple`, replacing/expanding `whisperView`) so she immediately sees PAILA is hearing her.
   - Tapping `⏹ Aufnahme senden` closes the turn, opens Chat (`Screen.ORDER_DETAIL`), and runs the order immediately using the finalized transcript (skipping the slow `[TRANSCRIPT]` WAV round-trip).
2. **Variant 2 — `STANDARD` / Chat: Live Dictate → Review/Edit → Send**
   - In `Screen.ORDER_DETAIL` (or expanded face composer), stream live captions directly into `replyInput` (`activeReplyInputRef` in `MainActivity.kt`) so power users can review, fix names/numbers, and tap Send.
3. **Variant 3 — Optional Docked / Hands-Free Auto-Commit**
   - Opt-in when docked: after **~2.5 s** of trailing silence (measured via on-device RMS VAD), show a **2 s** countdown chip **`Sende… [Abbrechen]`** before auto-sending.
4. **E-Ink Ghosting Throttle (`palette.isEInk`)**
   - When `PailaPalette.isEInk` is true (`THEME_PAPER` in `PailaTheme.kt`), throttle live caption `TextView` redraws to **at most every ~1.5 s** or on sentence boundaries (`.`, `?`, `!`), avoiding high-frequency partial refreshes that cause E-Ink ghosting.

---

## 4. Voice Generation (`gemini-4-live` + Local Sherpa Safety Voice) & Communicating Voice Changes

### Calm Speaking Speed (`0.7×` Default for `SIMPLE`)
- **`UiProfile.SIMPLE` default speaking speed is `0.7×`** (currently `PailaTheme.DEFAULT_TTS_RATE = 1.0f` for all profiles).
  - Local TTS (`MediaProvider.speak`, `PailaTheme.ttsRate`): resolve default as `0.7f` when `uiProfile == SIMPLE` and no explicit caregiver override is stored (still bounded by `MIN_TTS_RATE = 0.5f` .. `MAX_TTS_RATE = 1.5f`).
  - **`gemini-4-live` system instruction**: explicitly enforce slow, calm cadence:
    > *"Sprich langsam, ruhig und deutlich — etwa 30 % langsamer als normal, mit kurzen Pausen zwischen den Sätzen."*

### Voice Identity Continuity & Fallback Messaging
- **Tone matching:** Select a `gemini-4-live` voice whose timbre/warmth matches the device's configured local Sherpa fallback (`thorsten`, `kerstin`, or `dii` in `PailaTheme.kt` / `SherpaVoiceManager`) so switching between cloud and local voice never feels like a stranger took over.
- **Audio playback seam:** Stream Live 4 PCM audio from Brain WS → Android `AudioTrack` (`MODE_STREAM` in `MediaProvider`), honoring existing `stopSpeaking()` / `speakingChangedListener` hooks so `⏹ Vorlesen stoppen` and barge-in work identically to `TextToSpeech`.
- **One-time warm intro (Live 4 activation):** Persist a boolean flag (`live4_voice_intro_done`); on the first Live 4 spoken reply after upgrade, prepend one warm, natural sentence introducing the clearer voice.
- **Temporary fallback to local Sherpa:** Prepend one calm sentence **at most once per offline/fallback stretch** (reset only after a successful Live 4 turn), e.g. *"Meine Stimme klingt heute kurz etwas anders — ich bin aber wie immer für dich da."*
- **Zero-jargon speech & UI rule:** Never say or display **"WLAN"**, **"Live 4"**, **"API"**, **"Sherpa"**, or **"Fehler"** to the user.
- **Caregiver-only visibility:** Expose actual voice engine state (e.g. `Stimme: Live 4 (Cloud)` vs `Stimme: Lokal (Sherpa fallback)` + last fallback reason) only inside the caregiver-gated Settings / Developer screens.

---

## 5. Honest Offline Handling (Zero Tech Jargon)

Today `PailaHumanFormatter.resolveCompanionState()` maps `!brainReachable` to `CompanionState.OFFLINE` with *"Mein Gehirn schläft gerade"* + `Aufwecken`, and `PailaFaceView` disables `talkButton` whenever `state == OFFLINE` — with no distinction between Brain-down and Internet-down.

### Connectivity Model & Copy
- Track internet reachability separately from local Brain loopback reachability (Brain health probe + Android `ConnectivityManager` `NET_CAPABILITY_VALIDATED` / Brain `/health` internet flag).
- Use plain **"Internet"** / **"Verbindung"** everywhere user-facing — **never "WLAN"** (the device may use SIM/5G, and "WLAN" confuses non-technical seniors).
- **Visual state (`PailaHaloView` + `PailaFaceView`):**
  - Show the distinct dashed `OFFLINE` Halo (`drawOfflineRings` in `PailaHaloView.kt`) with headline **`Gerade kein Internet`** (when Brain is alive locally without internet; reserve *"Mein Gehirn schläft gerade"* + `Aufwecken` only when the local Brain process itself is unreachable).
  - Keep all local essentials working seamlessly: **clock, date, cached today's schedule/orders, local alarms, and hardware volume**.
- **Tapping `🎤 Sprich mit mir` while offline:**
  - Keep `talkButton` tappable in `SIMPLE` mode when offline (do not silently disable it).
  - Immediately speak one calm sentence at **`0.7×`** via local Sherpa (`MediaProvider.speak`):
    > *"Ich habe gerade kein Internet und kann dir im Moment leider nicht helfen. Sobald die Verbindung wieder da ist, bin ich wieder für dich da."*
  - Do not open an empty error order or start an audio upload.
- **No stale voice replay:**
  - In `SIMPLE` mode, **never replay** queued voice requests after an outage (or enforce a strict **`<= 15 min` TTL** if any deferred queue is added later) so a question from hours ago does not unexpectedly play back in the evening.
  - **Silent auto-recovery:** When connectivity returns, quietly transition Halo and headline back to `LIVE` with no popup, alarm, or error banner.

---

## 6. Quota, Privacy & Phased Rollout Plan

### Gemini API Tier & Privacy Trade-Offs
| Endpoint / Model | Free Tier (AI Studio) | Paid Tier 1 | Notes for PAILA |
|---|---|---|---|
| **Live API** (`gemini-4-live`, `gemini-transcribe-live-1`) | **65k TPM**, no 20 RPD cap | Higher RPM/TPM + concurrent sessions | Ideal primary voice transport; free tier avoids the daily request wall. |
| **`gemini-3.5-flash-lite`** (REST) | **~15 RPM**, generous RPD | High RPM/RPD, lowest token cost | Best REST STT fallback (`HttpAgentRunner` default). |
| **`gemini-3.8-flash`** (REST) | **~5 RPM / ~20 RPD** | High RPM/RPD | **Avoid on Free tier** (20 RPD wall breaks daily use); optional upgrade on paid Tier 1. |

**Privacy trade-off (AI Studio Free vs Paid Tier 1):**
- On Google AI Studio's **Free tier**, submitted prompts and audio may be used by Google to improve/train models and reviewed by humans.
- On **Paid Tier 1** (billing enabled), Google does **not** use API prompts/audio to train models.
- **Recommendation:** Use **Paid Tier 1** for any family/senior deployment so private household audio and transcripts stay out of training datasets; keep Free tier only for developer testing with non-sensitive audio.

### Concrete 3-Phase Implementation Checklist

#### Phase 1 — Calm Defaults, Silence Guard, Honest Offline UX & Fast REST STT
- [ ] **`PailaTheme.kt` / `MediaProvider.kt`**: Default `ttsRate` to `0.7f` when `uiProfile == SIMPLE` (unless explicitly overridden by caregiver); add unit tests.
- [ ] **`MediaProvider.kt` / `MainActivity.kt`**: Add on-device silence & duration pre-check (`>= 0.4 s` + RMS energy threshold) inside `stopInteractiveRecording()` / `toggleInAppVoiceRecording()`, rejecting silence locally with a calm whisper.
- [ ] **`PailaHumanFormatter.kt` / `PailaFaceView.kt` / `PailaHaloView.kt` / `MainActivity.kt`**: Separate internet-offline from Brain-down; render `OFFLINE` Halo + **`Gerade kein Internet`**; keep clock/date/cached schedule/local alarms/volume active; speak the calm `0.7×` Sherpa sentence on `Sprich mit mir` tap; zero `"WLAN"`/`"Fehler"` strings; silent auto-recovery; block stale voice replay in `SIMPLE` mode.
- [ ] **`brain/src/http-agent-runner.mjs` & `brain/src/companion-api.mjs`**: Add `POST /voice/transcribe` backed by `gemini-3.5-flash-lite` (using `llm.json` key on Brain), falling back to existing `agy` WAV-attachment path (`brain/src/index.mjs`) and local `PAILA_STT_ENDPOINT` / `STT_SYSTEM`.

#### Phase 2 — Brain WebSocket Proxy & Live Captions
- [ ] **`brain/src/companion-api.mjs` (+ new `brain/src/live-voice-proxy.mjs`)**: Add authenticated loopback WebSocket upgrade (`ws://127.0.0.1:8780/voice/live`) proxying PCM16 chunks to `gemini-4-live` / `gemini-transcribe-live-1` (`bidiGenerateContent`) using the Brain-local `llm.json` key, with automatic downgrade to Phase 1 REST STT on connect error or `429`.
- [ ] **`MediaProvider.kt` / `MainActivity.kt` / `PailaFaceView.kt`**: Stream PCM16 frames from `startInteractiveRecording()` over the local WS while keeping a local PCM buffer for seamless REST fallback.
- [ ] **Workflow variants & E-Ink throttle**:
  - `SIMPLE`: live caption in Hero card → tap Send → `Screen.ORDER_DETAIL` auto-run.
  - `STANDARD`: live dictate into `replyInput` → review/edit → Send.
  - Optional docked hands-free: ~2.5 s silence VAD → 2 s `Sende… [Abbrechen]` countdown.
  - `palette.isEInk`: throttle caption redraws to `>= 1.5 s` or sentence boundaries.

#### Phase 3 — `gemini-4-live` Voice Generation & Calm Fallback Messaging
- [ ] **`brain/src/live-voice-proxy.mjs` / `brain/src/index.mjs`**: Enable `gemini-4-live` audio output with the `0.7×` slow/calm German system instruction for `SIMPLE` mode and voice matched to configured local Sherpa voice (`thorsten`/`kerstin`/`dii`).
- [ ] **`MediaProvider.kt`**: Add streaming `AudioTrack` (`MODE_STREAM`) playback for Live 4 audio chunks wired to `stopSpeaking()` and `speakingChangedListener`, with seamless fallback to local Sherpa `TextToSpeech` if stream drops.
- [ ] **Voice transition UX & Caregiver status**: Implement one-time warm Live 4 intro flag, once-per-outage calm fallback preface (no jargon), and caregiver-only voice-backend status line in Settings.
