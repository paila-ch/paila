#!/usr/bin/env bash
# One-command idempotent bootstrapper for PAILA Brain on its dedicated smartphone
# (Termux ARM64 or Pixel Android 15+ AVF Linux / Debian / Ubuntu).
set -euo pipefail

PAILA_HOME="${PAILA_HOME:-$HOME/.paila}"
ENV_FILE="${PAILA_ENV_FILE:-$PAILA_HOME/paila.env}"
REPO_URL="${PAILA_REPO_URL:-https://github.com/paila-ch/paila.git}"
INSTALL_DIR="${PAILA_INSTALL_DIR:-$PAILA_HOME/paila}"

BRIDGE_TOKEN=""
TELEGRAM_TOKEN=""
GEMINI_KEY=""
RUNNER_BACKEND=""
SETUP_BOOT=1
SETUP_MCP=1
SETUP_ADB=0
START_DAEMON=0
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: bootstrap.sh [options]
  --bridge-token <tok>    Set PAILA_BRIDGE_TOKEN in paila.env
  --telegram-token <tok>  Set PAILA_TELEGRAM_BOT_TOKEN in paila.env
  --gemini-key <key>      Set PAILA_GEMINI_API_KEY in paila.env (zero-agy API mode)
  --runner <auto|agy|http> Set PAILA_RUNNER backend (default: auto)
  --no-boot               Skip Termux:Boot auto-start script creation
  --no-mcp                Skip registering paila-phone in ~/.gemini/config/mcp_config.json
  --adb                   Install Termux android-tools (adb), paila-adb helper, and set PAILA_ADB_ENABLED=1
  --no-adb                Keep ADB disabled (default; kept for compatibility)
  --start                 Start PAILA Brain daemon in background after setup
  --dry-run               Print actions without modifying the system
  -h, --help              Show this help
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --bridge-token)
      BRIDGE_TOKEN="${2:-}"
      shift 2
      ;;
    --bridge-token=*)
      BRIDGE_TOKEN="${1#*=}"
      shift
      ;;
    --telegram-token)
      TELEGRAM_TOKEN="${2:-}"
      shift 2
      ;;
    --telegram-token=*)
      TELEGRAM_TOKEN="${1#*=}"
      shift
      ;;
    --gemini-key)
      GEMINI_KEY="${2:-}"
      shift 2
      ;;
    --gemini-key=*)
      GEMINI_KEY="${1#*=}"
      shift
      ;;
    --runner)
      RUNNER_BACKEND="${2:-}"
      shift 2
      ;;
    --runner=*)
      RUNNER_BACKEND="${1#*=}"
      shift
      ;;
    --no-boot)
      SETUP_BOOT=0
      shift
      ;;
    --no-mcp)
      SETUP_MCP=0
      shift
      ;;
    --adb)
      SETUP_ADB=1
      shift
      ;;
    --no-adb)
      SETUP_ADB=0
      shift
      ;;
    --start)
      START_DAEMON=1
      shift
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[paila-bootstrap] Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [ -n "$RUNNER_BACKEND" ] && [[ "$RUNNER_BACKEND" != "auto" && "$RUNNER_BACKEND" != "agy" && "$RUNNER_BACKEND" != "http" ]]; then
  echo "[paila-bootstrap] Invalid --runner value: $RUNNER_BACKEND (expected auto, agy, or http)" >&2
  exit 2
fi

is_termux() {
  [ -n "${TERMUX_VERSION:-}" ] || [ -d "/data/data/com.termux/files/usr" ]
}

run_cmd() {
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] $*"
    return 0
  fi
  # </dev/null: under `curl | bash` the script itself is stdin; pkg/apt/git must not eat it.
  "$@" </dev/null
}

