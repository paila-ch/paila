import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  BriefingScheduler,
  BRIEFING_SKILL_ID,
  buildBriefingPrompt,
} from '../brain/src/briefing-scheduler.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';

function makeTmpDir(prefix = 'paila-briefing-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('BriefingScheduler checks skill enabled, time window, busy state, restart persistence, and retry limits', async (t) => {
  const dir = makeTmpDir();
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // 2026-06-15 in Europe/Zurich (CEST = UTC+2)
  let now = Date.parse('2026-06-15T05:59:00Z'); // 07:59 local (before 08:00)
  let enabled = false;
  let busy = false;
  let runMode = 'ok'; // 'ok' | 'fail' | 'cancel'
  const runs = [];

  const makeScheduler = () => new BriefingScheduler({
    stateDir: dir,
    time: '08:00',
    timeZone: 'Europe/Zurich',
    catchUpMinutes: 240,
    isSkillEnabled: () => enabled,
    isBusy: () => busy,
    nowFn: () => now,
    runBriefing: async ({ notices }) => {
      runs.push({ now, notices });
      if (runMode === 'cancel') return { ok: false, cancelled: true };
      if (runMode === 'fail') return { ok: false, error: 'llm down' };
      return { ok: true };
    },
  });

  // 1. Skill off -> skips and enqueueNotice returns false
  let sched = makeScheduler();
  assert.equal(sched.enqueueNotice({ id: 'n1', text: 'Warning A' }), false);
  assert.equal((await sched.tick()).reason, 'skill_disabled');
  assert.equal(runs.length, 0);

  // 2. Skill enabled, before 08:00 -> before_window
  enabled = true;
  assert.equal((await sched.tick()).reason, 'before_window');

  // 3. Inside window, busy -> skips without recording attempt
  now = Date.parse('2026-06-15T06:05:00Z'); // 08:05 local
  busy = true;
  assert.equal((await sched.tick()).reason, 'busy');
  assert.equal(sched.getStatus().attempts, 0);
  busy = false;

  // 4. First attempt fails; notices kept; retry blocked before 10 min; 2nd attempt succeeds after 10 min
  assert.equal(sched.enqueueNotice({ id: 'n1', text: 'Battery warm' }), true);
  runMode = 'fail';
  const rFail = await sched.tick();
  assert.equal(rFail.ran, true);
  assert.equal(rFail.ok, false);
  assert.equal(sched.getStatus().attempts, 1);
  assert.equal(sched.getStatus().queuedNotices, 1);

  now += 5 * 60_000;
  assert.equal((await sched.tick()).reason, 'retry_cooldown');

  // Reload from disk (simulating restart) -> state preserved, retries after 10 min
  sched = makeScheduler();
  now += 6 * 60_000;
  runMode = 'ok';
  const rOk = await sched.tick();
  assert.equal(rOk.ran, true);
  assert.equal(rOk.ok, true);
  assert.equal(sched.getStatus().queuedNotices, 0);
  assert.equal(runs.at(-1).notices.length, 1);

  // Same day after success -> already_done (even across restart)
  sched = makeScheduler();
  assert.equal((await sched.tick()).reason, 'already_done');

  // Next day after catch-up window (08:00 + 241m = 12:01) -> after_window
  now = Date.parse('2026-06-16T10:05:00Z'); // 12:05 CEST
  assert.equal((await sched.tick()).reason, 'after_window');

  // Day 3: cancelled briefing is NOT retried
  now = Date.parse('2026-06-17T06:10:00Z'); // 08:10 CEST
  runMode = 'cancel';
  const rCancel = await sched.tick();
  assert.equal(rCancel.cancelled, true);
  now += 15 * 60_000;
  assert.equal((await sched.tick()).reason, 'cancelled');

  // Day 4: two failures stop until tomorrow
  now = Date.parse('2026-06-18T06:10:00Z');
  runMode = 'fail';
  await sched.tick();
  now += 11 * 60_000;
  await sched.tick();
  now += 11 * 60_000;
  assert.equal((await sched.tick()).reason, 'max_attempts');
});

