import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const DEFAULT_REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const COMPAT_FIELDS = ['brainApi', 'minBrainApi', 'bridgeApi', 'minBridgeApi'];

export const ZERO_COMPAT = Object.freeze({
  brainApi: 0,
  minBrainApi: 0,
  bridgeApi: 0,
  minBridgeApi: 0,
});

function toNonNegativeLevel(value) {
  if (typeof value === 'number' && Number.isInteger(value) && value >= 0) {
    return value;
  }
  return 0;
}

/**
 * Parse and validate a compat.json string.
 * All four fields must be integers >= 0 with min <= own.
 */
export function parseCompat(text) {
  if (typeof text !== 'string') {
    throw new TypeError('compat.json content must be a string');
  }
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (err) {
    throw new SyntaxError(`Invalid compat.json: ${err?.message || err}`);
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new TypeError('compat.json must contain a JSON object');
  }
  const out = {};
  for (const field of COMPAT_FIELDS) {
    const val = parsed[field];
    if (typeof val !== 'number' || !Number.isInteger(val) || val < 0) {
      throw new RangeError(`compat.json field "${field}" must be an integer >= 0`);
    }
    out[field] = val;
  }
  if (out.minBrainApi > out.brainApi) {
    throw new RangeError(`compat.json minBrainApi (${out.minBrainApi}) exceeds brainApi (${out.brainApi})`);
  }
  if (out.minBridgeApi > out.bridgeApi) {
    throw new RangeError(`compat.json minBridgeApi (${out.minBridgeApi}) exceeds bridgeApi (${out.bridgeApi})`);
  }
  return out;
}

/**
 * Load compat.json from repoRoot. Missing compat.json defaults to all-zero levels.
 */
export function loadCompat(repoRoot = DEFAULT_REPO_ROOT) {
  const filePath = path.join(repoRoot, 'compat.json');
  if (!fs.existsSync(filePath)) {
    return { ...ZERO_COMPAT };
  }
  return parseCompat(fs.readFileSync(filePath, 'utf8'));
}

/**
 * Check whether a Brain and Bridge pair can work together.
 * Missing levels count as 0 so installed APKs without apiLevel remain accepted.
 */
export function checkPair({ brain, bridge } = {}) {
  const brainApi = toNonNegativeLevel(brain?.brainApi);
  const minBridgeApi = toNonNegativeLevel(brain?.minBridgeApi);
  const bridgeApi = toNonNegativeLevel(
    typeof bridge === 'number' ? bridge : (bridge?.bridgeApi ?? bridge?.apiLevel)
  );
  const minBrainApi = toNonNegativeLevel(
    typeof bridge === 'number' ? 0 : bridge?.minBrainApi
  );

  if (bridgeApi < minBridgeApi) {
    return { ok: false, reason: 'app_too_old' };
  }
  if (brainApi < minBrainApi) {
    return { ok: false, reason: 'brain_too_old' };
  }
  return { ok: true, reason: '' };
}
