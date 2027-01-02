import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { AlivePing } from '../brain/src/alive-ping.mjs';
import { loadConfig, redactConfig } from '../brain/src/config.mjs';
import { BrainHeartbeat } from '../brain/src/heartbeat.mjs';

test('AlivePing is disabled by default even when support token is configured', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-off-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: stateDir,
      PAILA_SUPPORT_HUB_URL: 'https://hub.example.test',
      PAILA_SUPPORT_TOKEN: 'sup_secret_token',
    },
  });
  assert.equal(cfg.alive.enabled, false);
  assert.equal(cfg.alive.intervalMs, 15 * 60_000);

  let fetchCalls = 0;
  const alive = new AlivePing({
    stateDir,
    enabled: cfg.alive.enabled,
    hubUrl: cfg.support.hubUrl,
    token: cfg.support.token,
    intervalMs: cfg.alive.intervalMs,
    fetchFn: async () => {
      fetchCalls++;
      return { status: 204 };
    },
  });

  assert.equal(alive.start(), false);
  const res = await alive.pingOnce();
  assert.equal(res.sent, false);
  assert.equal(res.reason, 'disabled');
  assert.equal(fetchCalls, 0);
  assert.equal(fs.existsSync(path.join(stateDir, 'alive-state.json')), false);
});

test('AlivePing sends strictly {v:1, id} and persists UUID across restarts', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-on-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  const seenRequests = [];
  const fakeFetch = async (url, init) => {
    seenRequests.push({ url, init });
    return { status: 204 };
  };

  const a1 = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_live_1',
    fetchFn: fakeFetch,
  });
  const r1 = await a1.pingOnce();
  assert.equal(r1.sent, true);
  assert.equal(r1.status, 204);
  assert.equal(seenRequests.length, 1);
  assert.equal(seenRequests[0].url, 'https://hub.example.test/api/paila/alive');
  assert.equal(seenRequests[0].init.method, 'POST');
  assert.equal(seenRequests[0].init.redirect, 'error');
  assert.equal(seenRequests[0].init.headers.Authorization, 'Bearer tok_live_1');

  const body1 = JSON.parse(seenRequests[0].init.body);
  assert.deepEqual(Object.keys(body1).sort(), ['id', 'v']);
  assert.equal(body1.v, 1);
  assert.match(body1.id, /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);

  const statePath = path.join(stateDir, 'alive-state.json');
  assert.equal(fs.statSync(statePath).mode & 0o777, 0o600);

  // Restart with a fresh instance -> reuses same UUID
  const a2 = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_live_1',
    fetchFn: fakeFetch,
  });
  await a2.pingOnce();
  assert.equal(seenRequests.length, 2);
  const body2 = JSON.parse(seenRequests[1].init.body);
  assert.equal(body2.id, body1.id);
});

test('AlivePing skips ping when unhealthy and BrainHeartbeat tracks lastTickOkAtMs / lastIntervalMs', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-health-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  let fetchCalls = 0;
  const alive = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_health',
    isHealthyFn: () => false,
    fetchFn: async () => {
      fetchCalls++;
      return { status: 204 };
    },
  });
  const res = await alive.pingOnce();
  assert.equal(res.sent, false);
  assert.equal(res.reason, 'unhealthy');
  assert.equal(fetchCalls, 0);

  const hb = new BrainHeartbeat({
    bridgeClient: {
      callTool: async (name) => {
        if (name === 'phone.device_status') return { ok: true, data: { batteryPct: 80, charging: true } };
        return { ok: true, data: {} };
      },
    },
    memory: { remember: () => {}, hasDedupeKey: () => false },
    modeController: { evaluate: () => ({ mode: 'docked', heartbeatIntervalMs: 15_000, alerts: [], transitioned: false, features: { pollSensors: false, offlineOnly: false } }) },
    router: { route: async () => ({ toolCalls: [] }) },
    approvalRelay: { relayPending: async () => [] },
  });
  assert.equal(hb.lastTickOkAtMs, 0);
  assert.equal(hb.lastIntervalMs, 0);
  hb.start();
  await new Promise((r) => setTimeout(r, 30));
  hb.stop();
  assert.ok(hb.lastTickOkAtMs > 0);
  assert.equal(hb.lastIntervalMs, 15_000);
});

