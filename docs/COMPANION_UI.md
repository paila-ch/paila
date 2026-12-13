# PAILA Companion UI — Live Face, Welcome Wizard & Settings

`MainActivity` is a calm, dependency-free companion (plain `android.view` + `Canvas`, no AndroidX/Compose) with three modes.

## Modes
1. **Welcome Wizard (first run, or "Einrichtung erneut öffnen")** — shown until `onboarding_completed` is `true` in `paila_bridge_prefs`.
   - Step 1 *Willkommen*: what PAILA is (its own dedicated phone), language (`Deutsch / English`) and look (`Auto / Papier-Modus / Nacht-Modus`).
   - Step 2 *Sinne verbinden*: live readiness checklist — Device Owner, notification access, accessibility helper, runtime permissions. On a Device-Owner phone missing runtime permissions are granted automatically (`applyManagedPolicies`, idempotent) and items turn green.
   - Step 3 *Sag Hallo & los geht's*: TTS test (`Hallo PAILA testen`) and `Fertig — Live-Ansicht öffnen`, which sets `onboarding_completed`.
2. **Live Companion Face (home)** — `PAILA` wordmark, mode chip (`Auf dem Pult` / `Unterwegs` / `Sparmodus` · battery), `⚙` settings, `PailaHaloView` + headline, pending owner-approval cards (`Ja, ausführen` / `Ablehnen`, amber caution banner for untrusted sources), `Pause / Weiter` and `Sag Hallo` pills, and `Heute erledigt` (up to 5 of today's moments).
3. **Settings & Developer sheet** — theme (`Auto / Papier / Nacht`), language (`Auto / DE / EN`), reopen setup, Device-Owner Lock-Task toggle and policy apply, notification/accessibility shortcuts, raw endpoint (`http://127.0.0.1:8765/mcp`), and `Copy Bridge Token` / `Copy Owner Token` (clipboard marked `EXTRA_IS_SENSITIVE`).

## Preferences (`paila_bridge_prefs`)
| Key | Values | Default |
| --- | --- | --- |
| `ui_theme` | `auto`, `paper`, `night` | `auto` → `paper` on Onyx/Boox/Kobo/reMarkable/PocketBook, else `night` |
| `ui_lang` | `auto`, `de`, `en` | `auto` → `de` if `Locale.getDefault().language` is German, else `en` |
| `onboarding_completed` | boolean | `false` |

## Themes
- **Night** (OLED/LCD): dark navy palette, slow breathing halo (`ValueAnimator`, stopped when detached, hidden or paused), ripples.
- **Paper** (E-Ink/daylight): warm white, high-contrast opaque rings, thicker strokes, no animation/ripples/translucency. Lists are only redrawn when their content changes to avoid E-Ink flashes.

## Code map
- `bridge-core/.../ui/PailaHumanFormatter.kt` (pure JVM, unit-tested): approval prompts, activity labels, headlines, mode/battery chip, E-Ink theme detection. All argument values are flattened to one line, stripped of control/bidi-override characters and length-capped before display, because they can come from untrusted content.
- `bridge-core/.../ui/ActivityLog.kt`: thread-safe ring buffer (10 entries, newest first; repeats of the same tool and outcome such as cyclic heartbeat polls are coalesced).
- `ToolRegistry(onToolExecuted = …)`: observer called after every evaluated call of a registered tool. `PailaBridgeService` records non-approval outcomes into the activity log and calls `notifyStateChanged()` so the face refreshes live; `PailaBridgeService.recentActivity()` and `activeMediaProvider` back the timeline and `Sag Hallo`.
- `PolicyGate` approval `argsSummary` shortens long string values before the 200-char cap, so short identifying fields (e.g. an SMS recipient) stay visible on the approval card. Approval binding still uses the full-argument `argsHash`.
- `app/.../ui/PailaTheme.kt`, `PailaHaloView.kt`, `PailaWidgets.kt`: palettes and prefs, the halo emblem (ring = live, dot = waiting for OK, bars = paused), and shared cards/pills/chips.

`Sag Hallo` respects the physical pause switch: while paused, PAILA stays silent.
