import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import { ApprovalCoordinator } from '../brain/src/approval-coordinator.mjs';
import { ApprovalRelay, formatApprovalNotice } from '../brain/src/approval-relay.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { BridgeError } from '../bridge-client/src/mcp-client.mjs';

function makeTempDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-coord-'));
}

describe('ApprovalCoordinator', () => {
  it('retries failed approval notice and marks notified only after delivery succeeds', async () => {
    const tmpDir = makeTempDir();
    try {
      const orderStore = new OrderStore({ stateDir: tmpDir }).load();
      const order = orderStore.createOrder({ prompt: 'Send mail', source: 'app' });

      let sendAttempts = 0;
      const notices = [];
      const approvalRelay = new ApprovalRelay({
        notifyFn: async (payload) => {
          sendAttempts += 1;
          if (sendAttempts === 1) {
            return { ok: false, error: 'Telegram network glitch' };
          }
          notices.push(payload);
          return { ok: true };
        },
      });

      let status = 'pending';
      const bridgeClient = {
        async getApproval(id) {
          return { id, toolName: 'paila.gmail_send', executor: 'brain', status };
        },
      };

      const coordinator = new ApprovalCoordinator({
        bridgeClient,
        orderStore,
        approvalRelay,
        pollMs: 60_000,
      });

      const approval = {
        id: 'apr_retry_notice',
        toolName: 'paila.gmail_send',
        executor: 'brain',
        source: 'untrusted',
        status: 'pending',
        argsSummary: JSON.stringify({ to: 'alice@example.com' }),
        expiresAtMs: Date.now() + 900_000,
      };
      coordinator.track({ approval, orderId: order.id, execute: async () => ({ ok: true }) });

      // First poll awaits initial failed attempt and retries delivery
      await coordinator.pollOnce();
      assert.equal(sendAttempts, 2);
      assert.equal(notices.length, 1);
      assert.match(notices[0].text, /^PAILA needs your OK: send email to alice@example\.com\. Please decide on PAILA's phone by /);
      assert.equal(approvalRelay.hasNotified('apr_retry_notice'), true);

      // Next poll does not resend notice
      await coordinator.pollOnce();
      assert.equal(sendAttempts, 2);
      coordinator.stop();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('does not execute Brain action when claim returns 409', async () => {
    const tmpDir = makeTempDir();
    try {
      const orderStore = new OrderStore({ stateDir: tmpDir }).load();
      const order = orderStore.createOrder({ prompt: 'Send telegram', source: 'app' });

      let executeCount = 0;
      const bridgeClient = {
        async getApproval(id) {
          return { id, toolName: 'paila.telegram_send', executor: 'brain', status: 'approved' };
        },
        async claimApproval() {
          throw new BridgeError('Conflict', { status: 409 });
        },
      };

      const coordinator = new ApprovalCoordinator({
        bridgeClient,
        orderStore,
        pollMs: 60_000,
      });
      coordinator.track({
        approval: { id: 'apr_409', toolName: 'paila.telegram_send', executor: 'brain', status: 'pending' },
        orderId: order.id,
        execute: async () => {
          executeCount += 1;
          return { ok: true, text: 'Sent' };
        },
      });

      await coordinator.pollOnce();
      assert.equal(executeCount, 0);
      coordinator.stop();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('reports outcome unknown when the claim response is lost, without executing', async () => {
    const tmpDir = makeTempDir();
    try {
      const orderStore = new OrderStore({ stateDir: tmpDir }).load();
      const order = orderStore.createOrder({ prompt: 'Send telegram', source: 'app' });
      let status = 'approved';
      let executeCount = 0;
      const coordinator = new ApprovalCoordinator({
        bridgeClient: {
          async getApproval(id) {
            return { id, toolName: 'paila.telegram_send', executor: 'brain', status };
          },
          async claimApproval() {
            status = 'executing';
            throw new Error('timeout');
          },
        },
        orderStore,
        pollMs: 60_000,
      });
      coordinator.track({
        approval: { id: 'apr_lost', toolName: 'paila.telegram_send', executor: 'brain', status: 'pending' },
        orderId: order.id,
        execute: async () => { executeCount += 1; return { ok: true }; },
      });
      await coordinator.pollOnce();
      const outcomes = await coordinator.pollOnce();
      assert.equal(outcomes[0]?.status, 'unknown');
      assert.equal(executeCount, 0);
      assert.equal(coordinator.trackedCount(), 0);
      assert.deepEqual(orderStore.getOrder(order.id).pendingApprovalIds, []);
      coordinator.stop();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('never retries after a successful claim even when execution times out, and reports outcome unknown', async () => {
    const tmpDir = makeTempDir();
    try {
      const orderStore = new OrderStore({ stateDir: tmpDir }).load();
      const order = orderStore.createOrder({ prompt: 'Send mail', source: 'app' });

      let claimCalls = 0;
      let executeCalls = 0;
      const completed = [];
      const ownerNotices = [];
      let status = 'approved';

      const bridgeClient = {
        async getApproval(id) {
          return { id, toolName: 'paila.gmail_send', executor: 'brain', status };
        },
        async claimApproval(id) {
          claimCalls += 1;
          status = 'executing';
          return { id, status };
        },
        async completeApproval(id, payload) {
          completed.push({ id, payload });
          status = payload.ok ? 'executed' : 'failed';
          return { ok: true };
        },
      };

      const coordinator = new ApprovalCoordinator({
        bridgeClient,
        orderStore,
        notifyOwner: async (text) => ownerNotices.push(text),
        pollMs: 60_000,
      });

      coordinator.track({
        approval: { id: 'apr_timeout', toolName: 'paila.gmail_send', executor: 'brain', status: 'pending' },
        orderId: order.id,
        execute: async () => {
          executeCalls += 1;
          const err = new Error('Request timed out after 15000ms');
          err.name = 'AbortError';
          throw err;
        },
      });
      orderStore.updateOrder(order.id, { status: 'waiting_approval' });

      await coordinator.pollOnce();
      await coordinator.pollOnce();
      assert.equal(claimCalls, 1);
      assert.equal(executeCalls, 1);
      assert.equal(completed.length, 1);
      assert.equal(completed[0].payload.ok, false);
      assert.equal(coordinator.trackedCount(), 0);
      assert.equal(ownerNotices.length, 1);
      assert.match(ownerNotices[0], /outcome unknown/i);

      const savedOrder = orderStore.getOrder(order.id);
      assert.equal(savedOrder.status, 'error');
      assert.deepEqual(savedOrder.pendingApprovalIds, []);
      const lastMsg = savedOrder.messages.at(-1);
      assert.equal(lastMsg.untrusted, true);
      assert.match(lastMsg.text, /outcome unknown/i);
      coordinator.stop();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('cancels pending approval on cancelForOrder and marks waiting_approval orders as error on restart', async () => {
    const tmpDir = makeTempDir();
    try {
      const orderStore = new OrderStore({ stateDir: tmpDir }).load();
      const o1 = orderStore.createOrder({ prompt: 'Call mom', source: 'app' });
      const o2 = orderStore.createOrder({ prompt: 'Pending across restart', source: 'app' });
      orderStore.addPendingApproval(o2.id, 'apr_stale');
      orderStore.updateOrder(o2.id, { status: 'waiting_approval' });

      const cancelledIds = [];
      const bridgeClient = {
        async getApproval(id) {
          return { id, toolName: 'phone.call_place', executor: 'bridge', status: 'pending' };
        },
        async cancelApproval(id) {
          cancelledIds.push(id);
          return { ok: true };
        },
      };

      const coordinator = new ApprovalCoordinator({
        bridgeClient,
        orderStore,
        pollMs: 60_000,
      });
      coordinator.track({
        approval: { id: 'apr_cancel_me', toolName: 'phone.call_place', executor: 'bridge', status: 'pending' },
        orderId: o1.id,
      });
      assert.equal(coordinator.trackedCount(), 1);

      await coordinator.cancelForOrder(o1.id);
      assert.deepEqual(cancelledIds, ['apr_cancel_me']);
      assert.equal(coordinator.trackedCount(), 0);
      assert.deepEqual(orderStore.getOrder(o1.id).pendingApprovalIds, []);
      coordinator.stop();

      // Simulate Brain restart via createBrainRuntime
      const cfg = loadConfig({ env: { PAILA_STATE_DIR: tmpDir } });
      const rt = createBrainRuntime(
        { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
        {}
      );
      // --status and other one-shot commands must not touch a running daemon's orders.
      assert.equal(rt.orderStore.getOrder(o2.id).status, 'waiting_approval');
      rt.recoverInterruptedOrders({ beforeMs: Date.now() + 1000 });
      const recovered = rt.orderStore.getOrder(o2.id);
      assert.equal(recovered.status, 'error');
      assert.match(recovered.summary, /interrupted, please ask again/i);
      assert.deepEqual(recovered.pendingApprovalIds, []);
      rt.approvalCoordinator.stop();
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('formatApprovalNotice formats action and expiry without decision buttons', () => {
    const text = formatApprovalNotice({
      id: 'apr_1',
      toolName: 'phone.sms_send',
      argsSummary: JSON.stringify({ to: '+41791234567', body: 'Hello' }),
      expiresAtMs: Date.now() + 900_000,
    });
    assert.match(text, /^PAILA needs your OK: send SMS to \+41791234567\. Please decide on PAILA's phone by \d{2}:\d{2}\.$/);
  });
});
