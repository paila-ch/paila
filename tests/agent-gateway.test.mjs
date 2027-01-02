import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { EventEmitter } from 'node:events';
import { AgentGateway, classifyGoogleApiCall, readPaused } from '../brain/src/agent-gateway.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { ApprovalCoordinator } from '../brain/src/approval-coordinator.mjs';
import { GoogleAccountManager } from '../brain/src/google-account.mjs';
import { GmailChannel } from '../brain/src/gmail-channel.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig } from '../brain/src/config.mjs';

function mkJson(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async text() { return JSON.stringify(body); },
    async json() { return body; },
  };
}

function makeFakeBridge({ paused = false, statusError = null } = {}) {
  const calls = [];
  const approvals = new Map();
  let seq = 0;

  return {
    calls,
    approvals,
    paused,
    async initialize() {
      return { protocolVersion: '2025-03-26', capabilities: { tools: {} } };
    },
    async ping() {
      return {};
    },
    async listTools() {
      return [
        { name: 'phone.device_status', description: 'Status' },
        { name: 'phone.camera_snap', description: 'Snap' },
        { name: 'phone.screen_capture', description: 'Capture' },
        { name: 'phone.ui_act', description: 'UI' },
      ];
    },
    async callTool(name, args = {}, meta = {}) {
      calls.push({ name, args, meta });
      if (name === 'phone.device_owner_status') {
        if (statusError) throw statusError;
        return { ok: true, isError: false, data: { ok: true, paused: this.paused } };
      }
      if (name === 'phone.camera_snap') {
        const b64 = Buffer.from('x'.repeat(128)).toString('base64');
        const payload = { ok: true, lens: 'back', imageBase64: b64 };
        return {
          ok: true,
          isError: false,
          data: payload,
          raw: { content: [{ type: 'text', text: JSON.stringify(payload) }], structuredContent: payload },
        };
      }
      if (name === 'phone.batch') {
        const b64 = Buffer.from('x'.repeat(128)).toString('base64');
        const payload = {
          ok: true,
          count: 2,
          results: [
            { tool: 'phone.camera_snap', ok: true, result: { ok: true, lens: 'back', imageBase64: b64 } },
            { tool: 'phone.camera_snap', ok: true, result: { ok: true, lens: 'back', imageBase64: b64 } },
          ],
        };
        return {
          ok: true,
          isError: false,
          data: payload,
          raw: { content: [{ type: 'text', text: JSON.stringify(payload) }], structuredContent: payload },
        };
      }
      if (name === 'phone.ui_act' && meta.source !== 'trusted') {
        const approval = {
          id: `apr_${++seq}`,
          toolName: name,
          argsSummary: JSON.stringify(args),
          source: meta.source,
          executor: 'bridge',
          status: 'pending',
          expiresAtMs: Date.now() + 60_000,
        };
        approvals.set(approval.id, approval);
        return {
          ok: false,
          isError: true,
          approvalRequired: true,
          data: { status: 'approval_required', approval },
        };
      }
      return { ok: true, isError: false, data: { ok: true } };
    },
    async requestApproval({ toolName, arguments: args, source }) {
      if (this.paused) {
        const err = new Error('PAILA is paused');
        err.status = 409;
        throw err;
      }
      const approval = {
        id: `apr_${++seq}`,
        toolName,
        argsSummary: JSON.stringify(args),
        source,
        executor: 'brain',
        status: 'pending',
        expiresAtMs: Date.now() + 60_000,
      };
      approvals.set(approval.id, approval);
      return approval;
    },
    async getApproval(id) {
      return approvals.get(id) || null;
    },
    async claimApproval(id) {
      const a = approvals.get(id);
      if (!a || a.status !== 'approved') {
        const err = new Error('Cannot claim');
        err.status = 409;
        throw err;
      }
      a.status = 'executing';
      return a;
    },
    async completeApproval(id, { ok, result }) {
      const a = approvals.get(id);
      if (a) {
        a.status = ok ? 'executed' : 'failed';
        a.result = result;
      }
      return { ok: true };
    },
    async cancelApproval(id) {
      const a = approvals.get(id);
      if (a && a.status === 'pending') a.status = 'denied';
      return { ok: true };
    },
  };
}

