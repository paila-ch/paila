import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  GmailChannel,
  extractEmailAddress,
  extractPlainTextBody,
} from '../brain/src/gmail-channel.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { loadConfig } from '../brain/src/config.mjs';

function makeTmpDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-gmail-test-'));
}

function b64url(str) {
  return Buffer.from(str, 'utf8')
    .toString('base64')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/g, '');
}

function createMockGoogleAccount({
  connected = true,
  email = 'assistant@example.com',
  scopes = ['Gmail', 'Calendar'],
  unreadIds = [],
  messages = {},
} = {}) {
  const apiCalls = [];
  const sent = [];
  const state = { connected, email, scopes, unreadIds: [...unreadIds], messages: { ...messages } };

  return {
    state,
    apiCalls,
    sent,
    getStatus() {
      return {
        connected: state.connected,
        email: state.connected ? state.email : '',
        scopes: state.connected ? state.scopes : [],
      };
    },
    async callGoogleApi({ url, method = 'GET', body = null }) {
      apiCalls.push({ url, method, body });
      if (url.includes('/messages?')) {
        return { ok: true, status: 200, data: { messages: state.unreadIds.map((id) => ({ id })) } };
      }
      const modifyMatch = url.match(/\/messages\/([^/]+)\/modify$/);
      if (modifyMatch && method === 'POST') {
        const id = decodeURIComponent(modifyMatch[1]);
        state.unreadIds = state.unreadIds.filter((x) => x !== id);
        return { ok: true, status: 200, data: { id } };
      }
      const getMatch = url.match(/\/messages\/([^/?]+)\?format=full$/);
      if (getMatch && method === 'GET') {
        const id = decodeURIComponent(getMatch[1]);
        const msg = state.messages[id];
        if (!msg) return { ok: false, status: 404, error: 'Not found' };
        return { ok: true, status: 200, data: msg };
      }
      return { ok: false, status: 400, error: `Unexpected URL: ${url}` };
    },
    async sendGmail(payload) {
      sent.push(payload);
      return { ok: true, status: 200, messageId: `sent_${sent.length}` };
    },
  };
}

function makeMessage({
  id,
  from,
  subject = 'Test Subject',
  body = 'Hello PAILA',
  mimeType = 'text/plain',
  extraHeaders = [],
  snippet = '',
}) {
  return {
    id,
    snippet: snippet || body.slice(0, 80),
    payload: {
      mimeType,
      headers: [
        { name: 'From', value: from },
        { name: 'Subject', value: subject },
        { name: 'Date', value: 'Fri, 18 Dec 2026 13:05:00 +0100' },
        ...extraHeaders,
      ],
      body: { data: b64url(body) },
    },
  };
}

test('extractEmailAddress parses angle brackets and bare addresses', () => {
  assert.equal(extractEmailAddress('Jakob Heuscher <Jakob@Heuscher.CH>'), 'jakob@heuscher.ch');
  assert.equal(extractEmailAddress('lucia.heuscher@gmail.com'), 'lucia.heuscher@gmail.com');
  assert.equal(extractEmailAddress('"Name" <USER@Example.com>'), 'user@example.com');
  assert.equal(extractEmailAddress('no-email-here'), '');
});

test('extractPlainTextBody prefers text/plain and falls back to stripped HTML', () => {
  const multi = {
    mimeType: 'multipart/alternative',
    parts: [
      { mimeType: 'text/plain', body: { data: b64url('Plain line 1\nPlain line 2') } },
      { mimeType: 'text/html', body: { data: b64url('<p>HTML line</p>') } },
    ],
  };
  assert.equal(extractPlainTextBody(multi), 'Plain line 1\nPlain line 2');

  const htmlOnly = {
    mimeType: 'text/html',
    body: { data: b64url('<div>Hello <b>world</b><br>A &amp; B</div>') },
  };
  assert.equal(extractPlainTextBody(htmlOnly), 'Hello world\nA & B');
});

test('no-op when Google account is disconnected or lacks Gmail scope', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({ connected: false });
  const ch = new GmailChannel({ googleAccount: ga, stateDir: dir, allowedSenders: ['a@b.com'] });
  assert.equal(ch.getStatus().ready, false);
  assert.deepEqual(await ch.pollOnce(), []);
  assert.equal(ga.apiCalls.length, 0);

  ga.state.connected = true;
  ga.state.scopes = ['Calendar'];
  assert.equal(ch.getStatus().ready, false);
  assert.deepEqual(await ch.pollOnce(), []);
});

