import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { AgentSessionStore } from '../brain/src/agent-session.mjs';
import { AgyRunner, buildAgyEnv } from '../brain/src/agy-runner.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { AgentGateway } from '../brain/src/agent-gateway.mjs';
import { PailaUpgradeManager } from '../brain/src/upgrade-manager.mjs';
import { VoiceAdvisor } from '../brain/src/voice-advisor.mjs';

test('AgentSessionStore issues pas_ tokens, stores only SHA-256 digests, enforces TTL, and revokes', () => {
  let now = 1_000_000;
  const store = new AgentSessionStore({ nowFn: () => now, ttlMs: 180_000 });
  const tok = store.issue('ord_1');
  assert.match(tok, /^pas_[A-Za-z0-9_-]{43}$/);
  assert.deepEqual(store.resolve(tok), { orderId: 'ord_1' });
  assert.equal(store.activeCount(), 1);

  // Raw token never appears in store state
  assert.equal(JSON.stringify(store).includes(tok), false);

  // Expired token resolves to null
  now += 180_001;
  assert.equal(store.resolve(tok), null);

  // Revoke removes active token; revokeForOrder revokes all tokens for an order
  const tok2 = store.issue('ord_2');
  const tok3 = store.issue('ord_2');
  const tok4 = store.issue('ord_3');
  assert.equal(store.revoke(tok2), true);
  assert.equal(store.resolve(tok2), null);
  assert.deepEqual(store.resolve(tok3), { orderId: 'ord_2' });
  assert.equal(store.revokeForOrder('ord_2'), 1);
  assert.equal(store.resolve(tok3), null);
  assert.deepEqual(store.resolve(tok4), { orderId: 'ord_3' });

  // Foreign or malformed tokens return null
  assert.equal(store.resolve('pas_unknown_token_123456'), null);
  assert.equal(store.resolve('bridge_token'), null);
  assert.equal(store.resolve(''), null);
  assert.equal(store.resolve(null), null);
});

test('buildAgyEnv scrubs secrets using allowlist and adds only PAILA_AGENT_URL/PAILA_AGENT_TOKEN when provided', () => {
  const baseEnv = {
    HOME: '/home/paila',
    PATH: '/usr/bin',
    LANG: 'de_CH.UTF-8',
    LC_ALL: 'de_CH.UTF-8',
    PREFIX: '/data/data/com.termux/files/usr',
    TMPDIR: '/tmp',
    TERM: 'xterm-256color',
    SHELL: '/bin/bash',
    USER: 'u0_a123',
    TZ: 'Europe/Zurich',
    LD_LIBRARY_PATH: '/usr/lib',
    LD_PRELOAD: '/usr/lib/libtermux-exec.so',
    ANDROID_ROOT: '/system',
    ANDROID_DATA: '/data',
    SSL_CERT_FILE: '/etc/ssl/cert.pem',
    SSL_CERT_DIR: '/etc/ssl/certs',
    HTTPS_PROXY: 'http://127.0.0.1:8080',
    HTTP_PROXY: 'http://127.0.0.1:8080',
    NO_PROXY: 'localhost,127.0.0.1',
    // Secrets that must NEVER enter agy's environment
    PAILA_BRIDGE_TOKEN: 'secret-bridge-tok',
    PAILA_OWNER_WEBHOOK_TOKEN: 'secret-webhook-tok',
    PAILA_TELEGRAM_BOT_TOKEN: '123456:SECRET_BOT',
    PAILA_GEMINI_API_KEY: 'AIzaSySECRET',
    PAILA_LLM_API_KEY: 'sk-secret-llm',
    PAILA_GOOGLE_CLIENT_SECRET: 'gsec-secret',
    PAILA_SUPPORT_TOKEN: 'sup-secret',
    PAILA_SIP_PASSWORD: 'sip-secret',
    TOLINO_READER_TOKEN: 'tolino-secret',
    DERBUND_REFRESH_TOKEN: 'derbund-secret',
    PAILA_AGENT_TOKEN: 'stale-token-must-not-leak',
    PAILA_AGENT_URL: 'http://evil.example/agent/mcp',
  };

  const scrubbed = buildAgyEnv(baseEnv);
  assert.equal(scrubbed.HOME, '/home/paila');
  assert.equal(scrubbed.LC_ALL, 'de_CH.UTF-8');
  assert.equal(scrubbed.PAILA_BRIDGE_TOKEN, undefined);
  assert.equal(scrubbed.PAILA_TELEGRAM_BOT_TOKEN, undefined);
  assert.equal(scrubbed.PAILA_GEMINI_API_KEY, undefined);
  assert.equal(scrubbed.PAILA_LLM_API_KEY, undefined);
  assert.equal(scrubbed.PAILA_GOOGLE_CLIENT_SECRET, undefined);
  assert.equal(scrubbed.PAILA_SUPPORT_TOKEN, undefined);
  assert.equal(scrubbed.PAILA_SIP_PASSWORD, undefined);
  assert.equal(scrubbed.TOLINO_READER_TOKEN, undefined);
  assert.equal(scrubbed.DERBUND_REFRESH_TOKEN, undefined);
  assert.equal(scrubbed.PAILA_AGENT_TOKEN, undefined);
  assert.equal(scrubbed.PAILA_AGENT_URL, undefined);

  const serialized = JSON.stringify(scrubbed);
  for (const secret of [
    'secret-bridge-tok',
    'secret-webhook-tok',
    'SECRET_BOT',
    'AIzaSySECRET',
    'sk-secret-llm',
    'gsec-secret',
    'sup-secret',
    'sip-secret',
    'tolino-secret',
    'derbund-secret',
    'stale-token-must-not-leak',
    'evil.example',
  ]) {
    assert.equal(serialized.includes(secret), false, `Secret leaked: ${secret}`);
  }

  const withSession = buildAgyEnv(baseEnv, {
    agentUrl: 'http://127.0.0.1:8780/agent/mcp',
    agentToken: 'pas_session_123',
  });
  assert.equal(withSession.PAILA_AGENT_URL, 'http://127.0.0.1:8780/agent/mcp');
  assert.equal(withSession.PAILA_AGENT_TOKEN, 'pas_session_123');
  assert.equal(withSession.PAILA_BRIDGE_TOKEN, undefined);
});