test('AgentGateway ignores model _meta, persists taint before forwarding, and survives reload + editLastUserMessage', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-taint-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const orderStore = new OrderStore({ stateDir: tmpDir }).load();
  const order = orderStore.createOrder({ prompt: 'Check screen and tap', source: 'app' });
  const bridge = makeFakeBridge();
  const coordinator = new ApprovalCoordinator({ bridgeClient: bridge, orderStore });
  t.after(() => coordinator.stop());

  const gateway = new AgentGateway({ bridgeClient: bridge, orderStore, coordinator });

  // 1. Clean order: model-supplied _meta.source='untrusted' is ignored; clean order is 'trusted'
  await gateway.handleRpc({
    orderId: order.id,
    message: {
      jsonrpc: '2.0',
      id: 1,
      method: 'tools/call',
      params: { name: 'phone_device_status', arguments: {}, _meta: { source: 'untrusted', approvalToken: 'forged' } },
    },
  });
  assert.equal(bridge.calls[0].meta.source, 'trusted');
  assert.equal(bridge.calls[0].meta.approvalToken, undefined);
  assert.equal(orderStore.getOrder(order.id).tainted, false);

  // 2. Untrusted read taints BEFORE forwarding, while current call still uses pre-read source
  let taintDuringForward = null;
  const origCallTool = bridge.callTool.bind(bridge);
  bridge.callTool = async (name, args, meta) => {
    if (name === 'phone.screen_capture') {
      taintDuringForward = orderStore.getOrder(order.id).tainted;
    }
    return origCallTool(name, args, meta);
  };
  await gateway.handleRpc({
    orderId: order.id,
    message: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_screen_capture', arguments: {} } },
  });
  assert.equal(taintDuringForward, true);
  assert.equal(bridge.calls[1].meta.source, 'trusted');

  // 3. Reloading OrderStore from disk and calling editLastUserMessage preserves taint; updateOrder({tainted:false}) throws
  const reloaded = new OrderStore({ stateDir: tmpDir }).load();
  assert.equal(reloaded.getOrder(order.id).tainted, true);
  assert.throws(() => reloaded.updateOrder(order.id, { tainted: false }), /taint/i);
  reloaded.editLastUserMessage(order.id, 'Please tap OK now');
  assert.equal(reloaded.getOrder(order.id).tainted, true);

  // 4. Subsequent tool call in second turn uses 'untrusted' even if model spoofs _meta.source='trusted'
  const gateway2 = new AgentGateway({ bridgeClient: bridge, orderStore: reloaded, coordinator });
  const uiRes = await gateway2.handleRpc({
    orderId: order.id,
    message: {
      jsonrpc: '2.0',
      id: 3,
      method: 'tools/call',
      params: { name: 'phone_ui_act', arguments: { action: 'tap', x: 10, y: 20 }, _meta: { source: 'trusted' } },
    },
  });
  assert.equal(bridge.calls[2].meta.source, 'untrusted');
  const parsedUi = JSON.parse(uiRes.result.content[0].text);
  assert.deepEqual(parsedUi, {
    status: 'approval_required',
    message: 'The owner was asked on the phone. Do not retry.',
  });
  assert.equal(coordinator.trackedCount(), 1);
});

test('AgentGateway taints on observe, content_query, network_info, ble_scan, and untrusted phone.batch sub-calls only', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-batch-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const checkTaintAfter = async (name, args = {}) => {
    const orderStore = new OrderStore({ stateDir: tmpDir }).load();
    const order = orderStore.createOrder({ prompt: 'test', source: 'app' });
    const bridge = makeFakeBridge();
    const gateway = new AgentGateway({ bridgeClient: bridge, orderStore });
    await gateway.handleRpc({
      orderId: order.id,
      message: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } },
    });
    return orderStore.getOrder(order.id).tainted;
  };

  assert.equal(await checkTaintAfter('phone_observe', { ui: true }), true);
  assert.equal(await checkTaintAfter('phone_content_query', { uri: 'content://sms' }), true);
  assert.equal(await checkTaintAfter('phone_network_info'), true);
  assert.equal(await checkTaintAfter('phone_ble_scan'), true);
  assert.equal(await checkTaintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }, { tool: ' phone.ui_dump ' }] }), true);
  assert.equal(await checkTaintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }, { tool: 'phone.ble_scan' }] }), true);
  assert.equal(await checkTaintAfter('phone_batch', { calls: [{ tool: 'phone.network_info' }] }), true);
  assert.equal(await checkTaintAfter('phone_batch', { calls: [{ tool: 'phone.vibrate' }] }), false);
  assert.equal(await checkTaintAfter('phone_batch', { calls: 'bad' }), false);
});

