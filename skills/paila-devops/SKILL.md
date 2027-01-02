---
name: paila-devops
description: Autonomous self-DevOps and self-optimization skill for PAILA. Checks hardware, battery, disk/log hygiene, local ADB (127.0.0.1:5555), MCP registration, Google/Telegram health, git repo updates, and Android APK currency, applying safe self-healing automatically.
---
# PAILA Self-DevOps & Self-Optimization

Use this skill whenever asked to check PAILA's health, keep hardware/software up to date, clean up disk/logs, fix broken services, or optimize performance.

## Workflow
1. Call `paila_devops_check` with `{ "applyUpdates": true, "pruneArtifacts": true }` to run a full deterministic checkup and safe self-heal.
2. Call `phone_capabilities` and `phone_device_status` to verify battery, charging, thermal state, cameras, mic, speaker, sensors, and Device Owner status.
3. Inspect `warnings` and `recommendations` from the DevOps report:
   - **Repo behind update channel (`PAILA_UPDATE_CHANNEL`: `main` | `stable` | `release`):** stages candidate commits into a shadow worktree (`~/.paila/staging`), runs `node --test`, asks `agy` for a security review of the code changes and to co-decide (`install` / `defer` / `reject`) with device context (nothing is installed unless the security review says ok), applies cleanly with `termux-fix-shebang` + live smoke check + automatic rollback on failure, and sends the boss a short Telegram message: what is new and the result of the security check (`PAILA_TELEGRAM_UPGRADE_DETAILS=true` adds commits and verdict). Under `run-brain.sh` the daemon then restarts itself (exit code 75) once no order or live voice call is active (waits at most 15 min); started any other way, it needs a manual restart. If the new code crashes within 15s while still `pendingVerification`, `run-brain.sh` resets to `previousCommit`. A clean DevOps check from the restarted process marks it verified.
   - **`Security: …` (details in `report.security`):** tell the owner what was found. Do not revert changed code, close ports or re-enable the tool guard without their OK. `skipped` lists what could not be checked; say so instead of calling it fine.
   - **Disk/Logs growing:** prune old files in `~/.paila/captures` and `~/.paila/uploads` (>7d or >100 MB) and rotate all `~/.paila/logs/*.log` (>1 MB, keeps the last 512 KB). The check also runs daily and low-disk (<2 GB free) cleanup tiers, see `docs/ARCHITECTURE.md`.
   - **Local ADB (off by default):** loopback ADB checks, Android housekeeping, and BMS reboots only run when `PAILA_ADB_ENABLED=1` (`bootstrap.sh --adb`). When disabled, `report.adb.status` is `disabled` (normal, not a fault). When enabled and disconnected, reconnect via `paila-adb connect 127.0.0.1:5555` (with `TMPDIR=/data/data/com.termux/files/usr/tmp`).
   - **Auto-start & battery exemption (Termux):** verify `~/.termux/boot/start-paila.sh` exists, **Termux:Boot** has been opened once manually, and **Termux**, **Termux:Boot**, and **PAILA Bridge** are exempted from battery optimization (unrestricted background) so the brain restarts automatically after reboot or battery drain.
   - **Stuck orders / repeated timeouts:** summarize root cause and recommend or trigger a clean restart (`phone_device_reboot` requires Tier-2 owner approval).
4. Reply with a concise health summary: what was checked, what was auto-fixed/optimized, and any remaining owner action.
