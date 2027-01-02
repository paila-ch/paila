#!/usr/bin/env node
// agy PreToolUse hook. Rules: tool-guard.mjs. Registered in
// ~/.gemini/config/hooks.json by bootstrap.sh and the DevOps check.
//
// ~/.paila/state/tool-guard.json {"mode": "log" | "block" | "off"}; without the
// file it blocks. Hits go to tool-guard.jsonl there: rule, program and file
// name, never the command itself. Any failure lets the call through.
//
//   node brain/src/tool-guard-hook.mjs --report
//   node brain/src/tool-guard-hook.mjs --install [hooks.json]
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { checkToolCall, registerToolGuard } from './tool-guard.mjs';

const MAX_LOG_BYTES = 512 * 1024;
const stateDir = process.env.PAILA_STATE_DIR
  || path.join(process.env.PAILA_HOME || path.join(os.homedir(), '.paila'), 'state');
const logFile = path.join(stateDir, 'tool-guard.jsonl');

const VALID_MODES = new Set(['log', 'block', 'off']);

function readMode() {
  try {
    const mode = JSON.parse(fs.readFileSync(path.join(stateDir, 'tool-guard.json'), 'utf8'))?.mode;
    return VALID_MODES.has(mode) ? mode : 'block';
  } catch {
    return 'block';
  }
}

function logHit(entry) {
  try {
    fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
    if (fs.existsSync(logFile) && fs.statSync(logFile).size > MAX_LOG_BYTES) fs.renameSync(logFile, `${logFile}.1`);
    fs.appendFileSync(logFile, `${JSON.stringify(entry)}\n`, { encoding: 'utf8', mode: 0o600 });
  } catch {
    // A full disk must not turn blocking off.
  }
}

function runHook() {
  const mode = readMode();
  if (mode === 'off') return;
  const payload = JSON.parse(fs.readFileSync(0, 'utf8'));
  const hit = checkToolCall(payload);
  if (!hit) return;
  logHit({ at: new Date().toISOString(), mode, rule: hit.rule, detail: hit.detail, conversation: payload.conversationId ?? '' });
  if (mode === 'block') console.log(JSON.stringify({ decision: 'deny', reason: `paila-tool-guard (${hit.rule}): ${hit.reason}` }));
}

function report() {
  const lines = fs.existsSync(logFile)
    ? fs.readFileSync(logFile, 'utf8').split('\n').filter(Boolean).flatMap((l) => {
      try { return [JSON.parse(l)]; } catch { return []; }
    })
    : [];
  console.log(`mode: ${readMode()}, hits: ${lines.length}`);
  for (const l of lines.slice(-30)) console.log(`${l.at} ${l.rule}: ${l.detail}`);
}

function install(target) {
  const hooksPath = target || path.join(os.homedir(), '.gemini', 'config', 'hooks.json');
  try {
    registerToolGuard({ hooksPath, hookScript: fileURLToPath(import.meta.url) });
  } catch (err) {
    console.error(`[paila-tool-guard] WARNING: ${err.message}; leaving ${hooksPath} untouched, guard not registered.`);
  }
}

const [flag, target] = process.argv.slice(2);
if (flag === '--report') report();
else if (flag === '--install') install(target);
else {
  try {
    runHook();
  } catch (err) {
    console.error(`[paila-tool-guard] ${err.message}`);
  }
}
