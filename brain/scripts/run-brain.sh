#!/usr/bin/env bash
# Launcher for PAILA Brain with safe environment loading and bounded restart backoff.
set -euo pipefail

PAILA_HOME="${PAILA_HOME:-$HOME/.paila}"
ENV_FILE="${PAILA_ENV_FILE:-$PAILA_HOME/paila.env}"
SOURCE_PATH="${BASH_SOURCE[0]}"
while [ -L "$SOURCE_PATH" ]; do
  LINK_DIR="$(cd -P "$(dirname "$SOURCE_PATH")" && pwd)"
  SOURCE_PATH="$(readlink "$SOURCE_PATH")"
  [[ "$SOURCE_PATH" != /* ]] && SOURCE_PATH="$LINK_DIR/$SOURCE_PATH"
done
SCRIPT_DIR="$(cd -P "$(dirname "$SOURCE_PATH")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

load_env_file() {
  local file="$1"
  local line key val
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    [[ "$line" =~ ^[[:space:]]*$ ]] && continue
    [[ "$line" =~ ^[[:space:]]*# ]] && continue
    line="${line#"${line%%[![:space:]]*}"}"
    [[ "$line" == export[[:space:]]* ]] && line="${line#export}" && line="${line#"${line%%[![:space:]]*}"}"
    [[ "$line" != *=* ]] && continue
    key="${line%%=*}"
    val="${line#*=}"
    key="${key%"${key##*[![:space:]]}"}"
    [[ ! "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] && continue
    if [[ "$val" =~ ^\"(.*)\"$ ]]; then
      val="${BASH_REMATCH[1]}"
    elif [[ "$val" =~ ^\'(.*)\'$ ]]; then
      val="${BASH_REMATCH[1]}"
    fi
    if [[ "$val" == "\$HOME/"* ]]; then
      val="${HOME}/${val#\$HOME/}"
    elif [[ "$val" == "~/"* ]]; then
      val="${HOME}/${val#\~/}"
    fi
    export "$key=$val"
  done <"$file"
}

if [ -f "$ENV_FILE" ]; then
  load_env_file "$ENV_FILE"
fi

is_daemon=0
for arg in "$@"; do
  if [ "$arg" = "--daemon" ]; then
    is_daemon=1
    break
  fi
done

if [ "$is_daemon" -eq 0 ]; then
  exec node "$REPO_ROOT/brain/src/index.mjs" "$@"
fi

# On Termux (Android), only enable local loopback ADB on TCP 5555 when opted in via PAILA_ADB_ENABLED=1.
if [ "${PAILA_ADB_ENABLED:-0}" = "1" ] || [ "${PAILA_ADB_ENABLED:-}" = "true" ]; then
  if [ -d "/data/data/com.termux/files/usr" ] && command -v adb >/dev/null 2>&1; then
    export TMPDIR="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
    (
      adb connect 127.0.0.1:5555 >/dev/null 2>&1 || true
      if ! adb devices 2>/dev/null | grep -q "127.0.0.1:5555	device$"; then
        if adb devices 2>/dev/null | grep -q "	device$"; then
          adb tcpip 5555 >/dev/null 2>&1 || true
          sleep 1
          adb connect 127.0.0.1:5555 >/dev/null 2>&1 || true
        fi
      fi
    ) </dev/null >/dev/null 2>&1 &
  fi
fi

child_pid=""
cleanup() {
  if [ -n "$child_pid" ] && kill -0 "$child_pid" 2>/dev/null; then
    kill -TERM "$child_pid" 2>/dev/null || true
    wait "$child_pid" 2>/dev/null || true
  fi
  exit 0
}
trap cleanup INT TERM

# Tells Brain that exit code 75 will be answered with a restart.
export PAILA_BRAIN_SUPERVISED=1

backoff=2
max_backoff=60
while true; do
  start_ts=$SECONDS
  node "$REPO_ROOT/brain/src/index.mjs" "$@" &
  child_pid=$!
  rc=0
  wait "$child_pid" || rc=$?
  child_pid=""
  if [ "$rc" -eq 0 ]; then
    exit 0
  fi
  if [ "$rc" -eq 75 ]; then
    # EX_TEMPFAIL: intentional restart (e.g. after applying an upgrade); skip crash rollback and backoff.
    echo "[paila-brain] restart requested (exit 75); restarting immediately..." >&2
    backoff=2
    continue
  fi
  # A/B slot crash-loop rollback: if Brain crashes within 15s of starting on a freshly installed,
  # not-yet-verified upgrade (HEAD == lastInstalledCommit, pendingVerification), roll back to previousCommit.
  # The upgrade only goes live on the next daemon restart, so this is keyed on verification, not install age.
  run_secs=$((SECONDS - start_ts))
  STATE_DIR="${PAILA_STATE_DIR:-$PAILA_HOME/state}"
  UPGRADE_STATE="$STATE_DIR/upgrade-state.json"
  if [ "$run_secs" -lt 15 ] && [ -f "$UPGRADE_STATE" ] && [ -e "$REPO_ROOT/.git" ]; then
    head_sha="$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || true)"
    prev_sha="$(node -e '
      const fs = require("fs");
      try {
        const s = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
        const head = String(process.argv[2] || "");
        if (
          s.lastDecision === "install" &&
          s.pendingVerification === true &&
          !s.startupRolledBack &&
          head &&
          s.lastInstalledCommit === head &&
          s.previousCommit &&
          /^[0-9a-f]{7,40}$/i.test(s.previousCommit)
        ) {
          process.stdout.write(s.previousCommit);
        }
      } catch {}
    ' "$UPGRADE_STATE" "$head_sha" 2>/dev/null || true)"
    if [ -n "$prev_sha" ]; then
      echo "[paila-brain] startup crash (${run_secs}s) after recent upgrade — rolling back to ${prev_sha}..." >&2
      if git -C "$REPO_ROOT" reset --hard "$prev_sha" >/dev/null 2>&1; then
        if [ -x /data/data/com.termux/files/usr/bin/termux-fix-shebang ]; then
          termux-fix-shebang "$REPO_ROOT/brain/scripts/run-brain.sh" "$REPO_ROOT/brain/scripts/bootstrap.sh" >/dev/null 2>&1 || true
        fi
        node -e '
          const fs = require("fs");
          const crypto = require("crypto");
          try {
            const p = process.argv[1];
            const s = JSON.parse(fs.readFileSync(p, "utf8"));
            const nowMs = Date.now();
            s.startupRolledBack = true;
            s.pendingVerification = false;
            s.lastDecision = "reject";
            s.lastReason = "Auto-rolled back by run-brain.sh after startup crash";
            s.lastReviewedAtMs = nowMs;
            s.lastReviewedAt = new Date(nowMs).toISOString();
            const tmp = `${p}.tmp.${process.pid}.${crypto.randomBytes(4).toString("hex")}`;
            fs.writeFileSync(tmp, JSON.stringify(s, null, 2) + "\n", { mode: 0o600 });
            fs.renameSync(tmp, p);
          } catch {}
        ' "$UPGRADE_STATE" 2>/dev/null || true
      fi
    fi
  fi
  if [ "$run_secs" -ge 60 ]; then
    backoff=2
  fi
  echo "[paila-brain] exited unexpectedly; restarting in ${backoff}s..." >&2
  sleep "$backoff" &
  child_pid=$!
  wait "$child_pid" || true
  child_pid=""
  backoff=$((backoff * 2))
  if [ "$backoff" -gt "$max_backoff" ]; then
    backoff="$max_backoff"
  fi
done
