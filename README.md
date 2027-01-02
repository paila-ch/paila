# PAILA — Pocket AI Live Assistant *(DE: Persönlicher Alltags-Intelligenz-Live-Assistent)*

**Always live. Always loyal. On its own dedicated smartphone — its own small data center in your pocket.**

Quick browser-local QR onboarding: **[`https://paila.io/setup/`](https://paila.io/setup/)**

## Repository Layout
- `android/bridge-core/` — Pure Kotlin/JVM MCP JSON-RPC 2.0 server (`McpServer`), `ToolRegistry`, deterministic 3-tier `PolicyGate`, and JUnit 4 test suite.
- `android/usage-core/` — Daily usage counters and tap/visit rules shared by the PAILA app and the Tolino reader (plain JVM, counts only).
- `android/app/` — Native Android Foreground Service APK (`io.paila.bridge`) exposing telephony/SMS, headless notification direct-reply, Accessibility UI automation, GPS/BLE/NFC/ambient sensors, camera/TTS, and a live Tier-2 owner approval UI.
- `bridge-client/` — Zero-dependency Node.js 22+ MCP client and CLI (`npm run bridge:cli`). Works identically over localhost (Phase 2 on-phone) or over an encrypted tunnel (Phase 1 remote brain).
- `brain/` — Phase 2 standalone on-phone Linux brain (Termux / Pixel AVF Linux):
  - `mode-controller.mjs` — Pocket / Docked / Low-Power state machine + 24/7 battery charge-cap alerts
  - `memory-store.mjs` & `durable-facts.mjs` — Local-first JSONL episodic memory and approval-gated durable owner facts
  - `briefing-scheduler.mjs` — Opt-in local-time daily briefing scheduler with catch-up window and notice deduplication
  - `telegram-channel.mjs` — 6-digit pairing lock, inline commands, FIFO order lane, and voice/photo/PDF media intake
  - `router.mjs` — 3-tier Edge/Fast/Frontier router with strict untrusted-input taint propagation
  - `edge-voice.mjs` — Edge Tier-0 PCM16 VAD, wake-word detection, local STT/TTS adapters
  - `live-voice-proxy.mjs` — Bearer-authenticated loopback WebSocket `/voice/live` (status: `GET /voice/live/status`) to the Gemini Live API; the key stays in `llm.json`. REST fallback: `POST /voice/transcribe` (`{dataBase64, mimeType?, language?, model?}`)
  - `sip-voice.mjs` — SIP/VoIP call coordinator gated by `PolicyGate` Tier-2 approval
  - `approval-relay.mjs` — Deduplicated Tier-2 owner approval relay to the user's personal phone
  - `heartbeat.mjs` & `index.mjs` — Adaptive heartbeat daemon & CLI
- `provisioning/` — Phase 3 zero-root Android Enterprise Device-Owner QR provisioning generator (`npm run provision:qr`), plus `PailaDeviceAdminReceiver`, `DeviceOwnerController`, `PailaBootReceiver`, physical Pause kill-switch (`PolicyGate.paused`), and Live Status Face UI in `android/app/`.
- `docs/MCP_SPEC.md`, `docs/ARCHITECTURE.md`, `docs/PHASE3_DEVICE_OWNER.md`, & `docs/INSTALLATION.md` — Protocol, architecture, QR provisioning, and simplified installation guides.

## Quick Start

```bash
# Run all Node.js tests (Phase 1 + Phase 2 + Phase 3)
npm test

# Run Kotlin bridge-core JVM tests (works on both x86_64 and aarch64)
npm run android:test

# Build debug APK (requires x86_64 host / GitHub Actions CI for Android aapt2)
npm run android:build

# Install & run Brain on dedicated phone (Termux or AVF Linux)
./brain/scripts/install-termux.sh
./brain/scripts/run-brain.sh --status
./brain/scripts/run-brain.sh --once
```

### APK signing
CI signs the APK with one stable key so new builds update an installed (Device-Owner) PAILA in place. Android refuses an update signed with another key, and a Device Owner can't simply be uninstalled. The keystore lives in the GitHub secrets `PAILA_SIGNING_KEYSTORE_B64` (base64 PKCS12, alias `paila`) and `PAILA_SIGNING_PASSWORD`. For a local build, set `PAILA_SIGNING_KEYSTORE=<path>` and `PAILA_SIGNING_PASSWORD=<password>`. Without them, Gradle uses the default debug key.
