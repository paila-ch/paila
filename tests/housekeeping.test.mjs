import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import {
  runHousekeeping,
  runAndroidHousekeeping,
  capJsonlFile,
  isFactLine,
  APT_ARCHIVE_MAX_AGE_MS,
  KEEP_LOG_BYTES,
  TIER2_INTERVAL_MS,
  TIER3_COOLDOWN_MS,
} from '../brain/src/housekeeping.mjs';
import { PailaDevOpsService } from '../brain/src/devops-service.mjs';

function touchWithAge(filePath, ageMs, now) {
  const mtime = new Date(now - ageMs);
  fs.utimesSync(filePath, mtime, mtime);
}

test('Tier 1 rotates all *.log files in logs/ (including tolino-tunnel.log) and prunes stale state *.tmp.*', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-t1-'));
  const stateDir = path.join(root, 'state');
  const logsDir = path.join(root, 'logs');
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);
  fs.mkdirSync(stateDir, { recursive: true });
  fs.mkdirSync(logsDir, { recursive: true });

  try {
    const brainLog = path.join(logsDir, 'brain.log');
    const tunnelLog = path.join(logsDir, 'tolino-tunnel.log');
    const noteFile = path.join(logsDir, 'notes.txt');
    fs.writeFileSync(brainLog, Buffer.alloc(2 * 1024 * 1024, 65));
    fs.writeFileSync(tunnelLog, Buffer.alloc(3 * 1024 * 1024, 66));
    fs.writeFileSync(noteFile, Buffer.alloc(2 * 1024 * 1024, 67));

    const staleTmp = path.join(stateDir, 'orders.json.tmp.1234.old');
    const freshTmp = path.join(stateDir, 'orders.json.tmp.5678.new');
    fs.writeFileSync(staleTmp, 'stale');
    fs.writeFileSync(freshTmp, 'fresh');
    touchWithAge(staleTmp, 2 * 60 * 60 * 1000, now);
    touchWithAge(freshTmp, 5 * 60 * 1000, now);

    const res = await runHousekeeping({
      pailaHome: root,
      stateDir,
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });

    assert.equal(fs.statSync(brainLog).size, KEEP_LOG_BYTES);
    assert.equal(fs.statSync(tunnelLog).size, KEEP_LOG_BYTES);
    assert.equal(fs.statSync(noteFile).size, 2 * 1024 * 1024);
    assert.equal(fs.existsSync(staleTmp), false);
    assert.equal(fs.existsSync(freshTmp), true);
    assert.equal(res.tier2Ran, true);
    assert.equal(res.tier3Ran, false);
    assert.equal(res.warnings.length, 0);
    assert.ok(res.byCategory.logs >= 3 * 1024 * 1024);
    assert.equal(res.byCategory.stateTmp, 5);

    // Calling again 30m later runs Tier 1 only (Tier 2 respects 24h cadence)
    const res2 = await runHousekeeping({
      pailaHome: root,
      stateDir,
      nowFn: () => now + 30 * 60 * 1000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    assert.equal(res2.tier2Ran, false);
    assert.equal(res2.tier3Ran, false);

    // Calling again after 24h runs Tier 2 again
    const res3 = await runHousekeeping({
      pailaHome: root,
      stateDir,
      nowFn: () => now + TIER2_INTERVAL_MS + 1000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    assert.equal(res3.tier2Ran, true);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Tier 2 prunes tmpDir, old papers, allowlisted gemini-cli logs/sessions, and caps memory.jsonl safely', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-t2-'));
  const stateDir = path.join(root, 'state');
  const papersDir = path.join(stateDir, 'papers');
  const tmpDir = path.join(root, 'tmp');
  const geminiDir = path.join(root, 'gemini-cli');
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);
  const DAY = 24 * 60 * 60 * 1000;

  fs.mkdirSync(papersDir, { recursive: true });
  fs.mkdirSync(tmpDir, { recursive: true });
  fs.mkdirSync(path.join(geminiDir, 'log'), { recursive: true });
  fs.mkdirSync(path.join(geminiDir, 'crashes'), { recursive: true });
  fs.mkdirSync(path.join(geminiDir, 'brain', 'old-session'), { recursive: true });
  fs.mkdirSync(path.join(geminiDir, 'brain', 'new-session'), { recursive: true });
  fs.mkdirSync(path.join(geminiDir, 'conversations'), { recursive: true });

  try {
    // tmpDir: old file deleted, old .pid protected, fresh file kept
    const oldTmp = path.join(tmpDir, 'scratch.bin');
    const oldPid = path.join(tmpDir, 'daemon.pid');
    const freshTmp = path.join(tmpDir, 'recent.bin');
    fs.writeFileSync(oldTmp, Buffer.alloc(1024, 1));
    fs.writeFileSync(oldPid, '12345');
    fs.writeFileSync(freshTmp, Buffer.alloc(1024, 2));
    touchWithAge(oldTmp, 3 * DAY, now);
    touchWithAge(oldPid, 3 * DAY, now);
    touchWithAge(freshTmp, 2 * 60 * 60 * 1000, now);

    // papers: old paper deleted, recent kept
    const oldPaper = path.join(papersDir, '2026-12-01.json');
    const newPaper = path.join(papersDir, '2026-12-28.json');
    fs.writeFileSync(oldPaper, '{"old":true}');
    fs.writeFileSync(newPaper, '{"new":true}');
    touchWithAge(oldPaper, 20 * DAY, now);
    touchWithAge(newPaper, 1 * DAY, now);

    // gemini-cli: active cli.log symlink target & auth token must never be removed
    const oauthFile = path.join(geminiDir, 'antigravity-oauth-token');
    fs.writeFileSync(oauthFile, 'secret-token');
    touchWithAge(oauthFile, 90 * DAY, now);

    const activeLog = path.join(geminiDir, 'log', 'cli-active.log');
    const oldLog = path.join(geminiDir, 'log', 'cli-old.log');
    fs.writeFileSync(activeLog, 'active');
    fs.writeFileSync(oldLog, 'old-log-data');
    touchWithAge(activeLog, 20 * DAY, now);
    touchWithAge(oldLog, 20 * DAY, now);
    fs.symlinkSync('log/cli-active.log', path.join(geminiDir, 'cli.log'));

    fs.writeFileSync(path.join(geminiDir, 'brain', 'old-session', 'transcript.jsonl'), 'old-session-data');
    touchWithAge(path.join(geminiDir, 'brain', 'old-session', 'transcript.jsonl'), 40 * DAY, now);
    touchWithAge(path.join(geminiDir, 'brain', 'old-session'), 40 * DAY, now);

    // Old directory mtime but recently appended nested transcript -> still active, must be kept
    const activeSession = path.join(geminiDir, 'brain', 'active-session');
    const activeLogs = path.join(activeSession, 'logs');
    fs.mkdirSync(activeLogs, { recursive: true });
    fs.writeFileSync(path.join(activeLogs, 'transcript.jsonl'), 'active-session-data');
    touchWithAge(path.join(activeLogs, 'transcript.jsonl'), 1 * DAY, now);
    touchWithAge(activeLogs, 40 * DAY, now);
    touchWithAge(activeSession, 40 * DAY, now);

    // tmpDir directories: stale one removed, ones with fresh or protected content kept
    const tmpDirCase = (name, file, fileAge) => {
      const dir = path.join(tmpDir, name);
      fs.mkdirSync(dir);
      fs.writeFileSync(path.join(dir, file), 'x');
      touchWithAge(path.join(dir, file), fileAge, now);
      touchWithAge(dir, 5 * DAY, now);
      return dir;
    };
    const staleDir = tmpDirCase('stale-dir', 'a.bin', 5 * DAY);
    const busyDir = tmpDirCase('busy-dir', 'a.bin', 60 * 60 * 1000);
    const pidDir = tmpDirCase('pid-dir', 'svc.pid', 5 * DAY);
    fs.writeFileSync(path.join(geminiDir, 'brain', 'new-session', 'transcript.jsonl'), 'new-session-data');
    touchWithAge(path.join(geminiDir, 'brain', 'new-session'), 2 * DAY, now);

    // memory.jsonl cap preserves valid JSONL lines
    const memFile = path.join(stateDir, 'memory.jsonl');
    const line = JSON.stringify({ ts: now, msg: 'x'.repeat(200) }) + '\n';
    const linesCount = Math.ceil((6 * 1024 * 1024) / line.length);
    fs.writeFileSync(memFile, line.repeat(linesCount));

    const res = await runHousekeeping({
      pailaHome: root,
      stateDir,
      tmpDir,
      geminiCliDir: geminiDir,
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });

    assert.equal(res.tier2Ran, true);
    assert.equal(fs.existsSync(oldTmp), false);
    assert.equal(fs.existsSync(oldPid), true);
    assert.equal(fs.existsSync(freshTmp), true);
    assert.equal(fs.existsSync(oldPaper), false);
    assert.equal(fs.existsSync(newPaper), true);
    assert.equal(fs.existsSync(oauthFile), true);
    assert.equal(fs.existsSync(activeLog), true);
    assert.equal(fs.existsSync(oldLog), false);
    assert.equal(fs.existsSync(path.join(geminiDir, 'brain', 'old-session')), false);
    assert.equal(fs.existsSync(path.join(geminiDir, 'brain', 'new-session')), true);
    assert.equal(fs.existsSync(activeSession), true);
    assert.equal(fs.existsSync(staleDir), false);
    assert.equal(fs.existsSync(busyDir), true);
    assert.equal(fs.existsSync(pidDir), true);

    const rawCapped = fs.readFileSync(memFile, 'utf8');
    assert.ok(rawCapped.endsWith('\n'));
    const capped = rawCapped.trim().split('\n');
    assert.ok(capped.length > 0);
    for (const entryLine of capped) {
      assert.doesNotThrow(() => JSON.parse(entryLine));
    }
    assert.ok(fs.statSync(memFile).size <= 2.5 * 1024 * 1024);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Tier 3 is gated behind low free disk (< 2 GB), cleans APT .deb + npm cache + runs git gc, and obeys cooldown', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-t3-'));
  const stateDir = path.join(root, 'state');
  const aptDir = path.join(root, 'apt-archives');
  const npmDir = path.join(root, 'npm-cacache');
  const fakeRepo = path.join(root, 'repo');
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);

  fs.mkdirSync(stateDir, { recursive: true });
  fs.mkdirSync(aptDir, { recursive: true });
  fs.mkdirSync(npmDir, { recursive: true });
  fs.mkdirSync(path.join(fakeRepo, '.git'), { recursive: true });

  try {
    const DAY = 24 * 60 * 60 * 1000;
    const oldDebFile = path.join(aptDir, 'nodejs_20.deb');
    const freshDebFile = path.join(aptDir, 'nodejs_22.deb');
    const aptLock = path.join(aptDir, 'lock');
    const npmBlob = path.join(npmDir, 'blob.bin');
    fs.writeFileSync(oldDebFile, Buffer.alloc(128 * 1024, 9));
    fs.writeFileSync(freshDebFile, Buffer.alloc(128 * 1024, 8));
    touchWithAge(oldDebFile, APT_ARCHIVE_MAX_AGE_MS + DAY, now);
    touchWithAge(freshDebFile, 2 * 60 * 60 * 1000, now);
    fs.writeFileSync(aptLock, '');
    fs.writeFileSync(npmBlob, Buffer.alloc(1024, 7));

    const gitCalls = [];
    const execFn = async (cmd, args) => {
      gitCalls.push([cmd, ...args]);
      return { stdout: '', stderr: '' };
    };

    // High free disk -> Tier 3 does NOT run
    const healthy = await runHousekeeping({
      pailaHome: root,
      stateDir,
      repoRoot: fakeRepo,
      aptArchivesDir: aptDir,
      npmCacheDir: npmDir,
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 15000, usedPct: 38 }),
      execFn,
    });
    assert.equal(healthy.tier3Ran, false);
    assert.equal(fs.existsSync(oldDebFile), true);
    assert.equal(fs.existsSync(freshDebFile), true);
    assert.equal(gitCalls.length, 0);

    // Low free disk (< 2048 MB) -> Tier 3 runs + emits warning; removes expired .deb, preserves recent .deb & lock & small npm cache
    const low = await runHousekeeping({
      pailaHome: root,
      stateDir,
      repoRoot: fakeRepo,
      aptArchivesDir: aptDir,
      npmCacheDir: npmDir,
      nowFn: () => now + 60_000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 1200, usedPct: 95 }),
      execFn,
    });
    assert.equal(low.tier3Ran, true);
    assert.equal(fs.existsSync(oldDebFile), false);
    assert.equal(fs.existsSync(freshDebFile), true);
    assert.equal(fs.existsSync(aptLock), true);
    assert.equal(fs.existsSync(npmBlob), true);
    assert.equal(gitCalls.length, 1);
    assert.deepEqual(gitCalls[0], ['git', '-C', fakeRepo, 'gc', '--auto']);
    assert.ok(low.warnings.some((w) => w.includes('Low disk space (1200 MB free')));

    // Still low disk 1h later -> Tier 3 skipped due to 6h cooldown
    const cooldown = await runHousekeeping({
      pailaHome: root,
      stateDir,
      repoRoot: fakeRepo,
      aptArchivesDir: aptDir,
      npmCacheDir: npmDir,
      nowFn: () => now + 60 * 60 * 1000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 1200, usedPct: 95 }),
      execFn,
    });
    assert.equal(cooldown.tier3Ran, false);

    // After cooldown expires -> Tier 3 runs again
    const afterCooldown = await runHousekeeping({
      pailaHome: root,
      stateDir,
      repoRoot: fakeRepo,
      aptArchivesDir: aptDir,
      npmCacheDir: npmDir,
      nowFn: () => now + 60_000 + TIER3_COOLDOWN_MS + 1000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 1200, usedPct: 95 }),
      execFn,
    });
    assert.equal(afterCooldown.tier3Ran, true);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('PailaDevOpsService integrates housekeeping report and rotates tolino-tunnel.log', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-hk-'));
  const stateDir = path.join(root, 'state');
  const logsDir = path.join(root, 'logs');
  fs.mkdirSync(stateDir, { recursive: true });
  fs.mkdirSync(logsDir, { recursive: true });

  const tunnelLog = path.join(logsDir, 'tolino-tunnel.log');
  fs.writeFileSync(tunnelLog, Buffer.alloc(2 * 1024 * 1024, 88));

  try {
    const devops = new PailaDevOpsService({
      stateDir,
      pailaHome: root,
      mcpConfigPath: path.join(root, 'mcp_config.json'),
      housekeepingConfig: {
        diskUsageFn: () => ({ totalMb: 24000, freeMb: 21000, usedPct: 14 }),
      },
    });
    const report = await devops.runCheck({ applyUpdates: false, pruneArtifacts: true });
    assert.equal(fs.statSync(tunnelLog).size, KEEP_LOG_BYTES);
    assert.ok(report.housekeeping);
    assert.equal(report.housekeeping.disk.freeMb, 21000);
    assert.ok(report.housekeeping.byCategory.logs > 1024 * 1024);
    assert.equal(report.bytesFreed, report.housekeeping.bytesFreed);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('Android housekeeping cleans allowlisted scratch files, self-heals Doze whitelist, and runs pm trim-caches only on Tier 3', async () => {
  const calls = [];
  const execFn = async (cmd, args) => {
    calls.push([cmd, ...args]);
    const shellCmd = args[3] || '';
    if (shellCmd.includes('CLEANED=')) {
      return { stdout: 'CLEANED=2\n', stderr: '' };
    }
    if (shellCmd === 'dumpsys deviceidle whitelist') {
      // com.termux is missing from whitelist; ch.heuscher.adbtunnel is not installed
      return { stdout: 'user,io.paila.bridge,10142\nuser,com.termux.boot,10143\n', stderr: '' };
    }
    if (shellCmd === 'pm list packages') {
      return { stdout: 'package:io.paila.bridge\npackage:com.termux\npackage:com.termux.boot\n', stderr: '' };
    }
    return { stdout: '', stderr: '' };
  };

  // Tier 2 only: cleans scratch + heals com.termux, skips uninstalled adbtunnel & invalid pkg name, does NOT trim caches
  const t2 = await runAndroidHousekeeping({
    adbBinPath: '/fake/adb',
    adbConnected: true,
    execFn,
    runTier2: true,
    runTier3: false,
    corePackages: ['io.paila.bridge', 'com.termux', 'ch.heuscher.adbtunnel', 'bad;id'],
  });
  assert.equal(t2.ran, true);
  assert.equal(t2.scratchCleaned, 2);
  assert.deepEqual(t2.dozeHealed, ['com.termux']);
  assert.equal(t2.cacheTrimmed, false);
  assert.ok(calls.some((c) => c[4] === 'dumpsys deviceidle whitelist +com.termux'));
  assert.equal(calls.some((c) => c[4] === 'dumpsys deviceidle whitelist +ch.heuscher.adbtunnel'), false);
  assert.equal(calls.some((c) => String(c[4]).includes('bad;id')), false);
  assert.equal(calls.some((c) => c[4] === 'pm trim-caches 4G'), false);

  // Tier 3 low-disk: runs pm trim-caches 4G
  const t3 = await runAndroidHousekeeping({
    adbBinPath: '/fake/adb',
    adbConnected: true,
    execFn,
    runTier2: false,
    runTier3: true,
  });
  assert.equal(t3.ran, true);
  assert.equal(t3.cacheTrimmed, true);
  assert.ok(calls.some((c) => c[4] === 'pm trim-caches 4G'));

  // Disconnected ADB: clean no-op
  const off = await runAndroidHousekeeping({
    adbBinPath: '/fake/adb',
    adbConnected: false,
    execFn,
    runTier2: true,
    runTier3: true,
  });
  assert.equal(off.ran, false);

  // Disabled ADB: clean no-op and zero execFn calls
  const callsBeforeDisabled = calls.length;
  const disabled = await runAndroidHousekeeping({
    adbBinPath: '/fake/adb',
    adbEnabled: false,
    adbConnected: true,
    execFn,
    runTier2: true,
    runTier3: true,
  });
  assert.equal(disabled.ran, false);
  assert.equal(disabled.status, 'disabled');
  assert.equal(calls.length, callsBeforeDisabled);

  // ADB child process receives clean env without PAILA_* secrets
  let seenAdbEnv = null;
  const prevSecret = process.env.PAILA_BRIDGE_TOKEN;
  process.env.PAILA_BRIDGE_TOKEN = 'secret-must-not-reach-adb';
  try {
    await runAndroidHousekeeping({
      adbBinPath: '/fake/adb',
      adbEnabled: true,
      adbConnected: true,
      execFn: async (_cmd, _args, opts) => {
        seenAdbEnv = opts?.env;
        return { stdout: '' };
      },
      runTier2: false,
      runTier3: true,
    });
    assert.equal(seenAdbEnv.PAILA_BRIDGE_TOKEN, undefined);
  } finally {
    if (prevSecret === undefined) delete process.env.PAILA_BRIDGE_TOKEN;
    else process.env.PAILA_BRIDGE_TOKEN = prevSecret;
  }
});

test('Android scratch cleanup only removes allowlisted names, including names with spaces', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-scratch-'));
  const scratch = path.join(root, 'scratch');
  const sdcard = path.join(root, 'sdcard');
  const DAY = 24 * 60 * 60 * 1000;
  fs.mkdirSync(scratch);
  fs.mkdirSync(sdcard);
  try {
    const add = (dir, name, ageDays) => {
      fs.writeFileSync(path.join(dir, name), 'x');
      touchWithAge(path.join(dir, name), ageDays * DAY, Date.now());
    };
    add(scratch, 'foo bar.apk', 20);
    add(scratch, 'foo', 20);
    add(scratch, 'fresh.apk', 3);
    add(scratch, 'shot.png', 5);
    add(scratch, 'server.jar', 20);
    add(sdcard, 'ui.xml', 5);
    add(sdcard, 'keep.xml', 5);

    // Run the real shell command against sandboxed directories
    const execFn = async (_cmd, args) => {
      if (!args[3].includes('CLEANED=')) return { stdout: '' };
      const cmd = args[3].replaceAll('/data/local/tmp', scratch).replaceAll('/sdcard', sdcard);
      return { stdout: execFileSync('sh', ['-c', cmd], { encoding: 'utf8' }) };
    };
    const res = await runAndroidHousekeeping({ adbConnected: true, execFn, runTier2: true });
    assert.equal(res.scratchCleaned, 3);
    assert.deepEqual(fs.readdirSync(scratch).sort(), ['foo', 'fresh.apk', 'server.jar']);
    assert.deepEqual(fs.readdirSync(sdcard), ['keep.xml']);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('default paths: ~/.gemini is pruned for ~/.paila only, not for other homes under $HOME', async () => {
  const homeDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-home-'));
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);
  const logDir = path.join(homeDir, '.gemini', 'antigravity-cli', 'log');
  const oldLog = path.join(logDir, 'cli-old.log');
  fs.mkdirSync(logDir, { recursive: true });
  fs.writeFileSync(oldLog, 'old');
  touchWithAge(oldLog, 20 * 24 * 60 * 60 * 1000, now);
  try {
    const run = (name) => runHousekeeping({
      pailaHome: path.join(homeDir, name),
      homeDir,
      tmpDir: '',
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    await run('tmp-test-instance');
    assert.equal(fs.existsSync(oldLog), true);
    await run('.paila');
    assert.equal(fs.existsSync(oldLog), false);
  } finally {
    fs.rmSync(homeDir, { recursive: true, force: true });
  }
});

test('capJsonlFile handles oversized/no-newline/trailing-partial records, locks, and concurrent appends', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-jsonl-'));
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);

  try {
    // 1. Trailing incomplete record is discarded; every retained line is valid JSONL
    const partialFile = path.join(root, 'partial.jsonl');
    const validLine = JSON.stringify({ n: 1, pad: 'a'.repeat(80) }) + '\n';
    fs.writeFileSync(partialFile, validLine.repeat(30) + '{"partial":true');
    const freedPartial = capJsonlFile(partialFile, { maxBytes: 1000, keepBytes: 600, now });
    assert.ok(freedPartial > 0);
    const partialContent = fs.readFileSync(partialFile, 'utf8');
    assert.ok(partialContent.endsWith('\n'));
    assert.equal(partialContent.includes('partial'), false);
    for (const ln of partialContent.trim().split('\n')) {
      assert.doesNotThrow(() => JSON.parse(ln));
    }

    // 2. Single oversized record with no newline -> left untouched (no corruption)
    const noNlFile = path.join(root, 'no-nl.jsonl');
    const noNlData = JSON.stringify({ blob: 'x'.repeat(2000) });
    fs.writeFileSync(noNlFile, noNlData);
    assert.equal(capJsonlFile(noNlFile, { maxBytes: 500, keepBytes: 400, now }), 0);
    assert.equal(fs.readFileSync(noNlFile, 'utf8'), noNlData);

    // 3. Single oversized record whose only newline is the final byte -> left untouched
    const oneNlFile = path.join(root, 'one-nl.jsonl');
    const oneNlData = JSON.stringify({ blob: 'y'.repeat(2000) }) + '\n';
    fs.writeFileSync(oneNlFile, oneNlData);
    assert.equal(capJsonlFile(oneNlFile, { maxBytes: 500, keepBytes: 400, now }), 0);
    assert.equal(fs.readFileSync(oneNlFile, 'utf8'), oneNlData);

    // 4. Active lockfile prevents capping; stale lockfile is reclaimed and cleaned up
    const lockedFile = path.join(root, 'locked.jsonl');
    const lockPath = `${lockedFile}.lock`;
    fs.writeFileSync(lockedFile, validLine.repeat(30));
    fs.writeFileSync(lockPath, '99999\n');
    touchWithAge(lockPath, 1000, now);
    assert.equal(capJsonlFile(lockedFile, { maxBytes: 1000, keepBytes: 600, now }), 0);
    assert.equal(fs.existsSync(lockPath), true);

    touchWithAge(lockPath, 60_000, now);
    assert.ok(capJsonlFile(lockedFile, { maxBytes: 1000, keepBytes: 600, now }) > 0);
    assert.equal(fs.existsSync(lockPath), false);

    // 5. Concurrent append between read and rename triggers retry and preserves appended line
    const raceFile = path.join(root, 'race.jsonl');
    fs.writeFileSync(raceFile, validLine.repeat(30));
    const appendedLine = JSON.stringify({ concurrent: 'kept-safe' }) + '\n';
    const origWriteFileSync = fs.writeFileSync;
    let injected = false;
    fs.writeFileSync = (target, data, opts) => {
      const ret = origWriteFileSync(target, data, opts);
      if (!injected && typeof target === 'string' && target.startsWith(`${raceFile}.tmp.`)) {
        injected = true;
        fs.appendFileSync(raceFile, appendedLine);
      }
      return ret;
    };
    try {
      const freedRace = capJsonlFile(raceFile, { maxBytes: 1000, keepBytes: 600, now });
      assert.ok(freedRace > 0);
    } finally {
      fs.writeFileSync = origWriteFileSync;
    }
    assert.equal(injected, true);
    const raceContent = fs.readFileSync(raceFile, 'utf8');
    assert.ok(raceContent.includes('"concurrent":"kept-safe"'));
    for (const ln of raceContent.trim().split('\n')) {
      assert.doesNotThrow(() => JSON.parse(ln));
    }
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('runHousekeeping persists state when stateDir is missing and warns when stateDir is unwritable', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-state-'));
  const missingStateDir = path.join(root, 'nested', 'state');
  const blockedStateDir = path.join(root, 'blocked-state');
  const now = Date.UTC(2026, 11, 29, 6, 0, 0);

  try {
    // Missing stateDir is created and housekeeping-state.json persisted
    const first = await runHousekeeping({
      pailaHome: root,
      stateDir: missingStateDir,
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    assert.equal(first.tier2Ran, true);
    assert.equal(fs.existsSync(path.join(missingStateDir, 'housekeeping-state.json')), true);

    const second = await runHousekeeping({
      pailaHome: root,
      stateDir: missingStateDir,
      nowFn: () => now + 30 * 60 * 1000,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    assert.equal(second.tier2Ran, false);

    // Blocked stateDir (regular file) cannot persist state -> emits warning without throwing
    fs.writeFileSync(blockedStateDir, 'not-a-directory');
    const unwritable = await runHousekeeping({
      pailaHome: root,
      stateDir: blockedStateDir,
      nowFn: () => now,
      diskUsageFn: () => ({ totalMb: 24000, freeMb: 20000, usedPct: 17 }),
    });
    assert.equal(unwritable.tier2Ran, true);
    assert.ok(unwritable.warnings.some((w) => w.includes('Failed to persist housekeeping state')));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('PailaDevOpsService housekeepingConfig cannot override pruneArtifacts or stateDir', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-hk-cfg-'));
  const stateDir = path.join(root, 'state');
  const otherStateDir = path.join(root, 'other-state');
  const logsDir = path.join(root, 'logs');
  fs.mkdirSync(stateDir, { recursive: true });
  fs.mkdirSync(otherStateDir, { recursive: true });
  fs.mkdirSync(logsDir, { recursive: true });

  const bigLog = path.join(logsDir, 'brain.log');
  fs.writeFileSync(bigLog, Buffer.alloc(2 * 1024 * 1024, 65));

  try {
    const devops = new PailaDevOpsService({
      stateDir,
      pailaHome: root,
      mcpConfigPath: path.join(root, 'mcp_config.json'),
      housekeepingConfig: {
        prune: true,
        stateDir: otherStateDir,
        diskUsageFn: () => ({ totalMb: 24000, freeMb: 21000, usedPct: 14 }),
      },
    });
    const skipped = await devops.runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(skipped.bytesFreed, 0);
    assert.equal(fs.statSync(bigLog).size, 2 * 1024 * 1024);
    assert.equal(fs.existsSync(path.join(otherStateDir, 'housekeeping-state.json')), false);

    const ran = await devops.runCheck({ applyUpdates: false, pruneArtifacts: true });
    assert.equal(fs.statSync(bigLog).size, KEEP_LOG_BYTES);
    assert.ok(ran.bytesFreed > 1024 * 1024);
    assert.equal(fs.existsSync(path.join(stateDir, 'housekeeping-state.json')), true);
    assert.equal(fs.existsSync(path.join(otherStateDir, 'housekeeping-state.json')), false);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('capJsonlFile with isFactLine preserves oldest facts over 5 MB including one straddling the cut boundary', async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-hk-facts-'));
  const memFile = path.join(root, 'memory.jsonl');
  try {
    const oldestFact = JSON.stringify({ id: 'mem_oldest000001', kind: 'fact', text: 'Oldest durable fact' }) + '\n';
    const noteLine = JSON.stringify({ id: 'mem_note00000001', kind: 'note', text: 'n'.repeat(180) }) + '\n';
    const cutFact = JSON.stringify({ id: 'mem_cut000000002', kind: 'fact', text: 'Fact right on the cut boundary ' + 'x'.repeat(80) }) + '\n';

    const targetSize = 5 * 1024 * 1024 + 512 * 1024;
    const keepBytes = 2.5 * 1024 * 1024;
    const preBoundaryCount = Math.floor((targetSize - keepBytes - oldestFact.length - Math.floor(cutFact.length / 2)) / noteLine.length);
    const prefix = oldestFact + noteLine.repeat(preBoundaryCount) + cutFact;
    const remainingBytes = targetSize - Buffer.byteLength(prefix, 'utf8');
    const suffixCount = Math.ceil(remainingBytes / noteLine.length);
    fs.writeFileSync(memFile, prefix + noteLine.repeat(suffixCount));

    assert.ok(fs.statSync(memFile).size > 5 * 1024 * 1024);
    const freed = capJsonlFile(memFile, { keepLine: isFactLine });
    assert.ok(freed > 0);

    const lines = fs.readFileSync(memFile, 'utf8').trim().split('\n');
    const parsed = lines.map((l) => JSON.parse(l));
    assert.equal(parsed[0].id, 'mem_oldest000001');
    assert.equal(parsed[1].id, 'mem_cut000000002');
    assert.equal(isFactLine('{bad json'), false);
    assert.equal(isFactLine(noteLine), false);
    assert.equal(isFactLine(oldestFact), true);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

