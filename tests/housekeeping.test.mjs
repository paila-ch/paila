import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  runHousekeeping,
  runAndroidHousekeeping,
  rotateLogsDir,
  capJsonlFile,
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
    touchWithAge(path.join(geminiDir, 'brain', 'old-session'), 40 * DAY, now);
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

    const capped = fs.readFileSync(memFile, 'utf8').trim().split('\n');
    assert.ok(capped.length > 0);
    assert.doesNotThrow(() => JSON.parse(capped[0]));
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
    const debFile = path.join(aptDir, 'nodejs_22.deb');
    const aptLock = path.join(aptDir, 'lock');
    fs.writeFileSync(debFile, Buffer.alloc(128 * 1024, 9));
    fs.writeFileSync(aptLock, '');
    fs.writeFileSync(path.join(npmDir, 'blob.bin'), Buffer.alloc(1024, 7));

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
    assert.equal(fs.existsSync(debFile), true);
    assert.equal(gitCalls.length, 0);

    // Low free disk (< 2048 MB) -> Tier 3 runs + emits warning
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
    assert.equal(fs.existsSync(debFile), false);
    assert.equal(fs.existsSync(aptLock), true);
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

  // Tier 2 only: cleans scratch + heals com.termux, skips uninstalled adbtunnel, does NOT trim caches
  const t2 = await runAndroidHousekeeping({
    adbBinPath: '/fake/adb',
    adbConnected: true,
    execFn,
    runTier2: true,
    runTier3: false,
  });
  assert.equal(t2.ran, true);
  assert.equal(t2.scratchCleaned, 2);
  assert.deepEqual(t2.dozeHealed, ['com.termux']);
  assert.equal(t2.cacheTrimmed, false);
  assert.ok(calls.some((c) => c[4] === 'dumpsys deviceidle whitelist +com.termux'));
  assert.equal(calls.some((c) => c[4] === 'dumpsys deviceidle whitelist +ch.heuscher.adbtunnel'), false);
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
});