test('AlivePing refuses http:// to non-loopback host while allowing http://127.0.0.1', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-http-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  let fetchCalls = 0;
  const remoteHttp = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'http://hub.example.test',
    token: 'tok_1',
    fetchFn: async () => {
      fetchCalls++;
      return { status: 204 };
    },
  });
  assert.ok(remoteHttp.getStatus().configError);
  assert.equal(remoteHttp.start(), false);
  const res = await remoteHttp.pingOnce();
  assert.equal(res.sent, false);
  assert.equal(res.reason, 'config_error');
  assert.equal(fetchCalls, 0);
  assert.equal(fs.existsSync(path.join(stateDir, 'alive-state.json')), false);

  const localHttp = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'http://127.0.0.1:8080',
    token: 'tok_1',
    fetchFn: async () => {
      fetchCalls++;
      return { status: 204 };
    },
  });
  assert.equal(localHttp.getStatus().configError, '');
  const ok = await localHttp.pingOnce();
  assert.equal(ok.sent, true);
  assert.equal(fetchCalls, 1);
});

test('AlivePing applies 6h backoff on 404, normal interval on 500, and avoids overlapping requests', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-backoff-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  // 1. Overlapping request guard
  let releaseFetch;
  const fetchGate = new Promise((r) => { releaseFetch = r; });
  let calls = 0;
  const overlapPing = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_1',
    fetchFn: async () => {
      calls++;
      await fetchGate;
      return { status: 204 };
    },
  });
  const p1 = overlapPing.pingOnce();
  const p2 = await overlapPing.pingOnce();
  assert.equal(p2.sent, false);
  assert.equal(p2.reason, 'in_flight');
  releaseFetch();
  await p1;
  assert.equal(calls, 1);

  // 2. 404 -> 6h backoff; 500 -> normal interval (using mocked timers)
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  let nextStatus = 404;
  let scheduledCalls = 0;
  const schedPing = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_1',
    intervalMs: 15 * 60_000,
    randomFn: () => 0.5, // jitter factor 1.0 -> exact 15m interval
    fetchFn: async () => {
      scheduledCalls++;
      return { status: nextStatus };
    },
  });

  schedPing.start();
  t.mock.timers.tick(60_000);
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(scheduledCalls, 1);

  // After 404, advancing 15m + 1h must NOT trigger another ping (6h backoff)
  t.mock.timers.tick(3_600_000);
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(scheduledCalls, 1);

  // After remaining 5h, next ping fires; return 500 -> normal 15m interval
  nextStatus = 500;
  t.mock.timers.tick(5 * 3_600_000);
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(scheduledCalls, 2);

  nextStatus = 204;
  t.mock.timers.tick(15 * 60_000);
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(scheduledCalls, 3);

  schedPing.stop();
  t.mock.timers.reset();
});

test('AlivePing never reads the response body', async (t) => {
  const stateDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-alive-nobody-'));
  t.after(() => fs.rmSync(stateDir, { recursive: true, force: true }));

  const alive = new AlivePing({
    stateDir,
    enabled: true,
    hubUrl: 'https://hub.example.test',
    token: 'tok_body',
    fetchFn: async () => ({
      status: 204,
      ok: true,
      json() { throw new Error('json() must not be called'); },
      text() { throw new Error('text() must not be called'); },
      arrayBuffer() { throw new Error('arrayBuffer() must not be called'); },
    }),
  });
  const res = await alive.pingOnce();
  assert.equal(res.sent, true);
  assert.equal(res.status, 204);
  assert.equal(res.reason, 'ok');
});

test('redactConfig masks support.token and loadConfig parses PAILA_ALIVE_* bounds', () => {
  const cfg = loadConfig({
    env: {
      PAILA_ALIVE_PING: '  TRUE ',
      PAILA_ALIVE_INTERVAL_MIN: '30',
      PAILA_SUPPORT_TOKEN: 'secret_support_tok_123',
    },
  });
  assert.equal(cfg.alive.enabled, true);
  assert.equal(cfg.alive.intervalMs, 30 * 60_000);

  const safe = redactConfig(cfg);
  assert.equal(safe.support.token, '<REDACTED>');
  assert.equal(JSON.stringify(safe).includes('secret_support_tok_123'), false);

  assert.throws(() => loadConfig({ env: { PAILA_ALIVE_INTERVAL_MIN: '4' } }), RangeError);
  assert.throws(() => loadConfig({ env: { PAILA_ALIVE_INTERVAL_MIN: '1441' } }), RangeError);
});
