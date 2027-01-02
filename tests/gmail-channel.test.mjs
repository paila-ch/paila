import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  GmailChannel,
  authenticateSender,
  detectBounceInfo,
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
    extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' }],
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
      m1: makeMessage({
        id: 'm1',
        from: 'admin@example.com',
        subject: 'Re: Hello',
        body: 'Ping',
        extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' }],
      }),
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

test('reports delivery failure bounces via onBounce instead of ignoring Auto-Submitted', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: ['m_bounce', 'm_forged_bounce'],
    messages: {
      m_bounce: makeMessage({
        id: 'm_bounce',
        from: 'Mail Delivery Subsystem <mailer-daemon@googlemail.com>',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Address not found. Your message wasn\'t delivered to stefan@tauscher.ch.',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'stefan@tauscher.ch' },
          { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=googlemail.com' },
        ],
      }),
      m_forged_bounce: makeMessage({
        id: 'm_forged_bounce',
        from: 'mailer-daemon@evil.example',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for victim@example.com',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'victim@example.com' },
          { name: 'Authentication-Results', value: 'mx.google.com; spf=fail; dkim=fail' },
        ],
      }),
    },
  });
  const bounces = [];
  const orders = [];
  const ch = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
    onOrder: async (o) => { orders.push(o); return { id: 'o1', summary: 'x' }; },
    onBounce: async (b) => { bounces.push(b); },
  });
  const results = await ch.pollOnce();
  assert.equal(orders.length, 0);
  assert.equal(bounces.length, 1);
  assert.deepEqual(bounces[0].failedRecipients, ['stefan@tauscher.ch']);
  assert.equal(results.find((r) => r.id === 'm_bounce')?.action, 'bounce_reported');
  assert.equal(results.find((r) => r.id === 'm_forged_bounce')?.action, 'ignored_auto');
});

