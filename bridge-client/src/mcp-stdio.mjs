#!/usr/bin/env node
/**
 * Zero-dependency MCP stdio-to-HTTP proxy for PAILA Hardware Bridge & Brain Meta-Interfaces.
 * - Forwards all `phone_*` tools to `io.paila.bridge` (http://127.0.0.1:8765/mcp).
 * - Auto-materializes `imageBase64` / `audioBase64` payloads into `~/.paila/captures/`
 *   and injects `savedPath` so agents can inspect images with vision or attach them cleanly.
 * - Exposes Brain-level Meta-Interfaces (`paila_google_gmail_send`, `paila_google_api`,
 *   `paila_telegram_send`) backed by the local Companion API (http://127.0.0.1:8780).
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';

const DEFAULT_BRIDGE_URL = 'http://127.0.0.1:8765';
const DEFAULT_COMPANION_URL = 'http://127.0.0.1:8780';
const DEFAULT_TIMEOUT_MS = 45_000;
let captureSeq = 0;

/**
 * Tools that ingest external/untrusted content (screen text, notifications, SMS, camera, NFC, audio,
 * clipboard, content providers, received media names, Wi-Fi SSIDs, and BLE device names).
 * `phone.batch` is checked per sub-call.
 * Once an MCP stdio session reads from any of these tools, subsequent tool calls in the same
 * session are tainted (`_meta.source = 'untrusted'`) so PolicyGate requires owner approval for
 * non-Tier-0 actions.
 */
export const UNTRUSTED_DATA_TOOLS = new Set([
  'phone.ui_dump',
  'phone.screen_capture',
  'phone.notifications_list',
  'phone.sms_list',
  'phone.camera_snap',
  'phone.observe',
  'phone.content_query',
  'phone.clipboard',
  'phone.media_list',
  'phone.network_info',
  'phone.ble_scan',
  'phone.nfc_last',
  'phone.audio_record',
]);

function readsUntrustedData(toolName, args) {
  if (UNTRUSTED_DATA_TOOLS.has(toolName)) return true;
  return toolName === 'phone.batch'
    && Array.isArray(args?.calls)
    && args.calls.some((call) => UNTRUSTED_DATA_TOOLS.has(String(call?.tool ?? '').trim()));
}

const BRAIN_META_TOOLS = [
  {
    name: 'paila_google_gmail_send',
    description:
      'META-INTERFACE: Send an email (with optional local file attachments such as camera photos or audio recordings from savedPath) using PAILA\'s own connected Google account.',
    inputSchema: {
      type: 'object',
      properties: {
        to: { type: 'string', description: 'Recipient email address(es)' },
        subject: { type: 'string', description: 'Email subject line' },
        body: { type: 'string', description: 'Plain-text email body' },
        attachmentPaths: {
          type: 'array',
          items: { type: 'string' },
          description: 'Optional local file paths (e.g. savedPath from phone_camera_snap or phone_audio_record)',
        },
      },
      required: ['to', 'subject', 'body'],
    },
  },
  {
    name: 'paila_google_api',
    description:
      'META-INTERFACE: Universal authenticated Google Workspace REST client for PAILA\'s own Google account (Gmail, Calendar, Drive, Contacts, Tasks). Only https://*.googleapis.com URLs are allowed.',
    inputSchema: {
      type: 'object',
      properties: {
        url: { type: 'string', description: 'Full https://*.googleapis.com/... URL' },
        method: { type: 'string', description: 'HTTP method: GET, POST, PUT, PATCH, DELETE (default GET)' },
        body: { type: 'object', description: 'Optional JSON request body' },
      },
      required: ['url'],
    },
  },
  {
    name: 'paila_telegram_send',
    description:
      'META-INTERFACE: Send a text message, photo (photoPath), or audio/document file (documentPath) directly to the paired Telegram owner chat, or a text message to a paired helper (recipient) when the owner directly asked for it.',
    inputSchema: {
      type: 'object',
      properties: {
        recipient: { type: 'string', description: 'Optional paired helper name (text only); omit for the owner chat' },
        text: { type: 'string', description: 'Text message or caption' },
        photoPath: { type: 'string', description: 'Optional local image path (e.g. savedPath from phone_camera_snap)' },
        documentPath: { type: 'string', description: 'Optional local audio/document path (e.g. savedPath from phone_audio_record)' },
        caption: { type: 'string', description: 'Optional caption for photo/document' },
      },
    },
  },
  {
    name: 'paila_devops_check',
    description:
      'META-INTERFACE: Run PAILA Self-DevOps & Self-Optimization check (hardware, battery, disk/log pruning, local ADB 5555, MCP registration, Google/Telegram, and optional git auto-update).',
    inputSchema: {
      type: 'object',
      properties: {
        applyUpdates: { type: 'boolean', description: 'Fast-forward ~/paila from origin/main if clean and idle (default false)' },
        pruneArtifacts: { type: 'boolean', description: 'Prune old captures/uploads and rotate large logs (default true)' },
      },
    },
  },
  {
    name: 'paila_skills_manage',
    description:
      'META-INTERFACE: List, activate, or deactivate PAILA skills and variant packs (everyday, care, home, field, meta).',
    inputSchema: {
      type: 'object',
      properties: {
        action: { type: 'string', description: 'list | toggle | variant (default list)' },
        skillId: { type: 'string', description: 'Skill ID when action=toggle' },
        variant: { type: 'string', description: 'Variant name when action=variant (everyday|care|home|field|meta)' },
        enabled: { type: 'boolean', description: 'true to activate, false to deactivate' },
      },
    },
  },
];

