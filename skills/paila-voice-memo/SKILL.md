---
name: paila-voice-memo
description: Record a voice memo via PAILA's microphone, extract action items, and save or forward a concise summary.
---
# PAILA Voice Memo → Action
1. Record audio via `phone_audio_record` (`durationSec`, default 10–20 s).
2. Inspect the recorded audio / transcript, extract clear action items, reminders, or draft messages.
3. Confirm briefly aloud (`phone_audio_speak`) and optionally send the summary to Telegram (`paila_telegram_send`).