# Detect if we are already running inside a cloned PAILA repo
SCRIPT_PATH="${BASH_SOURCE[0]:-}"
REPO_ROOT=""
if [ -n "$SCRIPT_PATH" ] && [ -f "$SCRIPT_PATH" ]; then
  CANDIDATE_ROOT="$(cd "$(dirname "$SCRIPT_PATH")/../.." 2>/dev/null && pwd || true)"
  if [ -n "$CANDIDATE_ROOT" ] && [ -f "$CANDIDATE_ROOT/brain/src/index.mjs" ]; then
    REPO_ROOT="$CANDIDATE_ROOT"
  fi
fi

ensure_deps() {
  local need_node=0
  local need_git=0
  local need_adb=0

  if ! command -v node >/dev/null 2>&1; then
    need_node=1
  else
    local major
    major="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
    if [ "$major" -lt 22 ]; then
      need_node=1
    fi
  fi

  if [ -z "$REPO_ROOT" ] && ! command -v git >/dev/null 2>&1; then
    need_git=1
  fi

  if is_termux && [ "$SETUP_ADB" -eq 1 ] && ! command -v adb >/dev/null 2>&1; then
    need_adb=1
  fi

  if [ "$need_node" -eq 0 ] && [ "$need_git" -eq 0 ] && [ "$need_adb" -eq 0 ]; then
    echo "[paila-bootstrap] Node.js 22+ is ready."
    return 0
  fi

  if is_termux; then
    echo "[paila-bootstrap] Installing missing Termux packages..."
    run_cmd pkg update -y
    local pkgs=()
    [ "$need_node" -eq 1 ] && pkgs+=(nodejs-lts)
    [ "$need_git" -eq 1 ] && pkgs+=(git)
    [ "$need_adb" -eq 1 ] && pkgs+=(android-tools)
    if [ "${#pkgs[@]}" -gt 0 ]; then
      run_cmd pkg install -y "${pkgs[@]}"
    fi
  elif command -v apt-get >/dev/null 2>&1; then
    echo "[paila-bootstrap] Installing missing Debian/Ubuntu packages..."
    local pkgs=()
    [ "$need_node" -eq 1 ] && pkgs+=(nodejs)
    [ "$need_git" -eq 1 ] && pkgs+=(git)
    if [ "${#pkgs[@]}" -gt 0 ]; then
      if [ "$(id -u)" -eq 0 ]; then
        run_cmd apt-get update -y
        run_cmd apt-get install -y "${pkgs[@]}"
      else
        run_cmd sudo apt-get update -y
        run_cmd sudo apt-get install -y "${pkgs[@]}"
      fi
    fi
  else
    echo "[paila-bootstrap] Please install Node.js 22+ (and git) manually for this OS." >&2
    exit 1
  fi
}

ensure_repo() {
  if [ -n "$REPO_ROOT" ]; then
    echo "[paila-bootstrap] Using existing PAILA repo at $REPO_ROOT"
    return 0
  fi
  REPO_ROOT="$INSTALL_DIR"
  if [ -d "$REPO_ROOT/.git" ]; then
    echo "[paila-bootstrap] Updating PAILA repo in $REPO_ROOT..."
    run_cmd git -C "$REPO_ROOT" pull --ff-only
  else
    echo "[paila-bootstrap] Cloning PAILA into $REPO_ROOT..."
    run_cmd mkdir -p "$(dirname "$REPO_ROOT")"
    run_cmd git clone --depth 1 "$REPO_URL" "$REPO_ROOT"
  fi
}

upsert_env_key() {
  local file="$1"
  local key="$2"
  local val="$3"
  [ -z "$val" ] && return 0
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] set $key in $file"
    return 0
  fi
  # run-brain.sh only strips surrounding quotes (no shell unescaping), so reject
  # characters it cannot round-trip instead of writing a corrupted value.
  if [[ "$val" == *$'\n'* || "$val" == *$'\r'* || "$val" == *"'"* ]]; then
    echo "[paila-bootstrap] Refusing value for $key containing newlines or single quotes" >&2
    exit 2
  fi
  local tmp="${file}.tmp.$$"
  if [ -f "$file" ]; then
    awk -v k="$key" 'index($0, k "=") != 1 { print }' "$file" >"$tmp"
  else
    : >"$tmp"
  fi
  printf "%s='%s'\n" "$key" "$val" >>"$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$file"
}