const BRAIN_META_ROUTES = new Map([
  ['paila_google_gmail_send', '/tools/google/gmail/send'],
  ['paila_google_api', '/tools/google/api'],
  ['paila_telegram_send', '/tools/telegram/send'],
  ['paila_devops_check', '/devops/run'],
  ['paila_skills_manage', '/skills'],
]);

/**
 * Antigravity (`agy`) requires MCP tool names to match `^[a-zA-Z0-9_-]{1,64}$`
 * (dots like `phone.device_status` are rejected). Map dotted Bridge names to
 * underscores on `tools/list` and map back on `tools/call`.
 */
export function sanitizeMcpToolName(rawName) {
  return String(rawName || '').replace(/[^a-zA-Z0-9_-]/g, '_');
}

export function resolveBridgeToolName(exposedName, nameMap = null) {
  const clean = String(exposedName || '');
  if (nameMap && nameMap.has(clean)) {
    return nameMap.get(clean);
  }
  if (clean.startsWith('phone_') && !clean.includes('.')) {
    return `phone.${clean.slice('phone_'.length)}`;
  }
  return clean;
}

export function parseEnvFile(filePath) {
  if (!filePath || !fs.existsSync(filePath)) return {};
  const out = {};
  const raw = fs.readFileSync(filePath, 'utf8');
  for (const rawLine of raw.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const stripped = line.startsWith('export ') ? line.slice('export '.length).trim() : line;
    const eq = stripped.indexOf('=');
    if (eq <= 0) continue;
    const key = stripped.slice(0, eq).trim();
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
    let val = stripped.slice(eq + 1).trim();
    if ((val.startsWith("'") && val.endsWith("'")) || (val.startsWith('"') && val.endsWith('"'))) {
      val = val.slice(1, -1);
    }
    out[key] = val;
  }
  return out;
}

export function resolveBridgeConfig({ env = process.env } = {}) {
  const pailaHome = env.PAILA_HOME || path.join(os.homedir(), '.paila');
  const envFile = env.PAILA_ENV_FILE || path.join(pailaHome, 'paila.env');
  const fileVars = parseEnvFile(envFile);

  const rawUrl = String(env.PAILA_BRIDGE_URL || fileVars.PAILA_BRIDGE_URL || DEFAULT_BRIDGE_URL).trim();
  const parsed = new URL(rawUrl);
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new TypeError(`PAILA_BRIDGE_URL must use http: or https:, got "${rawUrl}"`);
  }
  const bridgeUrl = parsed.toString().replace(/\/+$/, '');
  const rawCompanionUrl = String(env.PAILA_COMPANION_URL || fileVars.PAILA_COMPANION_URL || DEFAULT_COMPANION_URL).trim();
  const parsedCompanion = new URL(rawCompanionUrl);
  if (parsedCompanion.protocol !== 'http:' && parsedCompanion.protocol !== 'https:') {
    throw new TypeError(`PAILA_COMPANION_URL must use http: or https:, got "${rawCompanionUrl}"`);
  }
  const companionUrl = parsedCompanion.toString().replace(/\/+$/, '');
  const bridgeToken = String(env.PAILA_BRIDGE_TOKEN || fileVars.PAILA_BRIDGE_TOKEN || '').trim();
  const timeoutMs = Math.max(1_000, Number(env.PAILA_MCP_TIMEOUT_MS || DEFAULT_TIMEOUT_MS) || DEFAULT_TIMEOUT_MS);
  const capturesDir = env.PAILA_CAPTURES_DIR || path.join(pailaHome, 'captures');

  return { bridgeUrl, companionUrl, bridgeToken, timeoutMs, envFile, capturesDir };
}

