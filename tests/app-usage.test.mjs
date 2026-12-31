import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { APP_USAGE_FILE, AppUsageStore, countOrders, parseAppUsageUpload } from '../brain/src/app-usage.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';

const T0 = Date.parse('2026-12-30T10:00:00Z');
const at = (sec) => T0 + sec * 1000;
const order = (sec, source, turns, extra = {}) => ({
  source, status: 'done', createdAt: at(sec), steps: [],
  messages: turns.map(([role, s]) => ({ role, text: 'x', ts: at(s) })), ...extra,
});

test('countOrders: waiting time, follow-ups and quick repeats', () => {
  const days = countOrders([
    order(0, 'voice', [['user', 0], ['assistant', 40], ['user', 100], ['assistant', 110]]),
    order(200, 'app', [['user', 200], ['assistant', 212]]),
    order(900, 'app', [['user', 900]], { status: 'error' }),
  ]);
  assert.deepEqual(days, { '2026-12-30': {
    'order.voice': 1, 'order.followup': 1, answer: 3, 'answer.seconds': 62, 'answer.slow': 1,
    'order.app': 2, 'order.again': 1, 'order.error': 1,
  } });
});

test('countOrders: a saved Live conversation is no repeated question and has no waiting time', () => {
  const live = order(20, 'voice', [['user', 20], ['assistant', 20]], { steps: [{ label: 'Live Chat', ok: true }] });
  const days = countOrders([order(0, 'app', [['user', 0], ['assistant', 10]]), live]);
  assert.deepEqual(days['2026-12-30'], { 'order.app': 1, answer: 1, 'answer.seconds': 10, 'order.live': 1 });
});

test('countOrders: days follow the local time zone', () => {
  const late = { ...order(0, 'app', []), createdAt: Date.parse('2026-12-30T23:30:00Z') };
  assert.deepEqual(Object.keys(countOrders([late])), ['2026-12-31']);
});

test('every name the app counts is accepted by the Brain', () => {
  const root = new URL('../android/app/src/main/java/io/paila/bridge/', import.meta.url);
  const source = ['MainActivity.kt', 'ui/AppUsage.kt'].map((f) => fs.readFileSync(new URL(f, root), 'utf8')).join('\n');
  const names = [...source.matchAll(/(?:usage\.(?:count|reached)|log\.add)\((?:if \(approve\) )?"([a-z._]+)"(?: else "([a-z._]+)")?\)/g)]
    .flatMap((m) => [m[1], m[2]]).filter(Boolean);
  assert.ok(names.length >= 15, `found only ${names.length}`);
  const screens = source.match(/enum class Screen \{([^}]+)\}/)[1].split(',').map((s) => s.trim().toLowerCase());
  names.push(...screens.flatMap((s) => [`screen.${s}`, `dead.${s}`]), 'pin.1', 'pin.2', 'pin.3', 'visit', 'visit.empty', 'quirk.dead', 'quirk.repeat');
  for (const name of new Set(names)) {
    assert.ok(parseAppUsageUpload({ days: { '2026-12-30': { [name]: 1 } } }), `${name} would be rejected`);
  }
  assert.equal(parseAppUsageUpload({ days: { '2026-12-30': { 'Termine morgen': 1 } } }), null);
});

test('GET and POST /usage: token, strict names, no order text', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-app-usage-'));
  const orderStore = new OrderStore({ stateDir: dir });
  orderStore.createOrder({ prompt: 'Geheime Frage', source: 'app' });
  const token = 'b'.repeat(32);
  const server = new CompanionApiServer({ port: 0, bridgeToken: token, orderStore, appUsageStore: new AppUsageStore({ stateDir: dir }) });
  await server.start();
  const call = (method, body, auth = token) => fetch(`http://127.0.0.1:${server.port}/usage`, {
    method, headers: { Authorization: `Bearer ${auth}`, 'Content-Type': 'application/json' }, body: body && JSON.stringify(body),
  });
  try {
    assert.equal((await call('GET', null, 'wrong')).status, 401);
    assert.equal((await call('POST', { days: { '2026-12-30': { text: 1 } } })).status, 400);
    assert.equal((await call('POST', { days: { '2026-12-30': { visit: 2 } } })).status, 200);
    const text = await (await call('GET')).text();
    const body = JSON.parse(text);
    assert.deepEqual(body.app.days, { '2026-12-30': { visit: 2 } });
    assert.equal(Object.values(body.orders)[0]['order.app'], 1);
    assert.ok(!text.includes('Geheime'));
    assert.equal(fs.statSync(path.join(dir, APP_USAGE_FILE)).mode & 0o777, 0o600);
  } finally {
    await server.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
