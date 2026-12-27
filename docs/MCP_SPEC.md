# PAILA Hardware Bridge — MCP Specification (Phase 1)

## Transport & Security Model
- **Bind Address:** `127.0.0.1:8765` (strictly loopback; Variant 1 remote brains connect over WireGuard/Tailscale/SSH port-forward, Variant 2 on-phone brains connect directly over localhost).
- **Protocol:** JSON-RPC 2.0 MCP over HTTP `POST /mcp` (`initialize`, `ping`, `tools/list`, `tools/call`).
- **Dual-Token Separation:**
  - `bridgeToken` (`Authorization: Bearer <bridgeToken>`) authorizes agent tool calls on `/mcp` and read-only `GET /approvals`.
  - `ownerToken` (`Authorization: Bearer <ownerToken>`) authorizes `POST /approvals/decide`. The agent brain never holds `ownerToken` and cannot self-approve Tier-2 requests.
- **Foreground service:** `PailaBridgeService` runs as a `specialUse` foreground service (a `dataSync` FGS is capped at 6 h/day from targetSdk 35).
- **Body & Socket Hardening:** 256 KB max request payload, 10 s socket timeout, constant-time bearer comparison.

## Deterministic 3-Tier Policy Firewall (`PolicyGate`)
Enforced in native Kotlin code, never in prompts:

| Tier | Behavior | Examples |
|---|---|---|
| **Tier 0 (Autonomous)** | Always allowed (read-only sensors & status, even when `PolicyGate.paused` is active) | `phone.device_status`, `phone.notifications_list`, `phone.sms_list`, `phone.call_status`, `phone.location_get`, `phone.ble_scan`, `phone.nfc_last`, `phone.ui_dump`, `phone.media_status`, `phone.approvals_list`, `phone.device_owner_status` |
| **Tier 1 (Bounded)** | Allowed for `source="trusted"` within allowlists & non-sensitive packages; escalates to Tier 2 if `source="untrusted"` or out of bounds; denied when `PolicyGate.paused` is active | `phone.notify_reply`, `phone.sms_send` (allowlisted contacts), `phone.ui_act` (non-sensitive packages), `phone.camera_snap`, `phone.audio_speak`, `phone.audio_stop` |
| **Tier 2 (Owner Approval)** | Always requires single-use, TTL-bound owner approval (`approvalId` + `approvalToken`) cryptographically bound to exact `toolName` + canonical JSON `argsHash`; denied when `PolicyGate.paused` is active | `phone.call_place`, `phone.kiosk_mode`, `phone.sms_send` (non-allowlisted), `phone.ui_act` (settings/banking/wallet/bridge), any Tier 1/2 call triggered by `source="untrusted"` |

**Trust source:** `_meta.source` must be exactly `"trusted"` for a Tier 1 call to run without approval; a missing or blank source counts as `"untrusted"`. `phone.batch` passes its caller's source on to every sub-call (never its approval token).

**Session taint (`bridge-client/src/mcp-stdio.mjs`):** calls start as `trusted` (set `PAILA_MCP_SOURCE=untrusted` to start untrusted). After a tool that returns outside content (screen, notifications, SMS, camera, audio, NFC, clipboard, content providers, media list, `phone.observe`, or a `phone.batch` containing one of them) every later call in that process is sent as `untrusted`. `paila_telegram_send` with a `recipient` other than the owner is refused in such a session; messages to the owner chat still work.

## Registered Tools
1. `phone.device_status` (T0) — Battery %, voltage (`batteryVoltageMv`), current (`batteryCurrentUa`), charging state/source, temp, charge-cap alert (`>=80%`), thermal, network, ambient light, proximity, `modeHint` (`pocket` | `docked`).
2. `phone.notifications_list` (T0) — Active notifications with `canReply` indicator.
3. `phone.notify_reply` (T1) — Headless `RemoteInput` direct reply (WhatsApp, Threema, Signal, Telegram, SMS). Authoritative package name resolved from the tracked notification key.
4. `phone.sms_list` (T0) — Recent SMS on PAILA's own SIM.
5. `phone.sms_send` (T1/T2) — Send SMS via PAILA's own SIM.
6. `phone.call_status` (T0) — Telecom in-call status.
7. `phone.call_place` (T2) — Place call (`sip` handoff default on stock Android; `cellular` optional).
8. `phone.location_get` (T0) — Last known GPS/network coordinates.
9. `phone.ble_scan` (T0) — Bluetooth adapter state and paired devices.
10. `phone.nfc_last` (T0) — Most recently tapped NFC tag UID & technologies.
11. `phone.ui_dump` (T0) — Bounded semantic UI tree via `AccessibilityService`.
12. `phone.ui_act` (T1/T2) — UI actions (`click_text`, `tap` with `x`/`y` + optional `durationMs`, `set_text`, `scroll_forward/backward`, `global_back/home/recents`).
13. `phone.media_status` (T0) — Camera lenses, audio mode/volume, TTS readiness, `ttsVoice` and `ttsRate`.
14. `phone.camera_snap` (T1) — Camera permission & lens verification only (returns `cameraId`; no image capture yet).
15. `phone.audio_speak` (T1) — On-device TTS utterance; Markdown, URLs and emojis are stripped, long text is spoken in chunks, and consecutive calls queue up; `rate` defaults to the Settings speaking speed (`tts_rate`).
16. `phone.approvals_list` (T0) — List pending/recent Tier-2 approval requests.
17. `phone.device_owner_status` (T0) — Inspect Android Enterprise Device Owner provisioning, lock-task readiness, runtime permission grants, and physical `PolicyGate.paused` state.
18. `phone.kiosk_mode` (T2) — Enable/disable Live-Face Lock-Task mode on a Device-Owner provisioned phone (requires explicit owner approval).
19. `phone.device_owner_clear` (T2) — Release Android Device Owner and clear managed policies without a factory reset (requires explicit owner approval).
20. `phone.audio_stop` (T1) — Stop active and queued on-device TTS playback; returns `stopped`.
21. `phone.audio_synthesize` (T1) — Records up to 2000 characters as speech and returns base64 AAC (`audioBase64`, `sampleRate`) without playing it; answers `busy` while PAILA speaks.
