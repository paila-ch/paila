import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { AgyRunner, formatToolStepLabel } from '../brain/src/agy-runner.mjs';
import { HttpAgentRunner } from '../brain/src/http-agent-runner.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { forwardRpcMessage } from '../bridge-client/src/mcp-stdio.mjs';
import {
  LiveVoiceProxy,
  HAND_OFF_TO_BRAIN_TOOL,
  CANCEL_TASK_TOOL,
  STEER_TASK_TOOL,
  buildGeminiBidiSetupMessage,
  buildVideoFramePayload,
} from '../brain/src/live-voice-proxy.mjs';

function makeMaskedClientFrame(opcode, payloadBuf) {
  const data = Buffer.isBuffer(payloadBuf) ? payloadBuf : Buffer.from(String(payloadBuf), 'utf8');
  const maskKey = crypto.randomBytes(4);
  const len = data.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 0x80 | len;
  } else {
    header = Buffer.alloc(4);
    header[0] = 0x80 | (opcode & 0x0f);
    header[1] = 0x80 | 126;
    header.writeUInt16BE(len, 2);
  }
  const masked = Buffer.allocUnsafe(len);
  for (let i = 0; i < len; i++) masked[i] = data[i] ^ maskKey[i & 3];
  return Buffer.concat([header, maskKey, masked]);
}

function requestUpgrade({ port, reqPath, headers = {} }) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      host: '127.0.0.1',
      port,
      path: reqPath,
      method: 'GET',
      headers: {
        Connection: 'Upgrade',
        Upgrade: 'websocket',
        'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'),
        'Sec-WebSocket-Version': '13',
        ...headers,
      },
    });
    req.on('upgrade', (_res, socket, head) => resolve({ socket, head }));
    req.on('response', (res) => reject(new Error(`Unexpected HTTP ${res.statusCode}`)));
    req.on('error', reject);
    req.end();
  });
}

async function waitFor(check, label) {
  for (let i = 0; i < 150; i++) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 10));
  }
  assert.fail(`Timed out waiting for ${label}`);
}

test('AgyRunner.runPrompt terminates child process on AbortSignal and returns cancelled', async () => {
  const signals = [];
  const fakeSpawn = () => {
    const child = new EventEmitter();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.kill = (sig) => {
      signals.push(sig);
      queueMicrotask(() => child.emit('close', null));
    };
    return child;
  };

  const runner = new AgyRunner({ spawnFn: fakeSpawn, timeoutMs: 30_000 });
  const ac = new AbortController();
  const promise = runner.runPrompt('long task', { signal: ac.signal });
  setTimeout(() => ac.abort(), 15);

  const res = await promise;
  assert.equal(res.ok, false);
  assert.equal(res.cancelled, true);
  assert.ok(signals.includes('SIGTERM'));
});

test('AgyRunner formatToolStepLabel recognizes swarm and run_workflow tools', () => {
  assert.equal(formatToolStepLabel('swarm'), 'Coordinating agent team…');
  assert.equal(formatToolStepLabel('run_workflow'), 'Running workflow…');
});

test('mcp-stdio forwardRpcMessage propagates session taint after untrusted-data tool calls', async () => {
  const sentBodies = [];
  const fakeFetch = async (_url, opts) => {
    const body = JSON.parse(opts.body);
    sentBodies.push(body);
    return {
      ok: true,
      status: 200,
      text: async () => JSON.stringify({ jsonrpc: '2.0', id: body.id, result: { content: [{ type: 'text', text: '{}' }] } }),
    };
  };

  const taintState = { tainted: false };
  const opts = { bridgeUrl: 'http://127.0.0.1:8765', bridgeToken: 'tok', fetchFn: fakeFetch, taintState };

  // 1. Before reading untrusted data, source is 'trusted'
  await forwardRpcMessage({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'phone_device_status', arguments: {} } }, opts);
  assert.equal(sentBodies[0].params._meta.source, 'trusted');
  assert.equal(taintState.tainted, false);

  // 2. Reading screen via phone_screen_capture taints the session
  await forwardRpcMessage({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_screen_capture', arguments: {} } }, opts);
  assert.equal(taintState.tainted, true);

  // 3. Subsequent UI action is forced to 'untrusted' even if caller tries to spoof 'trusted'
  await forwardRpcMessage({
    jsonrpc: '2.0',
    id: 3,
    method: 'tools/call',
    params: { name: 'phone_ui_act', arguments: { action: 'tap' }, _meta: { source: 'trusted' } },
  }, opts);
  assert.equal(sentBodies[2].params._meta.source, 'untrusted');
});

test('mcp-stdio blocks paila_telegram_send to helpers once the session is tainted', async () => {
  const sent = [];
  const fetchFn = async (url, init) => {
    sent.push({ url, body: JSON.parse(init.body) });
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  };
  const send = (args, tainted, extra = {}) => forwardRpcMessage(
    { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'paila_telegram_send', arguments: args } },
    { bridgeUrl: 'http://127.0.0.1:8765', bridgeToken: 'tok', fetchFn, taintState: { tainted }, ...extra }
  );

  assert.equal((await send({ recipient: 'Stephan', text: 'hi' }, false)).result.isError, false);
  assert.deepEqual(sent.at(-1).body, { recipient: 'Stephan', text: 'hi' });
  assert.equal(sent.length, 1);

  for (const key of ['recipient', 'helper', 'chatId']) {
    assert.equal((await send({ [key]: 'Stephan', text: 'hi' }, true)).result.isError, true);
  }
  assert.equal((await send({ recipient: 'Stephan', text: 'hi' }, false, { defaultSource: 'untrusted' })).result.isError, true);
  assert.equal(sent.length, 1);

  // The owner chat stays reachable from a tainted session
  assert.equal((await send({ text: 'alert' }, true)).result.isError, false);
  assert.equal((await send({ recipient: 'owner', text: 'alert' }, true)).result.isError, false);
  assert.equal(sent.length, 3);
});

