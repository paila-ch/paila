# Releasing PAILA (`main` vs. `stable`)

PAILA uses a two-branch release model so development can move quickly on `main` while production phones stay on a verified baseline.

## Branches

- **`main`:** Active development branch. CI builds and tests every commit and updates the rolling `latest` pre-release APK on GitHub Releases.
- **`stable`:** Promoted, **fast-forward only** release branch. Fixes always land on `main` first and are promoted with `./scripts/release.sh` — never commit directly to `stable` and never force-push it.

## Compatibility Contract (`compat.json` & `Compat.kt`)

`compat.json` (Brain + release contract) and `android/bridge-core/src/main/kotlin/io/paila/bridge/Compat.kt` (Android Bridge) declare API levels:

```json
{ "brainApi": 1, "minBrainApi": 0, "bridgeApi": 1, "minBridgeApi": 0 }
```

- `minBrainApi`: lowest Brain API level the Android app works with.
- `minBridgeApi`: lowest Android Bridge API level the Brain works with.
- `node scripts/check-compat.mjs` checks that `compat.json` and `Compat.kt` agree, levels never decrease compared to `origin/stable`, and the new APK stays compatible with the current `stable` Brain (because `releases/latest` tracks `main` while phones may track `stable`).

### Two-Step Breaking Change Rule

Never bump a minimum level in the same commit that introduces a breaking change:

1. **Step 1:** Ship support for both the old and new protocol, promote it to `stable`, and update the phones/APKs.
2. **Step 2:** Only after devices are updated, raise `minBridgeApi` or `minBrainApi` on `main`.

## Handling a Bad Release

1. Revert the faulty change on `main` and push.
2. Wait for the `ci.yml` push workflow to succeed (including `node-tests`, `compat`, and `android-build-and-test`).
3. Run `./scripts/release.sh` to fast-forward `stable` and publish a new `v0.1.<commit-count>` release tag.
   - Note: Android never installs an APK with a lower `versionCode` over a newer installed app — always roll forward with a higher commit count rather than trying to downgrade.

## Promoting a Release

```bash
# Preview checks and commands without touching git or GitHub:
./scripts/release.sh --dry-run

# Verify origin/main, CI status, compat, fast-forward origin/stable, tag, and publish release:
./scripts/release.sh
```

`scripts/release.sh` requires:
- Clean working tree on `main` matching `origin/main` after fetch.
- `node scripts/check-compat.mjs` passing.
- `origin/stable` (if present) is an ancestor of `HEAD`.
- A successful `ci.yml` push workflow run for the exact `HEAD` commit SHA.
- Local `npm test` passing (unless `--skip-tests` is passed; `--skip-tests` never skips the CI check).

## Owner Bootstrap Steps (First-Time Setup)

Run these steps in order when enabling `stable` for production phones:

1. **Create `origin/stable`:** Wait for a green `ci.yml` run on `main`, then run `./scripts/release.sh` once to create `stable` and the first versioned release.
2. **Protect `main` and `stable` on GitHub:** Enable branch protection on both `main` and `stable` disallowing force-pushes and branch deletion (and restricting direct pushes to `stable`).
3. **Switch production phones:** Only after steps 1–2 are complete, set `PAILA_UPDATE_CHANNEL=stable` in `~/.paila/paila.env` on each phone and restart `run-brain.sh`.