test('detectBounceInfo handles DSN parts and rejects non-bounces, forwarded bounces, and partial auth failures', async () => {
  // 1. Genuine RFC 3464 DSN with angle-bracketed Final-Recipient
  const dsnPayload = {
    mimeType: 'multipart/report',
    headers: [{ name: 'Content-Type', value: 'multipart/report; report-type=delivery-status; boundary="b1"' }],
    parts: [
      { mimeType: 'text/plain', body: { data: b64url('Could not deliver.') } },
      {
        mimeType: 'message/delivery-status',
        body: { data: b64url('Final-Recipient: rfc822; <recipient@example.ch.>\r\nAction: failed\r\n') },
      },
    ],
  };
  const dsnInfo = detectBounceInfo(
    [
      { name: 'From', value: 'MAILER-DAEMON@mx.example.ch' },
      { name: 'Subject', value: 'Undelivered Mail Returned to Sender' },
    ],
    dsnPayload,
    '',
    'assistant@example.com'
  );
  assert.deepEqual(dsnInfo?.failedRecipients, ['recipient@example.ch']);

  // 2. Body fallback skips Message-ID / References / In-Reply-To headers
  const bodyFallback = detectBounceInfo(
    [
      { name: 'From', value: 'mailer-daemon@example.ch' },
      { name: 'Subject', value: 'Mail delivery failed' },
    ],
    {
      mimeType: 'text/plain',
      body: {
        data: b64url(
          'Message-ID: <CAF12345@mail.gmail.com>\nReferences: <ref@mail.gmail.com>\nIn-Reply-To: <orig@mail.gmail.com>\nFailed for real.user@example.ch.'
        ),
      },
    },
    '',
    'assistant@example.com'
  );
  assert.deepEqual(bodyFallback?.failedRecipients, ['real.user@example.ch']);

  // 3. Read receipt (multipart/report; report-type=disposition-notification) is NOT a bounce
  assert.equal(
    detectBounceInfo(
      [
        { name: 'From', value: 'colleague@example.com' },
        { name: 'Subject', value: 'Read: Hello' },
        { name: 'Content-Type', value: 'multipart/report; report-type=disposition-notification' },
      ],
      { mimeType: 'multipart/report', parts: [] },
      '',
      'assistant@example.com'
    ),
    null
  );

  // 4. Human postmaster email without bounce evidence is NOT a bounce
  assert.equal(
    detectBounceInfo(
      [
        { name: 'From', value: 'postmaster@example.com' },
        { name: 'Subject', value: 'Question about mail routing' },
      ],
      { mimeType: 'text/plain', body: { data: b64url('Can we talk?') } },
      '',
      'assistant@example.com'
    ),
    null
  );

  // 5. Channel-level checks: forwarded bounce in message/rfc822 dispatches to onOrder;
  //    partial SPF fail and DMARC fail do not trigger onBounce; no onBounce -> ignored_bounce.
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: ['m_no_handler_ok', 'm_dmarc_fail', 'm_spf_fail_only', 'm_fwd_bounce'],
    messages: {
      m_fwd_bounce: {
        id: 'm_fwd_bounce',
        snippet: 'Why did this bounce?',
        payload: {
          mimeType: 'multipart/mixed',
          headers: [
            { name: 'From', value: 'admin@example.com' },
            { name: 'Subject', value: 'Why did this bounce?' },
            { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
          ],
          parts: [
            { mimeType: 'text/plain', body: { data: b64url('Why did this bounce?') } },
            {
              mimeType: 'message/rfc822',
              parts: [
                {
                  mimeType: 'message/delivery-status',
                  body: { data: b64url('Final-Recipient: rfc822; old@example.ch') },
                },
              ],
            },
          ],
        },
      },
      m_spf_fail_only: makeMessage({
        id: 'm_spf_fail_only',
        from: 'mailer-daemon@evil.example',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for victim1@example.com',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'victim1@example.com' },
          { name: 'Authentication-Results', value: 'mx.google.com; spf=fail; dkim=none' },
        ],
      }),
      m_dmarc_fail: makeMessage({
        id: 'm_dmarc_fail',
        from: 'mailer-daemon@googlemail.com',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for victim2@example.com',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'victim2@example.com' },
          { name: 'Authentication-Results', value: 'mx.google.com; spf=pass; dmarc=fail' },
        ],
      }),
      m_no_handler_ok: makeMessage({
        id: 'm_no_handler_ok',
        from: 'mailer-daemon@googlemail.com',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for real@example.ch',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'real@example.ch' },
          { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=googlemail.com' },
        ],
      }),
    },
  });
  const bounces = [];
  const orders = [];
  const ch = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
    onOrder: async (o) => { orders.push(o); return { id: 'o_fwd', summary: 'Checked' }; },
    onBounce: async (b) => { bounces.push(b); },
  });
  const results = await ch.pollOnce();
  assert.equal(orders.length, 1);
  assert.equal(results.find((r) => r.id === 'm_fwd_bounce')?.action, 'dispatched');
  assert.equal(results.find((r) => r.id === 'm_spf_fail_only')?.action, 'ignored_auto');
  assert.equal(results.find((r) => r.id === 'm_dmarc_fail')?.action, 'ignored_auto');
  assert.equal(bounces.length, 1);
  assert.deepEqual(bounces[0].failedRecipients, ['real@example.ch']);

  // Without onBounce handler, valid bounce returns ignored_bounce instead of bounce_reported
  const dir2 = makeTmpDir();
  const ga2 = createMockGoogleAccount({
    unreadIds: ['m_no_handler_ok'],
    messages: { m_no_handler_ok: ga.state.messages.m_no_handler_ok },
  });
  const chNoBounce = new GmailChannel({
    googleAccount: ga2,
    stateDir: dir2,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
  });
  const resNoBounce = await chNoBounce.pollOnce();
  assert.equal(resNoBounce[0]?.action, 'ignored_bounce');
});

