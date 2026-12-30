import test from 'node:test';
import assert from 'node:assert/strict';
import dgram from 'node:dgram';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { TolinoEditionBuilder, computeArticleId } from '../brain/src/tolino-edition-builder.mjs';
import { TolinoEditionServer, computeDiscoveryProof } from '../brain/src/tolino-edition-server.mjs';
import { TolinoHandoffStore } from '../brain/src/tolino-handoff.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';

function makeTmpDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tolino-srv-'));
}

const READER_TOKEN = 'r'.repeat(40);
const BRIDGE_TOKEN = 'b'.repeat(40);

async function setupServer({ now = () => Date.now(), onReadAloud = async () => ({ ok: true, status: 200 }) } = {}) {
  const dir = makeTmpDir();
  const artUrl = 'https://www.derbund.ch/bern-verkehr-100000000001';
  const artId = computeArticleId('derbund', artUrl);
  const p1 = 'Erster sehr ausführlicher Absatz über den Verkehr in Bern am frühen Morgen und die neuen Planungen der Stadtverwaltung für das nächste Jahr.';
  const p2 = 'Zweiter sehr ausführlicher Absatz mit weiteren Details zu Buslinien, Tramgleisen und sicheren Velowegen in der gesamten Berner Innenstadt.';
  const p3 = 'Dritter sehr ausführlicher Absatz über die Rückmeldungen aus den Quartieren und den geplanten Zeitplan bis zur Abstimmung im Gemeinderat.';

  const fakeStore = {
    async fetchFeedItems(source) {
      if (source === 'derbund') return [{ index: 1, title: 'Verkehr in Bern', url: artUrl }];
      return [];
    },
    async fetchArticleText() {
      return { paywalled: false, text: `${p1}\n\n${p2}\n\n${p3}` };
    },
  };

  const editionBuilder = new TolinoEditionBuilder({
    stateDir: dir,
    newspaperStore: fakeStore,
    now,
  });
  await editionBuilder.build({ reason: 'test' });
  const handoffStore = new TolinoHandoffStore({ stateDir: dir, now });

  const server = new TolinoEditionServer({
    host: '127.0.0.1',
    port: 0,
    readerToken: READER_TOKEN,
    editionBuilder,
    handoffStore,
    onReadAloud,
    now,
  });
  const { port } = await server.start();

  const companion = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: BRIDGE_TOKEN,
    tolinoConfig: { enabled: true, port, configError: '' },
    tolinoEditionBuilder: editionBuilder,
    tolinoHandoffStore: handoffStore,
    tolinoEditionServer: server,
  });
  const compInfo = await companion.start();

  return {
    dir,
    baseUrl: `http://127.0.0.1:${port}`,
    companionUrl: compInfo.url,
    editionBuilder,
    handoffStore,
    server,
    companion,
    artId,
    async cleanup() {
      await server.stop();
      await companion.stop();
      fs.rmSync(dir, { recursive: true, force: true });
    },
  };
}