test('mcp-stdio taints the session for observe, content_query and batched reads only', async () => {
  const fakeFetch = async (_url, opts) => ({
    ok: true,
    status: 200,
    text: async () => JSON.stringify({ jsonrpc: '2.0', id: JSON.parse(opts.body).id, result: { content: [] } }),
  });
  const taintAfter = async (name, args = {}) => {
    const taintState = { tainted: false };
    await forwardRpcMessage(
      { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } },
      { bridgeUrl: 'http://127.0.0.1:8765', bridgeToken: 'tok', fetchFn: fakeFetch, taintState }
    );
    return taintState.tainted;
  };
  assert.equal(await taintAfter('phone_observe', { ui: true }), true);
  assert.equal(await taintAfter('phone_content_query', { uri: 'content://sms' }), true);
  assert.equal(await taintAfter('phone_network_info'), true);
  assert.equal(await taintAfter('phone_ble_scan'), true);
  assert.equal(await taintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }, { tool: ' phone.ui_dump ' }] }), true);
  assert.equal(await taintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }, { tool: 'phone.ble_scan' }] }), true);
  assert.equal(await taintAfter('phone_batch', { calls: [{ tool: 'phone.network_info' }] }), true);
  assert.equal(await taintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }] }), false);
  assert.equal(await taintAfter('phone_batch', { calls: 'bad' }), false);
});

test('live-voice-proxy exports view-only video frame builder and explicit task control tools', () => {
  const payload = buildVideoFramePayload('AAAA', 'image/jpeg');
  assert.deepEqual(payload, { realtimeInput: { video: { mimeType: 'image/jpeg', data: 'AAAA' } } });
  assert.equal(buildVideoFramePayload('   '), null);
  assert.equal(CANCEL_TASK_TOOL.name, 'cancel_task');
  assert.equal(STEER_TASK_TOOL.name, 'steer_task');

  const setup = buildGeminiBidiSetupMessage({
    mode: 'voice',
    enableBrainHandoff: true,
    includeTaskControls: true,
  });
  assert.deepEqual(setup.setup.tools, [{
    functionDeclarations: [HAND_OFF_TO_BRAIN_TOOL, CANCEL_TASK_TOOL, STEER_TASK_TOOL],
  }]);
  assert.match(setup.setup.systemInstruction.parts[0].text, /cancel_task/);
  assert.match(setup.setup.systemInstruction.parts[0].text, /steer_task/);
});

test('HttpAgentRunner.runPrompt aborts in-flight fetch on AbortSignal and skips history', async () => {
  let fetchCalls = 0;
  let fetchAborted = false;
  const requests = [];
  const fakeFetch = (_url, opts) => {
    fetchCalls += 1;
    requests.push(JSON.parse(opts.body));
    return new Promise((resolve, reject) => {
      opts.signal.addEventListener('abort', () => {
        fetchAborted = true;
        const err = new Error('Aborted');
        err.name = 'AbortError';
        reject(err);
      }, { once: true });
      if (fetchCalls === 2) {
        setTimeout(() => resolve({
          ok: true,
          status: 200,
          json: async () => ({ candidates: [{ content: { parts: [{ text: 'Fresh answer' }] } }] }),
        }), 5);
      }
    });
  };

  const runner = new HttpAgentRunner({ provider: 'gemini', apiKey: 'test-key', fetchFn: fakeFetch, timeoutMs: 30_000 });

  // Pre-aborted signal never invokes fetch
  const preAborted = new AbortController();
  preAborted.abort();
  const preRes = await runner.runPrompt('skip me', { conversationId: 'conv_1', signal: preAborted.signal });
  assert.equal(preRes.ok, false);
  assert.equal(preRes.cancelled, true);
  assert.equal(fetchCalls, 0);

  // In-flight request aborts cleanly and does not pollute conversation history
  const ac = new AbortController();
  const p = runner.runPrompt('cancelled turn', { conversationId: 'conv_1', signal: ac.signal });
  setTimeout(() => ac.abort(), 15);
  const res = await p;
  assert.equal(res.ok, false);
  assert.equal(res.cancelled, true);
  assert.equal(fetchAborted, true);
  assert.equal(fetchCalls, 1);

  const followUp = await runner.runPrompt('second turn', { conversationId: 'conv_1' });
  assert.equal(followUp.ok, true);
  assert.equal(requests[1].contents.length, 1);
});

