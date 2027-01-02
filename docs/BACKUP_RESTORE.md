# PAILA Encrypted Off-Device Backup & Tested Restore

PAILA can automatically create encrypted backups of its Brain state and environment, verify every backup by running an automated test restore, and send the encrypted `.pailabk` file to the paired owner's Telegram chat.

## Key Design (Asymmetric X25519)
- **Public key on phone (`PAILA_BACKUP_PUBLIC_KEY`):** PAILA encrypts backups using an ephemeral X25519 key + HKDF-SHA256 + AES-256-GCM (`PAILABK1`). Neither the phone nor Telegram can decrypt existing backups.
- **Private recovery key (`PAILA-RK1-...`) on owner's computer:** Keep the recovery key offline away from PAILA's phone (for example in your password manager or printed in a safe). **Losing the recovery key makes every backup unreadable.**

## 1. Key Setup (on the Owner's Computer)
Generate a key pair on your own computer (never store the recovery key on PAILA's phone):

```bash
node brain/src/backup-cli.mjs keygen --out ~/paila-recovery.key
```

This writes `~/paila-recovery.key` with mode `0600`, runs a seal/open round-trip check, and prints:

```env
PAILA_BACKUP_PUBLIC_KEY=PAILA-PK1-...
```

Add `PAILA_BACKUP_PUBLIC_KEY=...` to `~/.paila/paila.env` on PAILA's phone (and optionally `PAILA_BACKUP_INTERVAL_DAYS=7`, range `1`–`30`), then restart `run-brain.sh`.

## 2. Manual Backup & Status
Check backup status (contains no secrets):

```bash
node brain/src/backup-cli.mjs status
```

Run an immediate backup (verifies restore in a temp dir, then uploads to Telegram unless `--no-upload` is passed):

```bash
node brain/src/backup-cli.mjs backup
node brain/src/backup-cli.mjs backup --out /tmp/manual.pailabk --no-upload
```

Local backups are kept in `~/.paila/backups/` (newest 2 files).

## 3. Yearly Verification (with the Real Recovery Key)
Once a year, download the latest `.pailabk` file from your Telegram chat to your computer and verify it with your real recovery key:

```bash
node brain/src/backup-cli.mjs verify paila-20270102-0800.pailabk --key-file ~/paila-recovery.key
```

`verify` changes nothing on disk and prints the backup timestamp, file list, and order/proposal/memory counts.

## 4. What Is Backed Up vs. Not Covered
**Backed up:**
- `env/paila.env` (except device-specific paths/tokens such as `PAILA_BRIDGE_TOKEN`, `PAILA_OWNER_TOKEN`, `PAILA_HOME`, `PAILA_STATE_DIR`, `PAILA_AGY_BIN`, etc.)
- Core state files in `~/.paila/state/`: `telegram.json`, `google-account.json`, `google-oauth-client.json`, `llm.json`, `memory.jsonl`, `orders.json`, `proposals.json`, `ui-profile.json`, `skills.json`, `reading-state.json`, `tool-guard.json`, `app-usage.json`, `tolino-usage.json`, `alive-state.json`.

**Not covered:**
- Android app preferences (`paila_bridge_prefs`: bridge/owner/support tokens, app & voice settings)
- `agy` CLI login session
- Uploaded attachments (`uploads/`), camera captures (`captures/`), downloaded newspapers (`state/papers/`), audio caches, logs
- A custom `PAILA_CONFIG_PATH` JSON file (reported as skipped)
- `gmail-channel.json` and `telegram-updates.json` (on restore, any old `gmail-channel.json` is moved aside and a fresh `telegram-updates.json` ignores pre-restore messages)

## 5. Restore on a New Phone
1. **Bootstrap the new phone** with its own new `PAILA_BRIDGE_TOKEN`:
   ```bash
   ./brain/scripts/bootstrap.sh --bridge-token '<NEW_BRIDGE_TOKEN>'
   ```
2. **Stop the Brain daemon** (restore refuses to run while the daemon's `/health` endpoint answers):
   stop `run-brain.sh` / `termux` supervisor before restoring.
3. **Preview first with `--dry-run`**, then restore using `brain/scripts/restore.sh` (place the recovery key file temporarily only for the restore and delete it from the phone right after):
   ```bash
   ./brain/scripts/restore.sh paila-20270102-0800.pailabk --key-file ~/tmp-recovery.key --dry-run
   ./brain/scripts/restore.sh paila-20270102-0800.pailabk --key-file ~/tmp-recovery.key --yes
   rm -f ~/tmp-recovery.key
   ```
   Existing target files are moved to `~/.paila/before-restore-<timestamp>/`, and `PAILA_BRIDGE_TOKEN` and target phone paths in `paila.env` are preserved.
4. **Start the Brain** (`run-brain.sh --daemon`). Any restored `running` orders automatically become `interrupted` at startup instead of auto-rerunning.
5. **Check Telegram and Google:** send a test message in Telegram and verify Google access in the app's Settings.
