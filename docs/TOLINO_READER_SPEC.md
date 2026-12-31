# Architecture Spec: Variant C, Tolino Vision 6 Reader + PAILA Edition Builder + Read-Only LAN Server

Repo: `/home/ubuntu/paila`. Intended location: `docs/TOLINO_READER_SPEC.md` (currently an empty, untracked file).
Based on a read of the Brain and Android sources. Nothing was built, run or tested on a device. Items marked **[VERIFY]** need the physical Tolino or a live feed.

## 0. Fixed decisions

| # | Decision | Reason |
|---|---|---|
| D1 | Rotated Der Bund token goes in `<stateDir>/derbund-session.json`, never back into `paila.env` | `run-brain.sh` loads `paila.env` once, before its restart loop. A rewritten env file would not reach a restarted child. |
| D2 | "Vorlesen" plays a saved recording on the Tolino itself (speaker or headphones), never on PAILA; no LLM, no order, no memory entry | Sound comes from the device in hand, works away from PAILA, and article text never reaches a model |
| D3 | Handoffs have no ack endpoint. The server expires them; the Tolino remembers the last handled ID | Keeps the LAN API small |
| D4 | One handoff slot, latest wins | Matches the single "Von PAILA" card |
| D5 | Home tile opens a paginated headline list per paper; "← Übersicht" returns to it | Lets Lucia choose an article without scrolling |
| D6 | A progress bar shows the position within the current article | Only nearby articles need paginating, which saves RAM |
| D7 | Edition uses only the `derbund` and `20min` feeds plus optional LinkedIn posts (4.4), not ingested PDFs | PDF sections are not clean articles |
| D8 | Brain tests stay on `node --test` | This is the repo's existing runner |

## 1. Files

**New (Brain)**
- `brain/src/derbund-session-store.mjs`
- `brain/src/tolino-edition-builder.mjs` (builder and scheduler)
- `brain/src/tolino-handoff.mjs` (store, intent detection, target resolution, read-aloud)
- `brain/src/tolino-edition-server.mjs`
- `tests/tolino-edition.test.mjs`, `tests/tolino-server.test.mjs`, `tests/tolino-handoff.test.mjs`

**Changed (Brain)**
- `config.mjs`, `index.mjs`, `companion-api.mjs`, `newspaper-store.mjs`, `newspaper-reader.mjs`
- `live-voice-proxy.mjs` (one instruction line)
- `lan-setup-server.mjs` (export `isPrivateIpv4`)
- `google-account.mjs`, `telegram-channel.mjs` (protected-file lists)

**New (Android):** `android/tolino-reader/` (section 7)

**Changed (other)**
- `android/settings.gradle.kts`, `.github/workflows/ci.yml`, `package.json`
- `docs/ARCHITECTURE.md`, `docs/COMPANION_UI.md`, `docs/INSTALLATION.md`
- `skills/paila-newspaper-reader/SKILL.md`

## 2. Configuration (`config.mjs`)

| Env | Default | Rule |
|---|---|---|
| `TOLINO_LAN_PORT` | unset | 1024–65535. Not 8765, 8781 or the companion port. Recommended: 8782 |
| `TOLINO_READER_TOKEN` | unset | At least 32 characters, must differ from `PAILA_BRIDGE_TOKEN` |
| `TOLINO_EDITION_TIME` | `06:15` | `HH:MM`, 24 h; time of the Morgen edition. Mittag (12:00) and Abend (18:00) are fixed |
| `TOLINO_TIMEZONE` | `Europe/Zurich` | Valid IANA zone |
| `TOLINO_AUDIO` | `off` | `off`: no recordings, earlier ones are deleted; `open`: only articles opened on the reader; `all`: also the first 10 of each paper ahead |

```js
cfg.tolino = { enabled, host: '0.0.0.0', port, readerToken, editionTime, timezone, audio, configError }
```

- `enabled` is true only when both port and token are valid.
- Invalid values must **not throw**. Set `enabled: false` plus a `configError` that contains no secret, and log it once. A Tolino typo must never stop the Brain.
- `redactConfig` must mask `tolino.readerToken`. It spreads `...cfg`, so an omission would leak the token in `--status`.
- When disabled: no listener, no scheduler, no intent handling.

## 3. Der Bund session persistence

`<stateDir>/derbund-session.json`, mode 0600:

```json
{ "v": 1, "seedHash": "<sha256 hex of env token>", "refreshToken": "<secret>", "rotatedAt": "2026-12-26T05:15:04.000Z" }
```

```js
class DerbundSessionStore {
  constructor({ stateDir, seedToken })
  load()            // -> active token, or ''
  rotate(newToken)  // atomic write: tmp + fsync + rename, 0600
}
```

