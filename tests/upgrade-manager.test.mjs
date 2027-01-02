import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync, execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { PailaUpgradeManager, parseUpgradeVerdict } from '../brain/src/upgrade-manager.mjs';

const execFileAsync = promisify(execFile);

function git(cwd, args) {
  return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function setupGitFixture(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-upgrade-test-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const originDir = path.join(root, 'origin.git');
  const devDir = path.join(root, 'dev');
  const liveDir = path.join(root, 'live');
  const pailaHome = path.join(root, 'paila-home');
  const stateDir = path.join(pailaHome, 'state');
  fs.mkdirSync(stateDir, { recursive: true });

  execFileSync('git', ['init', '--bare', '-b', 'main', originDir], { stdio: 'ignore' });
  execFileSync('git', ['clone', originDir, devDir], { stdio: 'ignore' });
  git(devDir, ['config', 'user.email', 'test@paila.ch']);
  git(devDir, ['config', 'user.name', 'PAILA Test']);

  fs.mkdirSync(path.join(devDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(path.join(devDir, 'tests'), { recursive: true });
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 1;\n');
  fs.writeFileSync(
    path.join(devDir, 'tests', 'sample.test.mjs'),
    `import test from 'node:test';\nimport assert from 'node:assert/strict';\ntest('passes', () => { assert.equal(1 + 1, 2); });\n`
  );
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'chore: initial v1']);
  git(devDir, ['push', '-u', 'origin', 'main']);

  execFileSync('git', ['clone', originDir, liveDir], { stdio: 'ignore' });
  git(liveDir, ['config', 'user.email', 'test@paila.ch']);
  git(liveDir, ['config', 'user.name', 'PAILA Test']);

  return { root, originDir, devDir, liveDir, pailaHome, stateDir };
}

function makeFakeTelegram() {
  const sent = [];
  return {
    sent,
    getStatus: () => ({ configured: true, paired: true, ownerChatId: '999999' }),
    sendMessage: async (chatId, text) => {
      sent.push({ chatId, text });
      return { ok: true };
    },
  };
}

test('parseUpgradeVerdict parses fenced JSON, handles prose braces, and falls back safely to defer', () => {
  const parsed = parseUpgradeVerdict('```json\n{"decision":"install","risk":"low","reason":"Safe bugfix","summary":"Fixed typo"}\n```');
  assert.equal(parsed.decision, 'install');
  assert.equal(parsed.risk, 'low');
  assert.equal(parsed.reason, 'Safe bugfix');

  const proseBraces = parseUpgradeVerdict(
    'Reviewed {battery: 90%} and ```txt\nnot json\n``` verdict:\n{"decision":"reject","risk":"high","reason":"Broken auth","summary":"Auth regression"}'
  );
  assert.equal(proseBraces.decision, 'reject');
  assert.equal(proseBraces.risk, 'high');
  assert.equal(proseBraces.reason, 'Broken auth');

  const missingDecision = parseUpgradeVerdict('{"ok": true}');
  assert.equal(missingDecision.decision, 'defer');
  assert.equal(missingDecision.risk, 'unknown');

  const conflicting = parseUpgradeVerdict(
    'Example: {"decision":"install","risk":"low"} but actually {"decision":"reject","risk":"high","reason":"Broken"}'
  );
  assert.equal(conflicting.decision, 'defer');
  assert.match(conflicting.reason, /Conflicting/);

  const invalid = parseUpgradeVerdict('I think maybe install it?');
  assert.equal(invalid.decision, 'defer');
  assert.equal(invalid.risk, 'unknown');
});

test('PailaUpgradeManager stages in shadow worktree, runs tests, lets agy approve, applies, and notifies boss', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const initialSha = git(liveDir, ['rev-parse', '--short', 'HEAD']);

  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 2;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: bump to v2']);
  git(devDir, ['push', 'origin', 'main']);
  const nextSha = git(devDir, ['rev-parse', '--short', 'HEAD']);

  fs.mkdirSync(stateDir, { recursive: true });
  fs.writeFileSync(path.join(stateDir, 'upgrade-state.json'), JSON.stringify({ verifiedCommit: initialSha }));

  const tg = makeFakeTelegram();
  let seenPrompt = '';
  const agyRunner = {
    runPrompt: async (prompt) => {
      seenPrompt = prompt;
      return {
        ok: true,
        text: JSON.stringify({
          decision: 'install',
          security: 'ok',
          risk: 'low',
          reason: 'Clean version bump, all tests passed, battery healthy.',
          summary: 'Bumped brain VERSION from 1 to 2.',
        }),
      };
    },
  };

  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'main',
    agyRunner,
    telegramChannel: tg,
  });

  const res = await mgr.checkAndUpgrade({
    applyUpdates: true,
    deviceContext: { batteryPct: 82, charging: true, freeMemMb: 1200, recentTimeoutCount: 0 },
  });

  assert.equal(res.updated, true);
  assert.equal(res.decision, 'install');
  assert.equal(res.risk, 'low');
  assert.equal(res.stagingTestsPassed, true);
  assert.equal(res.previousCommit, initialSha);
  assert.equal(res.currentCommit, nextSha);
  assert.equal(res.bossNotified, true);
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), nextSha);
  assert.equal(fs.existsSync(path.join(pailaHome, 'staging')), false, 'shadow worktree should be cleaned up');
  assert.match(seenPrompt, /battery=82%/);
  assert.equal(tg.sent.length, 1);
  assert.equal(tg.sent[0].text, '✅ PAILA was updated.\nNew: Bumped brain VERSION from 1 to 2.\nSecurity check: OK');
  assert.match(seenPrompt, /\+export const VERSION = 2;/, 'the reviewer must see the code, not only file names');
  assert.equal(mgr.getState().pendingVerification, true);
  assert.equal(mgr.getState().verifiedCommit, null, 'a new install must reset the prior verification');
  // The process that installed the upgrade still runs the old code: it must not self-verify.
  mgr.markCurrentVerified(nextSha);
  assert.equal(mgr.getState().pendingVerification, true);

  // After a daemon restart on the installed commit, a clean check verifies it.
  const restarted = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    processStartedAtMs: Date.now() + 1,
  });
  restarted.markCurrentVerified(nextSha);
  assert.equal(restarted.getState().pendingVerification, false);
  assert.ok(restarted.getState().verifiedAt);
  assert.equal(restarted.getState().verifiedCommit, git(liveDir, ['rev-parse', 'HEAD']));
});