test('authenticateSender enforces single strict From and trusted domain auth', () => {
  assert.deepEqual(
    authenticateSender([
      { name: 'From', value: 'Admin <admin@example.com>' },
      { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
    ]),
    { ok: true, address: 'admin@example.com', reason: 'ok' }
  );

  assert.deepEqual(
    authenticateSender([
      { name: 'From', value: 'admin@example.com' },
      { name: 'From', value: 'other@example.com' },
      { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
    ]),
    { ok: false, address: '', reason: 'bad_from' }
  );

  assert.deepEqual(
    authenticateSender([
      { name: 'From', value: 'admin@example.com, evil@y.com' },
      { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
    ]),
    { ok: false, address: '', reason: 'bad_from' }
  );

  assert.deepEqual(
    authenticateSender([{ name: 'From', value: 'admin@example.com' }]),
    { ok: false, address: 'admin@example.com', reason: 'missing_auth' }
  );

  assert.deepEqual(
    authenticateSender([
      { name: 'From', value: 'admin@example.com' },
      { name: 'Authentication-Results', value: 'mx.google.com; dkim=pass; spf=pass' },
    ]),
    { ok: false, address: 'admin@example.com', reason: 'auth_failed' }
  );
});

test('rejects unaligned, missing, forged, or dmarc-failed auth for allowlisted senders with zero onOrder/sendGmail', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: [
      'm_two_from',
      'm_display_spoof',
      'm_dmarc_fail',
      'm_forged_second',
      'm_missing_auth',
      'm_unaligned',
    ],
    messages: {
      m_unaligned: makeMessage({
        id: 'm_unaligned',
        from: 'admin@example.com',
        subject: 'Unaligned',
        body: 'Do thing',
        extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; dkim=pass; spf=pass' }],
      }),
      m_missing_auth: makeMessage({
        id: 'm_missing_auth',
        from: 'admin@example.com',
        subject: 'No auth',
        body: 'Do thing',
      }),
      m_forged_second: makeMessage({
        id: 'm_forged_second',
        from: 'admin@example.com',
        subject: 'Forged second',
        body: 'Do thing',
        extraHeaders: [
          { name: 'Authentication-Results', value: 'mx.google.com.evil; dmarc=pass header.from=example.com' },
          { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
        ],
      }),
      m_dmarc_fail: makeMessage({
        id: 'm_dmarc_fail',
        from: 'admin@example.com',
        subject: 'DMARC fail',
        body: 'Do thing',
        extraHeaders: [
          {
            name: 'Authentication-Results',
            value: 'mx.google.com; dkim=pass header.d=example.com; dmarc=fail header.from=example.com',
          },
        ],
      }),
      m_display_spoof: makeMessage({
        id: 'm_display_spoof',
        from: '"<admin@example.com>" <evil@y.com>',
        subject: 'Display spoof',
        body: 'Do thing',
        extraHeaders: [{ name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=y.com' }],
      }),
      m_two_from: {
        id: 'm_two_from',
        snippet: 'Two froms',
        payload: {
          mimeType: 'text/plain',
          headers: [
            { name: 'From', value: 'admin@example.com' },
            { name: 'From', value: 'evil@y.com' },
            { name: 'Subject', value: 'Two froms' },
            { name: 'Authentication-Results', value: 'mx.google.com; dmarc=pass header.from=example.com' },
          ],
          body: { data: b64url('Do thing') },
        },
      },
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
    onOrder: async (o) => { orders.push(o); return { id: 'ord', summary: 'reply' }; },
  });

  const results = await ch.pollOnce();
  assert.equal(results.find((r) => r.id === 'm_unaligned')?.action, 'rejected_auth');
  assert.equal(results.find((r) => r.id === 'm_missing_auth')?.action, 'rejected_auth');
  assert.equal(results.find((r) => r.id === 'm_forged_second')?.action, 'rejected_auth');
  assert.equal(results.find((r) => r.id === 'm_dmarc_fail')?.action, 'rejected_auth');
  assert.equal(results.find((r) => r.id === 'm_display_spoof')?.action, 'ignored_sender');
  assert.equal(results.find((r) => r.id === 'm_two_from')?.action, 'ignored_self');

  assert.equal(orders.length, 0);
  assert.equal(ga.sent.length, 0);
  assert.equal(memories.filter((m) => m.text.includes('[auth failed]')).length, 4);
});

test('bounces with missing trusted header are reported as unverified, while unaligned bounces fail bounce auth', async () => {
  const dir = makeTmpDir();
  const ga = createMockGoogleAccount({
    unreadIds: ['m_unaligned_bounce', 'm_no_auth_bounce'],
    messages: {
      m_no_auth_bounce: makeMessage({
        id: 'm_no_auth_bounce',
        from: 'mailer-daemon@googlemail.com',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for unknown@example.ch',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'unknown@example.ch' },
        ],
      }),
      m_unaligned_bounce: makeMessage({
        id: 'm_unaligned_bounce',
        from: 'mailer-daemon@googlemail.com',
        subject: 'Delivery Status Notification (Failure)',
        body: 'Failed for spoofed@example.ch',
        extraHeaders: [
          { name: 'Auto-Submitted', value: 'auto-replied' },
          { name: 'X-Failed-Recipients', value: 'spoofed@example.ch' },
          { name: 'Authentication-Results', value: 'mx.google.com; dkim=pass; spf=pass' },
        ],
      }),
    },
  });

  const bounces = [];
  const orders = [];
  const ch = new GmailChannel({
    googleAccount: ga,
    stateDir: dir,
    allowedSenders: ['admin@example.com'],
    seedExistingOnFirstRun: false,
    onOrder: async (o) => { orders.push(o); return { id: 'o', summary: 'r' }; },
    onBounce: async (b) => { bounces.push(b); },
  });

  const results = await ch.pollOnce();
  assert.equal(orders.length, 0);
  assert.equal(ga.sent.length, 0);
  assert.equal(bounces.length, 1);
  assert.deepEqual(bounces[0].failedRecipients, ['unknown@example.ch']);
  assert.equal(bounces[0].unverified, true);
  assert.equal(results.find((r) => r.id === 'm_no_auth_bounce')?.action, 'bounce_reported');
  assert.equal(results.find((r) => r.id === 'm_no_auth_bounce')?.unverified, true);
  assert.equal(results.find((r) => r.id === 'm_unaligned_bounce')?.action, 'ignored_auto');
});
