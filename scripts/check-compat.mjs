#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { ZERO_COMPAT, parseCompat } from '../brain/src/compat.mjs';

const DEFAULT_REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const KOTLIN_COMPAT_REL = 'android/bridge-core/src/main/kotlin/io/paila/bridge/Compat.kt';

/**
 * Extract BRIDGE_API and MIN_BRAIN_API integer constants from Compat.kt.
 */
export function readKotlinCompat(text) {
  if (typeof text !== 'string') {
    throw new TypeError('Compat.kt content must be a string');
  }
  const bridgeMatch = text.match(/\bconst\s+val\s+BRIDGE_API\s*=\s*(-?\d+)\b/);
  const minBrainMatch = text.match(/\bconst\s+val\s+MIN_BRAIN_API\s*=\s*(-?\d+)\b/);
  if (!bridgeMatch || !minBrainMatch) {
    throw new Error('Compat.kt must define integer constants BRIDGE_API and MIN_BRAIN_API');
  }
  const bridgeApi = Number(bridgeMatch[1]);
  const minBrainApi = Number(minBrainMatch[1]);
  if (!Number.isInteger(bridgeApi) || bridgeApi < 0 || !Number.isInteger(minBrainApi) || minBrainApi < 0) {
    throw new RangeError('Compat.kt constants must be integers >= 0');
  }
  return { bridgeApi, minBrainApi };
}

/**
 * Validate release compatibility invariants between compat.json (main), Compat.kt,
 * and an optional stable baseline.
 */
export function checkRelease({ main, kotlin, stable = null }) {
  const errors = [];
  if (!main || !kotlin) {
    errors.push('Missing main or kotlin compatibility data');
    return errors;
  }

  if (main.bridgeApi !== kotlin.bridgeApi) {
    errors.push(`compat.json bridgeApi (${main.bridgeApi}) differs from Compat.kt BRIDGE_API (${kotlin.bridgeApi})`);
  }
  if (main.minBrainApi !== kotlin.minBrainApi) {
    errors.push(`compat.json minBrainApi (${main.minBrainApi}) differs from Compat.kt MIN_BRAIN_API (${kotlin.minBrainApi})`);
  }

  if (stable) {
    for (const field of ['brainApi', 'minBrainApi', 'bridgeApi', 'minBridgeApi']) {
      if (main[field] < stable[field]) {
        errors.push(`compat.json ${field} (${main[field]}) is lower than stable (${stable[field]})`);
      }
    }
    if (main.bridgeApi < stable.minBridgeApi) {
      errors.push(`New APK bridgeApi (${main.bridgeApi}) is below stable minBridgeApi (${stable.minBridgeApi})`);
    }
    if (stable.brainApi < main.minBrainApi) {
      errors.push(`Stable brainApi (${stable.brainApi}) is below new APK minBrainApi (${main.minBrainApi})`);
    }
  }

  return errors;
}

function parseArgs(argv) {
  let stableRef = 'origin/stable';
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--stable-ref') {
      const next = argv[i + 1];
      if (!next || next.startsWith('--')) {
        throw new Error('Missing value for --stable-ref');
      }
      stableRef = next;
      i++;
    } else if (arg.startsWith('--stable-ref=')) {
      stableRef = arg.slice('--stable-ref='.length);
      if (!stableRef) throw new Error('Missing value for --stable-ref');
    } else if (arg === '-h' || arg === '--help') {
      console.log('Usage: node scripts/check-compat.mjs [--stable-ref origin/stable]');
      process.exit(0);
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return { stableRef };
}

function loadStableCompat(repoRoot, stableRef) {
  try {
    execFileSync('git', ['-C', repoRoot, 'rev-parse', '-q', '--verify', `${stableRef}^{commit}`], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    });
  } catch {
    console.log(`[check-compat] Notice: ref '${stableRef}' not found; skipping stable cross-check.`);
    return null;
  }

  try {
    const raw = execFileSync('git', ['-C', repoRoot, 'show', `${stableRef}:compat.json`], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    return parseCompat(raw);
  } catch (err) {
    const stderr = String(err?.stderr || err?.message || '');
    if (/exists on disk, but not in|does not exist in|invalid object name|path .* not in/i.test(stderr)) {
      return { ...ZERO_COMPAT };
    }
    throw err;
  }
}

function runCli(argv = process.argv.slice(2)) {
  const { stableRef } = parseArgs(argv);
  const main = parseCompat(fs.readFileSync(path.join(DEFAULT_REPO_ROOT, 'compat.json'), 'utf8'));
  const kotlin = readKotlinCompat(fs.readFileSync(path.join(DEFAULT_REPO_ROOT, KOTLIN_COMPAT_REL), 'utf8'));
  const stable = loadStableCompat(DEFAULT_REPO_ROOT, stableRef);
  const errors = checkRelease({ main, kotlin, stable });
  if (errors.length > 0) {
    for (const msg of errors) {
      console.error(`[check-compat] ERROR: ${msg}`);
    }
    process.exit(1);
  }
  console.log(`[check-compat] OK (brainApi=${main.brainApi}, minBrainApi=${main.minBrainApi}, bridgeApi=${main.bridgeApi}, minBridgeApi=${main.minBridgeApi})`);
}

const isEntry = (() => {
  if (!process.argv[1]) return false;
  const selfPath = fileURLToPath(import.meta.url);
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(selfPath);
  } catch {
    return path.resolve(process.argv[1]) === selfPath;
  }
})();

if (isEntry) {
  try {
    runCli();
  } catch (err) {
    console.error(`[check-compat] ERROR: ${err?.message || err}`);
    process.exit(1);
  }
}
