---
name: paila-room-eyes
description: On-demand room look via rear/front camera and ambient noise check, sending photos to Telegram or Gmail on request.
---
# PAILA Room Eyes & Ears
1. Call `phone_camera_snap` (`lens: "back" | "front" | "both"`) and `phone_audio_level`.
2. Inspect each `savedPath` with `read_file` and describe what is visible clearly.
3. If requested, send the photo(s) via `paila_telegram_send` (`photoPath`) or `paila_google_gmail_send` (`attachmentPaths`).