**Load rules**
1. Empty env token: return `''` and ignore the file.
2. `seedHash` matches the env token: return the stored token.
3. Otherwise the caregiver supplied a new token: use the env token. The next rotation overwrites the file.

**Changes in `NewspaperStore`**
- Add constructor option `onDerbundTokenRotated = null`.
- Add `#absorbDerbundCookies(res, jar)` and use it in **both** `fetchArticleText` and the homepage fallback.
  - This fixes an existing bug: the homepage loop puts a rotated `refreshToken` only in its local jar, so the rotation is lost.
- On rotation, update memory and call the callback before the next request.
- Ignore cookies that are empty, equal to `deleted`, or have `Max-Age<=0`.
- If persisting fails, keep the in-memory token and log a message without its value.
- Serialize Der Bund requests through a promise-chain lock, held per article or homepage fetch. Parallel requests could otherwise race a rotation.
- Extract feed loading into `async fetchFeedItems(source, { limit })`, which returns items and persists nothing. `refreshNewsSources` calls it and keeps its current behaviour.

Add `derbund-session.json`, `tolino-edition.{morgen,mittag,abend}.json`, `tolino-edition.prev.json`, `tolino-handoff.json` and `tolino-usage.json` to all three protected-file lists.

## 4. Edition builder

### 4.1 Edition schema (exactly what the Tolino receives)

```json
{
  "schemaVersion": 1,
  "editionId": "2026-12-26-3fa91c02be77",
  "date": "2026-12-26",
  "generatedAt": "2026-12-26T05:16:40.000Z",
  "papers": [
    {
      "id": "derbund",
      "label": "Der Bund",
      "date": "2026-12-26",
      "articles": [
        { "id": "derbund-9c1e44a07b2d", "title": "…", "publishedAt": "…", "paragraphs": ["…", "…"] }
      ]
    },
    { "id": "20min", "label": "20 Minuten", "date": "2026-12-26", "articles": [] }
  ]
}
```

- `articleId` = `<paperId>-` + first 12 hex characters of `sha256(origin + pathname)`. Query and fragment are ignored.
  - Pattern: `^(derbund|20min|linkedin)-[0-9a-f]{12}$`
- `editionId` = `<date>-` + first 12 hex characters of `sha256(JSON.stringify({ date, papers }))`.
  - Pattern: `^\d{4}-\d{2}-\d{2}-[0-9a-f]{12}$`
- Article URLs are not included.
- `date` is computed with `Intl.DateTimeFormat` in the configured timezone. Do not reuse the store's `paper.date`, which is UTC.
- Paper order is always `derbund`, `20min`, then `linkedin` if present.

### 4.2 Build algorithm

**Three editions a day:** `morgen`, `mittag` and `abend`, each in `tolino-edition.<slot>.json`. A build fills the slot of the current time and never touches the others. Once both papers are complete the edition is locked: neither the scheduler nor a plain refresh changes it, only `build({ force: true })`. Later news go into the next edition. A slot PAILA missed stays empty. `incompletePapers` in the edition JSON lists papers still to be retried; a retry fetches only those.

```js
class TolinoEditionBuilder {
  constructor({ stateDir, newspaperStore, timezone, editionTime, now, onPublished })
  load(); getEdition();         // newest
  getEditions();                // newest day: [{ slot, edition }]
  getHeldEditions(); findArticle(editionId, articleId)  // also older ones a reader may have open
  isLocked(); build({ reason, force })    // single-flight: concurrent callers share one promise
  start(); stop(); getStatus()
}
```

For each paper:
1. Load up to 80 candidates with `fetchFeedItems` (which caps at 100; `refreshNewsSources` stays capped at 20) and drop duplicate article IDs.
2. Fetch text with `fetchArticleText`. Der Bund runs sequentially; 20 Minuten runs with concurrency 2.
3. Drop an article if the fetch failed, `paywalled === true`, it has fewer than 2 paragraphs, or it has fewer than 400 characters in total.
4. Check all candidates, sort newest `publishedAt` first (undated articles last, in feed order) and keep the first 50.
   - `publishedAt` comes from the feed, else from the article page. It is stored as ISO 8601 UTC, as `YYYY-MM-DD` if only a date is known, or as `""` if missing or invalid.
5. Normalize paragraphs:
   - Split on blank lines, strip control and bidi characters, collapse whitespace.
   - Remove a first paragraph identical to the title.
   - Split paragraphs over 1200 characters at sentence ends, into pieces of at most 900.
6. Caps: title 200 characters, article 20,000 characters, whole edition 1 MB.
7. Fewer than 3 usable articles: carry forward the previous version of that paper, **with its old `date`**.

