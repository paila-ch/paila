# PAILA Simplified Installation Guide

PAILA runs on **its own dedicated smartphone** — never on the boss's personal phone. All setup automation targets PAILA's dedicated phone, while the boss's phone only ever scans QR codes / opens deep-links.

## 1. Zero-Root QR Provisioning (Dedicated PAILA Phone)
1. Factory-reset PAILA's dedicated Android phone (Android 8.0+ / API 26+).
2. On the Welcome screen, tap **6 times** and scan the QR code from **[`https://paila.io/setup/`](https://paila.io/setup/)** (or generated via `npm run provision:qr`).
3. PAILA installs `io.paila.bridge` as Device Owner, connects to Wi-Fi, grants runtime permissions automatically, and launches the Live Companion Face.

### Alternative: White-Glove USB/ADB Provisioning
For development or concierge setup on a clean dedicated phone over USB/ADB:
```bash
npm run provision:adb -- \
  --apk dist/app-debug.apk \
  --set-device-owner \
  --launch \
  --verify
```
Pass `--dry-run` to inspect commands without modifying the device, or `--termux-apk` / `--termux-boot-apk` to install Termux in the same pass.

## 2. One-Command Brain Bootstrap (No Manual `paila.env`)
1. On PAILA's phone, open **Settings → Assistent, Telegram & Support** and tap **Copy bootstrap command** (automatically embeds `PAILA_BRIDGE_TOKEN`).
2. Paste into Termux (or Pixel Android 15+ AVF Linux Terminal):
   ```bash
   ./brain/scripts/bootstrap.sh \
     --bridge-token '<PAILA_BRIDGE_TOKEN>' \
     --gemini-key '<OPTIONAL_GEMINI_API_KEY>' \
     --start
   ```
   - Automatically installs Node.js 22+ and git if missing.
   - Writes mode-`0600` `~/.paila/paila.env`.
   - Configures `~/.termux/boot/start-paila.sh` on Termux for automatic start on reboot.
   - Registers the global `paila-phone` MCP server (`bridge-client/src/mcp-stdio.mjs`) in `~/.gemini/config/mcp_config.json` without any tokens or `PAILA_ENV_FILE`. During Brain-dispatched orders, `AgyRunner` passes a short-lived loopback `PAILA_AGENT_URL` and per-order `PAILA_AGENT_TOKEN` (`pas_...`) pointing at the Brain's `POST /agent/mcp` gateway. Manual `agy` sessions started directly in Termux have no active order token and therefore see an empty tool list (no phone or Google tools). Other servers in `mcp_config.json` are kept; an unparseable existing file is left untouched (warning, no registration). Skip with `--no-mcp`.
   - Registers the agy tool guard (`brain/src/tool-guard-hook.mjs`) as a `PreToolUse` hook in `~/.gemini/config/hooks.json`; the DevOps check adds it on phones that were installed earlier. It notices when agy would print a credentials file (`paila.env`, OAuth tokens, keys) or the environment into the conversation. By default (when `~/.paila/state/tool-guard.json` is missing or invalid) it blocks such calls and logs to `~/.paila/state/tool-guard.jsonl` (rule, program and file name, never the command). `{"mode": "log"}` logs without blocking and `{"mode": "off"}` disables it. Review hits with `node brain/src/tool-guard-hook.mjs --report`. It prevents accidental exposure and is not a security boundary.
   - **Loopback ADB is off by default (`PAILA_ADB_ENABLED=false`):** Pass `--adb` to `bootstrap.sh` (or set `PAILA_ADB_ENABLED=1` in `paila.env`) only if you explicitly want Termux ADB housekeeping (`pm trim-caches`, Doze whitelist self-heal, scratch cleanup) and scheduled BMS calibration reboots. Existing phones lose ADB housekeeping and BMS reboot until the owner opts in. Turning the setting off does not close an already-open ADB port: run `adb usb` (or reboot the phone if port 5555 is not set persistently) and verify that TCP port `5555` is closed.
3. **Auto-start & Battery Exemption (Required on Termux):**
   - Open **Termux:Boot** once manually after installing it so Android registers its boot receiver.
   - Exempt **Termux**, **Termux:Boot**, and **PAILA Bridge** from battery optimization (and disable vendor background killers, e.g. on Boox/Onyx, Samsung, Huawei) so `start-paila.sh` runs reliably after reboots or battery drain.

## 3. PAILA's Own Google Account (DIY, Free)
- During onboarding Step 3 (**My brain**) or in **Settings → PAILA's access**, tap **Connect / create PAILA's Google account**. The app calls `POST /setup/google/start` on the Companion API, which returns a Google OAuth2 + PKCE URL (RFC 8252 loopback redirect `http://127.0.0.1:8780/setup/google/callback`, single-use 192-bit `state`, 10-minute TTL) requesting full Gmail, Calendar, Drive, Contacts and Tasks scopes; Google's sign-in page also offers *Create account*. The unauthenticated callback only accepts a pending `state`, exchanges the code, reads PAILA's email from `userinfo` and stores the tokens in `<stateDir>/google-account.json` (mode 0600). `/setup/status` reports `googleAccount {connected,email,name,scopes,rawScopes,connectedAt,oauthConfigured}`; `POST /setup/google/client {clientId, clientSecret?}` stores an OAuth client in `<stateDir>/google-oauth-client.json` and `POST /setup/google/disconnect` deletes local tokens and revokes them best-effort.
- The OAuth client (a Google Cloud *Desktop app* client) comes from `PAILA_GOOGLE_CLIENT_ID` / `PAILA_GOOGLE_CLIENT_SECRET` or `google.clientId` / `google.clientSecret` in the config file (`--status` masks the secret). Without a client, or when the Brain is unreachable, the button opens `https://accounts.google.com/signup` in the browser instead (not Android's add-account flow, which Device-Owner devices force into a work-only login).
- **Bounce notices:** when the Gmail channel sees a delivery failure (from `mailer-daemon`/`postmaster` with bounce evidence, or an auto-submitted DSN / `X-Failed-Recipients` mail) that does not fail SPF, DKIM or DMARC, the Brain records an `error` order "Email not delivered: <address>", speaks the notice and sends it to the Telegram owner. Only validated failed recipient addresses are used; the bounce body never reaches the LLM.
- Create a dedicated `@gmail.com` account **exclusively for PAILA** (never sign into the boss's personal Google account on PAILA's device).
- Set the **boss's** email/phone as one-way recovery on PAILA's Google account, and enable 2FA prompt on PAILA's device. PAILA gets full control over *its own* Gmail, Calendar, and Drive while the boss's accounts stay completely isolated.

## 4. AI Backend (`agy` or Zero-`agy` Gemini API)
PAILA's Brain (`PAILA_RUNNER=auto`) supports two backends seamlessly:
- **Full `agy` mode (Google AI / Antigravity subscription OAuth):** Run `agy` in on-phone Linux (Pixel AVF or Termux `proot-distro` Debian) or on a remote Linux host (Variant 1).
- **Zero-`agy` API mode:** Paste a Gemini API key directly in **Settings → AI backend (no agy)** (calls `POST /setup/llm`, stored in `~/.paila/state/llm.json` with mode `0600`) or pass `--gemini-key` to `bootstrap.sh`. Uses a plain Gemini API key (sent as `x-goog-api-key`); OAuth is not supported in this mode. A key saved via the app (`llm.json`) takes precedence over `PAILA_GEMINI_API_KEY` in `paila.env`.
- **`agy` permissions on Android:** headless `--print` mode cannot prompt for tool permissions and `--mode` is unavailable on Android (no ZeroG VM), so on `process.platform === 'android'` (native Termux Node) the Brain runs `agy --print=<prompt> --dangerously-skip-permissions` instead of `--mode <PAILA_AGY_MODE>`. Orders only reach `agy` from the paired Telegram owner chat or the token-authenticated companion API. Override with `PAILA_AGY_SKIP_PERMISSIONS=true|false` (or `agy.skipPermissions` in the config file). A `jetski: no output produced` reply (tool auto-denied) is reported as a failed order.
- **`agy` model:** set `PAILA_AGY_MODEL` (or `agy.model` in the config file) to pass `--model <name>` to every `agy --print` turn, e.g. a faster low-tier model (`agy models` lists them). The env var wins over the config file; empty or unset keeps the `agy` default model.
- **Tick logging:** idle heartbeat ticks are only logged when mode/alerts change, on activity or errors, or every 30 minutes. Set `PAILA_VERBOSE_TICKS=true` to log every tick.

## 5. Telegram Pairing (Boss's Phone)
1. Paste a `@BotFather` token in **Settings → Telegram Bot** (or pass `--telegram-token` to `bootstrap.sh`).
2. PAILA resolves the bot username automatically via `getMe` and displays a one-tap deep-link:
   ```text
   https://t.me/<your_paila_bot>?start=<6-digit-code>
   ```
3. Tap **Copy pairing link** (or open it on the boss's phone) and tap **Start** in Telegram. The 6-digit pairing lock binds exclusively to the boss's chat ID.
4. **Helpers (optional):** trusted people (family, carers) can *suggest* actions but never run them. The owner chat manages them with `/helper list`, `/helper add <chatId> <Name>` and `/helper remove <chatId>`; seed them with `PAILA_TELEGRAM_HELPERS=<chatId>:<Name>,...` (or `telegram.helpers` in the config file; only applied while no helpers are persisted in `telegram.json`). A helper message is rewritten by the tool-less HTTP LLM (ephemeral, no history) into one action clause, stored in `<stateDir>/proposals.json` (0600, 24 h TTL, max 3 pending per helper) and shown to the owner as "<Name> said, I would … Is that ok?" with Yes/No buttons in Telegram and on the Face (`GET /proposals`, `POST /proposals/<id>/decide {approve}`). Only the approved draft clause runs as a `proposal`-source order; the first decision wins (later ones get 409), and the helper receives the result, decline or expiry notice.
5. **Voice notes & photos on Telegram (owner chat only):**
   - **Voice & audio (≤ 10 MB):** transcribed with the configured Gemini API key (`HttpAgentRunner.transcribeAudio`), or passed directly to a signed-in `agy` if no Gemini key is configured. If neither is available, PAILA replies explaining that a Gemini key or signed-in `agy` is needed.
   - **Photos & albums (≤ 10 MB, JPEG/PNG, up to 5 photos per album):** require a signed-in `agy` (HTTP-only mode cannot inspect images).
6. **Scheduled Daily Briefing (opt-in):**
   - Disabled by default; enable the `paila-daily-briefing` skill in **Settings → Skills** (or `POST /skills/paila-daily-briefing/toggle {"enabled":true}`).
   - Configure the local schedule in `~/.paila/paila.env` with `PAILA_BRIEFING_TIME` (24-hour `HH:MM`, default `08:00`) and `PAILA_BRIEFING_TIMEZONE` (IANA timezone, default `Europe/Zurich`).

## 6. Support Hub
- **Telegram:** the paired owner chat can send `/support <note>` (or `/support`, then reply with a note or `check` for an automatic checkup). The Brain posts `{note, channel, localSnapshot}` (`localSnapshot`: platform plus `brainOk`, `agyInstalled`, `agyLoggedIn`, `llmConfigured`, `telegramPaired` booleans, no secrets) to `<PAILA_SUPPORT_HUB_URL>/api/paila/support` with `Authorization: Bearer <PAILA_SUPPORT_TOKEN>` (75 s timeout) and replies with the Hub's `summary`. Configure via `PAILA_SUPPORT_HUB_URL` (default `https://hub.paila.io`, must be http/https) and `PAILA_SUPPORT_TOKEN`, or `support.hubUrl` / `support.token` in the config file; without a token the command answers that the Hub is not configured. `--status` masks the token.
- **App:** the Face's **Support** pill opens `Screen.SUPPORT`, which runs an automatic device check on open and then shows a chat-style thread (**Send to Support** for follow-ups, quiet **Allow temporary remote access** to start the support tunnel only on an explicit tap). The app calls the same endpoint directly with device model, app version, the last 6 thread messages as `history` and a `localSnapshot` (device owner, bridge/brain/agy/LLM/Telegram/Termux status booleans); the Hub's optional `tunnelConnected` flag switches the remote-access button to *Check / reconnect*. An active thread is pinned at the top of the Today list; Hub URL and token are set in the Developer drawer (*Support Hub* card).
- **Opt-in "I am alive" ping (off by default):** when `PAILA_ALIVE_PING=true` (trimmed, case-insensitive) and `PAILA_SUPPORT_TOKEN` is set over HTTPS (`http:` is allowed only for loopback hosts), the daemon sends `POST <PAILA_SUPPORT_HUB_URL>/api/paila/alive` with `{"v":1,"id":"<random UUID>"}` stored in `<stateDir>/alive-state.json` (mode `0600`). It starts 60 s after boot and repeats every `PAILA_ALIVE_INTERVAL_MIN` minutes (default `15`, range `5–1440`, ±10% jitter) **only** while the local heartbeat loop is healthy (`lastTickOkAtMs` younger than `max(20 min, 3 × lastIntervalMs)`). Response bodies are completely ignored; HTTP 401/403/404/410 backs off for 6 hours. The payload contains no version, device model, battery, mode, location, counts, errors, or local time, though the Hub inevitably sees the source IP address and request arrival time. To turn it off, set `PAILA_ALIVE_PING=false` (or remove the line from `paila.env`) and restart the Brain daemon.

## 7. Tolino Vision 6 Reader (Optional)
- Configure `TOLINO_LAN_PORT` (recommended `8782`, must not be `8765`, `8781`, or `PAILA_COMPANION_PORT`) and `TOLINO_READER_TOKEN` (`openssl rand -hex 32`, ≥ 32 chars, must differ from `PAILA_BRIDGE_TOKEN`) in `~/.paila/paila.env`. Optional: `TOLINO_EDITION_TIME` (Morgen edition, default `06:15`; Mittag and Abend follow at 12:00 and 18:00), `TOLINO_TIMEZONE` (default `Europe/Zurich`), `TOLINO_AUDIO` (recordings for «Vorlesen»: `off` by default, `open` or `all`).
- Fully restart `run-brain.sh` after editing `paila.env` (it loads the env file once before its restart loop).
- Invalid Tolino config disables only the Tolino listener and scheduler without stopping the Brain. `--status` masks `tolino.readerToken`.
- Provision the Tolino reader APK (`io.paila.tolino`) via ADB broadcast:
  ```bash
  adb shell am broadcast --include-stopped-packages \
    -n io.paila.tolino/.ProvisionReceiver -a io.paila.tolino.PROVISION \
    --es base_url 'http://<PAILA_LAN_IP>:8782' --es token '<TOLINO_READER_TOKEN>'
  ```
- Optional game **Bergretter** (`io.paila.bergretter`, offline, no permissions): install `bergretter-debug.apk` from the `latest` release (`adb -s <TOLINO> install -r bergretter-debug.apk`). Start it with five quick taps on the date on the start page. Without the app nothing happens. See `docs/BERGRETTER.md`.
- Let the light buttons change the system brightness: `adb -s <TOLINO> shell appops set io.paila.tolino WRITE_SETTINGS allow`.

## 8. Encrypted Off-Device Backup & Restore
- See [`docs/BACKUP_RESTORE.md`](BACKUP_RESTORE.md) for setting up `PAILA_BACKUP_PUBLIC_KEY`, running manual backups, verifying backups yearly with your offline recovery key, and restoring onto a new phone.
