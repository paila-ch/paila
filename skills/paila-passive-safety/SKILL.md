---
name: paila-passive-safety
description: Opt-in room noise, sensor, and device-health presence digest for caregivers.
---
# PAILA Passive Room Safety Check
1. Call `phone_observe` with `audioLevel: true, sensors: true` (no camera/audio recording unless explicitly requested).
2. Report battery, charging, ambient light/noise level, and last interaction time concisely via `paila_telegram_send`.