Publishing:
- No paper has content: keep the existing files and report failure.
- Same `editionId`: write nothing.
- Otherwise copy the slot's old file to `tolino-edition.prev.json`, then atomically replace it (both 0600). Then call `onPublished(edition)`.
- Overall build deadline: 10 minutes, with the remaining time split evenly over the papers still to load. On expiry, publish what qualifies under the rules above.

### 4.3 Scheduler

- Tick every 60 s with an `unref()`ed timer.
- Build when the current slot has no edition of today or an incomplete one. Before `editionTime` there is no slot. This also catches up after downtime.
- After an incomplete build, retry after 10, 20, then 40 minutes, up to 6 attempts per slot.
- `getStatus()` returns only `{ building, editionId, date, generatedAt, editions: [{ slot, editionId, generatedAt, complete }], lastError, papers: [{ id, date, usable, paywalled, failed, carriedForward }] }`. It never returns titles or text.

### 4.4 LinkedIn posts (optional third paper)

If `<stateDir>/tolino-linkedin.json` exists, each edition gets a third paper:

```json
{ "label": "Stephan auf LinkedIn", "posts": [{ "key": "urn:li:share:…", "publishedAt": "…", "text": "…" }] }
```

- PAILA never contacts LinkedIn and holds no login. Another machine writes the file (atomically, 0600) with posts that are already public.
- The first line becomes the headline; links and lines of hashtags are dropped; newest 50 posts.
- New posts appear with the next edition. If the file arrives after an edition was completed, only the missing paper is added.
- Without the file there is no third paper. `GET /edition/latest` leaves it out, because older readers reject papers they do not know.

## 5. LAN server (`TolinoEditionServer`)

Separate `http.Server` on `0.0.0.0:<TOLINO_LAN_PORT>`. It shares no router with `CompanionApiServer` and receives only `{ port, readerToken, editionBuilder, handoffStore, onReadAloud }`.

**Request pipeline, in order**
1. Remote address must be loopback or RFC1918, after unwrapping `::ffff:`. Otherwise destroy the socket.
2. Constant-time Bearer check. Failure: 401 for **every** path, so there is no open health endpoint.
3. More than 10 failed logins per minute from one IP: further failures get 429. A valid token always passes, because all clients behind the relay share one IP. Cap the tracking map at 256 entries.
4. Exact method and path match. Otherwise 404.

**Limits:** headers timeout 5 s, request timeout 10 s, `maxConnections` 8, POST body 1 KB (`/usage`: 8 KB). No CORS headers and no upgrades. All responses send `Cache-Control: private, no-cache`.

Errors have the form `{ "ok": false, "code": "…" }`, with no exception text.

### `GET /editions`
200 `{ "ok": true, "editions": [{ "slot": "morgen", "editionId": "…" }] }`: the newest day, Morgen first.

### `GET /edition/<slot>` and `GET /edition/latest`
`<slot>` is `morgen`, `mittag` or `abend`. `latest` serves reader versions without slot buttons: the day's first edition, so theirs does not change during the day either. Gzipped when the client accepts it (about 170 KB instead of 430 KB).

| Case | Response |
|---|---|
| Edition available | 200, edition JSON, `ETag: "<editionId>"` |
| `If-None-Match` matches | 304, empty body |
| No edition yet | 404 `NO_EDITION` |

### `GET /handoff/pending`
```json
{ "ok": true, "handoff": { "id": "h_1f2e3d4c5b6a7988", "editionId": "…", "articleId": "…", "paragraph": 4, "createdAt": "…", "expiresAt": "…" } }
```
`handoff` is `null` when nothing is pending. This call never changes state.

### `GET /audio/<key>`

`<key>` is `<articleId>-<first 12 hex of sha256(title and paragraphs joined by blank lines)>`, so a recording never belongs to older text. `?now=1` moves the article to the front of the queue.

- `200`: AAC (ADTS, mono) with `X-Paila-Offsets`, the start of each paragraph in ms.
- `202`: not recorded yet. `404`: unknown article, or recording failed three times.

`brain/src/tolino-audio.mjs` records with the bridge tool `phone.audio_synthesize`, which writes to a file and plays nothing. `TOLINO_AUDIO` decides what is recorded, by default nothing (every request then answers 404 and the button shows «Vorlesen nicht aktiv»). With `all` it prepares the first 10 articles of each paper. It records while the tablet charges or has at least 50 % battery and 3.7 V (15 % and 3.4 V for an article opened on the reader), checked before every paragraph, pauses while PAILA is busy or speaking, and keeps files in `<stateDir>/tolino-audio/` (mode `0600`) for the current and previous edition only.