test('PailaUpgradeManager rejects upgrade when shadow-worktree tests fail without touching live repo', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const initialSha = git(liveDir, ['rev-parse', '--short', 'HEAD']);

  fs.writeFileSync(
    path.join(devDir, 'tests', 'sample.test.mjs'),
    `import test from 'node:test';\nimport assert from 'node:assert/strict';\ntest('fails', () => { assert.equal(1, 2); });\n`
  );
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'chore: broken test']);
  git(devDir, ['push', 'origin', 'main']);

  const tg = makeFakeTelegram();
  let agyCalled = false;
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    agyRunner: { runPrompt: async () => { agyCalled = true; return { ok: true, text: '{}' }; } },
    telegramChannel: tg,
  });

  const res = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(res.updated, false);
  assert.equal(res.stagingTestsPassed, false);
  assert.equal(res.decision, 'reject');
  assert.equal(agyCalled, false, 'should not even call agy if staging tests already failed');
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), initialSha, 'live repo must remain untouched');
  assert.equal(fs.existsSync(path.join(pailaHome, 'staging')), false);
  assert.equal(tg.sent.length, 1);
  assert.match(tg.sent[0].text, /not installed because its tests failed/);
});

test('PailaUpgradeManager defers when agy defers and respects cooldown without spamming boss', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const initialSha = git(liveDir, ['rev-parse', '--short', 'HEAD']);

  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 3;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: risky auth change']);
  git(devDir, ['push', 'origin', 'main']);

  const tg = makeFakeTelegram();
  let agyCalls = 0;
  let now = 1_700_000_000_000;
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    cooldownMs: 3_600_000,
    nowFn: () => now,
    agyRunner: {
      runPrompt: async () => {
        agyCalls++;
        return {
          ok: true,
          text: JSON.stringify({
            decision: 'defer',
            security: 'ok',
            risk: 'high',
            reason: 'Battery too low (12%, unplugged).',
            summary: 'Auth change deferred until charging.',
          }),
        };
      },
    },
    telegramChannel: tg,
  });

  const r1 = await mgr.checkAndUpgrade({ applyUpdates: true, deviceContext: { batteryPct: 12, charging: false } });
  assert.equal(r1.updated, false);
  assert.equal(r1.decision, 'defer');
  assert.equal(r1.bossNotified, true);
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), initialSha);
  assert.equal(agyCalls, 1);
  assert.equal(tg.sent.length, 1);
  assert.match(tg.sent[0].text, /is waiting[^]*Reason: Battery too low/);

  // Second run within cooldown: cached, no extra agy call, no extra Telegram spam
  now += 60_000;
  const r2 = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(r2.decision, 'defer');
  assert.equal(agyCalls, 1);
  assert.equal(tg.sent.length, 1);
});