test('TolinoEditionServer: auth on every path, cross-token rejection, ETag 304, 404 unknown routes', async () => {
  const ctx = await setupServer();
  try {
    // 401 on every path without token
    for (const [method, p] of [
      ['GET', '/edition/latest'],
      ['GET', '/editions'],
      ['GET', '/edition/morgen'],
      ['GET', '/handoff/pending'],
      ['POST', '/handoff/read-aloud'],
      ['GET', '/orders'],
      ['GET', '/setup/status'],
    ]) {
      const res = await fetch(`${ctx.baseUrl}${p}`, { method });
      assert.equal(res.status, 401);
      assert.equal(res.headers.get('cache-control'), 'private, no-cache');
    }

    // Bridge token rejected on Tolino LAN server
    const cross1 = await fetch(`${ctx.baseUrl}/edition/latest`, {
      headers: { Authorization: `Bearer ${BRIDGE_TOKEN}` },
    });
    assert.equal(cross1.status, 401);

    // Reader token rejected on Companion API (8780)
    const cross2 = await fetch(`${ctx.companionUrl}/tolino/status`, {
      headers: { Authorization: `Bearer ${READER_TOKEN}` },
    });
    assert.equal(cross2.status, 401);

    // GET /edition/latest -> 200 with ETag
    const edRes = await fetch(`${ctx.baseUrl}/edition/latest`, {
      headers: { Authorization: `Bearer ${READER_TOKEN}` },
    });
    assert.equal(edRes.status, 200);
    const etag = edRes.headers.get('etag');
    const edition = await edRes.json();
    assert.equal(etag, `"${edition.editionId}"`);
    assert.equal(JSON.stringify(edition).includes(READER_TOKEN), false);

    // Matching If-None-Match -> 304
    const notMod = await fetch(`${ctx.baseUrl}/edition/latest`, {
      headers: { Authorization: `Bearer ${READER_TOKEN}`, 'If-None-Match': etag },
    });
    assert.equal(notMod.status, 304);

    // The index lists what exists; a slot without an edition is a 404.
    const get = (p, headers = {}) => fetch(`${ctx.baseUrl}${p}`, {
      headers: { Authorization: `Bearer ${READER_TOKEN}`, ...headers },
    });
    const { slot } = ctx.editionBuilder.getEditions()[0];
    assert.deepEqual(await (await get('/editions')).json(), {
      ok: true,
      editions: [{ slot, editionId: edition.editionId }],
    });
    const slotRes = await get(`/edition/${slot}`, { 'Accept-Encoding': 'gzip' });
    assert.equal(slotRes.headers.get('content-encoding'), 'gzip');
    assert.deepEqual(await slotRes.json(), edition);
    assert.equal((await get(`/edition/${slot}`, { 'Accept-Encoding': 'identity' })).headers.get('content-encoding'), null);
    const other = ['morgen', 'mittag', 'abend'].find((s) => s !== slot);
    assert.equal((await get(`/edition/${other}`)).status, 404);

    // GET /handoff/pending -> null initially
    const pendingRes = await fetch(`${ctx.baseUrl}/handoff/pending`, {
      headers: { Authorization: `Bearer ${READER_TOKEN}` },
    });
    assert.equal(pendingRes.status, 200);
    assert.deepEqual(await pendingRes.json(), { ok: true, handoff: null });

    // Unknown routes return 404
    for (const p of ['/orders', '/setup/status', '/edition/latest?foo=bar']) {
      const r = await fetch(`${ctx.baseUrl}${p}`, {
        headers: { Authorization: `Bearer ${READER_TOKEN}` },
      });
      assert.equal(r.status, 404);
    }
  } finally {
    await ctx.cleanup();
  }
});

test('TolinoEditionServer: validates read-aloud body strictly and enforces TOO_FAST', async () => {
  let nowMs = 1_000_000;
  const ctx = await setupServer({ now: () => nowMs });
  try {
    const edition = ctx.editionBuilder.getEdition();
    const auth = { Authorization: `Bearer ${READER_TOKEN}` };

    // Missing content-type -> 415
    const r415 = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'text/plain' },
      body: '{}',
    });
    assert.equal(r415.status, 415);

    // Extra key -> 400
    const rExtra = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({
        editionId: edition.editionId,
        articleId: ctx.artId,
        paragraph: 0,
        text: 'injected',
      }),
    });
    assert.equal(rExtra.status, 400);

    // Oversized body (> 1 KB) -> 400
    const rBig = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ padding: 'x'.repeat(1200) }),
    });
    assert.equal(rBig.status, 400);

    // Negative paragraph -> 400
    const rNeg = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ editionId: edition.editionId, articleId: ctx.artId, paragraph: -1 }),
    });
    assert.equal(rNeg.status, 400);

    // Valid call -> 200
    const rOk = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ editionId: edition.editionId, articleId: ctx.artId, paragraph: 1 }),
    });
    assert.equal(rOk.status, 200);

    // Immediate second call (< 3 s) -> 429 TOO_FAST
    nowMs += 1_000;
    const rFast = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ editionId: edition.editionId, articleId: ctx.artId, paragraph: 1 }),
    });
    assert.equal(rFast.status, 429);
    assert.equal((await rFast.json()).code, 'TOO_FAST');

    // After 3 s -> 200 again
    nowMs += 3_000;
    const rOk2 = await fetch(`${ctx.baseUrl}/handoff/read-aloud`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ editionId: edition.editionId, articleId: ctx.artId, paragraph: 0 }),
    });
    assert.equal(rOk2.status, 200);
  } finally {
    await ctx.cleanup();
  }
});

test('TolinoEditionServer: auth failure rate limit returns 429 after 10 failures but never blocks a valid token', async () => {
  const ctx = await setupServer();
  try {
    for (let i = 0; i < 11; i++) {
      const r = await fetch(`${ctx.baseUrl}/edition/latest`, {
        headers: { Authorization: 'Bearer wrong' },
      });
      assert.equal(r.status, 401);
    }
    const get = (token) => fetch(`${ctx.baseUrl}/editions`, { headers: { Authorization: `Bearer ${token}` } });
    assert.equal((await get('wrong')).status, 429);
    // The reader shares its IP with everyone behind the relay and must still get in.
    assert.equal((await get(READER_TOKEN)).status, 200);
    assert.equal((await get('wrong')).status, 429);
  } finally {
    await ctx.cleanup();
  }
});