### `POST /handoff/read-aloud`

Only for reader versions before local playback; the current app never calls it.
```json
{ "editionId": "2026-12-26-3fa91c02be77", "articleId": "derbund-9c1e44a07b2d", "paragraph": 4 }
```
- Requires `Content-Type: application/json`.
- Exactly these three keys. Any extra key returns 400, so raw text cannot be submitted.
- `paragraph` is an integer from 0 to `paragraphs.length - 1`.

| Status | Code | Meaning |
|---|---|---|
| 200 | – | `{ "ok": true }`, speech queued |
| 400 / 415 | `INVALID_REQUEST` | Bad shape or content type |
| 404 | `UNKNOWN_ARTICLE` | Not in the current or previous edition |
| 409 | `BUSY` | Order or live voice session active |
| 429 | `TOO_FAST` | Less than 3 s since the last accepted request |
| 503 | `SPEAK_UNAVAILABLE` | Bridge failed, is paused, or took over 8 s |

### `POST /usage`

Daily counters, so that quirks of the reader show up without asking its user. **Counts only:** no titles, article IDs or times of day.
```json
{ "days": { "2026-12-31": { "open.derbund": 8, "read.seconds": 1380, "quirk.dead": 3 } } }
```
- At most 7 days. An unknown name, a value outside 0 to 1,000,000 or any extra key: 400, and nothing is stored. The list of names is in `brain/src/tolino-usage.mjs`; the counter class `UsageLog` is shared with the PAILA app (`android/usage-core`).
- An upload replaces the days it contains, so repeating it adds nothing. `<stateDir>/tolino-usage.json` keeps 35 days.

| Counter | Meaning |
|---|---|
| `open.*`, `finished.*`, `edition.*` | Articles opened and read to the last page, per paper; opened per edition slot |
| `read.seconds`, `read.aloud` | Reading time (a page counts 5 minutes at most), recordings started |
| `turn.touch`, `turn.key`, `button.<key>_<scan>` | How pages are turned; codes of the hardware buttons, which are not documented |
| `quirk.dead`, `quirk.repeat`, `quirk.bounce` | Taps without effect, three quick taps on one spot, article left within 5 s |
| `sync.*`, `crash.reader`, `battery`, `version`, `font.*` | State of device and app |
| `game.*` | Counters of [Bergretter](BERGRETTER.md) |

## 6. Handoffs

### 6.1 Tolino → PAILA

`readAloud({ editionId, articleId, paragraph })` in `tolino-handoff.mjs`:
1. Resolve the article from Brain-side edition files.
2. Return `BUSY` if an order is in flight or `liveVoiceProxy` has active sessions.
3. Build the text from `paragraph` to the article end. Prepend the title when `paragraph === 0`. Cap at 6000 characters on a paragraph boundary.
4. Call `phone.audio_stop`, then **one** `phone.audio_speak` through `bridgeClient.callTool(..., { source: 'trusted' })`.
   - Success requires `res.ok && res.data?.ok !== false`.
   - One call matters: with several, a stop on the tablet would be undone by the next segment.
   - `trusted` describes the fixed Brain action. The bridge's `PolicyGate` would demand owner approval for `untrusted`. The existing isolated reader does the same for voice replies.
5. Best effort: if the store's paper contains an article with the same ID, set the reading bookmark so "Lies weiter" works. Otherwise leave the bookmark alone.

This function must not receive or import `orderStore`, `memory`, `agyRunner` or `httpRunner`. Pressing Vorlesen again restarts from the current page. Stopping uses the tablet's existing "Vorlesen stoppen" button.

### 6.2 PAILA → Tolino

`<stateDir>/tolino-handoff.json` (0600) holds one handoff with a 24 h lifetime. When a new edition is published:
- Article still present: update `editionId`, clamp `paragraph`, keep the handoff `id`.
- Article gone: delete the handoff.

**Intent:** `isShowOnTolinoRequest(text)` needs both:
- a device word: `tolino`, `e-reader`, `lesegerät`
- an action: `zeig`, `öffne`, `schick`, `sende`, `leg`, `bring`, `lesen`

Return false if the text mentions mail, photo, calendar, SMS or Telegram. Use `(?<!\p{L})…(?!\p{L})` with the `u` flag, because JavaScript `\b` does not work before `ö`.

**Target resolution, first match wins**
1. "Artikel N" within the named or bookmarked paper, mapped from the store article's URL to `articleId`
2. Title word overlap within the current edition
3. The current reading bookmark, including its paragraph

If the target is not in the edition, reply: „Diesen Artikel habe ich heute nicht auf dem Tolino. Soll ich ihn dir vorlesen?"

