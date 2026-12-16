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

# On Termux (Android), best-effort ensure local loopback ADB stays pinned to TCP 5555 on every daemon start.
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

child_pid=""
cleanup() {
  if [ -n "$child_pid" ] && kill -0 "$child_pid" 2>/dev/null; then
    kill -TERM "$child_pid" 2>/dev/null || true
    wait "$child_pid" 2>/dev/null || true
  fi
  exit 0
}
trap cleanup INT TERM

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
  if [ $((SECONDS - start_ts)) -ge 60 ]; then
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
