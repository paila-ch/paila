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
1. **Dual-Token Separation:** The Brain holds `bridgeToken` (can call `/mcp` and read `/approvals`), never `ownerToken`. Tier-2 approvals happen exclusively via the dedicated phone's local UI or the owner's own authenticated channel.
2. **Untrusted-Input Taint Propagation:** All external SMS, notifications, NFC tags, and inbound calls are unconditionally marked `source: "untrusted"`. Any action derived from untrusted input is quarantined or escalated to Tier-2 owner approval by `PolicyGate`. LLM tool calls planned for a trusted owner request are also tagged `untrusted` when the recalled memory context contains untrusted entries.
3. **24/7 Battery & Thermal Protection:** `ModeController` switches between `docked` (15 s), `pocket` (60 s), and `low_power` (180 s) and raises a `charge_cap_warning` when charging at >= 80%.