function materializeMediaInObject(obj, capturesDir, prefix = 'capture') {
  if (!obj || typeof obj !== 'object') return false;
  if (Array.isArray(obj)) {
    let changed = false;
    obj.forEach((item, idx) => {
      if (materializeMediaInObject(item, capturesDir, `${prefix}-${idx}`)) changed = true;
    });
    return changed;
  }
  let changed = false;
  const saveField = (field, ext, label) => {
    if (typeof obj[field] === 'string' && obj[field].length > 64) {
      try {
        fs.mkdirSync(capturesDir, { recursive: true, mode: 0o700 });
        const safeLabel = String(label || prefix).replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 32);
        captureSeq = (captureSeq + 1) % 1_000_000;
        const filename = `${Date.now()}-${captureSeq}-${safeLabel}.${ext}`;
        const outPath = path.join(capturesDir, filename);
        fs.writeFileSync(outPath, Buffer.from(obj[field], 'base64'), { mode: 0o600 });
        obj.savedPath = outPath;
        delete obj[field];
        obj.base64Omitted = true;
        changed = true;
      } catch {
        // Keep original payload if saving fails.
      }
    }
  };
  saveField('imageBase64', 'jpg', obj.lens || prefix);
  saveField('audioBase64', 'wav', 'mic');

  for (const [k, v] of Object.entries(obj)) {
    if (v && typeof v === 'object') {
      if (materializeMediaInObject(v, capturesDir, k)) changed = true;
    }
  }
  return changed;
}

function materializeMcpResponseMedia(parsed, capturesDir) {
  if (!capturesDir || !Array.isArray(parsed?.result?.content)) return parsed;
  let materializedInner = null;
  for (const item of parsed.result.content) {
    if (item?.type === 'text' && typeof item.text === 'string' && (item.text.includes('imageBase64') || item.text.includes('audioBase64'))) {
      try {
        const inner = JSON.parse(item.text);
        if (materializeMediaInObject(inner, capturesDir)) {
          item.text = JSON.stringify(inner);
          materializedInner = inner;
        }
      } catch {
        // Non-JSON text content; leave untouched.
      }
    }
  }
  if (materializedInner && parsed.result.structuredContent && typeof parsed.result.structuredContent === 'object') {
    parsed.result.structuredContent = materializedInner;
  }
  return parsed;
}

/** True when a paila_telegram_send call names anyone but the owner (same aliases as the Companion API). */
function targetsTelegramHelper(args) {
  return [args?.recipient, args?.helper, args?.chatId].some((value) => {
    const target = String(value ?? '').trim().toLowerCase();
    return target !== '' && target !== 'owner';
  });
}