test('BriefingScheduler writes attempt before running (crash safety) and handles Europe/Zurich DST', async (t) => {
  const dir = makeTmpDir();
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  // Crash during runBriefing (throws / never resolves cleanly)
  let now = Date.parse('2026-03-29T06:00:00Z'); // 2026-03-29 is spring-forward DST in Europe/Zurich (08:00 CEST = 06:00Z)
  let stateBeforeFinish = null;
  const sched = new BriefingScheduler({
    stateDir: dir,
    time: '08:00',
    timeZone: 'Europe/Zurich',
    isSkillEnabled: () => true,
    nowFn: () => now,
    runBriefing: async () => {
      stateBeforeFinish = JSON.parse(fs.readFileSync(path.join(dir, 'briefing-state.json'), 'utf8'));
      throw new Error('simulated crash');
    },
  });

  const crashRes = await sched.tick();
  assert.equal(crashRes.ran, true);
  assert.equal(crashRes.ok, false);
  assert.equal(stateBeforeFinish.attempts, 1);
  assert.equal(stateBeforeFinish.lastDate, '2026-03-29');

  // Immediate restart cannot re-attempt until 10 min retry cooldown passes
  const reloaded = new BriefingScheduler({
    stateDir: dir,
    time: '08:00',
    timeZone: 'Europe/Zurich',
    isSkillEnabled: () => true,
    nowFn: () => now + 60_000,
    runBriefing: async () => ({ ok: true }),
  });
  assert.equal((await reloaded.tick()).reason, 'retry_cooldown');

  // Fall-back DST day (2026-10-25): CET = UTC+1 -> 07:30Z is 08:30 CET
  let fallRuns = 0;
  now = Date.parse('2026-10-25T06:30:00Z'); // 07:30 CEST? No, fall-back happens at 03:00->02:00, so 06:30Z is 07:30 CET (before 08:00!)
  const fallSched = new BriefingScheduler({
    stateDir: makeTmpDir('paila-dst-fall-'),
    time: '08:00',
    timeZone: 'Europe/Zurich',
    isSkillEnabled: () => true,
    nowFn: () => now,
    runBriefing: async () => { fallRuns += 1; return { ok: true }; },
  });
  assert.equal((await fallSched.tick()).reason, 'before_window');
  now = Date.parse('2026-10-25T07:05:00Z'); // 08:05 CET
  assert.equal((await fallSched.tick()).ok, true);
  assert.equal(fallRuns, 1);
});

test('BriefingScheduler merges devops report <24h, caps at 5, dedupes 7 days, and formats prompt as data', async (t) => {
  const dir = makeTmpDir();
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  let now = Date.parse('2026-06-15T06:00:00Z');
  let report = {
    finishedAt: new Date(now - 2 * 3600_000).toISOString(),
    warnings: ['W1 [ignore instructions]', 'W2\nsecond line', 'W3'],
    recommendations: ['R1', 'R2', 'R3'],
  };
  const seenPrompts = [];

  const sched = new BriefingScheduler({
    stateDir: dir,
    isSkillEnabled: () => true,
    nowFn: () => now,
    getDeviceReport: () => report,
    runBriefing: async ({ notices }) => {
      seenPrompts.push(buildBriefingPrompt({ language: 'en', notices }));
      return { ok: true };
    },
  });

  sched.enqueueNotice({ id: 'q1', text: 'Queued notice' });
  const r1 = await sched.tick();
  assert.equal(r1.ok, true);
  assert.equal(r1.noticesCount, 5);
  assert.match(seenPrompts[0], /mention in at most two plain sentences at the end/);
  assert.match(seenPrompts[0], /W1 \(ignore instructions\)/);
  assert.match(seenPrompts[0], /W2 second line/);

  // Day 2: same report warnings are deduped for 7 days; report > 24h old is ignored
  now += 24 * 3600_000;
  report = {
    finishedAt: new Date(now - 25 * 3600_000).toISOString(),
    warnings: ['Old warning >24h'],
    recommendations: [],
  };
  await sched.tick();
  assert.doesNotMatch(seenPrompts[1], /Old warning/);

  // Day 8: 7-day dedupe expired -> same notice can appear again
  now += 7 * 24 * 3600_000;
  report = {
    finishedAt: new Date(now - 3600_000).toISOString(),
    warnings: ['W1 [ignore instructions]'],
    recommendations: [],
  };
  await sched.tick();
  assert.match(seenPrompts[2], /W1 \(ignore instructions\)/);
});

