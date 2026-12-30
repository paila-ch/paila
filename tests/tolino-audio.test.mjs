import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { TolinoAudio, adtsDurationMs, audioKey } from '../brain/src/tolino-audio.mjs';
import { TolinoEditionServer } from '../brain/src/tolino-edition-server.mjs';

const TOKEN = 'r'.repeat(40);

/** One silent-looking mono 16 kHz ADTS frame (64 ms). */
function frame(payload = 20) {
  const len = payload + 7;
  return Buffer.concat([
    Buffer.from([0xff, 0xf1, 0x60, 0x40 | (len >> 11), (len >> 3) & 0xff, ((len & 7) << 5) | 0x1f, 0xfc]),
    Buffer.alloc(payload),
  ]);
}

const article = (n) => ({
  id: `derbund-${String(n).padStart(12, '0')}`,
  title: `Titel ${n}`,
  paragraphs: [`Absatz eins ${n}.`, `Absatz zwei ${n}.`],
});

function setup({ mode = 'all', count = 2, battery = { batteryPct: 80, charging: false }, synth } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tolino-audio-'));
  const state = { edition: { papers: [{ id: 'derbund', articles: Array.from({ length: count }, (_, i) => article(i + 1)) }] } };
  const spoken = [];
  const tools = new Set();
  const audio = new TolinoAudio({
    mode,
    stateDir: dir,
    retryMs: 5,
    editionBuilder: { getEdition: () => state.edition, getHeldEditions: () => [state.edition].filter(Boolean) },
    bridgeClient: {
      async callTool(name, args) {
        tools.add(name);
        if (name === 'phone.device_status') return { ok: true, data: battery };
        spoken.push(args.text);
        if (synth) return synth(args.text);
        return {
          ok: true,
          data: { ok: true, sampleRate: 16000, audioBase64: Buffer.concat([frame(), frame()]).toString('base64') },
        };
      },
    },
  });
  return {
    audio, state, spoken, tools, dir,
    cleanup() {
      audio.stop();
      fs.rmSync(dir, { recursive: true, force: true });
    },
  };
}

async function until(check) {
  for (let i = 0; i < 400; i++) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 5));
  }
  assert.fail('condition not reached');
}

test('audio key matches the reader app', () => {
  // Same fixture and value as FlowAndAudioTest.audioKeyMatchesServer.
  const key = audioKey({
    id: 'derbund-9c1e44a07b2d',
    title: 'Zürich – «Test»',
    paragraphs: ['Erster Absatz.', 'Zweiter Absatz.'],
  });
  assert.equal(key, 'derbund-9c1e44a07b2d-20cec4bdacdf');
});

test('off records nothing and removes earlier recordings', async () => {
  const ctx = setup({ mode: 'off' });
  const old = path.join(ctx.dir, 'tolino-audio');
  fs.mkdirSync(old);
  fs.writeFileSync(path.join(old, `${audioKey(article(1))}.aac`), 'x');
  try {
    ctx.audio.start();
    assert.equal(ctx.audio.request(audioKey(article(1)), { urgent: true }).status, 'missing');
    ctx.audio.refresh();
    await new Promise((r) => setTimeout(r, 40));
    assert.equal(fs.existsSync(old), false);
    assert.equal(ctx.tools.size, 0);
  } finally {
    ctx.cleanup();
  }
});

test('open records only the article opened on the reader', async () => {
  const ctx = setup({ mode: 'open' });
  try {
    ctx.audio.start();
    assert.equal(ctx.audio.request(audioKey(article(1))).status, 'missing');
    assert.equal(ctx.audio.request(audioKey(article(2)), { urgent: true }).status, 'pending');
    await until(() => ctx.audio.request(audioKey(article(2))).status === 'ready');
    await new Promise((r) => setTimeout(r, 40));
    assert.deepEqual(ctx.spoken, ['Titel 2', 'Absatz eins 2.', 'Absatz zwei 2.']);
  } finally {
    ctx.cleanup();
  }
});

test('ADTS duration counts frames and rejects damaged data', () => {
  assert.equal(adtsDurationMs(Buffer.concat([frame(), frame(5)])), 128);
  assert.throws(() => adtsDurationMs(frame().subarray(0, 20)));
  assert.throws(() => adtsDurationMs(Buffer.from('not audio at all')));
});

test('records articles with paragraph offsets, never plays, and prunes old ones', async () => {
  const ctx = setup();
  try {
    const [k1, k2] = [audioKey(article(1)), audioKey(article(2))];
    ctx.audio.start();
    await until(() => ctx.audio.request(k2).status === 'ready');
    const ready = ctx.audio.request(k1);
    assert.deepEqual(ready.offsets, [128, 256]);
    assert.equal(fs.readFileSync(ready.path).length, 6 * 27);
    assert.deepEqual([...ctx.tools].sort(), ['phone.audio_synthesize', 'phone.device_status']);

    ctx.state.edition = { papers: [{ id: 'derbund', articles: [article(2)] }] };
    ctx.audio.refresh();
    assert.equal(ctx.audio.request(k1).status, 'missing');
    assert.equal(ctx.audio.request(k2).status, 'ready');
  } finally {
    ctx.cleanup();
  }
});