Export `chunkStartOffset(text, chunkIndex)` and `chunkIndexAtOffset(text, offset)` from `newspaper-reader.mjs`, built on the existing chunking logic, to convert between bookmark chunks and paragraphs.

**Hook in `runOrderTurn`:** place it **before** `isPaperReadingRequest`, for sources `app`, `voice` and `telegram`, and skip synthetic voice prompts. The result has `isolated: true`, because the reply contains an external headline. It then follows the existing `untrusted` path.

**Live voice:** when Tolino is enabled and brain handoff is available, add one instruction: for "show on the Tolino" requests call `hand_off_to_brain` with kind `other`, and keep the word "Tolino" plus the article number or title in `request`.

### 6.3 Loopback endpoints on `CompanionApiServer`

Existing bridge token; 501 when Tolino is disabled.

| Endpoint | Body | Response |
|---|---|---|
| `GET /tolino/status` | – | Builder status plus `{ serverRunning, port, configError, handoffPending, usage }`; `usage` is `{ updatedAt, days }` with the last 8 days of counters |
| `POST /tolino/refresh` | `{ force? }` | 202 `{ ok, started }`; `started: false` if already building, or with `locked: true` if the edition is complete. `force: true` replaces it |
| `POST /tolino/handoff` | `{ prompt }` or `{ articleId, paragraph? }` | 200 `{ ok, handoff }`, or 404 `NOT_IN_EDITION` |

Responses contain IDs and counts only, never titles or text, because privileged `agy` may call these.

### 6.4 Lifecycle in `index.mjs`

- Construct the components in `createBrainRuntime` and return them.
- Start server and scheduler only in `--daemon`, after the companion API.
- A server start failure such as `EADDRINUSE` is logged and must not stop the Brain.
- Stop both during shutdown.

## 7. Android app `android/tolino-reader`

### 7.1 Gradle

- `settings.gradle.kts`: `include(":bridge-core", ":app", ":tolino-reader")`
- Plugins: `com.android.application`, `org.jetbrains.kotlin.android`
- Namespace and application ID `io.paila.tolino`; `compileSdk 36`, `minSdk 27`, `targetSdk 34`; Java/Kotlin 17
- Copy the commit-count `versionCode` and the `PAILA_SIGNING_*` block from `:app`, so CI builds update in place
- **No runtime dependencies** beyond the Kotlin stdlib, and no dependency on `:bridge-core`
- Tests: `junit:junit:4.13.2`, `org.json:json:20240303`
- No native code, so no ABI filter

### 7.2 Manifest

- Permissions: `INTERNET`, `ACCESS_NETWORK_STATE`
- Application: `allowBackup="false"`, `usesCleartextTraffic="true"` (LAN HTTP)
- `MainActivity`: `exported`, `singleTask`, portrait, `stateNotNeeded`
  - Filter 1: `MAIN` + `HOME` + `DEFAULT`
  - Filter 2: `MAIN` + `LAUNCHER`
- `ProvisionReceiver`: `exported="true"` with `android:permission="android.permission.DUMP"`. The ADB shell holds this permission; ordinary apps cannot.
- `<queries>` entry for `de.telekom.epub`

### 7.3 Source layout (`src/main/java/io/paila/tolino/`)

| Path | Responsibility |
|---|---|
| `core/Edition.kt` | Models, strict parser and validator |
| `core/Paginator.kt` | Lines to pages |
| `core/ReadingNavigator.kt` | Page and article transitions |
| `core/EditionRepository.kt` | Current and staged files, atomic swap |
| `core/SyncEngine.kt` | Sync flow over an `HttpTransport` interface |
| `core/HandoffPolicy.kt` | Open, show card, or ignore |
| `core/StaleBanner.kt` | Date wording |
| `core/ServerUrl.kt` | URL validation |
| `core/KeyMap.kt` | Key to `NEXT` / `PREV` / none |
| `net/UrlConnectionTransport.kt` | `HttpURLConnection` |
| `eink/EinkRefresher.kt` | Guarded vendor refresh |
| `ui/{Home,Overview,Reader,Caregiver,Device}Screen.kt`, `ui/PageView.kt` | Plain Views |
| `MainActivity.kt`, `Prefs.kt`, `ProvisionReceiver.kt` | Android glue |

`core/` must not import `android.*`.

### 7.4 Pagination

```kotlin
data class Line(val start: Int, val end: Int, val heightPx: Int)
fun interface LineBreaker { fun breakLines(text: String, block: BlockStyle, widthPx: Int): List<Line> }
data class Slice(val block: Int, val firstLine: Int, val lastLineExclusive: Int)  // block -1 = title
data class Anchor(val articleId: String, val paragraph: Int, val charOffset: Int)
data class Page(val slices: List<Slice>, val anchor: Anchor)
```