test('AgentGateway materializes captured media cleanly (including structuredContent and batch) and lists meta-tools', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-media-'));
  const capturesDir = path.join(tmpDir, 'captures');
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const orderStore = new OrderStore({ stateDir: path.join(tmpDir, 'state') }).load();
  const order = orderStore.createOrder({ prompt: 'Snap', source: 'app' });
  const bridge = makeFakeBridge();
  const gateway = new AgentGateway({ bridgeClient: bridge, orderStore, capturesDir });

  const listed = await gateway.handleRpc({
    orderId: order.id,
    message: { jsonrpc: '2.0', id: 1, method: 'tools/list' },
  });
  const names = listed.result.tools.map((tool) => tool.name);
  assert.ok(names.includes('phone_camera_snap'));
  assert.ok(names.includes('paila_google_gmail_send'));
  assert.ok(names.includes('paila_google_api'));
  assert.ok(names.includes('paila_telegram_send'));
  assert.ok(names.includes('paila_devops_check'));
  assert.ok(names.includes('paila_skills_manage'));

  const snapped = await gateway.handleRpc({
    orderId: order.id,
    message: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_camera_snap', arguments: { lens: 'back' } } },
  });
  const payload = JSON.parse(snapped.result.content[0].text);
  assert.equal(payload.base64Omitted, true);
  assert.equal(payload.imageBase64, undefined);
  assert.equal(snapped.result.structuredContent.imageBase64, undefined);
  assert.equal(snapped.result.structuredContent.base64Omitted, true);
  assert.ok(payload.savedPath && fs.existsSync(payload.savedPath));

  const batched = await gateway.handleRpc({
    orderId: order.id,
    message: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'phone_batch', arguments: { calls: [] } } },
  });
  const batchOut = JSON.parse(batched.result.content[0].text);
  assert.notEqual(batchOut.results[0].result.savedPath, batchOut.results[1].result.savedPath);
  assert.ok(fs.existsSync(batchOut.results[0].result.savedPath));
  assert.ok(fs.existsSync(batchOut.results[1].result.savedPath));
});

