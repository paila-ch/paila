import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  TolinoHandoffStore,
  createReadAloudHandler,
  isShowOnTolinoRequest,
  resolveHandoffTarget,
  handleShowOnTolino,
} from '../brain/src/tolino-handoff.mjs';
import { TolinoEditionBuilder, computeArticleId } from '../brain/src/tolino-edition-builder.mjs';
import { chunkStartOffset, chunkIndexAtOffset } from '../brain/src/newspaper-reader.mjs';
import { buildLiveSystemInstruction } from '../brain/src/live-voice-proxy.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig } from '../brain/src/config.mjs';

function makeTmpDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tolino-ho-'));
}

test('isShowOnTolinoRequest positives and negatives (including umlaut boundary)', () => {
  assert.equal(isShowOnTolinoRequest('Zeig mir Artikel 3 auf dem Tolino'), true);
  assert.equal(isShowOnTolinoRequest('Öffne den Artikel auf dem Tolino'), true);
  assert.equal(isShowOnTolinoRequest('Leg mir den Bund auf den E-Reader'), true);
  assert.equal(isShowOnTolinoRequest('Bring mir das auf das Lesegerät'), true);
  assert.equal(isShowOnTolinoRequest('Schick das Mail auf den Tolino'), false);
  assert.equal(isShowOnTolinoRequest('Zeig das Foto auf dem Tolino'), false);
  assert.equal(isShowOnTolinoRequest('Öffne den Kalender auf dem Tolino'), false);
  assert.equal(isShowOnTolinoRequest('Sende die SMS auf den Tolino'), false);
  assert.equal(isShowOnTolinoRequest('Schick Telegram auf den Tolino'), false);
  assert.equal(isShowOnTolinoRequest('Wie ist das Wetter in Bern?'), false);
});

test('chunkStartOffset and chunkIndexAtOffset round-trip cleanly', () => {
  const text = Array.from({ length: 40 }, (_, i) => `Absatz ${i + 1}: Ein kleiner Beispielsatz für den Test.`).join('\n\n');
  const start0 = chunkStartOffset(text, 0);
  const start1 = chunkStartOffset(text, 1);
  assert.equal(start0, 0);
  assert.ok(start1 > 0);
  assert.equal(chunkIndexAtOffset(text, start1), 1);
});

