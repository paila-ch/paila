import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';

import {
  VoiceAdvisor,
  buildSeedCatalog,
  inferGender,
  normalizeLangCode,
  parseApkFilename,
  parseVoiceLlmResponse,
} from '../brain/src/voice-advisor.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';

test('parseApkFilename validates strict Hugging Face APK schema and rejects unsafe inputs', () => {
  const de = parseApkFilename('tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-dii-high.apk');
  assert.ok(de);
  assert.equal(de.abi, 'arm64-v8a');
  assert.equal(de.lang3, 'deu');
  assert.equal(de.id, 'vits-piper-de_DE-dii-high');
  assert.equal(de.gender, 'female');
  assert.equal(de.qualityTier, 'high');
  assert.ok(de.url.startsWith('https://huggingface.co/csukuangfj2/sherpa-onnx-apk/resolve/main/tts-engine-new/2.0.3/'));

  const enLow = parseApkFilename('sherpa-onnx-2.0.3-arm64-v8a-eng-tts-engine-vits-inflect-en-nano-v2.apk');
  assert.ok(enLow);
  assert.equal(enLow.lang3, 'eng');
  assert.equal(enLow.qualityTier, 'x_low');
  assert.equal(enLow.gender, 'male');

  assert.equal(parseApkFilename('evil.apk'), null);
  assert.equal(parseApkFilename('sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-../bad.apk'), null);
  assert.equal(parseApkFilename('sherpa-onnx-2.0.3-mips-deu-tts-engine-vits-piper-de_DE-dii-high.apk'), null);
});

test('normalizeLangCode and inferGender handle DE, EN, FR, IT and edge cases', () => {
  assert.equal(normalizeLangCode('de'), 'deu');
  assert.equal(normalizeLangCode('de-CH'), 'deu');
  assert.equal(normalizeLangCode('en-US'), 'eng');
  assert.equal(normalizeLangCode('en_GB'), 'eng');
  assert.equal(normalizeLangCode('fr'), 'fra');
  assert.equal(normalizeLangCode('it-IT'), 'ita');
  assert.equal(normalizeLangCode('spa'), 'spa');
  assert.equal(normalizeLangCode('bad!'), 'deu');

  assert.equal(inferGender('vits-piper-de_DE-dii-high'), 'female');
  assert.equal(inferGender('vits-piper-de_DE-miro-high'), 'male');
  assert.equal(inferGender('vits-piper-de_DE-eva_k-x_low'), 'female');
  assert.equal(inferGender('vits-piper-en_US-lessac-medium'), 'female');
  assert.equal(inferGender('vits-piper-en_US-ryan-medium'), 'male');
  assert.equal(inferGender('vits-piper-en_GB-southern_english_female-low'), 'female');
  assert.equal(inferGender('vits-piper-en_GB-northern_english_male-medium'), 'male');
});