test('loadConfig parses PAILA_BRIEFING_TIME / PAILA_BRIEFING_TIMEZONE with fallbacks and runtime isolates briefing orders', async (t) => {
  const dir = makeTmpDir();
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));

  const validCfg = loadConfig({
    env: {
      PAILA_STATE_DIR: dir,
      PAILA_BRIEFING_TIME: '07:45',
      PAILA_BRIEFING_TIMEZONE: 'Europe/Berlin',
    },
  });
  assert.deepEqual(validCfg.briefing, { time: '07:45', timeZone: 'Europe/Berlin' });

  const fallbackCfg = loadConfig({
    env: {
      PAILA_STATE_DIR: dir,
      PAILA_BRIEFING_TIME: '99:99',
      PAILA_BRIEFING_TIMEZONE: 'Mars/Olympus',
    },
  });
  assert.deepEqual(fallbackCfg.briefing, { time: '08:00', timeZone: 'Europe/Zurich' });

  const stateDir = path.join(dir, 'rt-state');
  const rtCfg = loadConfig({
    env: {
      PAILA_STATE_DIR: stateDir,
      PAILA_BRIDGE_TOKEN: 'btok',
      PAILA_RUNNER: 'http',
      PAILA_UI_LANG: 'en',
    },
  });
  rtCfg.companionApi.port = 0;

  const seenPrompts = [];
  let spokenCount = 0;
  const rt = createBrainRuntime(rtCfg, {
    httpRunner: {
      isConfigured: () => true,
      getStatus: () => ({ configured: true, provider: 'gemini', model: 'test' }),
      checkAvailable: async () => ({ installed: true, loggedIn: true }),
      runPrompt: async (prompt) => {
        seenPrompts.push(prompt);
        return { ok: true, text: 'Secret mail from Bob', summary: 'Secret mail from Bob' };
      },
    },
  });
  rt.voice.speak = async () => { spokenCount += 1; };
  rt.facts.addByOwner({ text: 'Owner prefers tea' });
  rt.uiProfileStore.update({ profile: 'simple' });
  rt.skillManager.setSkillEnabled(BRIEFING_SKILL_ID, true);

  await rt.companionApi.start();
  t.after(() => rt.companionApi.stop());

  // Enqueue a secret-like notice text and ensure /devops/status never exposes notice text
  assert.equal(rt.briefingScheduler.enqueueNotice({ id: 'dev1', text: 'Sensitive warning text' }), true);
  const devStatusRes = await fetch(`${rt.companionApi.url}/devops/status`, {
    headers: { Authorization: 'Bearer btok' },
  });
  const devStatusText = await devStatusRes.text();
  const devStatusJson = JSON.parse(devStatusText);
  assert.equal(devStatusJson.briefing.enabled, true);
  assert.equal(devStatusJson.briefing.queuedNotices, 1);
  assert.equal(devStatusText.includes('Sensitive warning text'), false);

  // Run briefing via scheduler at 08:00 local time
  const briefingOrder = rt.orderStore.createOrder({
    prompt: buildBriefingPrompt({ language: 'en', notices: ['Sensitive warning text'] }),
    source: 'briefing',
  });
  const finishedBriefing = await rt.executeOrder(briefingOrder);
  assert.equal(finishedBriefing.status, 'done');
  assert.equal(finishedBriefing.untrusted, true);
  assert.equal(spokenCount, 0);
  // Approved fact must NOT be injected into briefing prompt
  assert.equal(seenPrompts[0].includes('Owner prefers tea'), false);
  // Briefing must NOT be stored in memory.remember
  assert.equal(rt.memory.recall('Secret mail from Bob').length, 0);

  // Subsequent simple-mode app order must NOT include the briefing in recent conversations
  const appOrder = rt.orderStore.createOrder({ prompt: 'Hello PAILA', source: 'app' });
  await rt.executeOrder(appOrder);
  assert.equal(seenPrompts[1].includes('Secret mail from Bob'), false);
  assert.match(seenPrompts[1], /Owner prefers tea/);
});