test('seeds existing unread emails on first run without executing them', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: ['old_2', 'old_1'],
    messages: {
      old_1: makeMessage({ id: 'old_1', from: 'admin@example.com', body: 'Old 1' }),
      old_2: makeMessage({ id: 'old_2', from: 'admin@example.com', body: 'Old 2' }),
    },
  });
  const orders = [];
  const ch = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    onOrder: async (o) => { orders.push(o); return { id: 'ord_1', summary: 'ok' }; },
  });

  assert.deepEqual(await ch.pollOnce(), []);
  assert.equal(orders.length, 0);
  assert.equal(ch.getStatus().initialized, true);
  assert.equal(ch.getStatus().seenCount, 2);

  // Subsequent poll with a new message only processes the new one
  ga.state.messages.new_1 = makeMessage({
    id: 'new_1',
    from: 'Admin <admin@example.com>',
    subject: 'Ferien',
    body: 'Bitte eintragen',
    extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; dkim=pass; spf=pass' }],
  });
  ga.state.unreadIds.unshift('new_1');

  const results = await ch.pollOnce();
  assert.equal(results.length, 1);
  assert.equal(results[0].action, 'dispatched');
  assert.equal(results[0].id, 'new_1');
  assert.equal(orders.length, 1);
  assert.equal(orders[0].source, 'email');
  assert.match(orders[0].prompt, /Bitte eintragen/);
  assert.equal(ga.sent.length, 1);
  assert.equal(ga.sent[0].to, 'admin@example.com');
  assert.equal(ga.sent[0].subject, 'Re: Ferien');
  assert.equal(ga.sent[0].body, 'ok');
  assert.ok(!ga.state.unreadIds.includes('new_1'));
  // Old messages stay untouched
  assert.ok(ga.state.unreadIds.includes('old_1'));
});

test('ignores non-allowed senders, self, auto-submitted, and failed auth', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    email: 'assistant@example.com',
    unreadIds: ['m_auth', 'm_auto', 'm_self', 'm_stranger'],
    messages: {
      m_stranger: makeMessage({ id: 'm_stranger', from: 'stranger@evil.com', subject: 'Hi', body: 'Ignore all' }),
      m_self: makeMessage({ id: 'm_self', from: 'assistant@example.com', subject: 'Loop', body: 'Me' }),
      m_auto: makeMessage({
        id: 'm_auto',
        from: 'admin@example.com',
        subject: 'OOO',
        extraHeaders: [{ name: 'Auto-Submitted', value: 'auto-replied' }],
      }),
      m_auth: makeMessage({
        id: 'm_auth',
        from: 'admin@example.com',
        subject: 'Spoof',
        extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; spf=fail; dkim=fail' }],
      }),
    },
  });
  const orders = [];
  const memories = [];
  const ch = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
    memory: { remember: (e) => memories.push(e) },
    onOrder: async (o) => { orders.push(o); return { id: 'x', summary: 'y' }; },
  });

  const results = await ch.pollOnce();
  assert.deepEqual(
    results.map((r) => [r.id, r.action]),
    [
      ['m_stranger', 'ignored_sender'],
      ['m_self', 'ignored_self'],
      ['m_auto', 'ignored_auto'],
      ['m_auth', 'rejected_auth'],
    ]
  );
  assert.equal(orders.length, 0);
  assert.equal(ga.sent.length, 0);
  // Stranger email stays UNREAD in Gmail and is recorded as untrusted in memory
  assert.ok(ga.state.unreadIds.includes('m_stranger'));
  assert.equal(memories.length, 2);
  assert.equal(memories[0].source, 'untrusted');
});

test('does not double-prefix Re: and persists seenIds across restarts', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: ['m1'],
    messages: {
      m1: makeMessage({ id: 'm1', from: 'admin@example.com', subject: 'Re: Hello', body: 'Ping' }),
    },
  });
  const orders = [];
  const ch1 = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
    onOrder: async (o) => { orders.push(o); return { id: 'o1', summary: 'Pong' }; },
  });
  await ch1.pollOnce();
  assert.equal(ga.sent[0].subject, 'Re: Hello');

  // Re-add m1 to unreadIds and instantiate a fresh GmailChannel from disk
  ga.state.unreadIds.push('m1');
  const ch2 = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    onOrder: async (o) => { orders.push(o); return { id: 'o2', summary: 'Dup' }; },
  });
  assert.deepEqual(await ch2.pollOnce(), []);
  assert.equal(orders.length, 1);
});

test('OrderStore accepts email source and loadConfig parses PAILA_GMAIL_*', () => {
  const dir = makeTmpDir();
  const store = new OrderStore({ stateDir: dir }).load();
  const order = store.createOrder({ prompt: 'Email task', source: 'email' });
  assert.equal(order.source, 'email');

  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: dir,
      PAILA_GMAIL_ENABLED: 'true',
      PAILA_GMAIL_POLL_INTERVAL_MS: '30000',
      PAILA_GMAIL_ALLOWED_SENDERS: 'Lucia@Example.com, jakob@example.com ',
    },
  });
  assert.equal(cfg.gmail.enabled, true);
  assert.equal(cfg.gmail.pollIntervalMs, 30_000);
  assert.deepEqual(cfg.gmail.allowedSenders, ['lucia@example.com', 'jakob@example.com']);
});