test('CompanionApiServer: /tolino/status, /tolino/refresh, /tolino/handoff return IDs only', async () => {
  const ctx = await setupServer();
  try {
    const auth = { Authorization: `Bearer ${BRIDGE_TOKEN}` };
    const statusRes = await fetch(`${ctx.companionUrl}/tolino/status`, { headers: auth });
    assert.equal(statusRes.status, 200);
    const statusBody = await statusRes.json();
    assert.equal(statusBody.ok, true);
    assert.equal(statusBody.serverRunning, true);
    assert.equal(statusBody.handoffPending, false);
    assert.equal(JSON.stringify(statusBody).includes('Verkehr in Bern'), false);

    const handoffRes = await fetch(`${ctx.companionUrl}/tolino/handoff`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ articleId: ctx.artId, paragraph: 1 }),
    });
    assert.equal(handoffRes.status, 200);
    const handoffBody = await handoffRes.json();
    assert.equal(handoffBody.handoff.articleId, ctx.artId);
    assert.equal(JSON.stringify(handoffBody).includes('Verkehr in Bern'), false);

    const missRes = await fetch(`${ctx.companionUrl}/tolino/handoff`, {
      method: 'POST',
      headers: { ...auth, 'Content-Type': 'application/json' },
      body: JSON.stringify({ articleId: 'derbund-000000000000' }),
    });
    assert.equal(missRes.status, 404);
    assert.equal((await missRes.json()).code, 'NOT_IN_EDITION');

    for (const badBody of [
      { articleId: '../etc/passwd' },
      { articleId: 123 },
      { prompt: 42 },
      { articleId: ctx.artId, paragraph: true },
      { articleId: ctx.artId, paragraph: -1 },
    ]) {
      const badRes = await fetch(`${ctx.companionUrl}/tolino/handoff`, {
        method: 'POST',
        headers: { ...auth, 'Content-Type': 'application/json' },
        body: JSON.stringify(badBody),
      });
      assert.equal(badRes.status, 400);
      assert.equal((await badRes.json()).code, 'INVALID_REQUEST');
    }

    const refRes = await fetch(`${ctx.companionUrl}/tolino/refresh`, {
      method: 'POST',
      headers: auth,
    });
    assert.equal(refRes.status, 202);
  } finally {
    await ctx.cleanup();
  }
});

function sendUdpProbe(port, payload, timeoutMs = 400) {
  return new Promise((resolve) => {
    const client = dgram.createSocket('udp4');
    const timer = setTimeout(() => {
      try { client.close(); } catch { /* ignore */ }
      resolve(null);
    }, timeoutMs);
    client.once('message', (msg) => {
      clearTimeout(timer);
      try { client.close(); } catch { /* ignore */ }
      resolve(msg.toString('utf8'));
    });
    client.send(Buffer.from(payload, 'utf8'), port, '127.0.0.1');
  });
}

test('TolinoEditionServer: UDP discovery responds with HMAC proof and ignores invalid probes', async () => {
  const ctx = await setupServer();
  try {
    const discoveryPort = ctx.server.getDiscoveryPort();
    assert.ok(Number.isInteger(discoveryPort) && discoveryPort > 0);

    const nonce = '0123456789abcdef0123456789abcdef';
    const raw = await sendUdpProbe(discoveryPort, `PAILA_TOLINO_DISCOVER:${nonce}`);
    assert.ok(raw, 'expected UDP discovery reply');
    const reply = JSON.parse(raw);
    assert.equal(reply.v, 1);
    assert.equal(reply.port, ctx.server.getPort());
    assert.equal(reply.nonce, nonce);
    assert.equal(reply.proof, computeDiscoveryProof(READER_TOKEN, nonce));
    assert.equal(raw.includes(READER_TOKEN), false);

    // Invalid probes must be silently ignored
    for (const bad of ['HELLO', 'PAILA_TOLINO_DISCOVER:short', 'PAILA_TOLINO_DISCOVER:zzzzzzzzzzzzzzzz']) {
      const noReply = await sendUdpProbe(discoveryPort, bad, 150);
      assert.equal(noReply, null);
    }
  } finally {
    await ctx.cleanup();
  }
});