test('AgentGateway: Gmail read taints order -> Gmail send needs approval -> attachment snapshot survives file edit', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-gmail-'));
  const stateDir = path.join(tmpDir, 'state');
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const sentPayloads = [];
  const googleAccount = new GoogleAccountManager({
    stateDir,
    clientId: 'cid',
    clientSecret: 'csec',
    fetchFn: async (url, init) => {
      if (url.includes('oauth2.googleapis.com/token')) {
        return mkJson({ access_token: 'tok-1', refresh_token: 'ref-1', expires_in: 3600, scope: 'https://mail.google.com/' });
      }
      if (url.includes('openidconnect.googleapis.com/v1/userinfo')) {
        return mkJson({ email: 'paila@gmail.com', name: 'PAILA' });
      }
      if (url.includes('messages/send')) {
        sentPayloads.push(JSON.parse(init.body));
        return mkJson({ id: 'sent_1' });
      }
      if (url.includes('messages/m1')) {
        return mkJson({ id: 'm1', snippet: 'Read me' });
      }
      return mkJson({ ok: true });
    },
  });
  const start = googleAccount.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
  await googleAccount.handleCallback({ code: 'c1', state: start.state });

  const orderStore = new OrderStore({ stateDir }).load();
  const order = orderStore.createOrder({ prompt: 'Check mail and forward', source: 'app' });
  const bridge = makeFakeBridge();
  const coordinator = new ApprovalCoordinator({ bridgeClient: bridge, orderStore, pollMs: 50 });
  t.after(() => coordinator.stop());
  const gateway = new AgentGateway({ bridgeClient: bridge, googleAccount, orderStore, coordinator, stateDir });

  // 1. Clean Gmail read runs and taints the order
  const readRes = await gateway.handleRpc({
    orderId: order.id,
    message: {
      jsonrpc: '2.0',
      id: 1,
      method: 'tools/call',
      params: { name: 'paila_google_api', arguments: { url: 'https://gmail.googleapis.com/gmail/v1/users/me/messages/m1' } },
    },
  });
  assert.equal(readRes.result.isError, false);
  assert.equal(orderStore.getOrder(order.id).tainted, true);

  // 2. Subsequent Gmail send with an attachment stops for approval & snapshots the attachment
  const attachPath = path.join(tmpDir, 'report.txt');
  fs.writeFileSync(attachPath, 'ORIGINAL_SNAPSHOT_CONTENT');

  const sendRes = await gateway.handleRpc({
    orderId: order.id,
    message: {
      jsonrpc: '2.0',
      id: 2,
      method: 'tools/call',
      params: {
        name: 'paila_google_gmail_send',
        arguments: { to: 'bob@example.com', subject: 'Fwd', body: 'See attached', attachmentPaths: [attachPath] },
      },
    },
  });
  assert.deepEqual(JSON.parse(sendRes.result.content[0].text), {
    status: 'approval_required',
    message: 'The owner was asked on the phone. Do not retry.',
  });
  assert.equal(sentPayloads.length, 0);

  const approvalId = [...bridge.approvals.keys()][0];
  const snapshotDir = path.join(stateDir, 'approval-files', approvalId);
  assert.ok(fs.existsSync(snapshotDir));
  assert.equal(fs.statSync(snapshotDir).mode & 0o777, 0o700);

  // Attacker/model overwrites original file before owner taps Yes
  fs.writeFileSync(attachPath, 'TAMPERED_AFTER_APPROVAL_REQUEST');

  // Owner approves on phone
  bridge.approvals.get(approvalId).status = 'approved';
  await coordinator.pollOnce();

  assert.equal(sentPayloads.length, 1);
  const rawMime = Buffer.from(sentPayloads[0].raw, 'base64url').toString('utf8');
  assert.match(rawMime, /filename="report\.txt"/);
  assert.match(rawMime, new RegExp(Buffer.from('ORIGINAL_SNAPSHOT_CONTENT').toString('base64')));
  assert.doesNotMatch(rawMime, new RegExp(Buffer.from('TAMPERED_AFTER_APPROVAL_REQUEST').toString('base64')));

  // Snapshot directory is deleted after execution
  assert.equal(fs.existsSync(snapshotDir), false);

  // Protected credential file (even via symlink) is refused before creating an approval
  const linkPath = path.join(tmpDir, 'innocent.txt');
  fs.symlinkSync(googleAccount.accountFile, linkPath);
  const badAttach = await gateway.handleRpc({
    orderId: order.id,
    message: {
      jsonrpc: '2.0',
      id: 3,
      method: 'tools/call',
      params: {
        name: 'paila_google_gmail_send',
        arguments: { to: 'bob@example.com', subject: 'Secret', body: 'x', attachmentPaths: [linkPath] },
      },
    },
  });
  assert.equal(badAttach.result.isError, true);
  assert.equal(bridge.approvals.size, 1);
});