test('PailaUpgradeManager rolls back automatically if post-apply live smoke check fails', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const initialSha = git(liveDir, ['rev-parse', '--short', 'HEAD']);

  // Commit broken syntax in brain/src/index.mjs (tests/sample.test.mjs doesn't import it, so staging tests pass,
  // but post-apply `node --check brain/src/index.mjs` catches it and triggers automatic rollback!)
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const BROKEN = (;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'chore: syntax error in entrypoint']);
  git(devDir, ['push', 'origin', 'main']);

  const tg = makeFakeTelegram();
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    agyRunner: {
      runPrompt: async () => ({
        ok: true,
        text: JSON.stringify({ decision: 'install', security: 'ok', risk: 'low', reason: 'Looks ok', summary: 'Entrypoint edit' }),
      }),
    },
    telegramChannel: tg,
  });

  const res = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(res.updated, false);
  assert.equal(res.rolledBack, true);
  assert.equal(res.decision, 'rolled_back');
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), initialSha, 'must roll back to previous commit');
  assert.equal(tg.sent.length, 1);
  assert.match(tg.sent[0].text, /was undone/);
});

test('PailaUpgradeManager release channel tracks latest v* tag', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);

  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 10;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'release: v0.2.0']);
  git(devDir, ['tag', 'v0.2.0']);
  git(devDir, ['push', 'origin', 'main', '--tags']);
  const tagSha = git(devDir, ['rev-parse', '--short', 'HEAD']);

  // Add an untagged dev commit after v0.2.0 — release channel must ignore it
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 11;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'wip: untagged dev commit']);
  git(devDir, ['push', 'origin', 'main']);

  const tg = makeFakeTelegram();
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'release',
    agyRunner: {
      runPrompt: async () => ({
        ok: true,
        text: JSON.stringify({ decision: 'install', security: 'ok', risk: 'low', reason: 'Official v0.2.0 release', summary: 'v0.2.0' }),
      }),
    },
    telegramChannel: tg,
  });

  const res = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(res.updated, true);
  assert.equal(res.targetRef, 'v0.2.0');
  assert.equal(res.currentCommit, tagSha);
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), tagSha);
});

test('PailaUpgradeManager stable channel works on shallow single-branch clone and strips PAILA_* env in staging', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-shallow-test-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const originDir = path.join(root, 'origin.git');
  const devDir = path.join(root, 'dev');
  const liveDir = path.join(root, 'live');
  const pailaHome = path.join(root, 'paila-home');
  const stateDir = path.join(pailaHome, 'state');
  fs.mkdirSync(stateDir, { recursive: true });

  execFileSync('git', ['init', '--bare', '-b', 'main', originDir], { stdio: 'ignore' });
  execFileSync('git', ['clone', originDir, devDir], { stdio: 'ignore' });
  git(devDir, ['config', 'user.email', 'test@paila.ch']);
  git(devDir, ['config', 'user.name', 'PAILA Test']);

  fs.mkdirSync(path.join(devDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(path.join(devDir, 'tests'), { recursive: true });
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const V = 1;\n');
  fs.writeFileSync(
    path.join(devDir, 'tests', 'env-isolation.test.mjs'),
    `import test from 'node:test';\nimport assert from 'node:assert/strict';\ntest('no leaked PAILA secrets', () => { assert.equal(process.env.PAILA_BRIDGE_TOKEN, undefined); });\n`
  );
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'chore: init']);
  git(devDir, ['push', '-u', 'origin', 'main']);

  // Shallow clone (just like bootstrap.sh) only tracking main
  execFileSync('git', ['clone', '--depth', '1', `file://${originDir}`, liveDir], { stdio: 'ignore' });
  git(liveDir, ['config', 'user.email', 'test@paila.ch']);
  git(liveDir, ['config', 'user.name', 'PAILA Test']);

  // Push a commit on a new stable branch
  git(devDir, ['checkout', '-b', 'stable']);
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const V = 2;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: stable v2']);
  git(devDir, ['push', '-u', 'origin', 'stable']);
  const stableSha = git(devDir, ['rev-parse', '--short', 'HEAD']);

  const prevToken = process.env.PAILA_BRIDGE_TOKEN;
  process.env.PAILA_BRIDGE_TOKEN = 'super-secret-should-not-leak';
  t.after(() => {
    if (prevToken === undefined) delete process.env.PAILA_BRIDGE_TOKEN;
    else process.env.PAILA_BRIDGE_TOKEN = prevToken;
  });

  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'stable',
    agyRunner: {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async () => ({
        ok: true,
        text: JSON.stringify({ decision: 'install', security: 'ok', risk: 'low', reason: 'Stable update ready', summary: 'V=2' }),
      }),
    },
  });

  const res = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(res.updated, true);
  assert.equal(res.targetRef, 'origin/stable');
  assert.equal(res.currentCommit, stableSha);
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), stableSha);
});

