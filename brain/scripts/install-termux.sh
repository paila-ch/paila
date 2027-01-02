#!/usr/bin/env bash
# Idempotent installer for PAILA Brain on its dedicated smartphone
# (Termux ARM64 or Pixel Android 15+ AVF Linux Terminal).
set -euo pipefail

PAILA_HOME="${PAILA_HOME:-$HOME/.paila}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

echo "[paila-install] Checking Node.js >= 22..."
if ! command -v node >/dev/null 2>&1; then
  echo "[paila-install] Node.js not found. On Termux run: pkg install nodejs-lts" >&2
  echo "[paila-install] On AVF Debian Linux run: sudo apt install nodejs" >&2
  exit 1
fi

NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
if [ "$NODE_MAJOR" -lt 22 ]; then
  echo "[paila-install] Node.js $NODE_MAJOR detected; Node 22+ is required." >&2
  exit 1
fi

mkdir -p "$PAILA_HOME/state" "$PAILA_HOME/logs"
chmod 700 "$PAILA_HOME" "$PAILA_HOME/state" "$PAILA_HOME/logs"

ENV_FILE="$PAILA_HOME/paila.env"
if [ ! -f "$ENV_FILE" ]; then
  cat >"$ENV_FILE" <<EOF
# PAILA On-Phone Brain Configuration (fill in tokens from PAILA Bridge app)
PAILA_BRIDGE_URL=http://127.0.0.1:8765
PAILA_BRIDGE_TOKEN=
PAILA_STATE_DIR=$PAILA_HOME/state
PAILA_WAKE_WORD=paila
PAILA_POCKET_INTERVAL_MS=60000
PAILA_DOCKED_INTERVAL_MS=15000
PAILA_CHARGE_CAP_ALERT_PCT=90
PAILA_SIP_ENABLED=false
# PAILA_BRIEFING_TIME=08:00
# PAILA_BRIEFING_TIMEZONE=Europe/Zurich
EOF
  chmod 600 "$ENV_FILE"
  echo "[paila-install] Created $ENV_FILE (fill in PAILA_BRIDGE_TOKEN from PAILA Bridge app)."
else
  echo "[paila-install] Keeping existing $ENV_FILE."
fi

echo "[paila-install] Running smoke test..."
(cd "$REPO_ROOT" && PAILA_ENV_FILE="$ENV_FILE" bash "$REPO_ROOT/brain/scripts/run-brain.sh" --status >/dev/null)

echo "[paila-install] Done!"
echo "  Run once:   $REPO_ROOT/brain/scripts/run-brain.sh --once"
echo "  Run daemon: $REPO_ROOT/brain/scripts/run-brain.sh --daemon"
echo "  Termux boot: create ~/.termux/boot/start-paila.sh running: exec \"$REPO_ROOT/brain/scripts/run-brain.sh\" --daemon"