test('VoiceAdvisor selects low_power + female + male for German and English with deterministic fallback', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-voice-'));
  try {
    const advisor = new VoiceAdvisor({
      stateDir: tmpDir,
      fetchFn: async () => { throw new Error('offline'); },
    });

    const de = await advisor.suggest({ lang: 'de', abi: 'arm64-v8a', totalMemMb: 3000, cpuCores: 8, model: 'SM-T813' });
    assert.equal(de.ok, true);
    assert.equal(de.lang, 'deu');
    assert.equal(de.source, 'seed');
    assert.equal(de.slots.low_power.id, 'vits-piper-de_DE-eva_k-x_low');
    assert.equal(de.slots.female.id, 'vits-piper-de_DE-dii-high');
    assert.equal(de.slots.male.id, 'vits-piper-de_DE-miro-high');

    const en = await advisor.suggest({ lang: 'en-US', abi: 'arm64-v8a', totalMemMb: 4096, cpuCores: 8, model: 'NoteAir4C' });
    assert.equal(en.ok, true);
    assert.equal(en.lang, 'eng');
    assert.equal(en.slots.low_power.id, 'vits-inflect-en-nano-v2');
    assert.equal(en.slots.female.gender, 'female');
    assert.equal(en.slots.male.gender, 'male');
    assert.notEqual(en.slots.low_power.id, en.slots.male.id);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('VoiceAdvisor uses local LLM when idle, rejects hallucinated IDs, and skips LLM when busy', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-voice-llm-'));
  let busy = false;
  let llmCalls = 0;
  try {
    const advisor = new VoiceAdvisor({
      stateDir: tmpDir,
      fetchFn: async () => { throw new Error('offline'); },
      isBusyFn: () => busy,
      agyRunner: {
        async checkAvailable() { return { installed: true, loggedIn: true }; },
        async runPrompt() {
          llmCalls++;
          return {
            ok: true,
            text: '```json\n{"low_power":{"id":"vits-piper-de_DE-kerstin-low","reason":"Fast and clear on tablet"},"female":{"id":"evil-injected-url","reason":"bad"},"male":{"id":"vits-piper-de_DE-thorsten-medium","reason":"Warm neutral male voice"}}\n```',
          };
        },
      },
    });

    // LLM picks kerstin + thorsten; hallucinated female ID falls back to deterministic catalog (dii).
    const res = await advisor.suggest({ lang: 'de', abi: 'arm64-v8a', totalMemMb: 4096, cpuCores: 8, useLlm: true });
    assert.equal(res.ok, true);
    assert.equal(res.source, 'llm');
    assert.equal(llmCalls, 1);
    assert.equal(res.slots.low_power.id, 'vits-piper-de_DE-kerstin-low');
    assert.equal(res.slots.low_power.reason, 'Fast and clear on tablet');
    assert.equal(res.slots.female.id, 'vits-piper-de_DE-dii-high');
    assert.equal(res.slots.male.id, 'vits-piper-de_DE-thorsten-medium');

    // When an order is busy, next() skips the LLM and responds deterministically.
    busy = true;
    const busyNext = await advisor.next({ lang: 'de', abi: 'arm64-v8a', slot: 'female', useLlm: true });
    assert.equal(busyNext.ok, true);
    assert.equal(busyNext.source, 'seed');
    assert.equal(llmCalls, 1);
    assert.equal(busyNext.slots.low_power.id, 'vits-piper-de_DE-kerstin-low');
    assert.equal(busyNext.slots.male.id, 'vits-piper-de_DE-thorsten-medium');
    assert.notEqual(busyNext.slots.female.id, 'vits-piper-de_DE-dii-high');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('VoiceAdvisor supports per-slot next, full-set alternative rotation, and HF pagination caching', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-voice-next-'));
  let fetchCalls = 0;
  try {
    const page1 = [
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-eva_k-x_low.apk', size: 48 * 1024 * 1024 },
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-dii-high.apk', size: 86 * 1024 * 1024 },
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-ramona-low.apk', size: 85 * 1024 * 1024 },
    ];
    const page2 = [
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-miro-high.apk', size: 86 * 1024 * 1024 },
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-thorsten-medium.apk', size: 86 * 1024 * 1024 },
      { path: 'tts-engine-new/2.0.3/sherpa-onnx-2.0.3-arm64-v8a-deu-tts-engine-vits-piper-de_DE-kerstin-low.apk', size: 85 * 1024 * 1024 },
    ];
    const advisor = new VoiceAdvisor({
      stateDir: tmpDir,
      fetchFn: async (url) => {
        fetchCalls++;
        const isPage2 = String(url).includes('cursor=p2');
        return {
          ok: true,
          headers: {
            get: (k) => (k.toLowerCase() === 'link' && !isPage2
              ? '<https://huggingface.co/api/models/csukuangfj2/sherpa-onnx-apk/tree/main/tts-engine-new/2.0.3?cursor=p2>; rel="next"'
              : null),
          },
          json: async () => (isPage2 ? page2 : page1),
        };
      },
    });

    const first = await advisor.suggest({ lang: 'de', abi: 'arm64-v8a' });
    assert.equal(first.ok, true);
    assert.equal(first.catalogSource, 'huggingface');
    assert.equal(fetchCalls, 2);

    // Per-slot next changes ONLY male; low_power and female remain identical.
    const nextMale = await advisor.next({ lang: 'de', abi: 'arm64-v8a', slot: 'male', useLlm: false });
    assert.equal(nextMale.ok, true);
    assert.equal(nextMale.catalogSource, 'cache');
    assert.equal(fetchCalls, 2);
    assert.equal(nextMale.slots.low_power.id, first.slots.low_power.id);
    assert.equal(nextMale.slots.female.id, first.slots.female.id);
    assert.notEqual(nextMale.slots.male.id, first.slots.male.id);

    // Full-set next rotates all 3 slots cleanly.
    const nextAll = await advisor.next({ lang: 'de', abi: 'arm64-v8a', slot: 'all', useLlm: false });
    assert.equal(nextAll.ok, true);
    assert.notEqual(nextAll.slots.low_power.id, nextMale.slots.low_power.id);
    assert.notEqual(nextAll.slots.female.id, nextMale.slots.female.id);

    // Wrap gracefully when exhausted.
    let last = nextAll;
    let sawWrap = false;
    for (let i = 0; i < 6; i++) {
      last = await advisor.next({ lang: 'de', abi: 'arm64-v8a', slot: 'female', useLlm: false });
      assert.ok(last.slots.female?.id);
      if (last.wrapped) sawWrap = true;
    }
    assert.equal(sawWrap, true);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('CompanionApiServer serves authenticated GET /voices/suggest and POST /voices/next', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-voice-api-'));
  const advisor = new VoiceAdvisor({
    stateDir: tmpDir,
    fetchFn: async () => { throw new Error('offline'); },
  });
  const api = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'secret-tok',
    voiceAdvisor: advisor,
  });
  try {
    await api.start();
    const unauth = await fetch(`${api.url}/voices/suggest?lang=en`);
    assert.equal(unauth.status, 401);

    const suggestRes = await fetch(`${api.url}/voices/suggest?lang=en&abi=arm64-v8a&ramMb=4096&cores=8`, {
      headers: { Authorization: 'Bearer secret-tok' },
    });
    assert.equal(suggestRes.status, 200);
    const suggestJson = await suggestRes.json();
    assert.equal(suggestJson.ok, true);
    assert.equal(suggestJson.lang, 'eng');
    assert.ok(suggestJson.slots.low_power && suggestJson.slots.female && suggestJson.slots.male);

    const nextRes = await fetch(`${api.url}/voices/next`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer secret-tok',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ lang: 'en', abi: 'arm64-v8a', slot: 'male', useLlm: false }),
    });
    assert.equal(nextRes.status, 200);
    const nextJson = await nextRes.json();
    assert.equal(nextJson.ok, true);
    assert.notEqual(nextJson.slots.male.id, suggestJson.slots.male.id);

    const badSlot = await fetch(`${api.url}/voices/next`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer secret-tok',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ lang: 'en', slot: 'bogus' }),
    });
    assert.equal(badSlot.status, 400);
    assert.ok(buildSeedCatalog('arm64-v8a').length > 20);
    assert.equal(parseVoiceLlmResponse('not json'), null);
  } finally {
    await api.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