test('PailaUpgradeManager handles busy/available/force/unavailable-agy and preserves dirty files on apply conflict', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const initialSha = git(liveDir, ['rev-parse', '--short', 'HEAD']);

  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 4;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: v4']);
  git(devDir, ['push', 'origin', 'main']);

  let busy = true;
  let agyAvail = false;
  let agyPromptCalls = 0;
  let now = 1_700_000_000_000;

  // Simulate previous startupRolledBack: true in state to verify it resets on new install
  fs.writeFileSync(
    path.join(stateDir, 'upgrade-state.json'),
    JSON.stringify({ startupRolledBack: true }, null, 2)
  );

  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    cooldownMs: 3_600_000,
    nowFn: () => now,
    isBusyFn: () => busy,
    agyRunner: {
      checkAvailable: async () => ({ installed: true, loggedIn: agyAvail }),
      runPrompt: async () => {
        agyPromptCalls++;
        return {
          ok: true,
          text: JSON.stringify({ decision: 'install', security: 'ok', risk: 'low', reason: 'Ready now', summary: 'v4' }),
        };
      },
    },
  });

  // 1. applyUpdates: false -> reports available
  const avail = await mgr.checkAndUpgrade({ applyUpdates: false });
  assert.equal(avail.decision, 'available');
  assert.equal(avail.behind, 1);

  // 2. isBusyFn -> deferred_busy
  const whileBusy = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(whileBusy.decision, 'deferred_busy');
  assert.equal(agyPromptCalls, 0);

  // 3. agy not logged in -> safe defer without running runPrompt
  busy = false;
  const noAgy = await mgr.checkAndUpgrade({ applyUpdates: true });
  assert.equal(noAgy.decision, 'defer');
  assert.equal(agyPromptCalls, 0);

  // 4. force: true bypasses cooldown once agy becomes available, but dirty local edit blocks merge safely without reset --hard
  agyAvail = true;
  fs.writeFileSync(path.join(liveDir, 'brain', 'src', 'index.mjs'), 'export const LOCAL_EDIT = 99;\n');
  const conflict = await mgr.checkAndUpgrade({ applyUpdates: true, force: true });
  assert.equal(conflict.updated, false);
  assert.equal(conflict.rolledBack, false);
  assert.equal(conflict.decision, 'apply_failed');
  assert.equal(agyPromptCalls, 1);
  assert.equal(git(liveDir, ['rev-parse', '--short', 'HEAD']), initialSha);
  assert.match(fs.readFileSync(path.join(liveDir, 'brain', 'src', 'index.mjs'), 'utf8'), /LOCAL_EDIT = 99/);

  // 5. Restore local edit cleanly and force upgrade -> succeeds and clears startupRolledBack
  git(liveDir, ['checkout', '--', 'brain/src/index.mjs']);
  const okRes = await mgr.checkAndUpgrade({ applyUpdates: true, force: true });
  assert.equal(okRes.updated, true);
  assert.equal(mgr.getState().startupRolledBack, false);
  assert.equal(mgr.getState().pendingVerification, true);
});

test('run-brain.sh --daemon rolls back to previousCommit after immediate startup crash', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-runbrain-rollback-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const repoDir = path.join(root, 'repo');
  const pailaHome = path.join(root, 'paila-home');
  const stateDir = path.join(root, 'custom-state');
  fs.mkdirSync(path.join(repoDir, 'brain', 'scripts'), { recursive: true });
  fs.mkdirSync(path.join(repoDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(stateDir, { recursive: true });

  fs.copyFileSync(path.resolve('brain/scripts/run-brain.sh'), path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'));
  fs.chmodSync(path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'), 0o755);

  execFileSync('git', ['init', '-b', 'main', repoDir], { stdio: 'ignore' });
  git(repoDir, ['config', 'user.email', 'test@paila.ch']);
  git(repoDir, ['config', 'user.name', 'PAILA Test']);

  // v1 exits cleanly (0)
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), 'process.exit(0);\n');
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v1 healthy']);
  const v1Sha = git(repoDir, ['rev-parse', 'HEAD']);

  // v2 crashes immediately (1)
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), 'process.exit(1);\n');
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v2 startup crash']);
  const v2Sha = git(repoDir, ['rev-parse', 'HEAD']);

  fs.writeFileSync(
    path.join(stateDir, 'upgrade-state.json'),
    JSON.stringify({
      previousCommit: v1Sha,
      lastInstalledCommit: v2Sha,
      lastReviewedCommit: v2Sha,
      lastDecision: 'install',
      pendingVerification: true,
      startupRolledBack: false,
      installedAtMs: Date.now(),
    }, null, 2)
  );

  const { stderr } = await execFileAsync(
    'bash',
    [path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'), '--daemon'],
    {
      cwd: repoDir,
      env: {
        ...process.env,
        PAILA_HOME: pailaHome,
        PAILA_STATE_DIR: stateDir,
        PAILA_ENV_FILE: path.join(root, 'missing.env'),
      },
      timeout: 15_000,
    }
  );

  assert.match(stderr, /startup crash .* rolling back to/);
  assert.equal(git(repoDir, ['rev-parse', 'HEAD']), v1Sha);
  const stateAfter = JSON.parse(fs.readFileSync(path.join(stateDir, 'upgrade-state.json'), 'utf8'));
  assert.equal(stateAfter.startupRolledBack, true);
  assert.equal(stateAfter.pendingVerification, false);
  assert.equal(stateAfter.lastDecision, 'reject');
  assert.ok(stateAfter.lastReviewedAtMs > 0);
});

