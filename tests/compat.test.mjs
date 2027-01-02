import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { loadCompat, parseCompat, checkPair } from '../brain/src/compat.mjs';
import { readKotlinCompat, checkRelease } from '../scripts/check-compat.mjs';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

test('parseCompat validates fields, types, and min <= own constraints', () => {
  const ok = parseCompat('{"brainApi":2,"minBrainApi":1,"bridgeApi":3,"minBridgeApi":0}');
  assert.deepEqual(ok, { brainApi: 2, minBrainApi: 1, bridgeApi: 3, minBridgeApi: 0 });

  assert.throws(() => parseCompat('not-json'), SyntaxError);
  assert.throws(() => parseCompat('[]'), TypeError);
  assert.throws(() => parseCompat('{"brainApi":1,"minBrainApi":0,"bridgeApi":1}'), RangeError);
  assert.throws(() => parseCompat('{"brainApi":-1,"minBrainApi":0,"bridgeApi":1,"minBridgeApi":0}'), RangeError);
  assert.throws(() => parseCompat('{"brainApi":1.5,"minBrainApi":0,"bridgeApi":1,"minBridgeApi":0}'), RangeError);
  assert.throws(() => parseCompat('{"brainApi":1,"minBrainApi":2,"bridgeApi":1,"minBridgeApi":0}'), RangeError);
  assert.throws(() => parseCompat('{"brainApi":1,"minBrainApi":0,"bridgeApi":1,"minBridgeApi":2}'), RangeError);
});

test('checkPair handles compatible, app_too_old, brain_too_old, and missing levels as 0', () => {
  assert.deepEqual(
    checkPair({ brain: { brainApi: 1, minBridgeApi: 1 }, bridge: { bridgeApi: 1, minBrainApi: 1 } }),
    { ok: true, reason: '' }
  );
  assert.deepEqual(
    checkPair({ brain: { brainApi: 2, minBridgeApi: 2 }, bridge: { bridgeApi: 1, minBrainApi: 0 } }),
    { ok: false, reason: 'app_too_old' }
  );
  assert.deepEqual(
    checkPair({ brain: { brainApi: 1, minBridgeApi: 0 }, bridge: { bridgeApi: 2, minBrainApi: 2 } }),
    { ok: false, reason: 'brain_too_old' }
  );

  // Missing levels count as 0 so installed APKs remain accepted when minBridgeApi == 0
  assert.deepEqual(
    checkPair({ brain: { brainApi: 1, minBridgeApi: 0 }, bridge: {} }),
    { ok: true, reason: '' }
  );
  assert.deepEqual(
    checkPair({ brain: { brainApi: 1, minBridgeApi: 1 }, bridge: {} }),
    { ok: false, reason: 'app_too_old' }
  );
});

test('repo compat.json and Compat.kt agree and checkRelease catches mismatches and stable regressions', () => {
  const main = loadCompat(REPO_ROOT);
  const ktText = fs.readFileSync(
    path.join(REPO_ROOT, 'android/bridge-core/src/main/kotlin/io/paila/bridge/Compat.kt'),
    'utf8'
  );
  const kotlin = readKotlinCompat(ktText);

  assert.equal(main.bridgeApi, kotlin.bridgeApi);
  assert.equal(main.minBrainApi, kotlin.minBrainApi);
  assert.deepEqual(checkRelease({ main, kotlin, stable: null }), []);

  const mismatch = checkRelease({
    main: { brainApi: 2, minBrainApi: 1, bridgeApi: 2, minBridgeApi: 1 },
    kotlin: { bridgeApi: 1, minBrainApi: 0 },
    stable: null,
  });
  assert.equal(mismatch.length, 2);

  const lowerThanStable = checkRelease({
    main: { brainApi: 1, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 0 },
    kotlin: { bridgeApi: 1, minBrainApi: 0 },
    stable: { brainApi: 2, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 0 },
  });
  assert.ok(lowerThanStable.some((e) => /brainApi/.test(e)));

  const apkBreaksStableBrain = checkRelease({
    main: { brainApi: 2, minBrainApi: 2, bridgeApi: 2, minBridgeApi: 0 },
    kotlin: { bridgeApi: 2, minBrainApi: 2 },
    stable: { brainApi: 1, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 0 },
  });
  assert.ok(apkBreaksStableBrain.some((e) => /Stable brainApi/.test(e)));

  const stableBrainRejectsNewApk = checkRelease({
    main: { brainApi: 2, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 1 },
    kotlin: { bridgeApi: 1, minBrainApi: 0 },
    stable: { brainApi: 2, minBrainApi: 0, bridgeApi: 2, minBridgeApi: 2 },
  });
  assert.ok(stableBrainRejectsNewApk.some((e) => /New APK bridgeApi/.test(e)));
});