async function callBrainMetaTool(msg, { companionUrl, bridgeToken, timeoutMs, fetchFn }) {
  const toolName = msg.params?.name;
  const args = msg.params?.arguments || {};
  let route = BRAIN_META_ROUTES.get(toolName);
  let method = 'POST';
  let payload = args;
  if (toolName === 'paila_skills_manage') {
    const action = String(args.action || 'list').trim().toLowerCase();
    const skillError = (message) => ({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        content: [{ type: 'text', text: JSON.stringify({ ok: false, error: message }) }],
        isError: true,
      },
    });
    if (action === 'toggle') {
      const skillId = String(args.skillId || '').trim();
      if (!skillId) return skillError('skillId is required when action=toggle');
      if (typeof args.enabled !== 'boolean') return skillError('enabled boolean is required when action=toggle');
      route = `/skills/${encodeURIComponent(skillId)}/toggle`;
      payload = { enabled: args.enabled };
    } else if (action === 'variant') {
      const variant = String(args.variant || '').trim();
      if (!variant) return skillError('variant is required when action=variant');
      if (typeof args.enabled !== 'boolean') return skillError('enabled boolean is required when action=variant');
      route = '/skills/variant';
      payload = { variant, enabled: args.enabled };
    } else if (action === 'list') {
      route = '/skills';
      method = 'GET';
      payload = null;
    } else {
      return skillError(`Unknown action: ${action} (expected list, toggle, or variant)`);
    }
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  timer.unref?.();
  try {
    const headers = { Accept: 'application/json' };
    if (payload !== null) headers['Content-Type'] = 'application/json';
    if (bridgeToken) headers.Authorization = `Bearer ${bridgeToken}`;
    const res = await fetchFn(`${companionUrl}${route}`, {
      method,
      headers,
      body: payload !== null ? JSON.stringify(payload) : undefined,
      signal: controller.signal,
    });
    const text = await res.text();
    let data;
    try {
      data = text ? JSON.parse(text) : { ok: res.ok };
    } catch {
      data = { ok: res.ok, raw: text };
    }
    return {
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        content: [{ type: 'text', text: JSON.stringify(data) }],
        isError: !res.ok || data?.ok === false,
      },
    };
  } catch (err) {
    return {
      jsonrpc: '2.0',
      id: msg.id,
      error: { code: -32000, message: `PAILA Brain meta-tool error: ${err?.message || err}` },
    };
  } finally {
    clearTimeout(timer);
  }
}

export async function forwardRpcMessage(
  msg,
  {
    bridgeUrl,
    companionUrl = DEFAULT_COMPANION_URL,
    bridgeToken,
    timeoutMs = DEFAULT_TIMEOUT_MS,
    capturesDir = '',
    fetchFn = fetch,
    nameMap = null,
    taintState = null,
    defaultSource = 'trusted',
  } = {}
) {
  if (!msg || typeof msg !== 'object' || Array.isArray(msg)) {
    return {
      jsonrpc: '2.0',
      id: null,
      error: { code: -32600, message: 'Invalid JSON-RPC request' },
    };
  }

  // Notifications have no id and must not receive a JSON-RPC response.
  if (msg.id === undefined) {
    return null;
  }

  if (msg.method === 'tools/call' && msg.params && BRAIN_META_ROUTES.has(msg.params.name)) {
    // Outside content must not be able to steer messages to third parties.
    const untrusted = taintState?.tainted || String(defaultSource || 'untrusted').trim().toLowerCase() !== 'trusted';
    if (msg.params.name === 'paila_telegram_send' && untrusted && targetsTelegramHelper(msg.params.arguments)) {
      return {
        jsonrpc: '2.0',
        id: msg.id,
        result: {
          content: [{
            type: 'text',
            text: JSON.stringify({
              ok: false,
              error: 'Not sent: this session has read untrusted content, so messages to helpers are blocked. Ask the owner to request the message again in a new order.',
            }),
          }],
          isError: true,
        },
      };
    }
    return callBrainMetaTool(msg, { companionUrl, bridgeToken, timeoutMs, fetchFn });
  }

  let outgoing = msg;
  let resolvedToolName = '';
  if (msg.method === 'tools/call' && msg.params && typeof msg.params.name === 'string') {
    const mappedName = resolveBridgeToolName(msg.params.name, nameMap);
    resolvedToolName = mappedName;
    const rawMeta = (msg.params._meta && typeof msg.params._meta === 'object' && !Array.isArray(msg.params._meta))
      ? msg.params._meta
      : {};
    const requestedSource = typeof rawMeta.source === 'string' && rawMeta.source.trim()
      ? rawMeta.source.trim().toLowerCase()
      : String(defaultSource || 'untrusted').trim().toLowerCase();
    // Never allow a tainted session to downgrade back to 'trusted'.
    const effectiveSource = (taintState?.tainted || requestedSource !== 'trusted') ? 'untrusted' : 'trusted';
    const nextMeta = { ...rawMeta, source: effectiveSource };
    outgoing = {
      ...msg,
      params: {
        ...msg.params,
        name: mappedName,
        _meta: nextMeta,
      },
    };
  }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  timer.unref?.();

  try {
    const headers = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
    };
    if (bridgeToken) {
      headers.Authorization = `Bearer ${bridgeToken}`;
    }
    const res = await fetchFn(`${bridgeUrl}/mcp`, {
      method: 'POST',
      headers,
      body: JSON.stringify(outgoing),
      signal: controller.signal,
    });
    const text = await res.text();
    let parsed = null;
    try {
      parsed = text ? JSON.parse(text) : null;
    } catch {
      parsed = null;
    }
    if (!res.ok) {
      const detail = parsed?.error?.message || parsed?.error || `HTTP ${res.status}`;
      return {
        jsonrpc: '2.0',
        id: msg.id,
        error: { code: -32000, message: `PAILA bridge error (${res.status}): ${detail}` },
      };
    }
    if (!parsed || typeof parsed !== 'object') {
      return {
        jsonrpc: '2.0',
        id: msg.id,
        error: { code: -32603, message: 'PAILA bridge returned invalid JSON' },
      };
    }
    if (msg.method === 'tools/list' && Array.isArray(parsed.result?.tools)) {
      const tools = parsed.result.tools.map((tool) => {
        if (!tool || typeof tool.name !== 'string') return tool;
        const safeName = sanitizeMcpToolName(tool.name);
        if (nameMap) nameMap.set(safeName, tool.name);
        return safeName === tool.name ? tool : { ...tool, name: safeName };
      });
      const existingNames = new Set(tools.map((t) => t?.name));
      for (const metaTool of BRAIN_META_TOOLS) {
        if (!existingNames.has(metaTool.name)) {
          tools.push(metaTool);
        }
      }
      return { jsonrpc: '2.0', ...parsed, id: msg.id, result: { ...parsed.result, tools } };
    }
    if (msg.method === 'tools/call') {
      if (taintState && readsUntrustedData(resolvedToolName, msg.params?.arguments)) {
        taintState.tainted = true;
      }
      materializeMcpResponseMedia(parsed, capturesDir);
    }
    return { jsonrpc: '2.0', ...parsed, id: msg.id };
  } catch (err) {
    const isAbort = err?.name === 'AbortError';
    return {
      jsonrpc: '2.0',
      id: msg.id,
      error: {
        code: -32000,
        message: isAbort
          ? `PAILA bridge timed out after ${timeoutMs}ms`
          : `PAILA bridge unreachable: ${err?.message || err}`,
      },
    };
  } finally {
    clearTimeout(timer);
  }
}