test('run-brain.sh --daemon treats exit 75 as an intentional restart without rollback or backoff', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-runbrain-restart-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const repoDir = path.join(root, 'repo');
  const stateDir = path.join(root, 'state');
  const runsFile = path.join(root, 'runs.log');
  fs.mkdirSync(path.join(repoDir, 'brain', 'scripts'), { recursive: true });
  fs.mkdirSync(path.join(repoDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(stateDir, { recursive: true });
  fs.copyFileSync(path.resolve('brain/scripts/run-brain.sh'), path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'));

  execFileSync('git', ['init', '-b', 'main', repoDir], { stdio: 'ignore' });
  git(repoDir, ['config', 'user.email', 'test@paila.ch']);
  git(repoDir, ['config', 'user.name', 'PAILA Test']);
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), 'process.exit(0);\n');
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v1']);
  const v1Sha = git(repoDir, ['rev-parse', 'HEAD']);
  // First run requests a restart, second run exits cleanly.
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), `
import fs from 'node:fs';
const runsFile = ${JSON.stringify(runsFile)};
const first = !fs.existsSync(runsFile);
fs.appendFileSync(runsFile, String(process.env.PAILA_BRAIN_SUPERVISED) + '\\n');
process.exit(first ? 75 : 0);
`);
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v2']);
  const v2Sha = git(repoDir, ['rev-parse', 'HEAD']);

  // A pending upgrade would be rolled back if exit 75 were mistaken for a startup crash.
  fs.writeFileSync(path.join(stateDir, 'upgrade-state.json'), JSON.stringify({
    previousCommit: v1Sha,
    lastInstalledCommit: v2Sha,
    lastDecision: 'install',
    pendingVerification: true,
    startupRolledBack: false,
  }));

  const { stderr } = await execFileAsync(
    'bash',
    [path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'), '--daemon'],
    {
      cwd: repoDir,
      env: { ...process.env, PAILA_HOME: root, PAILA_STATE_DIR: stateDir, PAILA_ENV_FILE: path.join(root, 'missing.env') },
      timeout: 15_000,
    }
  );

  assert.match(stderr, /restart requested \(exit 75\)/);
  assert.doesNotMatch(stderr, /rolling back|exited unexpectedly/);
  assert.equal(fs.readFileSync(runsFile, 'utf8'), '1\n1\n');
  assert.equal(git(repoDir, ['rev-parse', 'HEAD']), v2Sha);
});

test('run-brain.sh --daemon does not roll back when HEAD is not the pending installed commit', async (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-runbrain-norollback-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));

  const repoDir = path.join(root, 'repo');
  const stateDir = path.join(root, 'state');
  fs.mkdirSync(path.join(repoDir, 'brain', 'scripts'), { recursive: true });
  fs.mkdirSync(path.join(repoDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(stateDir, { recursive: true });
  fs.copyFileSync(path.resolve('brain/scripts/run-brain.sh'), path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'));
  fs.chmodSync(path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'), 0o755);

  execFileSync('git', ['init', '-b', 'main', repoDir], { stdio: 'ignore' });
  git(repoDir, ['config', 'user.email', 'test@paila.ch']);
  git(repoDir, ['config', 'user.name', 'PAILA Test']);
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), 'process.exit(0);\n');
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v1']);
  const v1Sha = git(repoDir, ['rev-parse', 'HEAD']);
  fs.writeFileSync(path.join(repoDir, 'brain', 'src', 'index.mjs'), 'process.exit(1);\n');
  git(repoDir, ['add', '.']);
  git(repoDir, ['commit', '-m', 'v2 (manually checked out, not the installed upgrade)']);
  const v2Sha = git(repoDir, ['rev-parse', 'HEAD']);

  fs.writeFileSync(
    path.join(stateDir, 'upgrade-state.json'),
    JSON.stringify({
      previousCommit: v1Sha,
      lastInstalledCommit: 'f'.repeat(40),
      lastDecision: 'install',
      pendingVerification: true,
      startupRolledBack: false,
      installedAtMs: Date.now(),
    }, null, 2)
  );

  const result = await execFileAsync(
    'bash',
    [path.join(repoDir, 'brain', 'scripts', 'run-brain.sh'), '--daemon'],
    {
      cwd: repoDir,
      env: { ...process.env, PAILA_HOME: root, PAILA_STATE_DIR: stateDir, PAILA_ENV_FILE: path.join(root, 'missing.env') },
      timeout: 3_000,
    }
  ).catch((err) => err);

  assert.doesNotMatch(String(result.stderr || ''), /rolling back/);
  assert.equal(git(repoDir, ['rev-parse', 'HEAD']), v2Sha);
});

