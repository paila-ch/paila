import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { TolinoUsageStore, TOLINO_USAGE_FILE, parseUsageUpload } from '../brain/src/tolino-usage.mjs';
import { TolinoEditionServer } from '../brain/src/tolino-edition-server.mjs';

const TOKEN = 'r'.repeat(40);
const makeDir = () => fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tolino-usage-'));

test('parseUsageUpload: accepts known counters and nothing that could name an article', () => {
  const days = { '2026-12-31': { 'open.derbund': 3, 'button.92_104': 7, 'game.won': 1 } };
  assert.deepEqual(parseUsageUpload({ days }), days);
  for (const bad of [
    null, [], {}, { days: {} }, { days, extra: 1 },
    { days: { today: {} } }, { days: { '2026-99-99': {} } },
    { days: { '2026-12-31': { 'derbund-9c1e44a07b2d': 1 } } },
    { days: { '2026-12-31': { 'open.derbund': 'Verkehr in Bern' } } },
    { days: { '2026-12-31': { 'open.derbund': -1 } } },
    { days: { '2026-12-31': { 'open.derbund': 1.5 } } },
    { days: Object.fromEntries(Array.from({ length: 8 }, (_, i) => [`2026-12-0${i + 1}`, {}])) },
  ]) assert.equal(parseUsageUpload(bad), null, JSON.stringify(bad));
});

test('TolinoUsageStore: repeated uploads replace a day, old days are dropped, damage starts over', () => {
  const dir = makeDir();
  try {
    const store = new TolinoUsageStore({ stateDir: dir, now: () => Date.parse('2026-12-31T06:00:00Z') });
    assert.deepEqual(store.getRecent(), { updatedAt: null, days: {} });
    store.record({ '2026-12-30': { 'sync.ok': 1 } });
    store.record({ '2026-12-30': { 'sync.ok': 2 }, '2026-12-31': { 'sync.ok': 5 } });
    assert.deepEqual(store.getRecent(), {
      updatedAt: '2026-12-31T06:00:00.000Z',
      days: { '2026-12-30': { 'sync.ok': 2 }, '2026-12-31': { 'sync.ok': 5 } },
    });
    assert.equal(fs.statSync(path.join(dir, TOLINO_USAGE_FILE)).mode & 0o777, 0o600);

    for (let i = 1; i <= 40; i++) store.record({ [new Date(Date.UTC(2027, 0, i)).toISOString().slice(0, 10)]: {} });
    assert.equal(Object.keys(store.getRecent(100).days).length, 35);

    fs.writeFileSync(path.join(dir, TOLINO_USAGE_FILE), '{');
    assert.deepEqual(store.getRecent().days, {});
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('TolinoEditionServer: POST /usage needs the token and a valid body', async () => {
  const dir = makeDir();
  const usageStore = new TolinoUsageStore({ stateDir: dir });
  const server = new TolinoEditionServer({ host: '127.0.0.1', port: 0, discoveryPort: null, readerToken: TOKEN, usageStore });
  const { port } = await server.start();
  const post = (body, headers = {}) => fetch(`http://127.0.0.1:${port}/usage`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json', ...headers },
    body,
  }).then((res) => res.status);
  try {
    const good = JSON.stringify({ days: { '2026-12-31': { 'read.seconds': 600 } } });
    assert.equal(await post(good, { Authorization: 'Bearer wrong' }), 401);
    assert.equal(await post(good, { 'Content-Type': 'text/plain' }), 415);
    assert.equal(await post('{'), 400);
    assert.equal(await post(JSON.stringify({ days: { '2026-12-31': { title: 1 } } })), 400);
    assert.equal(await post(' '.repeat(9000) + good), 400);
    assert.deepEqual(usageStore.getRecent().days, {});
    assert.equal(await post(good), 200);
    assert.deepEqual(usageStore.getRecent().days, { '2026-12-31': { 'read.seconds': 600 } });
  } finally {
    await server.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