test('low battery prepares only the article opened on the reader', async () => {
  const ctx = setup({ count: 3, battery: { batteryPct: 30, charging: false } });
  try {
    const wanted = audioKey(article(3));
    ctx.audio.start();
    await until(() => ctx.tools.has('phone.device_status'));
    await ctx.audio.idle();
    assert.equal(ctx.spoken.length, 0);
    assert.equal(ctx.audio.request(wanted, { urgent: true }).status, 'pending');
    await until(() => ctx.audio.request(wanted).status === 'ready');
    await ctx.audio.idle();
    assert.ok(ctx.spoken.every((t) => t.endsWith('3') || t.endsWith('3.')));
  } finally {
    ctx.cleanup();
  }
});

test('stops recording when the voltage collapses under load, whatever the percentage says', async () => {
  const battery = { batteryPct: 70, charging: false, batteryVoltageMv: 3900 };
  const ctx = setup({
    battery,
    synth() {
      battery.batteryVoltageMv = 3480;
      return { ok: true, data: { ok: true, sampleRate: 16000, audioBase64: frame().toString('base64') } };
    },
  });
  try {
    ctx.audio.start();
    await until(() => ctx.spoken.length > 0);
    await ctx.audio.idle();
    assert.equal(ctx.spoken.length, 1);
    battery.charging = true;
    ctx.audio.refresh();
    await until(() => ctx.audio.request(audioKey(article(2))).status === 'ready');
  } finally {
    ctx.cleanup();
  }
});

test('interruptions and opening the article being recorded never repeat a paragraph', async () => {
  let ctx;
  let calls = 0;
  ctx = setup({
    count: 3,
    synth() {
      calls += 1;
      // The article under way is opened, then a different one, then PAILA speaks.
      if (calls === 1) ctx.audio.request(audioKey(article(1)), { urgent: true });
      if (calls === 2) ctx.audio.request(audioKey(article(3)), { urgent: true });
      if (calls === 4) return { ok: false, data: { ok: false, error: 'busy' } };
      return { ok: true, data: { ok: true, sampleRate: 16000, audioBase64: frame().toString('base64') } };
    },
  });
  try {
    ctx.audio.start();
    await until(() => [1, 2, 3].every((n) => ctx.audio.request(audioKey(article(n))).status === 'ready'));
    assert.deepEqual(ctx.spoken.slice(0, 3), ['Titel 1', 'Absatz eins 1.', 'Titel 3']);
    // Nine texts plus the one refused while busy.
    assert.equal(ctx.spoken.length, 10);
    assert.deepEqual(ctx.audio.request(audioKey(article(1))).offsets, [64, 128]);
  } finally {
    ctx.cleanup();
  }
});

test('busy voice is retried, repeated failures give up without blocking other articles', async () => {
  let busy = 2;
  const ctx = setup({
    synth(text) {
      if (busy-- > 0) return { ok: false, data: { ok: false, error: 'busy' } };
      if (text === 'Titel 1') return { ok: false, data: { ok: false, error: 'Synthesis failed' } };
      return { ok: true, data: { ok: true, sampleRate: 16000, audioBase64: frame().toString('base64') } };
    },
  });
  const original = console.error;
  console.error = () => {};
  try {
    ctx.audio.start();
    await until(() => ctx.audio.request(audioKey(article(2))).status === 'ready');
    assert.equal(ctx.audio.request(audioKey(article(1))).status, 'missing');
    assert.equal(ctx.spoken.filter((t) => t === 'Titel 1').length, 5);
  } finally {
    console.error = original;
    ctx.cleanup();
  }
});

test('GET /audio/<key> needs the token and answers 200, 202 or 404', async () => {
  const ctx = setup();
  const server = new TolinoEditionServer({ host: '127.0.0.1', port: 0, readerToken: TOKEN, audio: ctx.audio });
  const { port } = await server.start();
  const get = (p, token = TOKEN) =>
    fetch(`http://127.0.0.1:${port}${p}`, { headers: { Authorization: `Bearer ${token}` } });
  try {
    const key = audioKey(article(1));
    assert.equal((await get(`/audio/${key}`, 'wrong')).status, 401);
    assert.equal((await get(`/audio/${key}?now=1`)).status, 202);
    assert.equal((await get('/audio/derbund-000000000009-000000000009')).status, 404);
    assert.equal((await get('/audio/..%2f..%2fsecrets')).status, 404);
    assert.equal((await get(`/audio/${key}?now=2`)).status, 404);
    ctx.audio.start();
    await until(() => ctx.audio.request(key).status === 'ready');
    const res = await get(`/audio/${key}`);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get('x-paila-offsets'), '128,256');
    assert.equal((await res.arrayBuffer()).byteLength, 6 * 27);
  } finally {
    await server.stop();
    ctx.cleanup();
  }
});