test('TolinoHandoffStore: TTL expiry, remap keeps id & clamps paragraph, removes missing article', () => {
  const dir = makeTmpDir();
  try {
    let nowMs = Date.parse('2026-12-26T08:00:00Z');
    const store = new TolinoHandoffStore({ stateDir: dir, now: () => nowMs });
    const h = store.set({ editionId: '2026-12-26-aaaaaaaaaaaa', articleId: 'derbund-111111111111', paragraph: 5 });
    assert.equal(fs.statSync(store.filePath).mode & 0o777, 0o600);

    // Remap with shorter article clamps paragraph and preserves id
    const remapped = store.remapToEdition({
      editionId: '2026-12-27-bbbbbbbbbbbb',
      papers: [{ id: 'derbund', articles: [{ id: 'derbund-111111111111', paragraphs: ['p0', 'p1', 'p2'] }] }],
    });
    assert.equal(remapped.id, h.id);
    assert.equal(remapped.editionId, '2026-12-27-bbbbbbbbbbbb');
    assert.equal(remapped.paragraph, 2);

    // Remap when article disappears deletes handoff
    const gone = store.remapToEdition({
      editionId: '2026-12-28-cccccccccccc',
      papers: [{ id: 'derbund', articles: [{ id: 'derbund-999999999999', paragraphs: ['p0'] }] }],
    });
    assert.equal(gone, null);
    assert.equal(store.getPending(), null);

    // 24h expiry
    store.set({ editionId: '2026-12-28-cccccccccccc', articleId: 'derbund-999999999999', paragraph: 0 });
    assert.ok(store.getPending());
    nowMs += 24 * 60 * 60 * 1000 + 1;
    assert.equal(store.getPending(), null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('createReadAloudHandler: audio_stop before single audio_speak, 409 busy, 503 bridge failure', async () => {
  const dir = makeTmpDir();
  try {
    const artUrl = 'https://www.derbund.ch/klima-100000000001';
    const artId = computeArticleId('derbund', artUrl);
    const builder = new TolinoEditionBuilder({
      stateDir: dir,
      newspaperStore: {
        async fetchFeedItems(source) {
          return source === 'derbund' ? [{ index: 1, title: 'Klimabericht Bern', url: artUrl }] : [];
        },
        async fetchArticleText() {
          return {
            paywalled: false,
            text: `${'A'.repeat(220)}\n\n${'B'.repeat(220)}`,
          };
        },
      },
    });
    await builder.build({ reason: 'test' });
    const ed = builder.getEdition();

    const calls = [];
    let failSpeak = false;
    let busy = false;
    const bridgeClient = {
      async callTool(name, args, opts) {
        calls.push({ name, args, opts });
        if (name === 'phone.audio_speak' && failSpeak) {
          return { ok: false, error: 'bridge down' };
        }
        return { ok: true, data: { ok: true } };
      },
    };

    const readAloud = createReadAloudHandler({
      editionBuilder: builder,
      bridgeClient,
      isBusy: () => busy,
    });

    // Success: audio_stop precedes exactly one audio_speak with trusted source
    const okRes = await readAloud({ editionId: ed.editionId, articleId: artId, paragraph: 0 });
    assert.equal(okRes.ok, true);
    assert.equal(calls.length, 2);
    assert.equal(calls[0].name, 'phone.audio_stop');
    assert.equal(calls[1].name, 'phone.audio_speak');
    assert.equal(calls[1].opts.source, 'trusted');
    assert.ok(calls[1].args.text.startsWith('Klimabericht Bern'));

    // Busy -> 409
    busy = true;
    const busyRes = await readAloud({ editionId: ed.editionId, articleId: artId, paragraph: 0 });
    assert.equal(busyRes.status, 409);
    assert.equal(busyRes.code, 'BUSY');
    busy = false;

    // audio_stop using up the whole budget -> 503 without starting late speech
    const slowCalls = [];
    const slowRead = createReadAloudHandler({
      editionBuilder: builder,
      bridgeClient: {
        callTool(name) {
          slowCalls.push(name);
          return new Promise((resolve) => setTimeout(() => resolve({ ok: true }), 100));
        },
      },
      speakTimeoutMs: 20,
    });
    const slowRes = await slowRead({ editionId: ed.editionId, articleId: artId, paragraph: 0 });
    assert.equal(slowRes.status, 503);
    assert.deepEqual(slowCalls, ['phone.audio_stop']);

    // Bridge failure -> 503
    failSpeak = true;
    const errRes = await readAloud({ editionId: ed.editionId, articleId: artId, paragraph: 0 });
    assert.equal(errRes.status, 503);
    assert.equal(errRes.code, 'SPEAK_UNAVAILABLE');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('resolveHandoffTarget covers Artikel N, title overlap, bookmark, and missing article message', () => {
  const url1 = 'https://www.derbund.ch/bund-alpha-100000000001';
  const url2 = 'https://www.20min.ch/story/sbb-verspaetung-123';
  const id1 = computeArticleId('derbund', url1);
  const id2 = computeArticleId('20min', url2);
  const edition = {
    editionId: '2026-12-26-abcdef012345',
    papers: [
      { id: 'derbund', articles: [{ id: id1, title: 'Gemeinderat beschliesst Budget', paragraphs: ['p0', 'p1'] }] },
      { id: '20min', articles: [{ id: id2, title: 'Grosse Verspätung bei der SBB', paragraphs: ['p0', 'p1'] }] },
    ],
  };
  const newspaperStore = {
    getPaper(id) {
      if (id === 'derbund') return { id: 'derbund', articles: [{ index: 2, url: url1 }] };
      return null;
    },
    getReadingState() {
      return { paperId: 'derbund', articleIndex: 2, chunkIndex: 0 };
    },
  };

  // 1. Artikel N
  const t1 = resolveHandoffTarget({ prompt: 'Zeig Artikel 2 aus Der Bund auf dem Tolino', edition, newspaperStore });
  assert.equal(t1.articleId, id1);

  // Declined paper name beats a bookmark in the other paper
  const t1b = resolveHandoffTarget({
    prompt: 'Zeig Artikel 2 aus dem Bund auf dem Tolino',
    edition,
    newspaperStore: { ...newspaperStore, getReadingState: () => ({ paperId: '20min', articleIndex: 1, chunkIndex: 0 }) },
  });
  assert.equal(t1b?.articleId, id1);

  // 2. Title word overlap
  const t2 = resolveHandoffTarget({ prompt: 'Zeig mir den Artikel über die SBB auf dem Tolino', edition, newspaperStore });
  assert.equal(t2.articleId, id2);

  // 3. Bookmark fallback
  const t3 = resolveHandoffTarget({ prompt: 'Leg das auf den Tolino', edition, newspaperStore });
  assert.equal(t3.articleId, id1);

  // 4. Not in edition message
  const dir = makeTmpDir();
  try {
    const ho = handleShowOnTolino({
      prompt: 'Zeig Artikel 9 aus Der Bund auf dem Tolino',
      editionBuilder: { getEditions: () => [{ slot: 'morgen', edition }] },
      handoffStore: new TolinoHandoffStore({ stateDir: dir }),
      newspaperStore,
    });
    assert.equal(ho.isolated, true);
    assert.equal(ho.text, 'Diesen Artikel habe ich heute nicht auf dem Tolino. Soll ich ihn dir vorlesen?');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('runOrderTurn intercepts Tolino request as untrusted and never calls agy or httpRunner', async () => {
  const dir = makeTmpDir();
  try {
    let agyCalled = 0;
    let httpCalled = 0;
    const cfg = loadConfig({
      env: {
        PAILA_STATE_DIR: dir,
        PAILA_BRIDGE_TOKEN: 'b'.repeat(40),
        TOLINO_LAN_PORT: '8782',
        TOLINO_READER_TOKEN: 'r'.repeat(40),
      },
    });
    const runtime = createBrainRuntime(cfg, {
      agyRunner: {
        async checkAvailable() { return { installed: true, loggedIn: true }; },
        async runPrompt() { agyCalled += 1; return { ok: true, text: 'should not happen' }; },
      },
      httpRunner: {
        isConfigured() { return true; },
        async runPrompt() { httpCalled += 1; return { ok: true, text: 'should not happen' }; },
      },
    });
    const order = runtime.orderStore.createOrder({
      prompt: 'Zeig mir Artikel 1 auf dem Tolino',
      source: 'app',
    });
    const done = await runtime.executeOrder(order);
    assert.equal(agyCalled, 0);
    assert.equal(httpCalled, 0);
    assert.equal(done.untrusted, true);
    assert.equal(done.status, 'done');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('buildLiveSystemInstruction includes Tolino instruction only when enabled', () => {
  const off = buildLiveSystemInstruction({ enableBrainHandoff: true, tolinoEnabled: false, language: 'de' });
  assert.equal(off.includes('Tolino'), false);
  const on = buildLiveSystemInstruction({ enableBrainHandoff: true, tolinoEnabled: true, language: 'de' });
  assert.equal(on.includes('Tolino'), true);
  assert.equal(on.includes('hand_off_to_brain'), true);
});
