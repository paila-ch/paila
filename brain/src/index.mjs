#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { PailaMcpClient } from '../../bridge-client/src/mcp-client.mjs';
import { loadConfig, redactConfig } from './config.mjs';
import { LocalMemoryStore } from './memory-store.mjs';
import { ModeController } from './mode-controller.mjs';
import { IntelligenceRouter } from './router.mjs';
import { EdgeVoicePipeline, detectWakeWord } from './edge-voice.mjs';
import { SipVoiceCoordinator } from './sip-voice.mjs';
import { ApprovalRelay } from './approval-relay.mjs';
import { BrainHeartbeat } from './heartbeat.mjs';

const USAGE = `PAILA Brain (Phase 2 — On-Phone Linux Runtime)
Usage:
  node brain/src/index.mjs --status
  node brain/src/index.mjs --once
  node brain/src/index.mjs --daemon
  node brain/src/index.mjs --recall "<query>"
  node brain/src/index.mjs --voice "<transcript>" [--speak]
  node brain/src/index.mjs --sip-call <number> [--approval-id <id>] [--approval-token <tok>]`;

export function createHttpLlmClient(llmCfg = {}) {
  const fastEndpoint = String(llmCfg?.fastEndpoint || '');
  const frontierEndpoint = String(llmCfg?.frontierEndpoint || '');
  if (!fastEndpoint && !frontierEndpoint) return null;
  const apiKey = String(llmCfg?.apiKey || '');
  const timeoutMs = llmCfg?.timeoutMs ?? 20_000;

  return {
    async complete(req) {
      const endpoint = req.tier === 2
        ? (frontierEndpoint || fastEndpoint)
        : (fastEndpoint || frontierEndpoint);
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), timeoutMs);
      try {
        const headers = { 'Content-Type': 'application/json', Accept: 'application/json' };
        if (apiKey) {
          headers.Authorization = `Bearer ${apiKey}`;
        }
        const res = await fetch(endpoint, {
          method: 'POST',
          headers,
          body: JSON.stringify(req),
          signal: controller.signal,
        });
        if (!res.ok) {
          throw new Error(`LLM HTTP ${res.status}`);
        }
        return await res.json();
      } finally {
        clearTimeout(timer);
      }
    },
  };
}

export function createBrainRuntime(cfg = loadConfig(), { llmClient = null } = {}) {
  const bridgeClient = new PailaMcpClient({
    baseUrl: cfg.bridgeUrl,
    bridgeToken: cfg.bridgeToken,
  });
  const memory = new LocalMemoryStore({ stateDir: cfg.stateDir }).load();
  const modeController = new ModeController(cfg.mode);
  const router = new IntelligenceRouter({ memory, llmClient: llmClient ?? createHttpLlmClient(cfg.llm) });
  const voice = new EdgeVoicePipeline({ config: cfg.edgeVoice, bridgeClient });
  const sip = new SipVoiceCoordinator({ config: cfg.sip, bridgeClient });
  const approvalRelay = new ApprovalRelay({ config: cfg.ownerApproval });
  const heartbeat = new BrainHeartbeat({
    bridgeClient,
    memory,
    modeController,
    router,
    approvalRelay,
    voice,
  });
  return { cfg, bridgeClient, memory, modeController, router, voice, sip, approvalRelay, heartbeat };
}

const BOOL_FLAGS = new Set(['help', 'status', 'once', 'daemon', 'speak']);
const VALUE_FLAGS = new Set(['recall', 'voice', 'sip-call', 'approval-id', 'approval-token']);

function parseCli(argv) {
  const flags = {};
  const positional = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '-h' || a === '--help') {
      flags.help = true;
    } else if (a.startsWith('--')) {
      const eq = a.indexOf('=');
      const key = eq !== -1 ? a.slice(2, eq) : a.slice(2);
      if (!BOOL_FLAGS.has(key) && !VALUE_FLAGS.has(key)) {
        throw new Error(`Unknown option --${key}`);
      }
      if (eq !== -1) {
        flags[key] = BOOL_FLAGS.has(key) ? a.slice(eq + 1) !== 'false' : a.slice(eq + 1);
      } else if (BOOL_FLAGS.has(key)) {
        flags[key] = true;
      } else {
        const val = argv[i + 1];
        if (val === undefined || val.startsWith('--')) {
          throw new Error(`Missing value for --${key}`);
        }
        flags[key] = val;
        i++;
      }
    } else {
      positional.push(a);
    }
  }
  return { flags, positional };
}

async function main() {
  const { flags, positional } = parseCli(process.argv.slice(2));
  if (positional.length > 0) {
    throw new Error(`Unexpected positional argument: ${positional[0]}`);
  }
  if (flags.help || Object.keys(flags).length === 0) {
    console.log(USAGE);
    return;
  }

  const runtime = createBrainRuntime();

  if (flags.status) {
    console.log(JSON.stringify({
      config: redactConfig(runtime.cfg),
      memoryEntries: runtime.memory.count(),
      mode: runtime.modeController.mode,
    }, null, 2));
    return;
  }

  if (flags.recall !== undefined) {
    const hits = runtime.memory.recall(String(flags.recall), { limit: 10 });
    console.log(JSON.stringify(hits, null, 2));
    return;
  }

  if (flags.voice !== undefined) {
    const wake = detectWakeWord(String(flags.voice), runtime.cfg.edgeVoice.wakeWord);
    if (!wake.triggered) {
      console.log(JSON.stringify({ triggered: false, wakeWord: runtime.cfg.edgeVoice.wakeWord }, null, 2));
      return;
    }
    const res = await runtime.heartbeat.handleOwnerCommand(wake.command, { speakReply: Boolean(flags.speak) });
    console.log(JSON.stringify({ triggered: true, command: wake.command, ...res }, null, 2));
    return;
  }

  if (flags['sip-call'] !== undefined) {
    const res = await runtime.sip.placeOutboundCall(String(flags['sip-call']), {
      source: 'trusted',
      approvalId: flags['approval-id'] || process.env.PAILA_APPROVAL_ID || null,
      approvalToken: flags['approval-token'] || process.env.PAILA_APPROVAL_TOKEN || null,
    });
    console.log(JSON.stringify(res, null, 2));
    process.exitCode = res.ok ? 0 : 1;
    return;
  }

  if (flags.once) {
    const summary = await runtime.heartbeat.tick();
    console.log(JSON.stringify(summary, null, 2));
    return;
  }

  if (flags.daemon) {
    // Keep process alive while daemon timer runs
    const keepAlive = setInterval(() => {}, 60_000);
    const shutdown = () => {
      clearInterval(keepAlive);
      runtime.heartbeat.stop();
      process.exit(0);
    };
    process.on('SIGINT', shutdown);
    process.on('SIGTERM', shutdown);
    runtime.heartbeat.start({
      onTick: (summary) => console.log(`[paila-brain] ${JSON.stringify(summary)}`),
      onError: (err) => console.error(`[paila-brain] tick error: ${err.message}`),
    });
    return;
  }

  throw new Error('No action flag specified (see --help)');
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
  main().catch((err) => {
    console.error(`[paila-brain] ${err.message}`);
    process.exit(1);
  });
}