write_env() {
  run_cmd mkdir -p "$PAILA_HOME/state" "$PAILA_HOME/logs"
  run_cmd chmod 700 "$PAILA_HOME" "$PAILA_HOME/state" "$PAILA_HOME/logs"

  if [ ! -f "$ENV_FILE" ]; then
    if [ "$DRY_RUN" -eq 1 ]; then
      echo "[dry-run] create base $ENV_FILE"
    else
      cat >"$ENV_FILE" <<EOF
# PAILA On-Phone Brain Configuration (managed by bootstrap.sh)
PAILA_BRIDGE_URL=http://127.0.0.1:8765
PAILA_BRIDGE_TOKEN=
PAILA_STATE_DIR=$PAILA_HOME/state
PAILA_WAKE_WORD=paila
PAILA_POCKET_INTERVAL_MS=60000
PAILA_DOCKED_INTERVAL_MS=15000
PAILA_CHARGE_CAP_ALERT_PCT=90
PAILA_SIP_ENABLED=false
PAILA_RUNNER=auto
# PAILA_BRIEFING_TIME=08:00
# PAILA_BRIEFING_TIMEZONE=Europe/Zurich
EOF
      chmod 600 "$ENV_FILE"
    fi
  fi

  upsert_env_key "$ENV_FILE" "PAILA_BRIDGE_TOKEN" "$BRIDGE_TOKEN"
  upsert_env_key "$ENV_FILE" "PAILA_TELEGRAM_BOT_TOKEN" "$TELEGRAM_TOKEN"
  upsert_env_key "$ENV_FILE" "PAILA_GEMINI_API_KEY" "$GEMINI_KEY"
  upsert_env_key "$ENV_FILE" "PAILA_RUNNER" "$RUNNER_BACKEND"
  if [ "$SETUP_ADB" -eq 1 ]; then
    upsert_env_key "$ENV_FILE" "PAILA_ADB_ENABLED" "1"
  fi
}

configure_termux_boot() {
  [ "$SETUP_BOOT" -eq 1 ] || return 0
  if ! is_termux; then
    return 0
  fi
  local boot_dir="$HOME/.termux/boot"
  local boot_script="$boot_dir/start-paila.sh"
  echo "[paila-bootstrap] Configuring Termux:Boot auto-start at $boot_script..."
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] write $boot_script"
    return 0
  fi
  mkdir -p "$boot_dir"
  cat >"$boot_script" <<EOF
#!/data/data/com.termux/files/usr/bin/sh
termux-wake-lock >/dev/null 2>&1 || true
exec /data/data/com.termux/files/usr/bin/bash "$REPO_ROOT/brain/scripts/run-brain.sh" --daemon >>"$PAILA_HOME/logs/brain.log" 2>&1
EOF
  chmod 700 "$boot_script"
}

configure_agy_mcp() {
  [ "$SETUP_MCP" -eq 1 ] || return 0
  local mcp_config="${PAILA_MCP_CONFIG_PATH:-$HOME/.gemini/config/mcp_config.json}"
  local stdio_script="$REPO_ROOT/bridge-client/src/mcp-stdio.mjs"
  local node_bin
  node_bin="$(command -v node || echo node)"
  echo "[paila-bootstrap] Registering global paila-phone MCP server in $mcp_config..."
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] merge paila-phone -> $mcp_config ($node_bin $stdio_script)"
    return 0
  fi
  "$node_bin" - "$mcp_config" "$node_bin" "$stdio_script" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const [cfgPath, nodeBin, stdioScript] = process.argv.slice(2);
