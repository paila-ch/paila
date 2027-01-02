import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';

import { AgyRunner } from '../brain/src/agy-runner.mjs';
import { HttpAgentRunner } from '../brain/src/http-agent-runner.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { LanSetupServer, detectLanIpv4 } from '../brain/src/lan-setup-server.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { createBrainRuntime, shouldLogTick } from '../brain/src/index.mjs';
import {
  resolveAgentConfig,
  forwardRpcMessage,
  startStdioProxy,
} from '../bridge-client/src/mcp-stdio.mjs';
import {
  parseAdbDevices,
  parseCliArgs,
  provisionDevice,
  PAILA_ADMIN_RECEIVER,
  PAILA_MAIN_ACTIVITY,
} from '../provisioning/src/provision-adb.mjs';

const execFileAsync = promisify(execFile);
const REPO_ROOT = path.resolve(new URL('..', import.meta.url).pathname);

function makeTempDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-p5-'));
}

describe('Phase 5: Simplified Installation, HttpAgentRunner, Telegram Deep-Link & ADB Provisioner', () => {
  let tmpDir;

  before(() => {
    tmpDir = makeTempDir();
  });

  after(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('HttpAgentRunner calls Gemini API via header, persists llm.json (0600), and supports multi-turn + OpenAI mode', async () => {
    const stateDir = path.join(tmpDir, 'http-runner-state');
    const seen = [];
    const fakeFetch = async (url, init) => {
      seen.push({ url, headers: init.headers, body: JSON.parse(init.body) });
      if (url.includes('generativelanguage.googleapis.com')) {
        return {
          ok: true,
          status: 200,
          async json() {
            return {
              candidates: [{ content: { parts: [{ text: 'Hello from Gemini!' }] } }],
            };
          },
        };
      }
      return {
        ok: true,
        status: 200,
        async json() {
          return {
            choices: [{ message: { content: 'Hello from OpenAI-compat!' } }],
          };
        },
      };
    };

    const runner = new HttpAgentRunner({ stateDir, fetchFn: fakeFetch });
    assert.equal(runner.isConfigured(), false);

    const status = runner.configure({ provider: 'gemini', apiKey: 'AIza-secret-test', model: 'gemini-2.5-flash' });
    assert.equal(status.configured, true);
    assert.equal(status.provider, 'gemini');
    assert.equal(status.model, 'gemini-2.5-flash');
    assert.equal('apiKey' in status, false);

    const filePath = path.join(stateDir, 'llm.json');
    assert.equal(fs.statSync(filePath).mode & 0o777, 0o600);

    const r1 = await runner.runPrompt('What is my status?');
    assert.equal(r1.ok, true);
    assert.equal(r1.text, 'Hello from Gemini!');
    assert.ok(r1.conversationId.startsWith('http_'));
    assert.equal(seen[0].url.includes('AIza-secret-test'), false);
    assert.equal(seen[0].headers['x-goog-api-key'], 'AIza-secret-test');

    // Follow-up turn includes prior history
    const r2 = await runner.runPrompt('Tell me more', { conversationId: r1.conversationId });
    assert.equal(r2.ok, true);
    assert.equal(seen[1].body.contents.length, 3);
    assert.equal(seen[1].body.contents[1].role, 'model');

    // Reload from disk preserves config
    const reloaded = new HttpAgentRunner({ stateDir, fetchFn: fakeFetch });
    assert.equal(reloaded.isConfigured(), true);
    assert.equal(reloaded.getStatus().provider, 'gemini');

    // OpenAI-compatible mode
    reloaded.configure({ provider: 'openai', endpoint: 'https://llm.example.test/v1/chat/completions', apiKey: 'sk-test' });
    const r3 = await reloaded.runPrompt('Ping');
    assert.equal(r3.ok, true);
    assert.equal(r3.text, 'Hello from OpenAI-compat!');
    assert.equal(seen[2].headers.Authorization, 'Bearer sk-test');
  });

  it('TelegramChannel resolves botUsername via getMe and exposes t.me pairingUrl until paired', async () => {
    const stateDir = path.join(tmpDir, 'tg-deeplink-state');
    const fakeFetch = async (url) => {
      if (url.endsWith('/getMe')) {
        return {
          ok: true,
          status: 200,
          async json() {
            return { ok: true, result: { id: 123, is_bot: true, username: 'my_paila_bot' } };
          },
        };
      }
      return {
        ok: true,
        status: 200,
        async json() {
          return { ok: true, result: { message_id: 1 } };
        },
      };
    };

    const tg = new TelegramChannel({ botToken: '12345:ABC', stateDir, fetchFn: fakeFetch });
    const username = await tg.resolveBotUsername();
    assert.equal(username, 'my_paila_bot');

    const st1 = tg.getStatus();
    assert.equal(st1.botUsername, 'my_paila_bot');
    assert.equal(st1.pairingUrl, `https://t.me/my_paila_bot?start=${st1.pairingCode}`);

    // Pairing clears pairingUrl
    const pairRes = await tg.handleUpdate({
      update_id: 1,
      message: { chat: { id: 999 }, text: `/start ${st1.pairingCode}` },
    });
    assert.equal(pairRes.paired, true);
    const st2 = tg.getStatus();
    assert.equal(st2.paired, true);
    assert.equal(st2.pairingUrl, '');
  });

  it('CompanionApiServer /setup/llm and /setup/telegram wire auto-fallback to HttpAgentRunner', async () => {
    const stateDir = path.join(tmpDir, 'companion-p5-state');
    const fakeFetch = async (url) => {
      if (url.includes('/getMe')) {
        return {
          ok: true,
          status: 200,
          async json() {
            return { ok: true, result: { username: 'paila_demo_bot' } };
          },
        };
      }
      if (url.includes('/getUpdates')) {
        return {
          ok: true,
          status: 200,
          async json() {
            return { ok: true, result: [] };
          },
        };
      }
      return {
        ok: true,
        status: 200,
        async json() {
          return {
            candidates: [{ content: { parts: [{ text: 'Fallback Gemini reply' }] } }],
          };
        },
      };
    };

    const cfg = loadConfig({
      env: {
        PAILA_BRIDGE_TOKEN: 'bridge-secret-123',
        PAILA_STATE_DIR: stateDir,
        PAILA_RUNNER: 'auto',
      },
    });

    const unavailableAgy = {
      async checkAvailable() {
        return { installed: false, loggedIn: false };
      },
      async runPrompt() {
        return { ok: false, text: '', summary: 'agy missing', error: 'agy missing', conversationId: null };
      },
    };

    const runtime = createBrainRuntime(cfg, { fetchFn: fakeFetch });
    // Replace companion API with unavailable agyRunner for deterministic auto-fallback test
    const api = new CompanionApiServer({
      host: '127.0.0.1',
      port: 0,
      bridgeToken: cfg.bridgeToken,
      orderStore: runtime.orderStore,
      agyRunner: unavailableAgy,
      httpRunner: runtime.httpRunner,
      runnerBackend: 'auto',
      telegramChannel: runtime.telegramChannel,
    });
    const { url } = await api.start();

    try {
      const headers = {
        Authorization: 'Bearer bridge-secret-123',
        'Content-Type': 'application/json',
      };

      const s0 = await (await fetch(`${url}/setup/status`, { headers })).json();
      assert.equal(s0.ok, true);
      assert.equal(s0.runner.active, 'none');
      assert.equal(s0.llm.configured, false);

      // Configure Gemini API key via POST /setup/llm
      const llmRes = await (await fetch(`${url}/setup/llm`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ provider: 'gemini', apiKey: 'AIza-demo-key' }),
      })).json();
      assert.equal(llmRes.ok, true);
      assert.equal(llmRes.llm.configured, true);

      // Configure Telegram via POST /setup/telegram -> resolves botUsername + pairingUrl
      const tgRes = await (await fetch(`${url}/setup/telegram`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ botToken: '98765:TOKEN' }),
      })).json();
      assert.equal(tgRes.ok, true);
      assert.equal(tgRes.telegram.botUsername, 'paila_demo_bot');
      assert.ok(tgRes.telegram.pairingUrl.startsWith('https://t.me/paila_demo_bot?start='));

      const s1 = await (await fetch(`${url}/setup/status`, { headers })).json();
      assert.equal(s1.runner.active, 'http');
      assert.equal(s1.runner.ready, true);
      assert.equal(s1.telegram.botUsername, 'paila_demo_bot');

      // Executing an order via httpRunner directly works
      const reply = await runtime.httpRunner.runPrompt('Say hi');
      assert.equal(reply.ok, true);
      assert.equal(reply.text, 'Fallback Gemini reply');
    } finally {
      await runtime.telegramChannel.stop();
      await api.stop();
    }
  });

  it('bootstrap.sh writes mode-0600 paila.env with passed tokens and registers global paila-phone MCP', async () => {
    const pailaHome = path.join(tmpDir, 'bootstrap-home');
    const mcpConfigPath = path.join(tmpDir, 'gemini-config', 'mcp_config.json');
    fs.mkdirSync(path.dirname(mcpConfigPath), { recursive: true });
    fs.writeFileSync(
      mcpConfigPath,
      JSON.stringify({ mcpServers: { existing: { command: 'echo', args: ['hi'] } } }),
      'utf8'
    );
    const bootstrapScript = path.join(REPO_ROOT, 'brain/scripts/bootstrap.sh');

    const { stdout } = await execFileAsync('bash', [
      bootstrapScript,
      '--bridge-token', 'tok-abc-123',
      '--telegram-token', '111:tg-secret',
      '--gemini-key', 'AIza-test-key',
      '--runner', 'http',
      '--no-boot',
    ], {
      env: {
        ...process.env,
        PAILA_HOME: pailaHome,
        PAILA_ENV_FILE: path.join(pailaHome, 'paila.env'),
        PAILA_INSTALL_DIR: path.join(pailaHome, 'paila'),
        PAILA_MCP_CONFIG_PATH: mcpConfigPath,
      },
    });

    assert.match(stdout, /\[paila-bootstrap\] Done!/);
    const envFile = path.join(pailaHome, 'paila.env');
    assert.equal(fs.statSync(envFile).mode & 0o777, 0o600);
    const envContent = fs.readFileSync(envFile, 'utf8');
    assert.match(envContent, /PAILA_BRIDGE_TOKEN='tok-abc-123'/);
    assert.match(envContent, /PAILA_TELEGRAM_BOT_TOKEN='111:tg-secret'/);
    assert.match(envContent, /PAILA_GEMINI_API_KEY='AIza-test-key'/);
    assert.match(envContent, /PAILA_RUNNER='http'/);
    assert.match(envContent, /^PAILA_CHARGE_CAP_ALERT_PCT=90$/m);

    const mcpRaw = fs.readFileSync(mcpConfigPath, 'utf8');
    assert.equal(mcpRaw.includes('tok-abc-123'), false);
    const mcpDoc = JSON.parse(mcpRaw);
    assert.deepEqual(mcpDoc.mcpServers.existing, { command: 'echo', args: ['hi'] });
    assert.equal(mcpDoc.mcpServers['paila-phone'].env, undefined);
    assert.ok(mcpDoc.mcpServers['paila-phone'].args[0].endsWith('bridge-client/src/mcp-stdio.mjs'));
    assert.doesNotMatch(envContent, /PAILA_ADB_ENABLED='1'/);

    const hooksDoc = JSON.parse(fs.readFileSync(path.join(path.dirname(mcpConfigPath), 'hooks.json'), 'utf8'));
    assert.match(hooksDoc['paila-tool-guard'].PreToolUse[0].hooks[0].command, /tool-guard-hook\.mjs'$/);

    // An unparseable existing mcp_config.json is never clobbered (it holds other servers).
    const corrupt = '{"mcpServers": {"existing": {"command": "echo",\n';
    fs.writeFileSync(mcpConfigPath, corrupt, 'utf8');
    const rerun = await execFileAsync('bash', [bootstrapScript, '--no-boot'], {
      env: { ...process.env, PAILA_HOME: pailaHome, PAILA_ENV_FILE: envFile, PAILA_MCP_CONFIG_PATH: mcpConfigPath },
    });
    assert.match(rerun.stderr, /not valid JSON; leaving .* untouched/);
    assert.equal(fs.readFileSync(mcpConfigPath, 'utf8'), corrupt);

    // Values run-brain.sh cannot round-trip (single quotes) are rejected, file untouched.
    await assert.rejects(
      execFileAsync('bash', [bootstrapScript, '--bridge-token', "tok'bad", '--no-boot', '--no-mcp'], {
        env: { ...process.env, PAILA_HOME: pailaHome, PAILA_ENV_FILE: envFile, PAILA_MCP_CONFIG_PATH: mcpConfigPath },
      }),
      (err) => err.code === 2
    );
    assert.match(fs.readFileSync(envFile, 'utf8'), /PAILA_BRIDGE_TOKEN='tok-abc-123'/);
  });

  it('mcp-stdio.mjs is a dumb loopback pipe to PAILA_AGENT_URL and fails closed without PAILA_AGENT_TOKEN', async () => {
    assert.throws(
      () => resolveAgentConfig({ env: { PAILA_AGENT_URL: 'http://192.168.1.10:8780/agent/mcp' } }),
      /loopback/i
    );
    const cfg = resolveAgentConfig({
      env: { PAILA_AGENT_URL: 'http://127.0.0.1:8780/agent/mcp', PAILA_AGENT_TOKEN: 'pas_tok_xyz' },
    });
    assert.equal(cfg.agentUrl, 'http://127.0.0.1:8780/agent/mcp');
    assert.equal(cfg.agentToken, 'pas_tok_xyz');

    // Without token: initialize/ping work, tools/list is empty, tools/call returns "No active PAILA order"
    const noTokList = await forwardRpcMessage({ jsonrpc: '2.0', id: 1, method: 'tools/list' }, { agentUrl: cfg.agentUrl });
    assert.deepEqual(noTokList.result.tools, []);
    const noTokCall = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_device_status', arguments: {} } },
      { agentUrl: cfg.agentUrl }
    );
    assert.equal(noTokCall.result.isError, true);
    assert.match(noTokCall.result.content[0].text, /No active PAILA order/);
    const noTokInit = await forwardRpcMessage({ jsonrpc: '2.0', id: 3, method: 'initialize' }, { agentUrl: cfg.agentUrl });
    assert.ok(noTokInit.result.protocolVersion);

    const seen = [];
    const fakeFetch = async (url, init) => {
      seen.push({ url, headers: init.headers, body: JSON.parse(init.body) });
      const req = JSON.parse(init.body);
      if (req.method === 'tools/list') {
        return {
          ok: true,
          status: 200,
          async text() {
            return JSON.stringify({
              jsonrpc: '2.0',
              id: req.id,
              result: { tools: [{ name: 'phone_device_status', description: 'Status' }] },
            });
          },
        };
      }
      return {
        ok: true,
        status: 200,
        async text() {
          return JSON.stringify({
            jsonrpc: '2.0',
            id: req.id,
            result: { ok: true, calledTool: req.params?.name },
          });
        },
      };
    };

    // Notification returns null
    const notifReply = await forwardRpcMessage(
      { jsonrpc: '2.0', method: 'notifications/initialized' },
      { ...cfg, fetchFn: fakeFetch }
    );
    assert.equal(notifReply, null);

    // Stdio stream round-trip
    const input = new PassThrough();
    const output = new PassThrough();
    const chunks = [];
    output.on('data', (c) => chunks.push(c));

    const proxy = startStdioProxy({
      input,
      output,
      env: { PAILA_AGENT_URL: 'http://127.0.0.1:8780/agent/mcp', PAILA_AGENT_TOKEN: 'pas_tok_xyz' },
      fetchFn: fakeFetch,
    });
    input.write(`${JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' })}\n`);
    input.write(`${JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list', params: {} })}\n`);
    input.write(`${JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_device_status', arguments: {} } })}\n`);
    input.end();
    await proxy.done;

    const lines = Buffer.concat(chunks).toString('utf8').trim().split('\n').map((l) => JSON.parse(l));
    assert.equal(lines.length, 2);
    const listLine = lines.find((l) => l.id === 1);
    const callLine = lines.find((l) => l.id === 2);
    assert.equal(listLine.result.tools[0].name, 'phone_device_status');
    assert.equal(callLine.result.calledTool, 'phone_device_status');
    assert.equal(seen[0].url, 'http://127.0.0.1:8780/agent/mcp');
    assert.equal(seen[0].headers.Authorization, 'Bearer pas_tok_xyz');
  });

  it('createBrainRuntime auto-falls back to HttpAgentRunner for orders when agy is unavailable', async () => {
    const stateDir = path.join(tmpDir, 'runtime-fallback-state');
    const seenUrls = [];
    const fakeFetch = async (url) => {
      seenUrls.push(url);
      return {
        ok: true,
        status: 200,
        async json() {
          return { candidates: [{ content: { parts: [{ text: 'Runtime Gemini reply' }] } }] };
        },
      };
    };
    const cfg = loadConfig({
      env: {
        PAILA_STATE_DIR: stateDir,
        PAILA_RUNNER: 'auto',
        PAILA_GEMINI_API_KEY: 'AIza-runtime-key',
        // Legacy PAILA-protocol endpoint must not become the Gemini base URL.
        PAILA_LLM_FRONTIER_ENDPOINT: 'https://legacy-llm.example.test/complete',
      },
    });
    let agyCalls = 0;
    const unavailableAgy = {
      async checkAvailable() {
        return { installed: false, loggedIn: false };
      },
      async runPrompt() {
        agyCalls++;
        return { ok: false, text: '', summary: 'agy missing', error: 'agy missing', conversationId: null };
      },
    };
    const runtime = createBrainRuntime(cfg, { agyRunner: unavailableAgy, fetchFn: fakeFetch });
    const order = runtime.orderStore.createOrder({ prompt: 'Hello there', source: 'telegram' });
    const done = await runtime.executeOrder(order);
    assert.equal(done.status, 'done');
    assert.equal(agyCalls, 0);
    assert.ok(seenUrls.some((u) => u.startsWith('https://generativelanguage.googleapis.com/')));
    assert.equal(seenUrls.some((u) => u.includes('legacy-llm.example.test')), false);
  });

  it('provision-adb.mjs parses devices/CLI args and runs deterministic ADB provisioning flow', async () => {
    const parsed = parseAdbDevices('List of devices attached\n127.0.0.1:5558\tdevice\nemulator-5554\toffline\n');
    assert.deepEqual(parsed, ['127.0.0.1:5558']);

    const cliOpts = parseCliArgs([
      '--serial', 'DEV123',
      '--apk', 'dist/app-debug.apk',
      '--set-device-owner',
      '--launch',
      '--verify',
      '--dry-run',
    ]);
    assert.equal(cliOpts.serial, 'DEV123');
    assert.equal(cliOpts.setDeviceOwner, true);
    assert.equal(cliOpts.verify, true);

    const calls = [];
    const fakeApk = path.join(tmpDir, 'fake.apk');
    fs.writeFileSync(fakeApk, 'apk-bytes', 'utf8');

    const res = await provisionDevice(
      {
        apk: fakeApk,
        setDeviceOwner: true,
        launch: true,
        verify: true,
      },
      {
        execFn: async (cmd, args) => {
          calls.push([cmd, ...args]);
          if (args[0] === 'devices') {
            return { stdout: 'List of devices attached\nPAILA01\tdevice\n', stderr: '' };
          }
          return { stdout: 'Success\n', stderr: '' };
        },
        fetchFn: async (url) => {
          assert.equal(url, 'http://127.0.0.1:18765/health');
          return { ok: true, status: 200 };
        },
      }
    );

    assert.equal(res.ok, true);
    assert.equal(res.serial, 'PAILA01');
    assert.equal(res.health.ok, true);
    assert.ok(calls.some((c) => c.includes(PAILA_ADMIN_RECEIVER)));
    assert.ok(calls.some((c) => c.includes(PAILA_MAIN_ACTIVITY)));
    assert.ok(calls.some((c) => c.includes('--remove')));
  });

  it('AgyRunner supports skipPermissions, strips Android ZeroG warning, and detects headless permission denials', async () => {
    const seenArgs = [];
    const spawnFake = (stdout, stderr = '', code = 0) => (_bin, args) => {
      seenArgs.push(args);
      const child = new EventEmitter();
      child.stdout = new EventEmitter();
      child.stderr = new EventEmitter();
      child.kill = () => {};
      setTimeout(() => {
        if (stdout) child.stdout.emit('data', Buffer.from(stdout, 'utf8'));
        if (stderr) child.stderr.emit('data', Buffer.from(stderr, 'utf8'));
        child.emit('close', code);
      }, 2);
      return child;
    };

    const okRunner = new AgyRunner({
      skipPermissions: true,
      spawnFn: spawnFake(
        'warning: --mode auto is not available: android: no ZeroG VM configured; continuing in the default mode.\nBoox Note Air4 C ready.\n'
      ),
    });
    const r1 = await okRunner.runPrompt('check hw');
    assert.equal(r1.ok, true);
    assert.equal(r1.text, 'Boox Note Air4 C ready.');
    assert.ok(seenArgs[0].includes('--dangerously-skip-permissions'));
    assert.equal(seenArgs[0].includes('--mode'), false);

    const deniedRunner = new AgyRunner({
      skipPermissions: false,
      spawnFn: spawnFake(
        'jetski: no output produced — a tool required the "command" permission that headless mode cannot prompt for, so it was auto-denied.\n',
        '',
        0
      ),
    });
    const r2 = await deniedRunner.runPrompt('check hw');
    assert.equal(r2.ok, false);
    assert.match(r2.error, /jetski: no output produced/i);
    assert.ok(seenArgs[1].includes('--mode'));
    assert.equal(seenArgs[1].includes('--dangerously-skip-permissions'), false);
  });

  it('loadConfig parses PAILA_AGY_SKIP_PERMISSIONS and falls back to platform default', () => {
    const base = { PAILA_CONFIG_PATH: path.join(os.tmpdir(), 'paila-missing-config.json') };
    assert.equal(loadConfig({ env: { ...base, PAILA_AGY_SKIP_PERMISSIONS: 'true' } }).agy.skipPermissions, true);
    assert.equal(loadConfig({ env: { ...base, PAILA_AGY_SKIP_PERMISSIONS: 'false' } }).agy.skipPermissions, false);
    assert.equal(
      loadConfig({ env: { ...base, PAILA_AGY_SKIP_PERMISSIONS: '' } }).agy.skipPermissions,
      process.platform === 'android'
    );
  });

  it('shouldLogTick suppresses identical idle charge_cap_warning ticks and logs activity/changes/keepalive', () => {
    const baseTick = {
      mode: 'docked',
      alerts: [{ code: 'charge_cap_warning' }],
      ingestedNotifications: 0,
      ingestedSms: 0,
      sensorEvents: 0,
      toolExecutions: [],
      relayedApprovals: [],
      ownerAlerts: [],
      errors: [],
    };
    const t0 = 1_000_000;
    const s1 = shouldLogTick(baseTick, null, { nowMs: t0 });
    assert.equal(s1.shouldLog, true);

    // 15s later, identical tick -> suppressed
    const s2 = shouldLogTick(baseTick, s1.nextState, { nowMs: t0 + 15_000 });
    assert.equal(s2.shouldLog, false);

    // Mode change -> logged
    const s3 = shouldLogTick({ ...baseTick, mode: 'pocket' }, s2.nextState, { nowMs: t0 + 30_000 });
    assert.equal(s3.shouldLog, true);

    // Error -> logged
    const s4 = shouldLogTick({ ...baseTick, mode: 'pocket', errors: ['bridge down'] }, s3.nextState, { nowMs: t0 + 45_000 });
    assert.equal(s4.shouldLog, true);

    // Null mode (e.g. bridge down) repeated -> suppressed after first log
    const n1 = shouldLogTick({ ...baseTick, mode: null }, null, { nowMs: t0 });
    const n2 = shouldLogTick({ ...baseTick, mode: null }, n1.nextState, { nowMs: t0 + 15_000 });
    assert.equal(n2.shouldLog, false);

    // 31 min later, idle keepalive -> logged
    const s5 = shouldLogTick({ ...baseTick, mode: 'pocket' }, s4.nextState, { nowMs: t0 + 45_000 + 31 * 60 * 1000 });
    assert.equal(s5.shouldLog, true);
  });

  it('LanSetupServer enforces 192-bit token, serves setup page, and configures Telegram via form POST', async () => {
    const ip = detectLanIpv4({
      lo: [{ address: '127.0.0.1', family: 'IPv4', internal: true }],
      wlan0: [{ address: '192.168.1.42', family: 'IPv4', internal: false }],
    });
    assert.equal(ip, '192.168.1.42');

    const stateDir = path.join(tmpDir, 'lan-setup-state');
    const fakeFetch = async (url) => {
      if (url.includes('/getMe')) {
        return {
          ok: true,
          status: 200,
          async json() {
            return { ok: true, result: { username: 'boox_paila_bot' } };
          },
        };
      }
      return {
        ok: true,
        status: 200,
        async json() {
          return { ok: true, result: [] };
        },
      };
    };

    const tg = new TelegramChannel({ stateDir, fetchFn: fakeFetch });
    const lan = new LanSetupServer({
      port: 0,
      telegramChannel: tg,
      detectIpFn: () => '127.0.0.1',
    });

    try {
      const info = await lan.startSession();
      assert.equal(info.active, true);
      assert.ok(info.url.startsWith('http://127.0.0.1:'));
      const parsed = new URL(info.url);
      const token = parsed.searchParams.get('t');
      assert.ok(token && token.length >= 24);

      // Missing/invalid token -> 403
      const badRes = await fetch(`${parsed.origin}/setup?t=wrong`);
      assert.equal(badRes.status, 403);

      // Valid GET /setup -> HTML form with @BotFather link
      const getRes = await fetch(info.url);
      assert.equal(getRes.status, 200);
      const html1 = await getRes.text();
      assert.match(html1, /https:\/\/t\.me\/BotFather/);

      // POST /setup/telegram -> saves token & renders t.me/boox_paila_bot?start=<code>
      const postRes = await fetch(`${parsed.origin}/setup/telegram?t=${encodeURIComponent(token)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: `t=${encodeURIComponent(token)}&botToken=${encodeURIComponent('123456:TESTTOKEN')}`,
      });
      assert.equal(postRes.status, 200);
      const html2 = await postRes.text();
      assert.match(html2, /https:\/\/t\.me\/boox_paila_bot\?start=\d{6}/);
      assert.equal(tg.getStatus().configured, true);
      assert.equal(tg.getStatus().botUsername, 'boox_paila_bot');

      // Companion API exposes the live LAN session in /setup/status and via POST /setup/lan-session
      const api = new CompanionApiServer({ host: '127.0.0.1', port: 0, telegramChannel: tg, lanSetupServer: lan });
      const { url: apiUrl } = await api.start();
      try {
        const st = await (await fetch(`${apiUrl}/setup/status`)).json();
        assert.equal(st.lanSetup.url, info.url);
        const again = await (await fetch(`${apiUrl}/setup/lan-session`, { method: 'POST' })).json();
        assert.equal(again.ok, true);
        assert.equal(again.lanSetup.url, info.url);
      } finally {
        await api.stop();
      }

      // Once paired, the LAN link must not be able to swap the bot token
      tg.configure({ ownerChatId: '4242' });
      const hijack = await fetch(`${parsed.origin}/setup/telegram?t=${encodeURIComponent(token)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: `botToken=${encodeURIComponent('999:ATTACKER')}`,
      });
      assert.equal(hijack.status, 409);
      assert.equal(tg.getStatus().botUsername, 'boox_paila_bot');
    } finally {
      await tg.stop();
      await lan.stop();
    }

    // A throwing IP detector (Termux netlink EACCES) must not break status reporting
    const flaky = new LanSetupServer({ port: 0, detectIpFn: () => { throw new Error('EACCES'); } });
    try {
      const st = await flaky.startSession();
      assert.equal(st.active, true);
      assert.equal(st.url, '');
    } finally {
      await flaky.stop();
    }
    assert.equal(flaky.getStatus().active, false);
  });
});