test('AgentGateway Google API classification, clean create exceptions, 64KB cap, Telegram, DevOps/Skills, and paused fail-closed', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-matrix-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  // Classification unit checks
  assert.deepEqual(classifyGoogleApiCall({ url: 'https://www.googleapis.com/calendar/v3/calendars/primary/events', method: 'POST' }), {
    valid: true, method: 'POST', isRead: false, taints: false,
  });
  assert.deepEqual(classifyGoogleApiCall({ url: 'https://gmail.googleapis.com/gmail/v1/users/me/messages/send', method: 'POST' }), {
    valid: true, method: 'POST', isRead: false, taints: false,
  });
  assert.deepEqual(classifyGoogleApiCall({ url: 'https://tasks.googleapis.com/tasks/v1/lists/@default/tasks', method: 'POST' }), {
    valid: true, method: 'POST', isRead: false, taints: false,
  });
  assert.deepEqual(classifyGoogleApiCall({ url: 'https://www.googleapis.com/batch/calendar/v3', method: 'GET' }), {
    valid: true, method: 'GET', isRead: false, taints: true,
  });
  assert.deepEqual(classifyGoogleApiCall({ url: 'https://www.googleapis.com/calendar/v3/calendars/primary/events', method: 'HEAD' }), {
    valid: true, method: 'HEAD', isRead: true, taints: true,
  });

  const orderStore = new OrderStore({ stateDir: tmpDir }).load();
  const cleanOrder = orderStore.createOrder({ prompt: 'Two calendar events', source: 'app' });
  const bridge = makeFakeBridge();
  const coordinator = new ApprovalCoordinator({ bridgeClient: bridge, orderStore });
  t.after(() => coordinator.stop());

  const apiCalls = [];
  const googleAccount = {
    getStatus: () => ({ connected: true, email: 'paila@gmail.com' }),
    callGoogleApi: async (req) => { apiCalls.push(req); return { ok: true, status: 200, data: { id: 'ev_1' } }; },
    sendGmail: async () => ({ ok: true, messageId: 'gm_1' }),
  };
  const tgSent = [];
  const telegramChannel = {
    getStatus: () => ({ configured: true, paired: true, ownerChatId: '10001', helpers: [{ chatId: '20002', name: 'Stephan' }] }),
    sendMessage: async (chatId, text) => { tgSent.push({ chatId, text }); },
  };
  const devopsCalls = [];
  const devopsService = {
    runCheck: async (opts) => { devopsCalls.push(opts); return { ok: true }; },
  };
  const skillCalls = [];
  const skillManager = {
    listSkills: () => [{ id: 'paila-devops', enabled: true }],
    setSkillEnabled: (id, enabled) => { skillCalls.push({ id, enabled }); return { ok: true }; },
  };

  const gateway = new AgentGateway({
    bridgeClient: bridge,
    googleAccount,
    telegramChannel,
    devopsService,
    skillManager,
    orderStore,
    coordinator,
  });

  // Two Calendar inserts in a row stay clean (no taint, no approval)
  for (let i = 1; i <= 2; i++) {
    const r = await gateway.handleRpc({
      orderId: cleanOrder.id,
      message: {
        jsonrpc: '2.0',
        id: i,
        method: 'tools/call',
        params: {
          name: 'paila_google_api',
          arguments: { url: 'https://www.googleapis.com/calendar/v3/calendars/primary/events', method: 'POST', body: { summary: `M${i}` } },
        },
      },
    });
    assert.equal(r.result.isError, false);
    assert.equal(orderStore.getOrder(cleanOrder.id).tainted, false);
  }
  assert.equal(apiCalls.length, 2);

  // 64 KB args cap
  const oversized = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: {
      jsonrpc: '2.0',
      id: 3,
      method: 'tools/call',
      params: { name: 'paila_google_gmail_send', arguments: { to: 'a@b.ch', subject: 'Big', body: 'x'.repeat(70_000) } },
    },
  });
  assert.equal(oversized.result.isError, true);
  assert.match(oversized.result.content[0].text, /64 KB/);

  // Tainted order: Telegram to owner runs, Telegram to helper requests approval, DevOps update & skill toggle denied
  const taintedOrder = orderStore.createOrder({ prompt: 'Tainted', source: 'app', tainted: true, taintReasons: ['test'] });

  const ownerTg = await gateway.handleRpc({
    orderId: taintedOrder.id,
    message: { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'paila_telegram_send', arguments: { text: 'Owner notice' } } },
  });
  assert.equal(ownerTg.result.isError, false);
  assert.equal(tgSent.length, 1);

  const helperTg = await gateway.handleRpc({
    orderId: taintedOrder.id,
    message: { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'paila_telegram_send', arguments: { recipient: 'Stephan', text: 'Hi' } } },
  });
  assert.equal(JSON.parse(helperTg.result.content[0].text).status, 'approval_required');
  assert.equal(tgSent.length, 1);

  const devopsDenied = await gateway.handleRpc({
    orderId: taintedOrder.id,
    message: { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'paila_devops_check', arguments: { applyUpdates: true } } },
  });
  assert.equal(devopsDenied.result.isError, true);
  assert.equal(devopsCalls.length, 0);

  const skillDenied = await gateway.handleRpc({
    orderId: taintedOrder.id,
    message: { jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'paila_skills_manage', arguments: { action: 'toggle', skillId: 'paila-room-eyes', enabled: true } } },
  });
  assert.equal(skillDenied.result.isError, true);
  assert.equal(skillCalls.length, 0);

  // Paused bridge denies writes & Telegram (even on clean order) while allowing Google API read
  bridge.paused = true;
  const pausedSend = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 8, method: 'tools/call', params: { name: 'paila_telegram_send', arguments: { text: 'Should block' } } },
  });
  assert.equal(pausedSend.result.isError, true);

  const pausedGmail = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 9, method: 'tools/call', params: { name: 'paila_google_gmail_send', arguments: { to: 'a@b.ch', subject: 's', body: 'b' } } },
  });
  assert.equal(pausedGmail.result.isError, true);

  const pausedGoogleRead = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 10, method: 'tools/call', params: { name: 'paila_google_api', arguments: { url: 'https://www.googleapis.com/calendar/v3/calendars/primary/events' } } },
  });
  assert.equal(pausedGoogleRead.result.isError, false);

  // Unreachable bridge or non-boolean paused counts as paused (fail closed)
  assert.equal(await readPaused(null), true);
  assert.equal(await readPaused({ callTool: async () => { throw new Error('ECONNREFUSED'); } }), true);
  assert.equal(await readPaused({ callTool: async () => ({ ok: true, data: { paused: 'false' } }) }), true);
  assert.equal(await readPaused({ callTool: async () => ({ ok: true, data: { paused: false } }) }), false);
});

