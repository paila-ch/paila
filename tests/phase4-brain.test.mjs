import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { EventEmitter } from 'node:events';

import { OrderStore } from '../brain/src/order-store.mjs';
import { AgyRunner } from '../brain/src/agy-runner.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { loadConfig, redactConfig } from '../brain/src/config.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';

function makeTempDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-p4-'));
}

function createFakeChild({ stdout = '', stderr = '', exitCode = 0, delayMs = 5, hang = false, error = null } = {}) {
  const child = new EventEmitter();
  child.stdout = new EventEmitter();
  child.stderr = new EventEmitter();
  child.killedWith = [];
  child.kill = (sig) => {
    child.killedWith.push(sig);
    if (hang) {
      queueMicrotask(() => child.emit('close', null));
    }
  };

  if (error) {
    queueMicrotask(() => child.emit('error', error));
  } else if (!hang) {
    setTimeout(() => {
      if (stdout) child.stdout.emit('data', Buffer.from(stdout, 'utf8'));
      if (stderr) child.stderr.emit('data', Buffer.from(stderr, 'utf8'));
      child.emit('close', exitCode);
    }, delayMs);
  }
  return child;
}

describe('Phase 4: Orders, agy Runner, Telegram Channel, and Companion HTTP API', () => {
  let tmpDir;

  before(() => {
    tmpDir = makeTempDir();
  });

  after(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('OrderStore creates, lists, updates, steps, replies, and persists across reloads', () => {
    const stateDir = path.join(tmpDir, 'orders-state');
    const store = new OrderStore({ stateDir, maxOrders: 3 }).load();

    const longPrompt = '   Check   my   calendar   and   send a short summary of today\'s meetings in Bern before 18:00 please   ';
    const o1 = store.createOrder({ prompt: longPrompt, source: 'app' });
    assert.ok(o1.id.startsWith('ord_'));
    assert.equal(o1.source, 'app');
    assert.equal(o1.status, 'running');
    assert.ok(o1.title.length <= 72);
    assert.equal(o1.title.includes('\n'), false);
    assert.equal(o1.messages.length, 1);
    assert.equal(o1.messages[0].role, 'user');

    store.addStep(o1.id, { label: 'Anfrage an PAILA gesendet', ok: true });
    store.appendMessage(o1.id, { role: 'assistant', text: 'Two meetings today: 10:00 and 15:30.' });
    const updated = store.updateOrder(o1.id, {
      status: 'done',
      summary: 'Two meetings today',
      conversationId: 'conv_abc123',
    });
    assert.equal(updated.status, 'done');
    assert.equal(updated.conversationId, 'conv_abc123');
    assert.equal(updated.steps.length, 1);
    assert.equal(updated.messages.length, 2);

    const fileMode = fs.statSync(store.filePath).mode & 0o777;
    assert.equal(fileMode, 0o600);

    // Max orders trimming + reload persistence
    store.createOrder({ prompt: 'Order 2', source: 'voice' });
    store.createOrder({ prompt: 'Order 3', source: 'telegram' });
    const o4 = store.createOrder({ prompt: 'Order 4', source: 'app' });

    const reloaded = new OrderStore({ stateDir, maxOrders: 3 }).load();
    const list = reloaded.listOrders({ limit: 10 });
    assert.equal(list.length, 3);
    assert.equal(list[0].id, o4.id);
    assert.equal(reloaded.getOrder(o1.id), null);
  });

  it('OrderStore.saveLiveTranscript validates roles/text, trims whitespace defaults, persists, and enforces maxOrders', () => {
    const stateDir = path.join(tmpDir, 'orders-live-transcript');
    const store = new OrderStore({ stateDir, maxOrders: 2 }).load();

    assert.throws(() => store.saveLiveTranscript({ messages: [] }), TypeError);
    assert.throws(
      () => store.saveLiveTranscript({ messages: [{ role: 'system', text: 'internal' }, { role: 'user', text: '   ' }] }),
      TypeError
    );

    const t1 = store.saveLiveTranscript({
      messages: [
        { role: 'system', text: 'should be ignored' },
        { role: 'user', text: '  Wie wird das Wetter?  ', ts: 1000 },
        { role: 'assistant', text: '  Sonnig in Bern.  ', ts: 2000 },
        { role: 'assistant', text: { bad: true } },
      ],
      title: '   ',
      summary: '   ',
    });
    assert.equal(t1.source, 'voice');
    assert.equal(t1.status, 'done');
    assert.equal(t1.title, 'Wie wird das Wetter?');
    assert.equal(t1.summary, 'Sonnig in Bern.');
    assert.equal(t1.createdAt, 1000);
    assert.deepEqual(
      t1.messages.map((m) => ({ role: m.role, text: m.text, ts: m.ts })),
      [
        { role: 'user', text: 'Wie wird das Wetter?', ts: 1000 },
        { role: 'assistant', text: 'Sonnig in Bern.', ts: 2000 },
      ]
    );
    assert.equal(t1.steps[0].label, 'Live Chat');

    const t2 = store.saveLiveTranscript({ messages: [{ role: 'user', text: 'Second chat' }] });
    const t3 = store.saveLiveTranscript({ messages: [{ role: 'assistant', text: 'Third chat' }] });
    const reloaded = new OrderStore({ stateDir, maxOrders: 2 }).load();
    assert.equal(reloaded.listOrders({ limit: 10 }).length, 2);
    assert.equal(reloaded.getOrder(t1.id), null);
    assert.ok(reloaded.getOrder(t2.id));
    assert.ok(reloaded.getOrder(t3.id));
  });

  it('OrderStore strips attached-files paths, replaces synthetic voice prompts, and truncates on word boundaries', () => {
    const stateDir = path.join(tmpDir, 'orders-title-cleanup');
    const store = new OrderStore({ stateDir }).load();

    const voiceOrder = store.createOrder({
      prompt: 'Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.\n[Attached files: /data/data/com.termux/files/home/.paila/uploads/1797-voice-input.wav (voice-input.wav, audio/wav)]',
      source: 'voice',
    });
    assert.equal(voiceOrder.title, 'Sprachnachricht');

    const attachOrder = store.createOrder({
      prompt: 'Rechnung prüfen\n[Attached files: /data/data/com.termux/files/home/.paila/uploads/1-bill.pdf (bill.pdf, application/pdf)]',
      source: 'app',
    });
    assert.equal(attachOrder.title, 'Rechnung prüfen');

    const longWordOrder = store.createOrder({
      prompt: 'Bitte erstelle eine kurze Zusammenfassung meiner heutigen Termine und offenen Aufgaben in Bern',
      source: 'app',
    });
    assert.ok(longWordOrder.title.length <= 72);
    assert.ok(longWordOrder.title.endsWith('…'));
    assert.ok(!longWordOrder.title.endsWith(' …'));
  });

  it('AgyRunner uses --print=<prompt> and --conversation, strips stderr noise, checks availability, and handles timeout/error', async () => {
    const calls = [];
    const tokenFile = path.join(tmpDir, 'antigravity-oauth-token');
    fs.writeFileSync(tokenFile, '{}', 'utf8');

    const runner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      skipPermissions: false,
      timeoutMs: 120,
      tokenPaths: [tokenFile],
      spawnFn: (bin, args, opts) => {
        calls.push({ bin, args, opts });
        if (args[0] === '--version') {
          return createFakeChild({ stdout: '1.5.30\n', exitCode: 0 });
        }
        if (args[0] === '--print=timeout test') {
          return createFakeChild({ hang: true });
        }
        if (args[0] === '--print=error test') {
          return createFakeChild({
            stderr: 'ERROR: logging before google.InitGoogleLogging()...\nAuth token expired\n',
            exitCode: 1,
          });
        }
        return createFakeChild({
          stdout: 'ERROR: logging before google.InitGoogleLogging()\n\nHere is your summary.\n',
          exitCode: 0,
        });
      },
    });

    const avail = await runner.checkAvailable();
    assert.deepEqual(avail, { installed: true, loggedIn: true });

    const okRes = await runner.runPrompt('Summarize my day', { conversationId: 'conv_42' });
    assert.equal(okRes.ok, true);
    assert.equal(okRes.summary, 'Here is your summary.');
    assert.equal(okRes.conversationId, 'conv_42');
    const promptCall = calls.find((c) => c.args[0].startsWith('--print='));
    assert.deepEqual(promptCall.args, ['--print=Summarize my day', '--mode', 'auto', '--conversation', 'conv_42']);
    assert.deepEqual(promptCall.opts.stdio, ['ignore', 'pipe', 'pipe']);

    const errRes = await runner.runPrompt('error test');
    assert.equal(errRes.ok, false);
    assert.match(errRes.error, /Auth token expired/);
    assert.doesNotMatch(errRes.summary, /google\.Init/);

    const timeoutRes = await runner.runPrompt('timeout test');
    assert.equal(timeoutRes.ok, false);
    assert.match(timeoutRes.error, /timed out/i);
  });

  it('AgyRunner passes --model when configured and loadConfig handles PAILA_AGY_MODEL precedence', async () => {
    const calls = [];
    const spawnFn = (_bin, args) => {
      calls.push(args);
      if (args[0] === '--version') return createFakeChild({ stdout: '1.5.30\n', exitCode: 0 });
      return createFakeChild({ stdout: 'ok\n', exitCode: 0 });
    };

    const withModel = new AgyRunner({
      bin: 'agy',
      mode: 'plan',
      model: '  gemini-4-hydrogen-low  ',
      skipPermissions: false,
      spawnFn,
    });
    await withModel.checkAvailable();
    await withModel.runPrompt('Hello', { conversationId: 'conv_m1', onProgress: () => {} });
    assert.deepEqual(calls[0], ['--version']);
    assert.deepEqual(calls[1], [
      '--print=Hello',
      '--mode', 'plan',
      '--model', 'gemini-4-hydrogen-low',
      '--output-format', 'stream-json',
      '--conversation', 'conv_m1',
    ]);

    const skipPermWithModel = new AgyRunner({
      bin: 'agy',
      model: 'Gemini Hydrogen (Low)',
      skipPermissions: true,
      spawnFn,
    });
    await skipPermWithModel.runPrompt('Hi');
    assert.deepEqual(calls[2], [
      '--print=Hi',
      '--dangerously-skip-permissions',
      '--model', 'Gemini Hydrogen (Low)',
    ]);

    const blankModel = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      model: '   ',
      skipPermissions: false,
      spawnFn,
    });
    await blankModel.runPrompt('No model');
    assert.deepEqual(calls[3], ['--print=No model', '--mode', 'auto']);

    const missingCfg = path.join(tmpDir, 'missing-model-config.json');
    assert.equal(loadConfig({ env: { PAILA_CONFIG_PATH: missingCfg } }).agy.model, '');

    const cfgPath = path.join(tmpDir, 'model-config.json');
    fs.writeFileSync(cfgPath, JSON.stringify({ agy: { model: 'gemini-4-hydrogen-medium' } }), 'utf8');
    assert.equal(
      loadConfig({ env: { PAILA_CONFIG_PATH: cfgPath } }).agy.model,
      'gemini-4-hydrogen-medium'
    );
    assert.equal(
      loadConfig({ env: { PAILA_CONFIG_PATH: cfgPath, PAILA_AGY_MODEL: '  gemini-4-hydrogen-low  ' } }).agy.model,
      'gemini-4-hydrogen-low'
    );
    assert.equal(
      loadConfig({ env: { PAILA_CONFIG_PATH: cfgPath, PAILA_AGY_MODEL: '' } }).agy.model,
      ''
    );
  });

  it('TelegramChannel enforces 6-digit pairing lock, rejects unauthorized chat IDs, and routes owner messages to onOrder', async () => {
    const stateDir = path.join(tmpDir, 'tg-state');
    const sent = [];
    const ordersReceived = [];
    let pollCount = 0;

    const fakeFetch = async (url, init = {}) => {
      if (url.includes('/sendMessage')) {
        const body = JSON.parse(init.body);
        sent.push(body);
        return {
          ok: true,
          status: 200,
          json: async () => ({ ok: true, result: { message_id: sent.length, chat: { id: body.chat_id } } }),
        };
      }
      if (url.includes('/getUpdates')) {
        pollCount++;
        if (pollCount === 1) {
          return {
            ok: true,
            status: 200,
            json: async () => ({
              ok: true,
              result: [
                { update_id: 10, message: { chat: { id: 9999 }, text: 'check status' } },
              ],
            }),
          };
        }
        return new Promise((_, reject) => {
          init.signal?.addEventListener('abort', () => {
            const err = new Error('Aborted');
            err.name = 'AbortError';
            reject(err);
          });
        });
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    };

    const tg = new TelegramChannel({
      botToken: '123456:SECRET_TG_TOKEN',
      stateDir,
      fetchFn: fakeFetch,
      onOrder: async (payload) => {
        ordersReceived.push(payload);
        return { id: 'ord_tg_1', summary: 'All systems nominal.' };
      },
    });

    const initialStatus = tg.getStatus();
    assert.equal(initialStatus.configured, true);
    assert.equal(initialStatus.paired, false);
    assert.match(initialStatus.pairingCode, /^\d{6}$/);
    assert.equal(JSON.stringify(initialStatus).includes('SECRET_TG_TOKEN'), false);
    assert.equal(fs.statSync(path.join(stateDir, 'telegram.json')).mode & 0o777, 0o600);

    // Unpaired rejection + wrong code rejection
    await tg.handleUpdate({ update_id: 1, message: { chat: { id: 111 }, text: 'hello' } });
    await tg.handleUpdate({ update_id: 2, message: { chat: { id: 111 }, text: '/start 000000' } });
    assert.equal(tg.getStatus().paired, false);
    assert.equal(ordersReceived.length, 0);

    // Valid pairing via /start <code>
    const pairRes = await tg.handleUpdate({
      update_id: 3,
      message: { chat: { id: 4242 }, text: `/start ${initialStatus.pairingCode}` },
    });
    assert.equal(pairRes.paired, true);
    assert.equal(tg.getStatus().paired, true);
    assert.equal(tg.getStatus().ownerChatId, '4242');

    // Unauthorized chat ID is rejected
    const unauthRes = await tg.handleUpdate({
      update_id: 4,
      message: { chat: { id: 9999 }, text: 'steal secrets' },
    });
    assert.equal(unauthRes.accepted, false);
    assert.equal(ordersReceived.length, 0);

    // Valid owner message executes onOrder and replies with summary
    const ownerRes = await tg.handleUpdate({
      update_id: 5,
      message: { chat: { id: 4242 }, text: 'Check my inbox' },
    });
    assert.equal(ownerRes.accepted, true);
    assert.equal(ordersReceived.length, 1);
    assert.equal(ordersReceived[0].source, 'telegram');
    assert.equal(sent.at(-1).chat_id, '4242');
    assert.equal(sent.at(-1).text, 'All systems nominal.');

    // Long-polling loop processes updates and stops cleanly
    tg.start();
    await new Promise((r) => setTimeout(r, 30));
    await tg.stop();
    assert.ok(pollCount >= 1);
    assert.equal(ordersReceived.length, 1); // update from chat 9999 rejected in poll
  });

  it('TelegramChannel /support routes inline and follow-up notes to onSupport only for the paired owner', async () => {
    const stateDir = path.join(tmpDir, 'tg-support-state');
    const sent = [];
    const supportCalls = [];
    const ordersReceived = [];
    const fakeFetch = async (url, init = {}) => {
      if (url.includes('/sendMessage')) {
        sent.push(JSON.parse(init.body));
        return { ok: true, status: 200, json: async () => ({ ok: true, result: {} }) };
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    };
    const tg = new TelegramChannel({
      botToken: '123456:SECRET_TG_TOKEN',
      ownerChatId: '4242',
      stateDir,
      fetchFn: fakeFetch,
      onOrder: async (payload) => {
        ordersReceived.push(payload);
        return { id: 'ord_x', summary: 'order done' };
      },
      onSupport: async (payload) => {
        supportCalls.push(payload);
        return `hub: ${payload.note || 'checkup'}`;
      },
    });

    // Non-owner cannot trigger support
    const unauth = await tg.handleUpdate({ update_id: 1, message: { chat: { id: 9999 }, text: '/support help' } });
    assert.equal(unauth.accepted, false);
    assert.equal(supportCalls.length, 0);

    // Inline note
    const inline = await tg.handleUpdate({ update_id: 2, message: { chat: { id: 4242 }, text: '/support Wi-Fi drops' } });
    assert.equal(inline.command, 'support');
    assert.deepEqual(supportCalls.at(-1), { note: 'Wi-Fi drops', channel: 'telegram' });
    assert.equal(sent.at(-1).text, 'hub: Wi-Fi drops');

    // Bare /support prompts, next message becomes the note ("check" => empty note)
    const prompt = await tg.handleUpdate({ update_id: 3, message: { chat: { id: 4242 }, text: '/support@PailaBot' } });
    assert.equal(prompt.command, 'support_prompt');
    await tg.handleUpdate({ update_id: 4, message: { chat: { id: 4242 }, text: 'check' } });
    assert.deepEqual(supportCalls.at(-1), { note: '', channel: 'telegram' });
    assert.equal(sent.at(-1).text, 'hub: checkup');

    // Awaiting state is cleared: the next message is a normal order again
    await tg.handleUpdate({ update_id: 5, message: { chat: { id: 4242 }, text: 'Check my inbox' } });
    assert.equal(supportCalls.length, 2);
    assert.equal(ordersReceived.length, 1);
    assert.equal(sent.at(-1).text, 'order done');
  });

  it('support config is redacted and the runtime posts to the Support Hub with a bounded request', async () => {
    const stateDir = path.join(tmpDir, 'support-rt-state');
    const cfg = loadConfig({
      env: {
        PAILA_STATE_DIR: stateDir,
        PAILA_SUPPORT_HUB_URL: 'https://hub.example.test/',
        PAILA_SUPPORT_TOKEN: 'support_secret_tok',
      },
    });
    assert.equal(cfg.support.hubUrl, 'https://hub.example.test');
    assert.equal(cfg.support.token, 'support_secret_tok');
    assert.equal(JSON.stringify(redactConfig(cfg)).includes('support_secret_tok'), false);
    assert.throws(() => loadConfig({ env: { PAILA_STATE_DIR: stateDir, PAILA_SUPPORT_HUB_URL: 'ftp://x' } }), TypeError);

    const hubCalls = [];
    const sent = [];
    const fetchFn = async (url, init = {}) => {
      if (url.includes('/sendMessage')) {
        sent.push(JSON.parse(init.body));
        return { ok: true, status: 200, json: async () => ({ ok: true, result: {} }) };
      }
      if (url === 'https://hub.example.test/api/paila/support') {
        hubCalls.push(init);
        return { ok: true, status: 200, json: async () => ({ ok: true, summary: 'Device looks healthy.' }) };
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    };
    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '1:TG', ownerChatId: '4242' } },
      { fetchFn }
    );
    try {
      await rt.telegramChannel.handleUpdate({ update_id: 1, message: { chat: { id: 4242 }, text: '/support slow phone' } });
      assert.equal(hubCalls.length, 1);
      assert.equal(hubCalls[0].method, 'POST');
      assert.equal(hubCalls[0].headers.Authorization, 'Bearer support_secret_tok');
      const hubBody = JSON.parse(hubCalls[0].body);
      assert.equal(hubBody.note, 'slow phone');
      assert.equal(hubBody.channel, 'telegram');
      assert.equal(hubBody.localSnapshot.brainOk, true);
      assert.equal(hubBody.localSnapshot.telegramPaired, true);
      assert.ok(hubCalls[0].signal instanceof AbortSignal);
      assert.equal(sent.at(-1).text, 'Device looks healthy.');
    } finally {
      await rt.telegramChannel.stop();
    }
  });

  it('support Hub request still goes out when the local status probe fails', async () => {
    const stateDir = path.join(tmpDir, 'support-rt-probe-state');
    const cfg = loadConfig({
      env: {
        PAILA_STATE_DIR: stateDir,
        PAILA_SUPPORT_HUB_URL: 'https://hub.example.test',
        PAILA_SUPPORT_TOKEN: 'support_secret_tok',
      },
    });
    const hubCalls = [];
    const sent = [];
    const fetchFn = async (url, init = {}) => {
      if (url.includes('/sendMessage')) {
        sent.push(JSON.parse(init.body));
        return { ok: true, status: 200, json: async () => ({ ok: true, result: {} }) };
      }
      if (url === 'https://hub.example.test/api/paila/support') {
        hubCalls.push(init);
        return { ok: true, status: 200, json: async () => ({ ok: true, summary: 'Still triaged.' }) };
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    };
    const agyRunner = {
      checkAvailable: () => { throw new Error('probe exploded'); },
      runPrompt: async () => ({ ok: false, text: '', summary: '', error: 'unused' }),
    };
    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '1:TG', ownerChatId: '4242' } },
      { fetchFn, agyRunner }
    );
    try {
      await rt.telegramChannel.handleUpdate({ update_id: 1, message: { chat: { id: 4242 }, text: '/support help' } });
      assert.equal(hubCalls.length, 1);
      const hubBody = JSON.parse(hubCalls[0].body);
      assert.equal(hubBody.localSnapshot.agyInstalled, false);
      assert.equal(hubBody.localSnapshot.agyLoggedIn, false);
      assert.equal(JSON.stringify(hubBody).includes('support_secret_tok'), false);
      assert.equal(sent.at(-1).text, 'Still triaged.');
    } finally {
      await rt.telegramChannel.stop();
    }
  });

  it('CompanionApiServer enforces Bearer auth, handles orders/reply/setup endpoints, and rejects bad payloads', async () => {
    const stateDir = path.join(tmpDir, 'api-state');
    const cfg = loadConfig({
      env: {
        PAILA_STATE_DIR: stateDir,
        PAILA_BRIDGE_TOKEN: 'phase4_secret_token',
        PAILA_COMPANION_PORT: '8781',
        PAILA_TELEGRAM_BOT_TOKEN: 'tg_secret_tok',
        PAILA_TELEGRAM_OWNER_CHAT_ID: '777',
        PAILA_AGY_BIN: 'agy',
        PAILA_AGY_MODE: 'plan',
        PAILA_AGY_TIMEOUT_MS: '45000',
      },
    });
    const safeCfg = redactConfig(cfg);
    assert.equal(safeCfg.telegram.botToken, '<REDACTED>');
    assert.equal(cfg.companionApi.port, 8781);
    assert.equal(cfg.agy.mode, 'plan');
    assert.equal(cfg.agy.timeoutMs, 45000);

    const tokenFile = path.join(tmpDir, 'api-oauth-tok');
    fs.writeFileSync(tokenFile, '{}', 'utf8');

    const mockRunner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      tokenPaths: [tokenFile],
      spawnFn: (_bin, args) => {
        if (args[0] === '--version') {
          return createFakeChild({ stdout: '1.5.30\n', exitCode: 0 });
        }
        return createFakeChild({
          stdout: `Reply to ${args[0].slice('--print='.length)}`,
          exitCode: 0,
        });
      },
    });

    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      {
        agyRunner: mockRunner,
        fetchFn: async () => ({
          ok: true,
          status: 200,
          json: async () => ({ ok: true, result: [] }),
        }),
      }
    );

    assert.throws(() => new CompanionApiServer({ host: '0.0.0.0', port: 0 }), TypeError);

    const { url } = await rt.companionApi.start();
    try {
      // Health is open
      const healthRes = await fetch(`${url}/health`);
      assert.equal(healthRes.status, 200);
      assert.deepEqual(await healthRes.json(), {
        ok: true,
        service: 'paila-companion-api',
        compat: { brainApi: 1, minBridgeApi: 0 },
      });

      // Unauthorized without Bearer token
      const unauthOrders = await fetch(`${url}/orders`);
      assert.equal(unauthOrders.status, 401);

      const authHeaders = {
        Authorization: 'Bearer phase4_secret_token',
        'Content-Type': 'application/json',
      };

      // Invalid JSON -> 400
      const badJson = await fetch(`${url}/orders`, {
        method: 'POST',
        headers: authHeaders,
        body: '{not-json',
      });
      assert.equal(badJson.status, 400);

      // Oversized payload >64KB -> 413
      const huge = await fetch(`${url}/orders`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ prompt: 'a'.repeat(70_000) }),
      });
      assert.equal(huge.status, 413);

      // POST /orders -> 202 and async execution updates order
      const createRes = await fetch(`${url}/orders`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ prompt: 'Draft weekly status', source: 'app' }),
      });
      assert.equal(createRes.status, 202);
      const createdBody = await createRes.json();
      assert.equal(createdBody.ok, true);
      const orderId = createdBody.order.id;

      // Poll until done
      let fetchedOrder = null;
      for (let i = 0; i < 30; i++) {
        const r = await fetch(`${url}/orders/${orderId}`, { headers: authHeaders });
        const d = await r.json();
        if (d.order.status === 'done') {
          fetchedOrder = d.order;
          break;
        }
        await new Promise((res) => setTimeout(res, 15));
      }
      assert.ok(fetchedOrder);
      assert.equal(fetchedOrder.status, 'done');
      assert.match(fetchedOrder.summary, /Reply to Draft weekly status/);
      assert.ok(fetchedOrder.steps.some((s) => s.label === 'Sent to PAILA'));
      assert.ok(fetchedOrder.steps.some((s) => s.label === 'Reply received'));

      // GET /orders
      const listRes = await fetch(`${url}/orders?limit=5`, { headers: authHeaders });
      assert.equal(listRes.status, 200);
      const listBody = await listRes.json();
      assert.equal(listBody.orders.length, 1);

      // GET /orders/:id 404
      const missingRes = await fetch(`${url}/orders/ord_missing`, { headers: authHeaders });
      assert.equal(missingRes.status, 404);

      // POST /orders/:id/reply -> 202
      const replyRes = await fetch(`${url}/orders/${orderId}/reply`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ text: 'Make it shorter' }),
      });
      assert.equal(replyRes.status, 202);

      let repliedOrder = null;
      for (let i = 0; i < 30; i++) {
        const r = await fetch(`${url}/orders/${orderId}`, { headers: authHeaders });
        const d = await r.json();
        if (d.order.status === 'done' && d.order.messages.length >= 4) {
          repliedOrder = d.order;
          break;
        }
        await new Promise((res) => setTimeout(res, 15));
      }
      assert.ok(repliedOrder);
      assert.equal(repliedOrder.messages.length, 4);
      assert.match(repliedOrder.summary, /Reply to Make it shorter/);

      // POST /orders/live-transcript enforces auth, validates messages, and persists archived voice order
      const unauthTranscript = await fetch(`${url}/orders/live-transcript`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ messages: [{ role: 'user', text: 'hi' }] }),
      });
      assert.equal(unauthTranscript.status, 401);

      const emptyTranscript = await fetch(`${url}/orders/live-transcript`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ messages: [] }),
      });
      assert.equal(emptyTranscript.status, 400);

      const invalidRoleTranscript = await fetch(`${url}/orders/live-transcript`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ messages: [{ role: 'system', text: 'ignored' }] }),
      });
      assert.equal(invalidRoleTranscript.status, 400);

      const transcriptRes = await fetch(`${url}/orders/live-transcript`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({
          messages: [
            { role: 'user', text: 'Erinnere mich an Milch' },
            { role: 'assistant', text: 'Okay, notiert.' },
          ],
        }),
      });
      assert.equal(transcriptRes.status, 201);
      const transcriptBody = await transcriptRes.json();
      assert.equal(transcriptBody.ok, true);
      assert.equal(transcriptBody.order.source, 'voice');
      assert.equal(transcriptBody.order.status, 'done');
      assert.equal(transcriptBody.order.messages.length, 2);

      // GET /setup/status
      const setupStatusRes = await fetch(`${url}/setup/status`, { headers: authHeaders });
      assert.equal(setupStatusRes.status, 200);
      const setupStatus = await setupStatusRes.json();
      assert.deepEqual(setupStatus.agy, { installed: true, loggedIn: true });
      assert.equal(setupStatus.telegram.configured, false);

      // POST /setup/telegram
      const tgSetupRes = await fetch(`${url}/setup/telegram`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ botToken: '999:NEW_TOKEN' }),
      });
      assert.equal(tgSetupRes.status, 200);
      const tgSetup = await tgSetupRes.json();
      assert.equal(tgSetup.telegram.configured, true);
      assert.equal(JSON.stringify(tgSetup).includes('999:NEW_TOKEN'), false);
    } finally {
      await rt.telegramChannel.stop();
      await rt.companionApi.stop();
    }
  });

  it('executeOrder records canonical English Execution failed step when runner fails without an error message', async () => {
    const stateDir = path.join(tmpDir, 'order-fail-state');
    const cfg = loadConfig({ env: { PAILA_STATE_DIR: stateDir } });
    const failingRunner = {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async () => ({ ok: false, text: '', summary: '', error: '' }),
    };
    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      { agyRunner: failingRunner }
    );
    const order = rt.orderStore.createOrder({ prompt: 'Run broken task', source: 'app' });
    const done = await rt.executeOrder(order);
    assert.equal(done.status, 'error');
    assert.deepEqual(
      done.steps.map((s) => ({ label: s.label, ok: s.ok })),
      [
        { label: 'Sent to PAILA', ok: true },
        { label: 'Execution failed', ok: false },
      ]
    );
  });

  it('AgyRunner streams NDJSON tool steps and text deltas when onProgress is passed, and OrderStore tracks draft messages', async () => {
    const stateDir = path.join(tmpDir, 'stream-state');
    const cfg = loadConfig({ env: { PAILA_STATE_DIR: stateDir } });
    const tokenFile = path.join(tmpDir, 'stream-oauth-tok');
    fs.writeFileSync(tokenFile, '{}', 'utf8');
    const seenArgs = [];
    const seenEvents = [];

    const ndjson = [
      JSON.stringify({ event: 'init', conversation_id: 'conv_stream_9' }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 1, state: 'ACTIVE', step_type: 'tool', tool_name: 'search_web' },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 1, state: 'DONE', step_type: 'tool', tool_name: 'search_web' },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: {
          step_index: 2,
          state: 'ACTIVE',
          step_type: 'tool',
          tool_name: 'run_command',
          tool_info: { parameters: { toolSummary: 'Check weather' } },
        },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 3, state: 'ACTIVE', step_type: 'agent_response', text_delta: 'Hello ' },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 3, state: 'DONE', step_type: 'agent_response', text_delta: 'world!' },
      }),
      JSON.stringify({
        event: 'result',
        result: { conversation_id: 'conv_stream_9', status: 'SUCCESS', response: 'Hello world!\n' },
      }),
    ].join('\n') + '\n';

    const runner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      tokenPaths: [tokenFile],
      spawnFn: (_bin, args) => {
        seenArgs.push(args);
        if (args[0] === '--version') return createFakeChild({ stdout: '1.5.32\n', exitCode: 0 });
        return createFakeChild({ stdout: ndjson, exitCode: 0 });
      },
    });

    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      { agyRunner: runner }
    );
    const origRun = runner.runPrompt.bind(runner);
    runner.runPrompt = (p, opts) => origRun(p, {
      ...opts,
      onProgress: (ev) => {
        seenEvents.push(ev);
        opts?.onProgress?.(ev);
      },
    });

    const order = rt.orderStore.createOrder({ prompt: 'Check weather', source: 'app' });
    const done = await rt.executeOrder(order);
    const promptArgs = seenArgs.find((a) => a[0].startsWith('--print='));
    assert.ok(promptArgs.includes('--output-format'));
    assert.ok(promptArgs.includes('stream-json'));
    assert.equal(done.status, 'done');
    assert.equal(done.conversationId, 'conv_stream_9');
    assert.deepEqual(
      done.steps.map((s) => s.label),
      ['Sent to PAILA', 'Searching the web…', 'Check weather…', 'Reply received']
    );
    assert.ok(seenEvents.some((e) => e.type === 'text' && e.text === 'Hello '));
    assert.equal(done.messages.length, 2);
    assert.equal(done.messages[1].text, 'Hello world!');
    assert.equal(done.messages[1].draft, undefined);

    // Direct draft upsert/finalize round-trip
    const o2 = rt.orderStore.createOrder({ prompt: 'Draft test', source: 'app' });
    const d1 = rt.orderStore.upsertDraftMessage(o2.id, 'Part 1');
    assert.equal(d1.messages.length, 2);
    assert.equal(d1.messages[1].draft, true);
    const d2 = rt.orderStore.upsertDraftMessage(o2.id, 'Part 1 + 2');
    assert.equal(d2.messages.length, 2);
    assert.equal(d2.messages[1].text, 'Part 1 + 2');
    const fin = rt.orderStore.finalizeDraftMessage(o2.id, 'Final');
    assert.equal(fin.messages.length, 2);
    assert.equal(fin.messages[1].text, 'Final');
    assert.equal(fin.messages[1].draft, undefined);

    // Voice transcript extraction & audio-read step label
    const voiceNdjson = [
      JSON.stringify({ event: 'init', conversation_id: 'conv_voice_1' }),
      JSON.stringify({
        event: 'step_update',
        step_update: {
          step_index: 1,
          state: 'ACTIVE',
          step_type: 'tool',
          tool_name: 'read_file',
          tool_info: { parameters: { Path: '/tmp/voice-input.wav' } },
        },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 2, state: 'ACTIVE', step_type: 'agent_response', text_delta: '[TRANSCRIPT] Wie wird' },
      }),
      JSON.stringify({
        event: 'step_update',
        step_update: { step_index: 2, state: 'DONE', step_type: 'agent_response', text_delta: ' das Wetter?\n\nEs wird sonnig.' },
      }),
      JSON.stringify({
        event: 'result',
        result: { conversation_id: 'conv_voice_1', status: 'SUCCESS', response: '[TRANSCRIPT] Wie wird das Wetter?\n\nEs wird sonnig.' },
      }),
    ].join('\n') + '\n';

    const voiceRunner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      tokenPaths: [tokenFile],
      spawnFn: (_bin, args) => {
        if (args[0] === '--version') return createFakeChild({ stdout: '1.5.32\n', exitCode: 0 });
        assert.match(args[0], /\[TRANSCRIPT\]/);
        return createFakeChild({ stdout: voiceNdjson, exitCode: 0 });
      },
    });
    const vrt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      { agyRunner: voiceRunner }
    );
    const vo = vrt.orderStore.createOrder({
      prompt: 'Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.\n[Attached files: /tmp/voice-input.wav]',
      source: 'voice',
    });
    assert.equal(vo.title, 'Sprachnachricht');
    const vdone = await vrt.executeOrder(vo);
    assert.equal(vdone.title, 'Wie wird das Wetter?');
    assert.equal(vdone.messages[0].text, 'Wie wird das Wetter?\n[Attached files: /tmp/voice-input.wav]');
    assert.equal(vdone.messages[1].text, 'Es wird sonnig.');
    assert.equal(vdone.summary, 'Es wird sonnig.');
    assert.ok(vdone.steps.some((s) => s.label === 'Listening to voice message…'));

    // Multi-turn voice reply without conversationId preserves both [TRANSCRIPT] format and prior history
    const multiVoicePrompts = [];
    const multiRunner = {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async (prompt) => {
        multiVoicePrompts.push(prompt);
        return {
          ok: true,
          text: '[TRANSCRIPT] Und morgen?\n\nMorgen wird es bewölkt.',
          summary: '[TRANSCRIPT] Und morgen?\n\nMorgen wird es bewölkt.',
          conversationId: null,
        };
      },
    };
    const mrt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      { agyRunner: multiRunner }
    );
    const mo = mrt.orderStore.createOrder({ prompt: 'Wetter heute?', source: 'app' });
    mrt.orderStore.appendMessage(mo.id, { role: 'assistant', text: 'Heute 20 Grad.' });
    const voiceReplyPrompt = 'Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.\n[Attached files: /tmp/reply.wav]';
    mrt.orderStore.appendMessage(mo.id, { role: 'user', text: voiceReplyPrompt });
    const mdone = await mrt.replyOrder(mo, voiceReplyPrompt);
    assert.match(multiVoicePrompts[0], /\[TRANSCRIPT\]/);
    assert.match(multiVoicePrompts[0], /Previous conversation in this order/);
    assert.equal(mdone.title, 'Wetter heute?');
    assert.equal(mdone.messages.at(-2).text, 'Und morgen?\n[Attached files: /tmp/reply.wav]');
    assert.equal(mdone.messages.at(-1).text, 'Morgen wird es bewölkt.');

    // Stream UTF-8 multi-byte chunk splitting and non-SUCCESS result status without error text
    const utf8Text = 'Grüße aus Zürich…';
    const utf8Line = JSON.stringify({
      event: 'step_update',
      step_update: { step_index: 1, state: 'ACTIVE', step_type: 'agent_response', text_delta: utf8Text },
    }) + '\n' + JSON.stringify({
      event: 'result',
      result: { status: 'SUCCESS', response: utf8Text },
    }) + '\n';
    const utf8Buf = Buffer.from(utf8Line, 'utf8');
    const splitAt = utf8Buf.indexOf(Buffer.from('ü', 'utf8')) + 1; // split mid-codepoint!
    const splitRunner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      tokenPaths: [tokenFile],
      spawnFn: () => {
        const child = new EventEmitter();
        child.stdout = new EventEmitter();
        child.stderr = new EventEmitter();
        child.kill = () => {};
        setTimeout(() => {
          child.stdout.emit('data', utf8Buf.subarray(0, splitAt));
          child.stdout.emit('data', utf8Buf.subarray(splitAt));
          child.emit('close', 0);
        }, 5);
        return child;
      },
    });
    const streamedUtf8 = [];
    const utf8Res = await splitRunner.runPrompt('utf8', {
      onProgress: (ev) => {
        if (ev.type === 'text') streamedUtf8.push(ev.text);
      },
    });
    assert.equal(utf8Res.ok, true);
    assert.equal(streamedUtf8[0], utf8Text);

    const statusErrRunner = new AgyRunner({
      bin: 'agy',
      mode: 'auto',
      tokenPaths: [tokenFile],
      spawnFn: () => createFakeChild({
        stdout: JSON.stringify({ event: 'result', result: { status: 'FAILED' } }) + '\n',
        exitCode: 0,
      }),
    });
    const statusErrRes = await statusErrRunner.runPrompt('fail status', { onProgress: () => {} });
    assert.equal(statusErrRes.ok, false);
    assert.match(statusErrRes.error, /FAILED/);

    // A blank result response falls back to the streamed text instead of losing the reply
    const blankRunner = new AgyRunner({
      tokenPaths: [tokenFile],
      spawnFn: () => createFakeChild({
        stdout: [
          { event: 'step_update', step_update: { step_index: 1, state: 'DONE', step_type: 'agent_response', text_delta: 'Streamed' } },
          { event: 'result', result: { status: 'SUCCESS', response: '' } },
        ].map((e) => JSON.stringify(e)).join('\n'),
      }),
    });
    const blankRes = await blankRunner.runPrompt('blank', { onProgress: () => {} });
    assert.equal(blankRes.ok, true);
    assert.equal(blankRes.text, 'Streamed');
  });

  it('ignores late progress after a turn, clears stale drafts on reload, and never shows the transcript marker', async () => {
    const stateDir = path.join(tmpDir, 'late-progress-state');
    const cfg = loadConfig({ env: { PAILA_STATE_DIR: stateDir } });
    const voicePrompt = 'Please listen to this voice message and handle my request directly.\n[Attached files: /tmp/v.wav]';
    let reply = '';
    let progress = null;
    const rt = createBrainRuntime(
      { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
      {
        agyRunner: {
          checkAvailable: async () => ({ installed: true, loggedIn: true }),
          runPrompt: async (_prompt, { onProgress }) => {
            progress = onProgress;
            onProgress({ type: 'text', text: 'Partial' });
            return { ok: true, text: reply, summary: reply, conversationId: null };
          },
        },
      }
    );

    reply = 'Final answer';
    const done = await rt.executeOrder(rt.orderStore.createOrder({ prompt: 'Hello', source: 'app' }));
    progress({ type: 'text', text: 'Late buffered output' });
    progress({ type: 'step', label: 'Late step' });
    assert.deepEqual(rt.orderStore.getOrder(done.id), done);
    assert.deepEqual(done.messages.map((m) => m.text), ['Hello', 'Final answer']);

    for (const [raw, userText, expected] of [
      ['[TRANSCRIPT]\n\nI could not hear anything.', voicePrompt, 'I could not hear anything.'],
      ['[TRANSCRIPT] Just a note', 'Just a note\n[Attached files: /tmp/v.wav]', 'Just a note'],
    ]) {
      reply = raw;
      const o = await rt.executeOrder(rt.orderStore.createOrder({ prompt: voicePrompt, source: 'app' }));
      assert.equal(o.messages[0].text, userText);
      assert.equal(o.messages.at(-1).text, expected);
      assert.equal(o.summary.includes('[TRANSCRIPT]'), false);
    }

    // A transcript recognized in a later turn names the order but keeps its original prompt
    const multi = rt.orderStore.createOrder({ prompt: voicePrompt, source: 'app' });
    rt.orderStore.appendMessage(multi.id, { role: 'user', text: voicePrompt });
    const named = rt.orderStore.setLastUserTranscript(multi.id, 'Weather tomorrow?');
    assert.equal(named.title, 'Weather tomorrow?');
    assert.equal(named.prompt, voicePrompt);

    const crashed = rt.orderStore.createOrder({ prompt: 'Crash', source: 'app' });
    rt.orderStore.upsertDraftMessage(crashed.id, 'Half a reply');
    const reloaded = new OrderStore({ stateDir }).getOrder(crashed.id);
    assert.equal(reloaded.messages[1].text, 'Half a reply');
    assert.equal(reloaded.messages[1].draft, undefined);
  });

  it('OrderStore keeps waiting_approval while pendingApprovalIds is non-empty and protects running turns from late results', () => {
    const stateDir = path.join(tmpDir, 'pending-approvals-state');
    const store = new OrderStore({ stateDir }).load();

    const o1 = store.createOrder({ prompt: 'Two approvals', source: 'app' });
    store.addPendingApproval(o1.id, 'apr_1');
    store.addPendingApproval(o1.id, 'apr_2');
    const waiting = store.updateOrder(o1.id, { status: 'done' });
    assert.equal(waiting.status, 'waiting_approval');
    assert.deepEqual(waiting.pendingApprovalIds, ['apr_1', 'apr_2']);

    // Resolving one leaves waiting_approval
    const afterOne = store.resolvePendingApproval(o1.id, 'apr_1', { nextStatus: 'done' });
    assert.equal(afterOne.status, 'waiting_approval');
    assert.deepEqual(afterOne.pendingApprovalIds, ['apr_2']);

    // Resolving second transitions to done
    const afterTwo = store.resolvePendingApproval(o1.id, 'apr_2', { nextStatus: 'done', summary: 'All done' });
    assert.equal(afterTwo.status, 'done');
    assert.deepEqual(afterTwo.pendingApprovalIds, []);

    // Late result on a running turn must not change its running status
    const o2 = store.createOrder({ prompt: 'Running turn', source: 'app' });
    store.addPendingApproval(o2.id, 'apr_late');
    assert.equal(store.getOrder(o2.id).status, 'running');
    const afterLate = store.resolvePendingApproval(o2.id, 'apr_late', { nextStatus: 'error', summary: 'Late error' });
    assert.equal(afterLate.status, 'running');
    assert.deepEqual(afterLate.pendingApprovalIds, []);
  });
});
