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
   - **Repo behind `origin/main`:** fast-forward cleanly (only when no other order is running) and run `termux-fix-shebang` on Termux scripts.
   - **Disk/Logs growing:** prune old files in `~/.paila/captures` and `~/.paila/uploads` (>7d or >100 MB) and rotate `~/.paila/logs/brain.log` (>5 MB).
   - **Local ADB disconnected:** reconnect `paila-adb connect 127.0.0.1:5555` (with `TMPDIR=/data/data/com.termux/files/usr/tmp`).
   - **Stuck orders / repeated timeouts:** summarize root cause and recommend or trigger a clean restart (`phone_device_reboot` requires Tier-2 owner approval).
4. Reply with a concise health summary: what was checked, what was auto-fixed/optimized, and any remaining owner action.