- Production `LineBreaker` uses `StaticLayout.Builder`: left-aligned, normal hyphenation, German locale. `PageView` draws the same layouts clipped to the slice, so measuring and drawing cannot disagree.
- Every article starts on a new page with its title.
- Past an article's last page comes the next article's first page. Before its first page comes the previous article's last page.
- After the final article, show one end page: „Das war «Der Bund»." with the Übersicht button.
- Changing font size re-paginates and opens the page containing the previous anchor.
- Cache pagination for the current article and its two neighbours only.
- Font steps: 28, 34, 40, 46 (default), 54, 66, 80 sp. The choice is persisted; sizes saved from older steps map to the nearest new step, and a size below the new default moves up to it once.
- Articles flow: when the next headline and two lines of text fit below the end of an article, the next article starts there after a rule. Reading on continues on its second page; going back returns to the shared page. After the last article the free space shows „Das war «…»." instead.

### 7.5 Screens

General: white background, black text, 2 dp borders, targets at least 72 dp high. No scrolling containers, ripples, animations, toasts or overscroll. Fullscreen immersive.

- **Home**
  - Header with today's date. If the edition is older: „Zeitung von Freitag", or „Zeitung vom 18. Dezember" from 7 days on. No banner if the device clock is behind the edition date.
  - Three buttons „Morgen", „Mittag", „Abend" directly below the header: white on black for the edition shown, black on white if available, gray and inactive if missing. Paper order, article count and layout are the same in every edition.
  - „Weiterlesen" card with the article title if a new day arrived while an article was open (not together with the „Von PAILA" card).
  - „Von PAILA" card when a handoff is waiting; one large tile per paper with its logo (Der Bund, 20 Minuten, LinkedIn; more compact from three papers on; other papers show their label). If one paper is older than the edition, its tile shows its own date.
  - No edition yet: „Die Zeitung kommt bald."
- **Top bar:** „A-" and „A+" sit at the same top-right position on Home, Overview and Reader; the size applies to all three.
- **Page gestures (article and overview):** swipe up or left is next, swipe down or right is previous; a tap on the left 35 % goes back, elsewhere forward.
- **Device bar (every screen):** light − / + with an 11-step level, Wi-Fi strength, battery percentage. The light uses the system brightness (0–100 on the Tolino). Every step also turns the Tolino's own light switch on (`front_light_mode=1`), because the light button in its pull-down panel keeps the light off at any brightness. Without the `WRITE_SETTINGS` grant it only lasts while the app is open.
- **Overview:** 2 to 5 headlines per page depending on the font size, each with its publication date and time (`dd.MM. · HH:mm`) above it when known, large arrow buttons, tap zones and a progress bar, back button „Zurück" (to the start page).
- **Reader**
  - Top bar: arrow and „Zurück" on the left (to the overview). Footer: progress bar, below it large ← and → buttons with „Vorlesen" between them (hidden on the end page). At the very bottom a slim second bar shows the position in the whole paper.
  - Draw the speaker icon as a vector, because emoji rendering on this device is unknown.
- **Back key:** Reader → Overview → Home. Home consumes it.

**Vorlesen:** plays the saved recording from the first paragraph visible on the page, through whatever output Android has active (speaker, wired, USB or Bluetooth headphones), and never on PAILA. While it plays the label is „Stopp" and the screen stays awake; leaving the article or the app stops it. Without a saved recording the button is gray: „Ton wird geladen" while PAILA prepares it, „Vorlesen nicht aktiv" if PAILA has none (recordings off or failed), „Noch kein Ton" if PAILA cannot be reached. Bluetooth headphones are paired from the caregiver screen.

**Saved audio:** `files/audio/<key>.aac` plus `.idx` (paragraph start times). The open article is fetched first, then the first 10 of each paper, at every sync and handoff poll. Recordings of articles that are in none of the stored editions and not open are deleted.

### 7.6 Input

| Action | Keys |
|---|---|
| Next | `PAGE_DOWN`, `VOLUME_DOWN`, `DPAD_RIGHT`, `DPAD_DOWN`, right 65 % tap, swipe left |
| Previous | `PAGE_UP`, `VOLUME_UP`, `DPAD_LEFT`, `DPAD_UP`, left 35 % tap, swipe right |

- Handle keys in `dispatchKeyEvent`: act on `ACTION_DOWN` with `repeatCount == 0`, and also consume the matching `ACTION_UP`.
- Ignore page turns less than 120 ms apart.
- The caregiver screen shows the last 10 key and scan codes and can learn "Vorwärts" and "Zurück". Match on scan code when the key code is 0. **[VERIFY]** real button codes.

