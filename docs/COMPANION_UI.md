# PAILA Companion UI — Three Zones, 4-Step Wizard & E-Ink/OLED Polish

`MainActivity` is a calm, zero-dependency companion (plain `android.view` + `Canvas`, no AndroidX/Compose) organized into three clear zones.

## Three Zones
1. **Everyday Face (home) + Paged Today + Order Detail**
   - Top bar: `PAILA` wordmark, `mode · battery` chip, quiet `⚙` icon.
   - Center hero: `PailaHaloView` + human headline in five states — `LIVE`, `WORKING` (shows running order title, orbiting dot on Night / 3-segment arc on Paper), `WAITING_APPROVAL` (full-screen approval takeover with 64 dp Yes/No buttons), `PAUSED`, and `OFFLINE` (dashed ring; *"Wake up"* button when the Brain is unreachable, *"No internet right now"* when only the internet is down — Talk then stays tappable and speaks a short offline notice).
   - E-Ink-safe inline **whisper status line** replaces toasts on the Face (fades after 4 s on OLED Night; stays quietly until the next event on Paper E-Ink).
   - Voice-first bottom bar (**🎤 Talk to me** primary button + collapsible **⌨ Type** box) and a merged **Today** list (up to 4 rows) with a paged **All** screen (`Screen.ALL_TODAY`, no E-Ink scrolling).
   - **Support** pill next to *Say Hi* / pause opens `Screen.SUPPORT`: an automatic device check runs on open (`POST <hub>/api/paila/support` with `history` + `localSnapshot`), replies render as a Markdown chat thread with **Send to Support** for follow-ups, and a quiet **Allow temporary remote access** button opens the support tunnel only on an explicit tap (the automatic check never does). An active Support thread is pinned as the first Today row.
   - **Order Detail** (`Screen.ORDER_DETAIL`): chat thread with a pinned composer. While an order runs the app polls every 1 s (otherwise 4 s) and shows live tool steps plus the partial reply, which the Brain streams from `agy --output-format stream-json` as a trailing message with `draft: true`. In-app voice messages are replaced by their transcript (the reply's leading `[TRANSCRIPT]` line). **🔊 Speak** reads a reply aloud and turns into **⏹ Stop**. Orders interrupted by a Brain restart show status `Interrupted` (`Unterbrochen` in amber) and their **↻ Retry** chip calls `POST /orders/:id/retry` (older APKs calling `/orders/:id/reply` with the exact last user message are also routed to retry).
   - **🎤 Talk about this** below the last answer opens a Live conversation that already knows the chat: the app sends the `orderId` with `POST /voice/live/token`, and the Brain adds the last 4000 characters to the Live instructions as untrusted data. Without Live, the recording becomes a voice reply in the same chat. Only shown when speech input is set to *In-App*.
   - **Simple mode** (*Settings → Mode*, `ui_profile=simple`): a calm senior/docked Face with clock, date, halo, one oversized Talk button, a Type button and up to 3 caregiver-pinned action pills. Approvals still take over the screen. Settings open only by pressing and holding `⚙` (or the wordmark).
2. **4-Step Onboarding Wizard (in PAILA's voice)** — shown until `onboarding_completed` is `true` in `paila_bridge_prefs`.
   - Step 1 *Hello*: pre-filled language & theme, one *"Looks good →"* tap.
   - Step 2 *My senses*: auto-grants runtime permissions on Device Owner; otherwise walks through each permission.
   - Step 3 *My brain*: live-polled readiness check; one *"Install brain"* button copies the bootstrap command and opens Termux, with an optional *"I have a Gemini key"* fold-out.
   - Step 4 *Connect with your phone*: renders a crisp black-on-white QR code (`QrView` + pure-Kotlin `SimpleQrEncoder`) of `https://t.me/<bot>?start=<code>` plus the 6-digit code in 36 sp monospace, polls live, speaks *"We're connected!"* on pairing, and auto-detects `@BotFather` tokens on clipboard when returning from Telegram.
     - *LAN quick setup* (before a bot exists): the app calls `POST /setup/lan-session` on the Companion API, which starts `brain/src/lan-setup-server.mjs` on `0.0.0.0:8781` for 10 minutes behind a 192-bit `?t=` token. The QR then encodes `http://<lan-ip>:8781/setup?t=<token>`, so the bot token is pasted on the personal phone instead of typed on PAILA. `/setup/status` reports the live session as `lanSetup {active,url,expiresAt}`; once Telegram is paired the LAN form refuses to replace the bot (409). Falls back to the plain `@BotFather` QR when no LAN IPv4 is found (the app retries at most every 30 s).
3. **Everyday Settings + Hidden Developer Drawer**
   - **Settings**: Look, language, *"Connected to your phone ✓ / Re-pair"*, *"Was PAILA sich merkt" / "What PAILA remembers"* (`Screen.MEMORY`), green checklist of PAILA's access (a `✓ Google: <email>` line once connected, plus *Connect PAILA's Google account* / *Switch Google account*, also offered in wizard Step 3, which starts the Brain's loopback OAuth flow via `POST /setup/google/start` and falls back to `https://accounts.google.com/signup` in the browser; see `docs/INSTALLATION.md` §3), *"Get help"* (support tunnel), and version footer.
   - **Memory (`Screen.MEMORY`, `ui/MemoryScreenView.kt`):** Lists pending facts first with Yes/No approval buttons, followed by approved facts with two-tap Delete (5 s confirmation reset), distinguishing loading, empty, and unreachable states via `GET /memory/facts`, `POST /memory/facts/:id/decide`, and `DELETE /memory/facts/:id` (plus `POST /memory/facts` for `agy` proposals).
   - **Voice & speech input** (Settings card): pick *System* (only shown when a non-Sherpa TTS engine exists) or one of three slots curated by the local Brain (`VoiceAdvisor` via `GET /voices/suggest` & `POST /voices/next`) for the active language and device CPU/RAM profile: **Low power**, **Female**, and **Male**. Each slot has a **↻** *Next* button to swap just that slot, and **↻ Alternative set** rotates all three at once (backed by the cached Hugging Face `tts-engine-new/2.0.3` catalog + strict URL/ZIP validation, deterministic offline fallback when the Brain or LLM is busy/unreachable, and LRU pruning of `files/voice-apks/` to 3 APKs). Set the speaking speed (0.7×–1.3×) and test it. Choosing a voice downloads the matching `com.k2fsa.sherpa.onnx.tts.engine` APK over HTTPS from Hugging Face into app-private storage, verifies the ZIP contains the expected `assets/<modelDirPrefix>/` model, and installs it through `PackageInstaller` (silent as Device Owner, otherwise via the system confirmation dialog); the active model is detected from the installed APK (`SherpaVoiceManager`). Speech input: *System* (default; hides the microphone buttons on the Face and Order Detail when no Android speech recognizer is installed) or *In-App* (tap 🎤 to record up to 60 s, tap again to upload the WAV to the Brain as a voice order/reply; clips under 0.4 s or without audible speech are dropped on the phone).
   - **Developer Drawer** (`Screen.DEVELOPER`, unlocked by tapping the version footer 7 times, persisted in `dev_unlocked`): MCP endpoint, Bridge/Owner tokens, bootstrap command, Termux launcher, Gemini API key, Support Hub URL + token, `agy` status, Device-Owner Lock-Task, policy apply, and two-tap Device-Owner release.

## Themes
- **Night (OLED/LCD):** True-black `#000000` canvas, breathing/orbit halo (`ValueAnimator`) only while `WORKING` or `WAITING_APPROVAL` (stopped when idle `LIVE`, detached, hidden, paused or offline); idle `LIVE` stays static and uses a 1-minute ±2.5 dp pixel-shift ticker against burn-in to cut idle CPU/GPU draw.
- **Paper (E-Ink/daylight):** Pure `#FFFFFF` canvas, `#000000` ink, crisp 2 dp borders, zero animation/translucency, shape + glyph (`✓ ⏳ !`) state encoding, and signature-gated redraws.
- **Warm Day:** cream `#FAF7F2` canvas, charcoal ink and larger text and buttons.
- **Amber Night:** true-black, low-blue evening palette with amber accents.
- **Auto:** `paper` on E-Ink devices. Other devices use `amber_night` from 21:00 to 06:59 or below 8 lux, else `warm_day`. This is evaluated when a screen is built and on resume (never while a typed draft is visible), not continuously.

## Remote UI profile
The Brain stores `{profile, theme, pinnedActions, updatedAt}` in `<stateDir>/ui-profile.json` (0600).
- **API:** `GET /ui-profile` and `POST /ui-profile` on the Companion API (Bearer token) with any of `profile` (`standard`, `simple`), `theme` (see below) and `pinnedActions` (`[{label, prompt}]`, max 3, label ≤ 28 and prompt ≤ 240 characters). Pinned actions can only be set here.
- **Remote UI & Telegram commands:**
  - `GET /ui-profile` and `POST /ui-profile` (`profile`, `theme`, `pinnedActions`), `GET /devops/status` (includes `briefing` schedule/counts).
  - **Telegram (owner chat only):** `/status`, `/cancel`, `/cancel all`, `/help`, `/remember <fact>`, `/memory` (inline Yes/No/Delete, up to 20), `/mode standard | simple`, and `/theme auto | paper | night | warm_day | amber_night`.
  - **Telegram media (owner chat only):** voice notes (`OggS`, ≤ 10 MB) and supported audio files (≤ 10 MB) transcribe via Gemini STT or fall back to `agy`; photos and JPEG/PNG image documents (≤ 10 MB) require `agy`, and `media_group_id` albums collect up to 5 photos over 1.5 s. Forwarded voice/photo messages are rejected without download; helper media replies *"Please send text."* without downloading. Queue limit is 10 waiting orders.
- **Sync:** the app polls on the Face and in Settings and applies newer `updatedAt` values. Choices made in the app are posted back (and re-sent on the next poll if the Brain was unreachable), and the merged response is applied. While the Brain has no stored profile, the app seeds it with the phone's own choices.

## Fast quick buttons
`brain/src/prepared-answers.mjs` answers a tap on a pinned action without `agy` when its prompt is one of these questions. Only the exact prompt of a pinned action counts; everything else, and every failed lookup (limit 6 s), takes the normal way.
- **Next appointments** (`Was sind meine nächsten Termine?`) and **unread mails** (`Gibt es neue E-Mails?`; senders and subjects of the newest 3): read from Google at the tap and formatted without an LLM. An empty calendar goes to `agy`, because a failed calendar looks the same.
- **News overview** (a newspaper prompt asking for the main topics): written ahead while the app polls `/orders`, between 06:00 and 22:00, and used for 30 minutes (headlines are then at most an hour old). A new paper or another UI profile discards it; after a failure the next try is 10 minutes later.
- **Isolation:** these replies are marked `untrusted` like newspaper answers, so `agy` never sees their text. For a follow-up it is only told that a list was given, and looks it up again.

## Usage counts
Counters per day show which parts of the UI do not work well. **Counts only:** never what was said, typed or shown, and no times of day. They stay in `<stateDir>/app-usage.json` (0600, 35 days).
- **App** (`AppUsage.kt`, uploaded every 10 minutes with `POST /usage`; unknown names are rejected, see `brain/src/app-usage.mjs`):

  | Counter | Meaning |
  | --- | --- |
  | `visit`, `visit.empty` | Touches with less than a minute between them; empty = no question, opened chat or decision |
  | `tap`, `quirk.dead`, `dead.<screen>`, `quirk.disabled`, `quirk.repeat` | Taps, taps on nothing or on a disabled button, three quick taps on one spot |
  | `talk.start`, `talk.heard`, `talk.fallback`, `talk.about` | Voice attempts, attempts in which words were recognized, Live unavailable, taps on *Talk about this* |
  | `blocked.busy`, `blocked.offline`, `blocked.brain` | Question refused: PAILA still working, no internet, Brain unreachable |
  | `pin.<n>`, `replay`, `hello`, `decide.*`, `order.stopped`, `screen.<name>`, `crash.app` | Use of the single functions |

- **Brain:** `GET /usage` returns these and, computed from the stored orders, questions per source, errors, follow-ups, questions within 2 minutes of the last answer (`order.again`), and waiting time (`answer`, `answer.seconds`, `answer.slow` above 30 s). Saved Live conversations are counted apart (`order.live`).

## Newspaper reader
PDF newspapers and the free 20 Minuten / Der Bund feeds are stored in `<stateDir>/papers/`; `<stateDir>/reading-context.md` holds the digest given to Live voice as untrusted data.
- **Requirement:** PDF text extraction needs `pdftotext` (Termux: `pkg install poppler`, Debian/Ubuntu: `apt-get install poppler-utils`). The bootstrap script does not install it.
- **Telegram (owner chat only):** send a PDF (max 20 MB); a caption is used as its title.
- **API (Bearer token):** `GET /papers`, `POST /papers/ingest` (`{path, filename?, title?}`, max 50 MB), `POST /papers/refresh-news` (`{sources?, limit?}`), `POST /papers/ask` (`{prompt, language?}`), `GET /papers/<id>/section/<n>`, `POST /papers/reading-state` (`{paperId, articleIndex, chunkIndex}`), `DELETE /papers/<id>`.
- **Follow-ups:** after a newspaper answer, a topic (`Feminismus`), `ja, gerne`, `einfacher` or an ordinal in the same chat stays with the isolated reader; a topic opens the matching article. Unrelated questions and actions (mail, calendar, …) go to `agy`, which never sees the newspaper text.
- **Isolation:** newspaper questions (orders and `/papers/ask`) are answered only by the tool-less HTTP LLM, never by `agy`; without a configured LLM the plain excerpt is returned. The replies are marked `untrusted` and left out of later `agy` prompts. Feeds older than 30 minutes are reloaded when asked about.
- **Pill:** while a PDF is loaded, one pinned action reads e.g. `📰 NZZ bereit`. If all 3 slots are taken it temporarily replaces the last one, which is restored when the last PDF is deleted (unless the pinned actions were changed meanwhile).
- **Tolino companion:** when Tolino is enabled, loopback `GET /tolino/status`, `POST /tolino/refresh`, and `POST /tolino/handoff` (`{prompt}` or `{articleId, paragraph?}`) manage editions and single-slot handoffs (IDs only, never headlines or text). "Zeig Artikel N auf dem Tolino" voice/app/Telegram requests are intercepted before privileged `agy` and return `untrusted`.

## Preferences (`paila_bridge_prefs`)
| Key | Values | Default |
| --- | --- | --- |
| `ui_theme` | `auto`, `paper`, `night`, `warm_day`, `amber_night` | `auto` → `paper` on Onyx/Boox/Kobo/reMarkable/PocketBook, else `warm_day` / `amber_night` by hour and ambient light |
| `ui_profile` | `standard`, `simple` | `standard` |
| `ui_pinned_actions` | JSON array of `{label, prompt}` (max 3) | empty |
| `ui_pinned_note` | text pinned via **📌 Pin** in Order Detail (≤ 500 chars), shown as the Simple Face «Wichtig» card; tapping the card opens its chat | empty |
| `ui_pinned_note_order_id` | order ID the pinned note came from (legacy notes without it are matched by text on first tap and back-filled) | unset |
| `ui_profile_synced_at` | epoch ms of the last applied Brain profile | `0` |
| `ui_lang` | `auto`, `de`, `en` | `auto` → `de` if `Locale.getDefault().language` is German, else `en` |
| `onboarding_completed` | boolean | `false` |
| `dev_unlocked` | boolean | `false` (7 taps on the Settings version line; "Hide Developer drawer" resets it) |
| `tts_voice` | `system`, `dii`, `kerstin`, `thorsten`, or validated catalog model ID | unset → `system`, unless Sherpa-ONNX is the only/default engine |
| `tts_voice_label` | display label string (≤ 80 chars) | empty (used for dynamic catalog voices) |
| *(speech language)* | not a preference: read-aloud detects German or English from the text and falls back to the UI language, so German newspapers use a German voice under an English UI | automatic |
| `tts_rate` | float `0.5`–`1.5` | `0.7` in Simple mode, else `1.0` (used by `phone.audio_speak` when no `rate` is passed) |
| `stt_mode` | `system`, `in_app` | `system` |
| `support_hub_url` | http(s) URL | `https://hub.paila.io` |
| `support_token` | string (Developer drawer) | empty |

## Code map
- `bridge-core/.../ui/PailaHumanFormatter.kt` (pure JVM, unit-tested): approval prompts, activity labels, headlines (incl. `WORKING` / `OFFLINE`), mode/battery chip, E-Ink theme detection and `extractBotFatherToken`. Untrusted values (e.g. order titles in the `WORKING` headline) are flattened to one line, stripped of control/bidi-override characters and length-capped before display.
- `bridge-core/.../ui/SimpleQrEncoder.kt` (pure JVM, unit-tested): byte-mode QR, ECC level M, versions 1–6 (≤ 106 UTF-8 bytes); `encode` returns `null` when the payload is empty or too long, and `QrView` then hides itself (the *Copy link* button stays available).
- `bridge-core/.../ui/FactListFormatter.kt` (pure JVM, unit-tested): sorts pending facts first and computes E-Ink redraw signatures.
- `bridge-core/.../ui/ActivityLog.kt`: thread-safe ring buffer (10 entries, newest first; repeats of the same tool and outcome are coalesced).
- `usage-core/.../usage/` (pure JVM, unit-tested): `UsageLog` (counts per day), `TapUsage`, `VisitUsage`; `AppUsage.kt` in the app applies them.
- `app/.../ui/PailaFaceView.kt`, `ApprovalCards.kt`, `MemoryScreenView.kt`: build the Standard/Simple Face, approval/proposal cards, and Memory screen from snapshots and callbacks supplied by `MainActivity`.
- `app/.../ui/PailaTheme.kt`, `PailaHaloView.kt`, `PailaWidgets.kt`, `QrView.kt`: palettes and prefs, the halo emblem (ring = live, arc + orbit = working, dot = waiting for OK, bars = paused, dashed rings + dash = offline), shared cards/pills/chips, and the Canvas QR view (4-module quiet zone).
- The clipboard is only read on wizard step 4, on resume and on window focus (Android 10+ hides the clipboard from unfocused apps); a token that was applied or ignored is not offered again.

`Sag Hallo` respects the physical pause switch: while paused, PAILA stays silent.
