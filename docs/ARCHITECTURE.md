# PAILA Architecture — Pocket AI Live Assistant

PAILA runs on **its own dedicated smartphone** — its own small data center in your pocket, never the user's personal phone. This provides clean identity & blast-radius isolation (own SIM/number, own accounts, own keys) and 24/7 uninterrupted access to every smartphone sensor, radio, and app.

## Two-Part Pocket Architecture (Phase 1 + Phase 2)

```
┌────────────────────────────────────────────────────────────────────┐
│                    PAILA's Dedicated Smartphone                    │
│                                                                    │
│  ┌──────────────────────────────┐   ┌───────────────────────────┐  │
│  │  PAILA Brain (Phase 2)       │   │ PAILA Bridge APK (Phase 1)│  │
│  │  On-Phone Linux (AVF/Termux) │   │ Native Android Service    │  │
│  │                              │   │                           │  │
│  │  • Adaptive Heartbeat        │   │ • Loopback MCP Server     │  │
│  │  • ModeController            │   │   (127.0.0.1:8765)        │  │
│  │    (Pocket / Docked / LowPwr)├──►│ • Deterministic PolicyGate│  │
│  │  • LocalMemoryStore (JSONL)  │MCP│   (Tier 0 / 1 / 2 + Taint)│  │
│  │  • 3-Tier IntelligenceRouter │   │ • NotificationBridge      │  │
│  │  • Edge Tier-0 Voice (VAD/   │   │ • UiAutomationBridge      │  │
│  │    Wake-Word/Local STT+TTS)  │   │ • CommsProvider (SIM/SMS) │  │
│  │  • SipVoiceCoordinator       │   │ • SensorRadioProvider     │  │
│  │  • ApprovalRelay             │   │   (GPS / BLE / NFC / Lux) │  │
│  └──────────────┬───────────────┘   │ • MediaProvider (Cam/TTS) │  │
│                 │                   └─────────────┬─────────────┘  │
└─────────────────┼─────────────────────────────────┼────────────────┘
                  │ (Encrypted 5G/Wi-Fi)            │ (Owner Approvals)
                  ▼                                 ▼
         Cloud LLM / SIP Trunk            Owner's Personal Phone
```

## Shared MCP Contract Across Variants
Because the Brain talks strictly over the standard `phone.*` MCP interface (`docs/MCP_SPEC.md`):
- **Variant 1 (Phase 1):** Remote server brain connects to `paila-bridge` over Tailscale/WireGuard/SSH tunnel.
- **Variant 2 (Phase 2 — Current):** Self-contained Linux brain runs directly on PAILA's phone (Pixel AVF Linux Terminal or Termux) talking to `paila-bridge` over `127.0.0.1:8765`.
- **Variant 3 (Phase 3 — Planned):** Consumer QR-code Android Enterprise Device-Owner provisioning.
- **Variant 4 (Phase 4 — Planned):** Custom AOSP/GrapheneOS privileged ROM unlocking native SIM cellular call-audio injection, invisible virtual displays, and kernel battery charge-caps.