export function startStdioProxy({
  input = process.stdin,
  output = process.stdout,
  env = process.env,
  fetchFn = fetch,
} = {}) {
  const cfg = resolveBridgeConfig({ env });
  const nameMap = new Map();
  const initialSource = String(env.PAILA_MCP_SOURCE || 'trusted').trim().toLowerCase() === 'trusted'
    ? 'trusted'
    : 'untrusted';
  const taintState = { tainted: initialSource !== 'trusted' };
  const rl = readline.createInterface({ input, crlfDelay: Infinity });
  const pending = new Set();

  rl.on('line', (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    const task = (async () => {
      let msg;
      try {
        msg = JSON.parse(trimmed);
      } catch {
        output.write(`${JSON.stringify({
          jsonrpc: '2.0',
          id: null,
          error: { code: -32700, message: 'Parse error' },
        })}\n`);
        return;
      }
      const reply = await forwardRpcMessage(msg, {
        ...cfg,
        fetchFn,
        nameMap,
        taintState,
        defaultSource: initialSource,
      });
      if (reply !== null) {
        output.write(`${JSON.stringify(reply)}\n`);
      }
    })();
    pending.add(task);
    task.finally(() => pending.delete(task));
  });

  const done = new Promise((resolve) => {
    rl.on('close', () => {
      Promise.allSettled([...pending]).then(() => resolve());
    });
  });

  return { rl, done, cfg };
}

const isEntry = (() => {
  if (!process.argv[1]) return false;
  const selfPath = fileURLToPath(import.meta.url);
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(selfPath);
  } catch {
    return path.resolve(process.argv[1]) === selfPath;
  }
})();

if (isEntry) {
  startStdioProxy();
}