### 7.7 E-Ink refresh

- `EinkRefresher.fullRefresh(view)` uses reflection, catches `Throwable`, and disables itself for the process after the first failure.
- Pref `eink_mode`: `off` (default) or `ntx`. In `off` mode it only calls `view.invalidate()`.
- `ntx` probes for a vendor `View.postInvalidateDelayed` overload with extra int parameters. **[VERIFY]** the signature and mode constants on the device; until then `ntx` stays a no-op.
- Once verified: full refresh every 8 page turns and on each screen change.

### 7.8 Sync and offline cache

**Triggers:** `onResume`, `SCREEN_ON`, network available, and manual sync, deduplicated within 10 s. If offline after wake, retry after 2, 5, 10 and 20 s. While the activity is resumed, poll `/handoff/pending` every 30 s. If the last sync failed on the connection, the first poll that gets through starts it again; a broken edition or wrong token does not.

**Flow** on a single background thread (connect timeout 3 s, read timeout 10 s, redirects disabled):
1. `GET /editions`, then `GET /edition/<slot>` only for editions not stored yet.
2. Parse and validate (max 2 MB), write a temp file, fsync, rename. Invalid data is discarded. An edition for an empty slot of the day on display goes to `editions/current/` and only turns its button black. Everything that would change what is shown (a new day, a replaced edition) waits in `editions/next/`.
3. `GET /handoff/pending`.
4. `POST /usage` with the counters of the last 7 days (`UsageLog`). A failure is ignored; the next sync sends them again.

**No surprise changes: showing `next/`**
- At cold start, and on Home as the reader wakes up, until the first touch.
- On any other screen only after at least 4 h without input, before the first touch. It leads to Home, with „Weiterlesen" for an open article.
- When someone goes back to Home, or opens a handoff that needs a waiting edition.
- Never on a visible page, list or Home someone has touched since waking up.
- A new day starts with its first edition; within a day the chosen one stays selected.

**Handoff policy**
- Already handled or expired: ignore.
- Article not found locally: ignore, do not mark as handled, try again at the next sync.
- On Home, or no input since resume: open the article at the given paragraph.
- Otherwise: show the card at the next visit to Home.
- Store `last_handoff_id` when the article is opened.

### 7.9 Caregiver settings and provisioning

A 3 s press on the date header opens the settings; movement cancels it. Contents:
- Server URL, and token (masked, replace-only)
- „Jetzt synchronisieren" with the last result, shown only here
- Key learning, E-Ink mode
- Open the stock Tolino app, open Android settings

A 3 s press on the Wi-Fi symbol in the top line opens „Verbindung" from any screen; „Zurück" returns to where it was opened. Contents:
- Current Wi-Fi and the last sync result
- „WLAN wählen und anmelden" (Android's Wi-Fi page, which asks for the password), „Bluetooth-Kopfhörer", „Verbindung zu PAILA testen"
- „Flugmodus": switches Wi-Fi and Bluetooth off and back on. Android does not let apps set its own flight mode, and the reader has no other radios.
- For technicians: the settings above, ADB and developer options, Android settings

**Getting back to the reader** (`ReturnButton.kt`): while another app is in front, a floating „Zurück zur Zeitung" button sits at the top right; it can be dragged up or down and keeps its place. If the device slept outside the reader, waking it opens the reader where it was left, except when the stock Tolino app was opened from the settings. As home app (section 12) the reader also opens after a restart and with the home button. The button needs `adb shell appops set io.paila.tolino SYSTEM_ALERT_WINDOW allow` once.

Open the stock app with `getLaunchIntentForPackage("de.telekom.epub")`. If that is null, query its `HOME` activity and start it explicitly, since a stock launcher may not declare `LAUNCHER`.

`ServerUrl` accepts `http` with a private IPv4 address or `.local` name, or any `https` host. It rejects user info, paths, queries and fragments.

```bash
adb shell am broadcast --include-stopped-packages \
  -n io.paila.tolino/.ProvisionReceiver -a io.paila.tolino.PROVISION \
  --es base_url 'http://<PAILA_LAN_IP>:8782' --es token '<TOLINO_READER_TOKEN>'
```

Either extra may be sent alone. The receiver replies `OK`, `INVALID_URL` or `INVALID_TOKEN`, and never logs or echoes the token. Values are stored in private `SharedPreferences`.

## 8. CI and scripts

