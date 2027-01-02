#!/usr/bin/env node
/**
 * Dumb loopback JSON-RPC stdio pipe for PAILA Agent Gateway (`POST ${PAILA_AGENT_URL}`).
 * Makes no security decisions and reads no credential files.
 * Without `PAILA_AGENT_TOKEN`, `initialize` and `ping` work, `tools/list` is empty,
 * and `tools/call` fails closed with "No active PAILA order".
 */
import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';

const DEFAULT_AGENT_URL = 'http://127.0.0.1:8780/agent/mcp';
const DEFAULT_TIMEOUT_MS = 45_000;
const LOOPBACK_HOSTS = new Set(['127.0.0.1', '::1', '[::1]', 'localhost']);

export function validateLoopbackAgentUrl(rawUrl) {
  const clean = String(rawUrl || DEFAULT_AGENT_URL).trim();
  const parsed = new URL(clean);
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new TypeError(`PAILA_AGENT_URL must use http: or https:, got "${clean}"`);
  }
  if (!LOOPBACK_HOSTS.has(parsed.hostname.toLowerCase())) {
    throw new TypeError(`PAILA_AGENT_URL must target a loopback host, got "${parsed.hostname}"`);
  }
  return parsed.toString();
}

export function resolveAgentConfig({ env = process.env } = {}) {
  const agentUrl = validateLoopbackAgentUrl(env.PAILA_AGENT_URL || DEFAULT_AGENT_URL);
  const agentToken = String(env.PAILA_AGENT_TOKEN || '').trim();
  const timeoutMs = Math.max(1_000, Number(env.PAILA_MCP_TIMEOUT_MS || DEFAULT_TIMEOUT_MS) || DEFAULT_TIMEOUT_MS);
  return { agentUrl, agentToken, timeoutMs };
}

export async function forwardRpcMessage(
  msg,
  {
    agentUrl = DEFAULT_AGENT_URL,
    agentToken = '',
    timeoutMs = DEFAULT_TIMEOUT_MS,
    fetchFn = fetch,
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

  const targetUrl = validateLoopbackAgentUrl(agentUrl);
  const token = String(agentToken || '').trim();

  if (!token) {
    if (msg.method === 'initialize') {
      return {
        jsonrpc: '2.0',
        id: msg.id,
        result: {
          protocolVersion: '2025-03-26',
          serverInfo: { name: 'paila-phone', version: '0.1.0' },
          capabilities: { tools: {} },
        },
      };
    }
    if (msg.method === 'ping') {
      return { jsonrpc: '2.0', id: msg.id, result: {} };
    }
    if (msg.method === 'tools/list') {
      return { jsonrpc: '2.0', id: msg.id, result: { tools: [] } };
    }
    if (msg.method === 'tools/call') {
      return {
        jsonrpc: '2.0',
        id: msg.id,
        result: {
          content: [{ type: 'text', text: JSON.stringify({ ok: false, error: 'No active PAILA order' }) }],
          isError: true,
        },
      };
    }
    return {
      jsonrpc: '2.0',
      id: msg.id,
      error: { code: -32601, message: 'No active PAILA order' },
    };
  }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  timer.unref?.();

  try {
    const res = await fetchFn(targetUrl, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify(msg),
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
        error: { code: -32000, message: `PAILA agent gateway error (${res.status}): ${detail}` },
      };
    }
    if (!parsed || typeof parsed !== 'object') {
      return {
        jsonrpc: '2.0',
        id: msg.id,
        error: { code: -32603, message: 'PAILA agent gateway returned invalid JSON' },
      };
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
          ? `PAILA agent gateway timed out after ${timeoutMs}ms`
          : `PAILA agent gateway unreachable: ${err?.message || err}`,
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
  const cfg = resolveAgentConfig({ env });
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