fs.mkdirSync(path.dirname(cfgPath), { recursive: true, mode: 0o700 });
const isObj = (v) => Boolean(v) && typeof v === 'object' && !Array.isArray(v);
// Never clobber an existing config we cannot parse: it holds the user's other MCP servers.
const skip = (why) => {
  process.stderr.write(`[paila-bootstrap] WARNING: ${why}; leaving ${cfgPath} untouched, paila-phone not registered.\n`);
  process.exit(0);
};
let doc = {};
if (fs.existsSync(cfgPath)) {
  let raw;
  try {
    raw = fs.readFileSync(cfgPath, 'utf8').trim();
  } catch (err) {
    skip(`cannot read existing config (${err.message})`);
  }
  if (raw) {
    try {
      doc = JSON.parse(raw);
    } catch {
      skip('existing config is not valid JSON');
    }
    if (!isObj(doc)) skip('existing config is not a JSON object');
  }
}
if (doc.mcpServers === undefined || doc.mcpServers === null) {
  doc.mcpServers = {};
} else if (!isObj(doc.mcpServers)) {
  skip('existing mcpServers is not a JSON object');
}
doc.mcpServers['paila-phone'] = {
  command: nodeBin,
  args: [stdioScript],
};
const tmp = `${cfgPath}.tmp.${process.pid}`;
fs.writeFileSync(tmp, JSON.stringify(doc, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
fs.renameSync(tmp, cfgPath);
NODE
}

configure_tool_guard() {
  [ "$SETUP_MCP" -eq 1 ] || return 0
  # Next to mcp_config.json: agy reads both from the same directory.
  local hooks_config
  hooks_config="$(dirname "${PAILA_MCP_CONFIG_PATH:-$HOME/.gemini/config/mcp_config.json}")/hooks.json"
  echo "[paila-bootstrap] Registering agy tool guard in $hooks_config..."
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] merge paila-tool-guard -> $hooks_config"
    return 0
  fi
  node "$REPO_ROOT/brain/src/tool-guard-hook.mjs" --install "$hooks_config"
}

configure_paila_adb() {
  [ "$SETUP_ADB" -eq 1 ] || return 0
  is_termux || return 0
  local helper_bin="${PREFIX:-/data/data/com.termux/files/usr}/bin/paila-adb"
  echo "[paila-bootstrap] Configuring local self-ADB helper ($helper_bin)..."
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] write $helper_bin"
    return 0
  fi
  cat >"$helper_bin" <<'HELPER'
#!/data/data/com.termux/files/usr/bin/bash
set -e
export HOME="${HOME:-/data/data/com.termux/files/home}"
export TMPDIR="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
export PATH="/data/data/com.termux/files/usr/bin:$PATH"
if ! adb devices 2>/dev/null | grep -q "	device$"; then
  PORT="${PAILA_ADB_PORT:-}"
  if [ -n "$PORT" ]; then
    adb connect "127.0.0.1:$PORT" >/dev/null 2>&1 || true
  else
    adb connect 127.0.0.1:5555 >/dev/null 2>&1 || true
  fi
fi
exec adb "$@"
HELPER
  chmod 755 "$helper_bin"
}

ensure_deps
ensure_repo
write_env
configure_termux_boot
configure_paila_adb
configure_agy_mcp
configure_tool_guard

if [ "$DRY_RUN" -eq 0 ]; then
  echo "[paila-bootstrap] Running smoke test..."
  (cd "$REPO_ROOT" && PAILA_ENV_FILE="$ENV_FILE" bash "$REPO_ROOT/brain/scripts/run-brain.sh" --status </dev/null >/dev/null)
fi

if [ "$START_DAEMON" -eq 1 ]; then
  echo "[paila-bootstrap] Starting PAILA Brain daemon in background..."
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "[dry-run] nohup bash $REPO_ROOT/brain/scripts/run-brain.sh --daemon >>$PAILA_HOME/logs/brain.log 2>&1 &"
  else
    nohup bash "$REPO_ROOT/brain/scripts/run-brain.sh" --daemon >>"$PAILA_HOME/logs/brain.log" 2>&1 &
  fi
fi

echo "[paila-bootstrap] Done!"
echo "  Config:     $ENV_FILE"
echo "  Run daemon: $REPO_ROOT/brain/scripts/run-brain.sh --daemon"
echo "  Next:       Open PAILA app -> Settings to scan Telegram pairing link or check Brain status."
