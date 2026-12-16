---
name: paila-multimodal-watcher
description: Combine camera, microphone noise level, sensors, and notifications via phone_observe into multimodal checks and alerts.
---
# PAILA Multimodal Watcher
- Call `phone_observe` with the needed modalities (`camera: "back"|"front"|"both"`, `audioLevel: true`, `sensors: true`, `notifications: true`).
- Inspect any saved image via `read_file` on `savedPath`.
- If an alert condition is met, notify the owner via `paila_telegram_send` (with `photoPath` when relevant) or speak aloud via `phone_audio_speak`.