test('PailaUpgradeManager.evaluateStabilityNudge tracks clean days on main, resets on errors, nudges boss once at threshold, and stays inactive on stable', async (t) => {
  const { liveDir, pailaHome, stateDir } = setupGitFixture(t);
  const tg = makeFakeTelegram();
  let now = 1_700_000_000_000;
  const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000;

  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'main',
    stabilityNudgeMs: SEVEN_DAYS,
    nowFn: () => now,
    telegramChannel: tg,
  });

  // Day 0: starts clean streak
  const d0 = await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  assert.equal(d0.active, true);
  assert.equal(d0.cleanDays, 0);
  assert.equal(d0.readyToPromote, false);
  assert.equal(d0.nudged, false);

  // Day 3: error resets streak
  now += 3 * 86_400_000;
  const errRes = await mgr.evaluateStabilityNudge({ isClean: false, currentCommit: 'abc1234' });
  assert.equal(errRes.cleanDays, 0);
  assert.equal(errRes.readyToPromote, false);
  assert.equal(tg.sent.length, 0);

  // Restart clean streak and advance 7 days -> nudges boss once
  await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  now += SEVEN_DAYS;
  const d7 = await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  assert.equal(d7.cleanDays, 7);
  assert.equal(d7.readyToPromote, true);
  assert.equal(d7.nudged, true);
  assert.equal(tg.sent.length, 1);
  assert.match(tg.sent[0].text, /7 consecutive day/);
  assert.match(tg.sent[0].text, /scripts\/release\.sh/);

  // 1 hour later: still readyToPromote, but does NOT spam Telegram again
  now += 3_600_000;
  const d7b = await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  assert.equal(d7b.readyToPromote, true);
  assert.equal(d7b.nudged, false);
  assert.equal(tg.sent.length, 1);

  // On stable channel: inactive
  const stableMgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'stable',
    nowFn: () => now,
    telegramChannel: tg,
  });
  const st = await stableMgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  assert.equal(st.active, false);
  assert.equal(st.readyToPromote, false);
});

test('scripts/release.sh --dry-run validates clean main branch and prints release plan', async (t) => {
  const { devDir } = setupGitFixture(t);
  fs.mkdirSync(path.join(devDir, 'scripts'), { recursive: true });
  const scriptDest = path.join(devDir, 'scripts', 'release.sh');
  fs.copyFileSync(path.resolve(path.dirname(new URL(import.meta.url).pathname), '../scripts/release.sh'), scriptDest);
  fs.chmodSync(scriptDest, 0o755);
  git(devDir, ['add', 'scripts/release.sh']);
  git(devDir, ['commit', '-m', 'chore: add release script']);

  const { stdout } = await execFileAsync('bash', [scriptDest, '--dry-run', '--skip-tests'], { cwd: devDir });
  assert.match(stdout, /DRY-RUN/);
  assert.match(stdout, /git tag -a "v0\.1\.2"/);
  assert.match(stdout, /git push --atomic origin "HEAD:refs\/heads\/stable" "refs\/tags\/v0\.1\.2"/);
  assert.match(stdout, /PAILA_UPDATE_CHANNEL=stable/);
});