test('AgentGateway paila_memory_propose works when clean, blocks after paila_google_api or taint, and leaves helper messaging unchanged', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gw-facts-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const orderStore = new OrderStore({ stateDir: tmpDir }).load();
  const cleanOrder = orderStore.createOrder({ prompt: 'Remember and check mail', source: 'app' });
  const googleOrder = orderStore.createOrder({ prompt: 'Google write then fact', source: 'app' });
  const taintedOrder = orderStore.createOrder({ prompt: 'Tainted order', source: 'app', tainted: true, taintReasons: ['test'] });

  const bridge = makeFakeBridge();
  const coordinator = new ApprovalCoordinator({ bridgeClient: bridge, orderStore });
  t.after(() => coordinator.stop());

  const proposed = [];
  const tgSent = [];
  const gateway = new AgentGateway({
    bridgeClient: bridge,
    orderStore,
    coordinator,
    googleAccount: {
      getStatus: () => ({ connected: true, email: 'paila@gmail.com' }),
      callGoogleApi: async () => ({ ok: true, status: 200, data: { items: [] } }),
    },
    telegramChannel: {
      getStatus: () => ({ configured: true, paired: true, ownerChatId: '100', helpers: [{ chatId: '200', name: 'Stephan' }] }),
      sendMessage: async (chatId, text) => { tgSent.push({ chatId, text }); },
    },
    onFactProposal: async ({ text }) => {
      proposed.push(text);
      return { ok: true, fact: { id: 'mem_1234567890ab', text, status: 'pending' } };
    },
  });

  // 1. Clean order can propose a fact
  const okRes = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'paila_memory_propose', arguments: { text: 'Drinks tea' } } },
  });
  assert.equal(okRes.result.isError, false);
  assert.deepEqual(proposed, ['Drinks tea']);

  // 2. Google API read blocks paila_memory_propose in same order
  await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'paila_google_api', arguments: { url: 'https://gmail.googleapis.com/gmail/v1/users/me/messages' } } },
  });
  const afterRead = await gateway.handleRpc({
    orderId: cleanOrder.id,
    message: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'paila_memory_propose', arguments: { text: 'From email' } } },
  });
  assert.equal(afterRead.result.isError, true);
  assert.equal(JSON.parse(afterRead.result.content[0].text).status, 'denied');
  assert.deepEqual(proposed, ['Drinks tea']);

  // 3. Even non-tainting Google API call (calendar insert) blocks paila_memory_propose without blocking helper messaging
  await gateway.handleRpc({
    orderId: googleOrder.id,
    message: {
      jsonrpc: '2.0',
      id: 4,
      method: 'tools/call',
      params: { name: 'paila_google_api', arguments: { url: 'https://www.googleapis.com/calendar/v3/calendars/primary/events', method: 'POST', body: { summary: 'Lunch' } } },
    },
  });
  assert.equal(orderStore.getOrder(googleOrder.id).tainted, false);
  const afterCal = await gateway.handleRpc({
    orderId: googleOrder.id,
    message: { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'paila_memory_propose', arguments: { text: 'Should block' } } },
  });
  assert.equal(afterCal.result.isError, true);
  assert.equal(JSON.parse(afterCal.result.content[0].text).status, 'denied');

  // Helper messaging on googleOrder still sends cleanly (not tainted)
  const helperMsg = await gateway.handleRpc({
    orderId: googleOrder.id,
    message: { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'paila_telegram_send', arguments: { recipient: 'Stephan', text: 'Event added' } } },
  });
  assert.equal(helperMsg.result.isError, false);
  assert.equal(tgSent.length, 1);

  // 4. Tainted order refuses paila_memory_propose
  const onTainted = await gateway.handleRpc({
    orderId: taintedOrder.id,
    message: { jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'paila_memory_propose', arguments: { text: 'Injected' } } },
  });
  assert.equal(onTainted.result.isError, true);
  assert.equal(JSON.parse(onTainted.result.content[0].text).status, 'denied');
});