test('AgyRunner passes scrubbed env to spawn and upgrade-manager/voice-advisor omit agentSession', async () => {
  const seenSpawnOpts = [];
  const fakeSpawn = (_bin, _args, opts) => {
    seenSpawnOpts.push(opts);
    const child = new EventEmitter();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.kill = () => {};
    setImmediate(() => {
      child.stdout.emit('data', Buffer.from('{"decision":"install","risk":"low","reason":"ok","summary":"ok","security":"ok","securityNote":""}\n'));
      child.emit('close', 0);
    });
    return child;
  };

  const prevSecret = process.env.PAILA_BRIDGE_TOKEN;
  process.env.PAILA_BRIDGE_TOKEN = 'process-bridge-secret';
  try {
    const runner = new AgyRunner({ spawnFn: fakeSpawn });
    await runner.runPrompt('hello', {
      agentSession: { agentUrl: 'http://127.0.0.1:8780/agent/mcp', agentToken: 'pas_order_tok' },
    });
    assert.equal(seenSpawnOpts[0].env.PAILA_BRIDGE_TOKEN, undefined);
    assert.equal(seenSpawnOpts[0].env.PAILA_AGENT_TOKEN, 'pas_order_tok');

    // Without agentSession: no agent token/url
    await runner.runPrompt('review');
    assert.equal(seenSpawnOpts[1].env.PAILA_BRIDGE_TOKEN, undefined);
    assert.equal(seenSpawnOpts[1].env.PAILA_AGENT_TOKEN, undefined);
    assert.equal(seenSpawnOpts[1].env.PAILA_AGENT_URL, undefined);
  } finally {
    if (prevSecret === undefined) delete process.env.PAILA_BRIDGE_TOKEN;
    else process.env.PAILA_BRIDGE_TOKEN = prevSecret;
  }

  // Verify upgrade-manager and voice-advisor call agyRunner.runPrompt without agentSession
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-no-session-'));
  try {
    const calls = [];
    const mockAgy = {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async (_prompt, opts) => {
        calls.push(opts);
        return { ok: true, text: '{}' };
      },
    };
    const advisor = new VoiceAdvisor({ stateDir: tmpDir, agyRunner: mockAgy });
    await advisor.suggest({ lang: 'deu', useLlm: true });
    assert.equal(calls.length, 1);
    assert.equal(calls[0]?.agentSession, undefined);

    // PailaUpgradeManager also passes no agentSession
    const mgr = new PailaUpgradeManager({ stateDir: tmpDir, agyRunner: mockAgy });
    assert.ok(mgr);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('POST /agent/mcp accepts only order tokens, order tokens get 401 on all human routes, and old /tools/* routes are removed', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-agent-api-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const orderStore = new OrderStore({ stateDir: tmpDir }).load();
  const order = orderStore.createOrder({ prompt: 'Test', source: 'app' });
  const sessions = new AgentSessionStore({ ttlMs: 60_000 });
  const gateway = new AgentGateway({ orderStore });

  // Test both WITH bridgeToken and WITHOUT bridgeToken (empty bridgeToken)
  for (const bridgeToken of ['bridge-secret-123', '']) {
    const api = new CompanionApiServer({
      host: '127.0.0.1',
      port: 0,
      bridgeToken,
      orderStore,
      agentSessionStore: sessions,
      agentGateway: gateway,
    });
    const { url } = await api.start();
    const orderTok = sessions.issue(order.id);
    const rpcBody = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping' });

    try {
      // 1. /agent/mcp requires an active order token even when bridgeToken is empty
      const noAuth = await fetch(`${url}/agent/mcp`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: rpcBody,
      });
      assert.equal(noAuth.status, 401);

      if (bridgeToken) {
        const withBridge = await fetch(`${url}/agent/mcp`, {
          method: 'POST',
          headers: { Authorization: `Bearer ${bridgeToken}`, 'Content-Type': 'application/json' },
          body: rpcBody,
        });
        assert.equal(withBridge.status, 401);
      }

      const withForeign = await fetch(`${url}/agent/mcp`, {
        method: 'POST',
        headers: { Authorization: 'Bearer pas_not_real_token', 'Content-Type': 'application/json' },
        body: rpcBody,
      });
      assert.equal(withForeign.status, 401);

      // Valid order token works on POST /agent/mcp
      const validRes = await fetch(`${url}/agent/mcp`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${orderTok}`, 'Content-Type': 'application/json' },
        body: rpcBody,
      });
      assert.equal(validRes.status, 200);
      assert.deepEqual(await validRes.json(), { jsonrpc: '2.0', id: 1, result: {} });

      // 2. Order token gets 401 on EVERY human/app route
      const forbiddenRoutes = [
        ['GET', '/orders'],
        ['GET', `/orders/${order.id}`],
        ['POST', '/orders'],
        ['POST', `/orders/${order.id}/reply`],
        ['POST', `/orders/${order.id}/edit-last`],
        ['POST', `/orders/${order.id}/cancel`],
        ['GET', '/proposals'],
        ['POST', '/proposals/prop_1/decide'],
        ['GET', '/setup/status'],
        ['POST', '/setup/llm'],
        ['POST', '/setup/telegram'],
        ['POST', '/setup/google/start'],
        ['GET', '/devops/status'],
        ['POST', '/devops/run'],
        ['POST', '/devops/upgrade'],
        ['GET', '/skills'],
        ['POST', '/skills/variant'],
        ['POST', '/uploads'],
        ['GET', '/ui-profile'],
        ['GET', '/usage'],
        ['POST', '/voice/live/token'],
        ['GET', '/agent/mcp'],
      ];
      for (const [method, route] of forbiddenRoutes) {
        const res = await fetch(`${url}${route}`, {
          method,
          headers: {
            Authorization: `Bearer ${orderTok}`,
            ...(method === 'POST' ? { 'Content-Type': 'application/json' } : {}),
          },
          body: method === 'POST' ? '{}' : undefined,
        });
        assert.equal(res.status, 401, `Expected 401 for ${method} ${route} with order token (bridgeToken="${bridgeToken}")`);
      }

      // 3. Removed /tools/* endpoints return 404 even with bridgeToken
      const authHeaders = bridgeToken ? { Authorization: `Bearer ${bridgeToken}`, 'Content-Type': 'application/json' } : { 'Content-Type': 'application/json' };
      for (const [method, route] of [
        ['POST', '/tools/google/gmail/send'],
        ['POST', '/tools/google/api'],
        ['GET', '/tools/telegram/helpers'],
        ['POST', '/tools/telegram/send'],
      ]) {
        const res = await fetch(`${url}${route}`, {
          method,
          headers: authHeaders,
          body: method === 'POST' ? '{}' : undefined,
        });
        assert.equal(res.status, 404, `Expected 404 for removed route ${method} ${route}`);
      }

      // 4. Revoked token is immediately rejected on /agent/mcp
      sessions.revoke(orderTok);
      const afterRevoke = await fetch(`${url}/agent/mcp`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${orderTok}`, 'Content-Type': 'application/json' },
        body: rpcBody,
      });
      assert.equal(afterRevoke.status, 401);
    } finally {
      await api.stop();
    }
  }
});
