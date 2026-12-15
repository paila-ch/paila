#!/usr/bin/env node
/**
 * Zero-dependency MCP stdio-to-HTTP proxy for PAILA Hardware Bridge.
 * Lets Antigravity (`agy`) and other stdio MCP clients call all `phone.*` tools
 * on `io.paila.bridge` (http://127.0.0.1:8765/mcp) without storing secrets in
 * `~/.gemini/config/mcp_config.json`.
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';

const DEFAULT_BRIDGE_URL = 'http://127.0.0.1:8765';
const DEFAULT_TIMEOUT_MS = 15_000;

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
  const bridgeToken = String(env.PAILA_BRIDGE_TOKEN || fileVars.PAILA_BRIDGE_TOKEN || '').trim();
  const timeoutMs = Math.max(1_000, Number(env.PAILA_MCP_TIMEOUT_MS || DEFAULT_TIMEOUT_MS) || DEFAULT_TIMEOUT_MS);

  return { bridgeUrl, bridgeToken, timeoutMs, envFile };
}

export async function forwardRpcMessage(
  msg,
  { bridgeUrl, bridgeToken, timeoutMs = DEFAULT_TIMEOUT_MS, fetchFn = fetch, nameMap = null } = {}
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

  let outgoing = msg;
  if (msg.method === 'tools/call' && msg.params && typeof msg.params.name === 'string') {
    const mappedName = resolveBridgeToolName(msg.params.name, nameMap);
    if (mappedName !== msg.params.name) {
      outgoing = { ...msg, params: { ...msg.params, name: mappedName } };
    }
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
      return { jsonrpc: '2.0', ...parsed, id: msg.id, result: { ...parsed.result, tools } };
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
      const reply = await forwardRpcMessage(msg, { ...cfg, fetchFn, nameMap });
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
