import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

import { HttpAgentRunner } from '../brain/src/http-agent-runner.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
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

  it('bootstrap.sh writes mode-0600 paila.env with passed tokens and passes smoke test', async () => {
    const pailaHome = path.join(tmpDir, 'bootstrap-home');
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

    // Values run-brain.sh cannot round-trip (single quotes) are rejected, file untouched.
    await assert.rejects(
      execFileAsync('bash', [bootstrapScript, '--bridge-token', "tok'bad", '--no-boot'], {
        env: { ...process.env, PAILA_HOME: pailaHome, PAILA_ENV_FILE: envFile },
      }),
      (err) => err.code === 2
    );
    assert.match(fs.readFileSync(envFile, 'utf8'), /PAILA_BRIDGE_TOKEN='tok-abc-123'/);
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
});
