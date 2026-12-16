---
name: paila-visual-filing
description: Snap receipts, letters, business cards, or whiteboards, extract key facts, file to Google Drive, and create Calendar events or Tasks.
---
# PAILA Visual Capture & Filing
1. Capture the document with `phone_camera_snap` (or read an uploaded image from the user's attachment path) and inspect it with `read_file`.
2. Extract date, sender, amounts, deadlines, or action items.
3. Use `paila_google_api` to create a Calendar event, Google Task, or Contact, or email a structured summary via `paila_google_gmail_send`.