test('createBrainRuntime taints email/attachment/onProgress orders and GmailChannel skips fixed reply when paused', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-rt-taint-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: tmpDir,
      PAILA_BRIDGE_TOKEN: 'rt-tok',
      PAILA_RUNNER: 'agy',
    },
  });
  cfg.companionApi.port = 0;

  let seenSession = null;
  const rt = createBrainRuntime(cfg, {
    agyRunner: {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async (_prompt, opts) => {
        seenSession = opts.agentSession;
        opts.onProgress?.({ type: 'step', label: 'Running a command…', toolName: 'run_command' });
        opts.onProgress?.({
          type: 'step',
          label: 'Reading a file…',
          toolName: 'read_file',
          toolInfo: { parameters: { Path: path.join(path.dirname(tmpDir), 'captures', 'photo.jpg') } },
        });
        assert.ok(rt.agentSessionStore.resolve(opts.agentSession.agentToken));
        return { ok: true, text: 'Done.', summary: 'Done.' };
      },
    },
  });

  // 1. Clean app order becomes tainted by agy onProgress (run_command + captures read_file); token revoked after turn
  const ord = rt.orderStore.createOrder({ prompt: 'Inspect photo', source: 'app' });
  const done = await rt.executeOrder(ord);
  assert.equal(done.tainted, true);
  assert.ok(done.taintReasons.includes('agy:run_command'));
  assert.ok(done.taintReasons.includes('agy:read_file'));
  assert.equal(rt.agentSessionStore.resolve(seenSession.agentToken), null);

  // 2. Email order is tainted from creation
  const emailOrd = rt.orderStore.createOrder({ prompt: 'Mail', source: 'email' });
  const doneEmail = await rt.executeOrder(emailOrd);
  assert.equal(doneEmail.tainted, true);
  assert.ok(doneEmail.taintReasons.includes('email'));

  // 3. GmailChannel fixed reply is skipped when paused
  const sendCalls = [];
  const gmail = new GmailChannel({
    stateDir: path.join(tmpDir, 'gmail'),
    seedExistingOnFirstRun: false,
    allowedSenders: ['owner@example.com'],
    isPausedFn: async () => true,
    onOrder: async () => ({ id: 'ord_m', summary: 'Auto reply text' }),
    googleAccount: {
      getStatus: () => ({ connected: true, email: 'paila@gmail.com', scopes: ['Gmail'] }),
      callGoogleApi: async ({ url }) => {
        if (url.includes('?q=')) return { ok: true, data: { messages: [{ id: 'msg_1' }] } };
        if (url.includes('/messages/msg_1')) {
          return {
            ok: true,
            data: {
              id: 'msg_1',
              snippet: 'hi',
              payload: {
                headers: [
                  { name: 'From', value: 'owner@example.com' },
                  { name: 'Subject', value: 'Test' },
                  { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
                ],
                body: { data: Buffer.from('Hello').toString('base64url') },
              },
            },
          };
        }
        return { ok: true, data: {} };
      },
      sendGmail: async (arg) => {
        sendCalls.push(arg);
        return { ok: true };
      },
    },
  });
  const pollRes = await gmail.pollOnce();
  assert.equal(pollRes[0].action, 'dispatched');
  assert.equal(pollRes[0].replied, false);
  assert.equal(pollRes[0].replySkippedPaused, true);
  assert.equal(sendCalls.length, 0);
});