test('markCurrentVerified adopts a newer HEAD commit instead of leaving pendingVerification wedged', (t) => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-verify-adopt-'));
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }));
  const stateDir = path.join(tmpRoot, 'state');
  fs.mkdirSync(stateDir, { recursive: true });
  fs.writeFileSync(path.join(stateDir, 'upgrade-state.json'), JSON.stringify({
    lastInstalledCommit: '0ac04fc79977b64c76ec6c595482c28a9038c62b',
    pendingVerification: true,
    verifiedAt: null,
    installedAtMs: 1_700_000_000_000,
  }));

  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome: tmpRoot,
    repoRoot: tmpRoot,
    processStartedAtMs: 1_700_000_060_000,
    nowFn: () => 1_700_000_120_000,
  });

  // Invalid non-hex commit string must not clear pendingVerification or mutate state
  mgr.markCurrentVerified('not-a-sha');
  assert.equal(mgr.getState().pendingVerification, true);
  assert.equal(mgr.getState().lastInstalledCommit, '0ac04fc79977b64c76ec6c595482c28a9038c62b');

  mgr.markCurrentVerified('e805312');
  const st = mgr.getState();
  assert.equal(st.pendingVerification, false);
  assert.equal(st.lastInstalledCommit, '0ac04fc79977b64c76ec6c595482c28a9038c62b');
  assert.equal(st.verifiedCommit, 'e805312');
  assert.ok(st.verifiedAt);
});

test('PailaUpgradeManager compat gate defers when app too old, deduplicates notification, and allows unknown/missing compat', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);

  // 1. Candidate requires minBridgeApi: 1 while app reports bridgeApi: 0 -> defer, no staging, 1 notification over 2 checks (even with force)
  fs.writeFileSync(
    path.join(devDir, 'compat.json'),
    JSON.stringify({ brainApi: 1, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 1 }) + '\n'
  );
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 20;\n');
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: require bridgeApi 1']);
  git(devDir, ['push', 'origin', 'main']);
  const c1Sha = git(devDir, ['rev-parse', 'HEAD']);

  const tg = makeFakeTelegram();
  let agyCalls = 0;
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    agyRunner: {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async () => {
        agyCalls++;
        return {
          ok: true,
          text: JSON.stringify({ decision: 'install', security: 'ok', risk: 'low', reason: 'ok', summary: 'v20' }),
        };
      },
    },
    telegramChannel: tg,
  });

  const d1 = await mgr.checkAndUpgrade({ applyUpdates: true, deviceContext: { bridgeApi: 0 } });
  assert.equal(d1.updated, false);
  assert.equal(d1.decision, 'defer');
  assert.equal(d1.stagingTestsPassed, null, 'must not run staging tests when app is too old');
  assert.equal(agyCalls, 0);
  assert.equal(tg.sent.length, 1);
  assert.equal(tg.sent[0].text, '⏸️ A PAILA update is waiting: the PAILA app must be updated first.');
  assert.equal(mgr.getState().compatNotifiedCommit, c1Sha);

  // Second check (even with force: true) still defers and does not notify again
  const d2 = await mgr.checkAndUpgrade({ applyUpdates: true, force: true, deviceContext: { bridgeApi: 0 } });
  assert.equal(d2.decision, 'defer');
  assert.equal(d2.stagingTestsPassed, null);
  assert.equal(tg.sent.length, 1);

  // 2. Candidate without compat.json (or with unknown bridgeApi and unchanged minBridgeApi) continues
  fs.rmSync(path.join(devDir, 'compat.json'));
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 21;\n');
  git(devDir, ['add', '-A']);
  git(devDir, ['commit', '-m', 'chore: remove compat.json']);
  git(devDir, ['push', 'origin', 'main']);

  const noCompatRes = await mgr.checkAndUpgrade({ applyUpdates: true, deviceContext: { bridgeApi: 0 } });
  assert.equal(noCompatRes.updated, true);
  assert.equal(noCompatRes.stagingTestsPassed, true);

  // 3. Unknown bridgeApi (null) with unchanged minBridgeApi (0 -> 0) continues
  fs.writeFileSync(
    path.join(devDir, 'compat.json'),
    JSON.stringify({ brainApi: 1, minBrainApi: 0, bridgeApi: 1, minBridgeApi: 0 }) + '\n'
  );
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 22;\n');
  git(devDir, ['add', '-A']);
  git(devDir, ['commit', '-m', 'feat: add compat.json with unchanged min']);
  git(devDir, ['push', 'origin', 'main']);

  const unknownUnchangedRes = await mgr.checkAndUpgrade({ applyUpdates: true, deviceContext: { bridgeApi: null } });
  assert.equal(unknownUnchangedRes.updated, true);
  assert.equal(unknownUnchangedRes.stagingTestsPassed, true);

  // 4. Unknown bridgeApi (null) when candidate raises minBridgeApi (0 -> 1) defers without staging
  fs.writeFileSync(
    path.join(devDir, 'compat.json'),
    JSON.stringify({ brainApi: 2, minBrainApi: 0, bridgeApi: 2, minBridgeApi: 1 }) + '\n'
  );
  fs.writeFileSync(path.join(devDir, 'brain', 'src', 'index.mjs'), 'export const VERSION = 23;\n');
  git(devDir, ['add', '-A']);
  git(devDir, ['commit', '-m', 'feat: raise minBridgeApi to 1']);
  git(devDir, ['push', 'origin', 'main']);

  const unknownRaisedRes = await mgr.checkAndUpgrade({ applyUpdates: true, deviceContext: { bridgeApi: null } });
  assert.equal(unknownRaisedRes.updated, false);
  assert.equal(unknownRaisedRes.decision, 'defer');
  assert.equal(unknownRaisedRes.stagingTestsPassed, null);
});

