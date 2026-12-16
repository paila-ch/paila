---
name: paila-intercom
description: Play a gentle chime and speak an announcement aloud through PAILA's loudspeaker.
---
# PAILA Room Intercom Speaker
1. Ensure audible volume via `phone_audio_control` if needed.
2. Play `phone_audio_play` (`tone: "chime"`), then speak the announcement clearly via `phone_audio_speak` with the matching `locale` (`de-CH`, `en-US`, etc.).
