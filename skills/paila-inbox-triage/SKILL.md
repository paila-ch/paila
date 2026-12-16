---
name: paila-inbox-triage
description: Triage PAILA's own Gmail inbox and Google Calendar, summarize priorities, and draft or send replies.
---
# PAILA Inbox & Calendar Triage
1. Query recent messages via `paila_google_api` (`https://gmail.googleapis.com/gmail/v1/users/me/messages?maxResults=10`) and upcoming events (`https://www.googleapis.com/calendar/v3/calendars/primary/events?singleEvents=true&orderBy=startTime`).
2. Summarize unread/urgent items concisely; never send outbound emails without explicit owner instruction.
3. Use `paila_google_gmail_send` when asked to reply or forward.