test('PailaUpgradeManager routes stability nudge and testsFailed via onNonUrgent when accepted, falls back when false, and keeps urgent kinds immediate', async (t) => {
  const { devDir, liveDir, pailaHome, stateDir } = setupGitFixture(t);
  let now = 1_700_000_000_000;
  const SEVEN_DAYS = 7 * 24 * 60 * 60 * 1000;

  // 1. onNonUrgent returns true -> queues stability nudge & testsFailed, records nudge timestamp
  const tg1 = makeFakeTelegram();
  const queued = [];
  let acceptNonUrgent = true;
  const mgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'main',
    stabilityNudgeMs: SEVEN_DAYS,
    nowFn: () => now,
    telegramChannel: tg1,
    onNonUrgent: async (item) => {
      queued.push(item);
      return acceptNonUrgent;
    },
  });

  await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  now += SEVEN_DAYS;
  const nudge1 = await mgr.evaluateStabilityNudge({ isClean: true, currentCommit: 'abc1234' });
  assert.equal(nudge1.nudged, true);
  assert.equal(queued.length, 1);
  assert.equal(queued[0].id, 'stability-nudge');
  assert.equal(tg1.sent.length, 0, 'accepted non-urgent notice must not send immediately');

  // Failing tests commit -> routed to onNonUrgent
  fs.writeFileSync(
    path.join(devDir, 'tests', 'sample.test.mjs'),
    `import test from 'node:test';\nimport assert from 'node:assert/strict';\ntest('fails', () => { assert.equal(1, 2); });\n`
  );
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'chore: failing test']);
  git(devDir, ['push', 'origin', 'main']);

  const failRes = await mgr.checkAndUpgrade({ applyUpdates: true, force: true });
  assert.equal(failRes.decision, 'reject');
  assert.equal(failRes.bossNotified, true);
  assert.equal(queued.length, 2);
  assert.equal(queued[1].id, 'upgrade-testsFailed');
  assert.equal(tg1.sent.length, 0);

  // 2. onNonUrgent returns false -> falls back to immediate Telegram send
  acceptNonUrgent = false;
  const failFallback = await mgr.checkAndUpgrade({ applyUpdates: true, force: true });
  assert.equal(failFallback.bossNotified, true);
  assert.equal(tg1.sent.length, 1);
  assert.match(tg1.sent[0].text, /tests failed/i);

  // 3. Urgent kind ('security') bypasses onNonUrgent even when it returns true
  acceptNonUrgent = true;
  fs.writeFileSync(
    path.join(devDir, 'tests', 'sample.test.mjs'),
    `import test from 'node:test';\nimport assert from 'node:assert/strict';\ntest('passes', () => { assert.equal(1, 1); });\n`
  );
  git(devDir, ['add', '.']);
  git(devDir, ['commit', '-m', 'feat: security concern test']);
  git(devDir, ['push', 'origin', 'main']);

  const queuedBeforeSecurity = queued.length;
  const tgBeforeSecurity = tg1.sent.length;
  const secMgr = new PailaUpgradeManager({
    stateDir,
    pailaHome,
    repoRoot: liveDir,
    channel: 'main',
    nowFn: () => now,
    telegramChannel: tg1,
    onNonUrgent: async (item) => {
      queued.push(item);
      return true;
    },
    agyRunner: {
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async () => ({
        ok: true,
        text: JSON.stringify({
          decision: 'reject',
          security: 'concern',
          securityNote: 'Leaks secret',
          risk: 'high',
          reason: 'Leaks secret',
          summary: 'Bad',
        }),
      }),
    },
  });
  const secRes = await secMgr.checkAndUpgrade({ applyUpdates: true, force: true });
  assert.equal(secRes.decision, 'reject');
  assert.equal(queued.length, queuedBeforeSecurity, 'security concern must bypass onNonUrgent');
  assert.equal(tg1.sent.length, tgBeforeSecurity + 1);
  assert.match(tg1.sent.at(-1).text, /security check/i);
});