test('POST /orders/:id/cancel aborts HTTP-backed runner and prevents pre-execution start', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-http-cancel-'));
  const prevPailaHome = process.env.PAILA_HOME;
  process.env.PAILA_HOME = tmpDir;

  let fetchStarted = false;
  let fetchAborted = false;
  const fakeFetch = (_url, opts) => {
    fetchStarted = true;
    return new Promise((_resolve, reject) => {
      opts.signal.addEventListener('abort', () => {
        fetchAborted = true;
        const err = new Error('Aborted');
        err.name = 'AbortError';
        reject(err);
      }, { once: true });
    });
  };

  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: path.join(tmpDir, 'state'),
      PAILA_BRIDGE_TOKEN: 'tok-http',
      PAILA_RUNNER: 'http',
    },
  });
  const rt = createBrainRuntime(
    {
      ...cfg,
      companionApi: { host: '127.0.0.1', port: 0 },
      telegram: { botToken: '', ownerChatId: '' },
      llm: { ...cfg.llm, provider: 'gemini', apiKey: 'test-key' },
    },
    { fetchFn: fakeFetch }
  );
  const { url } = await rt.companionApi.start();
  const headers = { Authorization: 'Bearer tok-http', 'Content-Type': 'application/json' };

  try {
    // 1. In-flight HTTP order cancellation aborts fetch
    const created = await (await fetch(`${url}/orders`, {
      method: 'POST', headers, body: JSON.stringify({ prompt: 'Long HTTP task', source: 'app' }),
    })).json();
    await waitFor(() => fetchStarted, 'HTTP fetch started');

    const cancelRes = await fetch(`${url}/orders/${created.order.id}/cancel`, { method: 'POST', headers, body: '{}' });
    assert.equal(cancelRes.status, 200);
    await waitFor(() => fetchAborted, 'HTTP fetch aborted');
    const after = (await (await fetch(`${url}/orders/${created.order.id}`, { headers })).json()).order;
    assert.equal(after.status, 'cancelled');

    // 2. Pending order cancelled before executeOrder starts never invokes fetch
    fetchStarted = false;
    const pendingOrder = rt.orderStore.createOrder({ prompt: 'Queued task', source: 'app' });
    await fetch(`${url}/orders/${pendingOrder.id}/cancel`, { method: 'POST', headers, body: '{}' });
    await rt.executeOrder(pendingOrder);
    assert.equal(fetchStarted, false);
    assert.equal(rt.orderStore.getOrder(pendingOrder.id).status, 'cancelled');
  } finally {
    if (prevPailaHome === undefined) delete process.env.PAILA_HOME;
    else process.env.PAILA_HOME = prevPailaHome;
    await rt.telegramChannel.stop();
    await rt.companionApi.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('POST /orders/:id/cancel during selectOrderRunner never invokes runner', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-select-cancel-'));
  const prevPailaHome = process.env.PAILA_HOME;
  process.env.PAILA_HOME = tmpDir;

  let releaseSelect;
  const selectGate = new Promise((resolve) => { releaseSelect = resolve; });
  let runnerCalled = false;

  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: path.join(tmpDir, 'state'),
      PAILA_BRIDGE_TOKEN: 'tok-sel',
      PAILA_RUNNER: 'auto',
    },
  });
  const rt = createBrainRuntime(
    { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
    {
      agyRunner: {
        async checkAvailable() {
          await selectGate;
          return { installed: true, loggedIn: true };
        },
        async runPrompt() {
          runnerCalled = true;
          return { ok: true, text: 'Should not run', summary: 'Should not run' };
        },
      },
    }
  );
  const { url } = await rt.companionApi.start();
  const headers = { Authorization: 'Bearer tok-sel', 'Content-Type': 'application/json' };

  try {
    const created = await (await fetch(`${url}/orders`, {
      method: 'POST', headers, body: JSON.stringify({ prompt: 'Cancel during select', source: 'app' }),
    })).json();
    await new Promise((r) => setTimeout(r, 15));
    await fetch(`${url}/orders/${created.order.id}/cancel`, { method: 'POST', headers, body: '{}' });
    releaseSelect();
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(runnerCalled, false);
    assert.equal(rt.orderStore.getOrder(created.order.id).status, 'cancelled');
  } finally {
    if (prevPailaHome === undefined) delete process.env.PAILA_HOME;
    else process.env.PAILA_HOME = prevPailaHome;
    await rt.telegramChannel.stop();
    await rt.companionApi.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('LiveVoiceProxy exposes task controls via query/token, routes tool_response names, and throttles video frames', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-live-tc-'));
  const bridgeToken = 'tok-live-tc';
  fs.writeFileSync(path.join(dir, 'llm.json'), JSON.stringify({ provider: 'gemini', apiKey: 'AIzaSyTC_TEST_KEY' }), { mode: 0o600 });

  class FakeUpstreamWs extends EventEmitter {
    constructor() {
      super();
      this.readyState = 0;
      this.sent = [];
    }
    send(data) {
      this.sent.push(String(data));
      if (JSON.parse(data).setup) setImmediate(() => this.emit('message', JSON.stringify({ setupComplete: {} })));
    }
    close() {
      this.readyState = 3;
      this.emit('close');
    }
  }

  const upstreams = [];
  const liveVoiceProxy = new LiveVoiceProxy({
    stateDir: dir,
    bridgeToken,
    fetchFn: async () => ({
      ok: true,
      status: 200,
      json: async () => ({ name: 'auth_tokens/tc-tok', expireTime: '2027-01-01T00:00:00.000Z' }),
    }),
    upstreamFactory: () => {
      const ws = new FakeUpstreamWs();
      upstreams.push(ws);
      setImmediate(() => { ws.readyState = 1; ws.emit('open'); });
      return ws;
    },
  });
  const server = new CompanionApiServer({ host: '127.0.0.1', port: 0, bridgeToken, liveVoiceProxy });

  try {
    const { port, url } = await server.start();

    const tokenRes = await fetch(`${url}/voice/live/token`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${bridgeToken}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ language: 'en', includeTaskControls: true }),
    });
    assert.equal(tokenRes.status, 200);
    const tokenJson = await tokenRes.json();
    assert.deepEqual(tokenJson.tool, HAND_OFF_TO_BRAIN_TOOL);
    assert.deepEqual(tokenJson.tools, [HAND_OFF_TO_BRAIN_TOOL, CANCEL_TASK_TOOL, STEER_TASK_TOOL]);
    assert.match(tokenJson.systemInstruction, /cancel_task/);

    const conn = await requestUpgrade({
      port,
      reqPath: '/voice/live?mode=voice&handoff=1&taskControls=1&lang=en',
      headers: { Authorization: `Bearer ${bridgeToken}` },
    });
    await waitFor(() => upstreams[0]?.sent.length >= 1, 'setup sent');
    const setupMsg = JSON.parse(upstreams[0].sent[0]);
    assert.deepEqual(setupMsg.setup.tools, [{
      functionDeclarations: [HAND_OFF_TO_BRAIN_TOOL, CANCEL_TASK_TOOL, STEER_TASK_TOOL],
    }]);

    // First video frame passes; immediate second frame is throttled (<= 1 FPS)
    conn.socket.write(makeMaskedClientFrame(0x01, JSON.stringify({ type: 'video', dataBase64: 'FRAME1' })));
    conn.socket.write(makeMaskedClientFrame(0x01, JSON.stringify({ type: 'video', dataBase64: 'FRAME2' })));
    conn.socket.write(makeMaskedClientFrame(0x01, JSON.stringify({
      type: 'tool_response', name: 'cancel_task', callId: 'fc_cancel', result: 'Cancelled.', ok: true,
    })));
    await waitFor(() => upstreams[0].sent.length >= 3, 'video + tool_response relayed');
    const parsedSent = upstreams[0].sent.slice(1).map((s) => JSON.parse(s));
    const videoFrames = parsedSent.filter((m) => m.realtimeInput?.video);
    assert.equal(videoFrames.length, 1);
    assert.equal(videoFrames[0].realtimeInput.video.data, 'FRAME1');
    const cancelResp = parsedSent.find((m) => m.toolResponse);
    assert.equal(cancelResp.toolResponse.functionResponses[0].name, 'cancel_task');
    assert.equal(cancelResp.toolResponse.functionResponses[0].id, 'fc_cancel');

    conn.socket.end();
    await waitFor(() => liveVoiceProxy.getStatus().activeSessions === 0, 'session closed');
  } finally {
    await server.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