- Gradle step: `./gradlew :bridge-core:test :tolino-reader:testDebugUnitTest :app:assembleDebug :tolino-reader:assembleDebug --no-daemon`
- Upload `android/tolino-reader/build/outputs/apk/debug/tolino-reader-debug.apk` as artifact `paila-tolino-reader-debug-apk`.
- Attach it as a second asset to the `latest` release. Keep the name `app-debug.apk` and its checksum note unchanged, because provisioning docs use that URL.
- Extend the `android:test` and `android:build` scripts in `package.json` accordingly.

## 9. Security invariants

1. `CompanionApiServer` stays loopback-only; its host check is unchanged.
2. The LAN server exposes only the routes in section 5, all requiring the reader token. The bridge token is rejected there, and the reader token is rejected on 8780.
3. The LAN server has no reference to orders, Gmail, Telegram, setup, devops, skills or any runner.
4. The Tolino sends IDs and daily counts only, never what was read. Spoken text always comes from Brain-side files.
5. `DERBUND_REFRESH_TOKEN`, the entitlement token, cookies and article URLs never appear in LAN responses, status output or logs.
6. Article text and headlines never reach `agy`. The skill document must forbid reading `tolino-edition*.json`.
7. All new state files are 0600 and written atomically.
8. The Tolino app never follows redirects, so its token cannot be forwarded.

**Accepted risk:** LAN traffic is plain HTTP, so someone on the same Wi-Fi could capture the reader token and article text. With the token they could read the edition, see handoff IDs and trigger read-aloud of existing articles. Rotate the token if that is suspected.

## 10. Test plan

**Brain (`npm test`)**
- *Session:* rotation survives a restart; a new env token wins; an empty env token disables; homepage-fallback rotation is kept; deleted cookies are ignored; mode is 0600; concurrent fetches are serialized.
- *Builder:* drops paywalled, short and failed articles; caps at 10; carries forward with the old date; stable `editionId`; an unchanged edition is not rewritten; Zurich date around midnight; single-flight; catch-up and retry limits; the news store is not modified.
- *Server:* 401 on every path without a token; both cross-token cases; 200, 304 and 404; unknown routes including `/orders` and `/setup/status` give 404; extra keys, oversized bodies and bad paragraphs are rejected; rate limits; non-private addresses are refused; no secret in any response.
- *Handoff:* intent positives and negatives („Zeig mir Artikel 3 auf dem Tolino" vs. „Schick das Mail auf den Tolino"); each resolution path; expiry; remapping on a new edition; reply marked `untrusted`; a spy proves `agy` and the HTTP runner are never called.
- *Read-aloud:* `audio_stop` precedes exactly one `audio_speak`; 409 when busy; 503 on bridge failure.
- *Config:* invalid values disable Tolino without throwing; the token is redacted.

**Android JVM tests**
- *Pagination:* no lost or duplicated text across pages; article transitions both ways; end page; anchor kept after a font change; single-line and very long paragraphs.
- *Repository and sync:* corrupt, oversized or truncated downloads keep the old edition; no swap in the Reader; the 4 h rule; 304 handling.
- *Policies:* handoff decisions, stale wording across year change, URL validation, key mapping with learned keys.

**On-device acceptance (caregiver present) [VERIFY]**
1. Both page buttons work, and holding one turns a single page.
2. The home button returns to the PAILA launcher, including after a reboot.
3. The stock app opens from the caregiver menu.
4. With Wi-Fi off, reading works and no error appears.
5. Handoff works in both directions.
6. `dumpsys meminfo io.paila.tolino` shows total PSS under 40 MB after paging through one paper.
7. 20 Minuten paragraphs read cleanly. The current extractor treats each text node as a paragraph and drops those under 20 characters, so inline links may fragment sentences.

## 11. Implementation order

1. Session store, cookie fix and feed extraction (sections 2 and 3)
2. Edition builder and scheduler
3. LAN server and read-aloud
4. PAILA → Tolino handoff, companion endpoints, live voice line
5. Android `core/` with tests, then UI
6. CI, docs and skill update

Each step must leave `npm test` green, and from step 5 the Gradle command in section 8 as well.

## 12. Rollout

1. Give the Tab S2 a DHCP reservation. Both devices must be able to reach each other; the current 192.168.1.x and 192.168.68.x networks are separate, so provision the URL again at Lucia's home.
2. Generate a token with `openssl rand -hex 32`. Set the port and token in `paila.env`, then **fully restart `run-brain.sh`**; restarting only its child process does not reload the file.
3. Record the original launcher before changing it:
   `adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME`
4. Install the APK, provision it, sync once, then run `adb shell cmd package set-home-activity io.paila.tolino/.MainActivity` and `adb shell appops set io.paila.tolino SYSTEM_ALERT_WINDOW allow`.
5. Rollback: set the recorded launcher as home again, then uninstall `io.paila.tolino`. `de.telekom.epub` is never disabled or removed.