## Security Boundaries
1. **Dual-Token Separation & Per-Order Agent Sessions:** The Brain holds `bridgeToken` (can call `/mcp`, `/approvals/request`, `/approvals/{id}/claim`, `/approvals/{id}/complete`, `/approvals/{id}/cancel`, and read `/approvals`), never `ownerToken`. Tier-2 approvals happen exclusively via the dedicated phone's local UI or the owner's own authenticated channel. `agy` never receives `bridgeToken` or `paila.env`: `AgyRunner` spawns it with an explicit environment allowlist (`buildAgyEnv`) and a per-turn SHA-256-hashed order token (`pas_...` via `AgentSessionStore`) pointing `bridge-client/src/mcp-stdio.mjs` at `POST /agent/mcp` (`AgentGateway`). Order tokens are rejected with 401 on all other Companion API routes, revoked on turn completion or cancellation, and omitted for `upgrade-manager` and `voice-advisor`.
2. **Untrusted-Input Taint Propagation:** All external SMS, notifications, NFC tags, and inbound calls are unconditionally marked `source: "untrusted"`. Orders from email, orders with attachments, orders calling external-data tools (`AgentGateway`, `onProgress` best-effort for `agy` built-in web/shell/file tools), or orders recalling untrusted memory are persistently tainted on `OrderStore` (surviving restarts, edits, and resumed conversations). `AgentGateway` discards any model-supplied `_meta` and enforces the taint/pause policy matrix (escalating tainted Gmail sends, Google API writes, and Telegram helper messages to Bridge approvals with 64 KB stored-args cap and frozen attachment snapshots under `<stateDir>/approval-files/<id>/`, blocking DevOps updates and skill toggles while tainted or paused, and failing closed on unreadable pause state or `phone.clipboard` reads containing Bridge/owner credentials).
3. **Residual Risk:** `agy` has a shell under the same Android UID as the Brain. It can still read `~/.paila/paila.env` from disk. Env scrubbing and the tool guard (`block` by default) reduce accidental exposure; they are not a boundary. A real boundary needs a separate UID or sandbox, or secrets held in the APK. That is outside P0.
4. **24/7 Battery & Thermal Protection:** `ModeController` switches between `docked` (15 s), `pocket` (60 s), and `low_power` (180 s) and raises a `charge_cap_warning` when charging at >= 90% (`PAILA_CHARGE_CAP_ALERT_PCT`). BMS drift guards use `batteryVoltageMv`/`batteryTempC` from `phone.device_status`: unplugged below `PAILA_BATTERY_LOW_MV` (3700) counts as `battery_low` even when the fuel gauge reports a higher %; `battery_overvoltage` fires above `PAILA_BATTERY_OVER_MAX_MV` (4550), above `PAILA_BATTERY_HIGH_MV` (4480) when unplugged, or when charging above it longer than `PAILA_BATTERY_HIGH_CHARGING_GRACE_MS` (60 min); `batteryTempC >= PAILA_BATTERY_TEMP_LOW_POWER_C` (38) forces `low_power` and `>= PAILA_BATTERY_TEMP_ALERT_C` (41) raises `thermal_throttle`. `PailaDevOpsService` mirrors these as report warnings and, when `PAILA_BMS_REBOOT_DAYS` > 0 and `PAILA_ADB_ENABLED=1` (both off by default), reboots the phone over loopback ADB `127.0.0.1:5555` for a fuel-gauge OCV recalibration once uptime reaches that many days, only during hour `PAILA_BMS_REBOOT_HOUR` (default 3) in `PAILA_BMS_REBOOT_TZ` (default `Europe/Zurich`), only while no order is running, at most once per 24 h (`bms-reboot-state.json`), and after notifying the paired Telegram owner.
5. **Tolino Reader Isolation (Optional):** When `TOLINO_LAN_PORT` and `TOLINO_READER_TOKEN` are configured, a separate LAN-only `TolinoEditionServer` serves **Der Bund** and **20 Minuten** editions on `0.0.0.0:<TOLINO_LAN_PORT>` using a dedicated Bearer token distinct from `PAILA_BRIDGE_TOKEN`. It exposes only these routes (`GET /editions`, `GET /edition/<morgen|mittag|abend|latest>`, `GET /handoff/pending`, `GET /audio/<key>`, and the legacy `POST /handoff/read-aloud`), accepts only loopback or RFC1918 clients, and has no reference to orders, mail, Telegram, skills, or any LLM runner. The reader plays saved recordings itself; recording (`tolino-audio.mjs`) pulls article text solely from Brain-side edition files (`tolino-edition.<slot>.json` / `tolino-edition.prev.json`). Rotated Der Bund session tokens persist separately in `<stateDir>/derbund-session.json` (mode `0600`). See `docs/TOLINO_READER_SPEC.md`.
6. **Tiered Housekeeping (`brain/src/housekeeping.mjs`):** Every `PailaDevOpsService` check rotates `logs/*.log`, prunes `captures/`, `uploads/` and stale state `*.tmp.*` files, and warns on low disk. Daily (or on every check below 2 GB free) it prunes Termux `$TMPDIR` (>48 h), `state/papers` (>14 d), agy logs/crashes (>14 d) and agy sessions (>30 d, judged by the newest file in the tree), caps `memory.jsonl` at 5 MB, and—when `PAILA_ADB_ENABLED=1`—over loopback ADB removes allowlisted scratch files and restores Doze exemptions for the core packages. Below 2 GB free, at most every 6 h, it also clears old APT archives and a large npm cache, runs `git gc --auto`, and (when ADB is enabled) runs `pm trim-caches 4G`. `~/.gemini` and `~/.npm` are only touched by the default `~/.paila` install or inside the Termux home. `housekeeping-state.json` stores the last run times.
7. **Security check (`brain/src/security-check.mjs`, `brain/src/upgrade-manager.mjs`):** Every `PailaDevOpsService` check looks at the device itself: key files in `~/.paila` and the state directory readable by others (repaired to `0600`), TCP ports that PAILA's own user opens beyond loopback (allowed: the LAN setup port 8781, the Tolino port and `PAILA_SECURITY_ALLOWED_PORTS`, comma-separated), an active agy tool guard, and program code that was changed locally or has commits unknown to the remote. Android may refuse access to `/proc/net/tcp`; the port check then appears under `report.security.skipped`. Each new issue is sent to the owner once; the known ones are in `security-state.json`. Before an update is installed, `agy` also reviews its code changes (without `android/`, `docs/` and `tests/`, at most 40,000 characters; longer ones are marked as only partly reviewed). A security concern rejects the update, a missing result defers it. The staging tests run before this review.
8. **Update messages on Telegram (`brain/src/upgrade-messages.mjs`):** By default the owner gets one short message in the device language (German or English): what is new and the result of the security check, or why an update was not installed. `PAILA_TELEGRAM_UPGRADE_DETAILS=true` in `paila.env` adds commits, risk, verdict and test output.
