import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { PailaDevOpsService } from '../brain/src/devops-service.mjs';
import { PailaSkillManager, PAILA_SKILL_CATALOG } from '../brain/src/skill-manager.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig, DEFAULT_CONFIG } from '../brain/src/config.mjs';
import { ModeController } from '../brain/src/mode-controller.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';

const execFileAsync = promisify(execFile);

test('PailaSkillManager manages 17 skills across 5 variants and syncs symlinks', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-skills-'));
  const stateDir = path.join(tmpDir, 'state');
  const activeDir = path.join(tmpDir, 'gemini-skills');

  try {
    const mgr = new PailaSkillManager({ stateDir, activeSkillsDir: activeDir });
    const list = mgr.listSkills();
    assert.equal(list.length, PAILA_SKILL_CATALOG.length);
    assert.ok(list.length >= 17);
    assert.equal(list.find((s) => s.id === 'paila-devops')?.enabled, true);
    assert.equal(list.find((s) => s.id === 'paila-room-eyes')?.enabled, false);
    assert.ok(fs.lstatSync(path.join(activeDir, 'paila-devops')).isSymbolicLink());

    const toggled = mgr.setSkillEnabled('paila-room-eyes', true);
    assert.equal(toggled.ok, true);
    assert.ok(fs.lstatSync(path.join(activeDir, 'paila-room-eyes')).isSymbolicLink());

    const disabled = mgr.setSkillEnabled('paila-room-eyes', false);
    assert.equal(disabled.ok, true);
    assert.equal(fs.existsSync(path.join(activeDir, 'paila-room-eyes')), false);

    const variantOn = mgr.setVariantEnabled('care', true);
    assert.equal(variantOn.ok, true);
    assert.ok(fs.lstatSync(path.join(activeDir, 'paila-letter-reader')).isSymbolicLink());

    const reloaded = new PailaSkillManager({ stateDir, activeSkillsDir: activeDir });
    assert.equal(reloaded.listSkills().find((s) => s.id === 'paila-letter-reader')?.enabled, true);

    assert.equal(mgr.setSkillEnabled('nonexistent-skill', true).ok, false);
    assert.equal(mgr.setVariantEnabled('nonexistent-variant', true).ok, false);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PailaDevOpsService extracts callTool().data battery, rotates logs, heals MCP config, and writes report', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-'));
  const stateDir = path.join(tmpDir, 'state');
  const capturesDir = path.join(tmpDir, 'captures');
  const logsDir = path.join(tmpDir, 'logs');
  const mcpConfigPath = path.join(tmpDir, 'mcp_config.json');
  const fakeRepoRoot = path.join(tmpDir, 'repo');
  fs.mkdirSync(capturesDir, { recursive: true });
  fs.mkdirSync(logsDir, { recursive: true });
  fs.mkdirSync(path.join(fakeRepoRoot, 'bridge-client', 'src'), { recursive: true });
  fs.writeFileSync(path.join(fakeRepoRoot, 'bridge-client', 'src', 'mcp-stdio.mjs'), '// stub\n');

  const oldFile = path.join(capturesDir, 'old.jpg');
  fs.writeFileSync(oldFile, Buffer.alloc(4096, 1));
  const oldTime = new Date(Date.now() - 10 * 24 * 60 * 60 * 1000);
  fs.utimesSync(oldFile, oldTime, oldTime);

  const bigLog = path.join(logsDir, 'brain.log');
  fs.writeFileSync(bigLog, Buffer.alloc(6 * 1024 * 1024, 65));

  try {
    const devops = new PailaDevOpsService({
      stateDir,
      pailaHome: tmpDir,
      repoRoot: fakeRepoRoot,
      mcpConfigPath,
      bridgeClient: {
        async health() { return { ok: true }; },
        async callTool() { return { ok: true, data: { batteryPct: 14, charging: false } }; },
      },
    });
    const report = await devops.runCheck({ applyUpdates: false, pruneArtifacts: true });
    assert.equal(report.ok, false);
    assert.equal(report.bridgeOk, true);
    assert.equal(report.batteryPct, 14);
    assert.equal(report.charging, false);
    assert.ok(report.warnings.some((w) => w.includes('Low battery (14%')));
    assert.ok(report.bytesFreed >= 4096 + 5 * 1024 * 1024);
    assert.equal(fs.existsSync(oldFile), false);
    assert.equal(fs.statSync(bigLog).size, 512 * 1024);
    assert.ok(fs.existsSync(path.join(stateDir, 'devops-report.json')));
    const mcpDoc = JSON.parse(fs.readFileSync(mcpConfigPath, 'utf8'));
    assert.ok(mcpDoc.mcpServers['paila-phone'].args[0].endsWith('mcp-stdio.mjs'));
    assert.equal(mcpDoc.mcpServers['paila-phone'].env, undefined);

    // Migrates an existing MCP entry that still carries an old env block (e.g. PAILA_ENV_FILE)
    mcpDoc.mcpServers['paila-phone'].env = { PAILA_ENV_FILE: '/tmp/old.env' };
    fs.writeFileSync(mcpConfigPath, JSON.stringify(mcpDoc));
    const migratedSvc = new PailaDevOpsService({
      stateDir,
      pailaHome: tmpDir,
      repoRoot: fakeRepoRoot,
      mcpConfigPath,
    });
    await migratedSvc.runCheck({ applyUpdates: false, pruneArtifacts: false });
    const migratedDoc = JSON.parse(fs.readFileSync(mcpConfigPath, 'utf8'));
    assert.equal(migratedDoc.mcpServers['paila-phone'].env, undefined);

    // BMS drift / voltage / temperature telemetry checks (including batteryPct === -1 unknown) & modeConfig overrides
    const runStatusCheck = async (statusData, modeConfig) => {
      const svc = new PailaDevOpsService({
        stateDir,
        pailaHome: tmpDir,
        repoRoot: fakeRepoRoot,
        mcpConfigPath,
        modeConfig,
        bridgeClient: {
          async health() { return { ok: true }; },
          async callTool() { return { ok: true, data: statusData }; },
        },
      });
      return svc.runCheck({ applyUpdates: false, pruneArtifacts: false });
    };

    const unknownPctDrift = await runStatusCheck({ batteryPct: -1, batteryVoltageMv: 3620, batteryTempC: 32, charging: false });
    assert.equal(unknownPctDrift.ok, false);
    assert.equal(unknownPctDrift.warnings.some((w) => w.includes('-1%')), false);
    assert.ok(unknownPctDrift.warnings.some((w) => w.includes('Low battery voltage (3620 mV, reported unknown')));

    const bmsDrift = await runStatusCheck({ batteryPct: 55, batteryVoltageMv: 3620, batteryTempC: 41.5, charging: false });
    assert.ok(bmsDrift.warnings.some((w) => w.includes('Low battery voltage (3620 mV, reported 55%')));
    assert.ok(bmsDrift.warnings.some((w) => w.includes('High battery temperature (41.5 °C)')));
    assert.equal(bmsDrift.batteryVoltageMv, 3620);
    assert.equal(bmsDrift.batteryTempC, 41.5);

    const highVolt = await runStatusCheck({ batteryPct: 90, batteryVoltageMv: 4560, batteryTempC: 30, charging: true });
    assert.ok(highVolt.warnings.some((w) => w.includes('High battery voltage (4560 mV, charging)')));

    const overridden = await runStatusCheck(
      { batteryPct: 80, batteryVoltageMv: 4280, batteryTempC: 42, charging: false },
      { batteryHighMv: 4300, batteryTempAlertC: 43 }
    );
    assert.equal(overridden.ok, true);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PailaDevOpsService triggers opt-in periodic BMS calibration reboot only in quiet window when idle and enforces 24h cooldown', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-bms-reboot-'));
  const stateDir = path.join(tmpDir, 'state');
  const fakeAdb = path.join(tmpDir, 'adb');
  fs.writeFileSync(fakeAdb, '#!/bin/sh\n', { mode: 0o755 });

  // 2026-12-18 03:15 Europe/Zurich (CET = UTC+1 -> 02:15Z) and 00:15 Europe/Zurich (Dec 19 -> 23:15Z)
  const quietMs = Date.parse('2026-12-18T02:15:00Z');
  const midnightMs = Date.parse('2026-12-18T23:15:00Z');
  const dayMs = Date.parse('2026-12-18T11:15:00Z');
  const rebootCalls = [];
  const adbCmds = [];
  const sentMessages = [];
  let adbConnected = false;
  let busy = false;

  const makeService = (overrides = {}) => new PailaDevOpsService({
    stateDir,
    pailaHome: tmpDir,
    mcpConfigPath: path.join(tmpDir, 'mcp_config.json'),
    adbEnabled: true,
    adbBinPath: fakeAdb,
    bmsRebootDays: 14,
    bmsRebootHour: 3,
    bmsRebootTz: 'Europe/Zurich',
    nowFn: () => quietMs,
    uptimeFn: () => 14 * 86_400 + 60,
    isBusyFn: () => busy,
    telegramChannel: {
      getStatus: () => ({ paired: true, ownerChatId: '12345' }),
      sendMessage: async (chatId, text) => { sentMessages.push({ chatId, text }); },
    },
    execFn: async (cmd, args) => {
      if (args[0] === 'devices' || args[0] === 'connect' || args[2] === 'reboot') {
        adbCmds.push(cmd);
      }
      if (args[0] === 'devices') {
        return { stdout: adbConnected ? 'List of devices attached\n127.0.0.1:5555\tdevice\n' : 'List of devices attached\n' };
      }
      if (args[2] === 'reboot') rebootCalls.push(args);
      return { stdout: '' };
    },
    ...overrides,
  });

  try {
    // Outside quiet hour
    let r = await makeService({ nowFn: () => dayMs }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'outside_window');
    assert.equal(rebootCalls.length, 0);

    // Blank/null/boolean bmsRebootHour must default to 3, NOT coerce to 0 (midnight)
    r = await makeService({ nowFn: () => midnightMs, bmsRebootHour: '  ' }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'outside_window');
    r = await makeService({ nowFn: () => midnightMs, bmsRebootHour: null }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'outside_window');

    // Non-finite uptimeFn must not bypass uptime check
    r = await makeService({ uptimeFn: () => NaN }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'uptime_below_threshold');

    // Uptime below threshold
    r = await makeService({ uptimeFn: () => 10 * 86_400 }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'uptime_below_threshold');

    // Busy
    busy = true;
    r = await makeService().runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'busy');
    busy = false;

    // ADB disconnected -> recommendation, no reboot
    r = await makeService().runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'adb_disconnected');
    assert.ok(r.recommendations.some((m) => m.includes('BMS calibration reboot')));
    assert.equal(rebootCalls.length, 0);

    // ADB connected -> triggers reboot once using adbBinPath + notifies owner
    adbConnected = true;
    r = await makeService().runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.triggered, true);
    assert.equal(rebootCalls.length, 1);
    assert.equal(sentMessages.length, 1);
    assert.ok(adbCmds.length > 0 && adbCmds.every((c) => c === fakeAdb));

    // Second check within 24h -> cooldown
    r = await makeService({ nowFn: () => quietMs + 30 * 60_000 }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'cooldown');
    assert.equal(rebootCalls.length, 1);

    // Explicit midnight hour (0) works once cooldown expires
    r = await makeService({ nowFn: () => quietMs + 24 * 3_600_000 - 2 * 3_600_000 }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.reason, 'outside_window');
    r = await makeService({
      nowFn: () => midnightMs + 24 * 3_600_000,
      bmsRebootHour: 0,
    }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.triggered, true);
    assert.equal(rebootCalls.length, 2);

    // Disabled by default when bmsRebootDays omitted (0) or boolean true
    r = await makeService({ bmsRebootDays: 0 }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.enabled, false);
    r = await makeService({ bmsRebootDays: true }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.bmsReboot.enabled, false);

    // ADB disabled by default: runs zero adb commands, reports disabled (not a fault)
    adbCmds.length = 0;
    r = await makeService({ adbEnabled: false }).runCheck({ applyUpdates: false, pruneArtifacts: false });
    assert.equal(r.adb.status, 'disabled');
    assert.equal(r.bmsReboot.reason, 'adb_disabled');
    assert.equal(adbCmds.length, 0);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('OrderStore.editLastUserMessage resets conversationId/summary and CompanionApiServer enforces atomic single-flight 409 lock + uploads + skills validation', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-lock-'));
  const prevPailaHome = process.env.PAILA_HOME;
  process.env.PAILA_HOME = tmpDir;

  let releaseRunner;
  const runnerGate = new Promise((resolve) => { releaseRunner = resolve; });
  const cfg = loadConfig({ env: { PAILA_STATE_DIR: path.join(tmpDir, 'state'), PAILA_BRIDGE_TOKEN: 'tok123' } });
  const rt = createBrainRuntime(
    { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
    {
      agyRunner: {
        async checkAvailable() { return { installed: true, loggedIn: true }; },
        async runPrompt(prompt) {
          await runnerGate;
          return { ok: true, text: `Reply:${prompt}`, summary: `Reply:${prompt}`, conversationId: 'conv_1' };
        },
      },
    }
  );
  const { url } = await rt.companionApi.start();
  const headers = { Authorization: 'Bearer tok123', 'Content-Type': 'application/json' };

  try {
    // 1. Concurrent POST /orders burst: first gets 202, second immediately gets 409 (no race window)
    const [r1, r2] = await Promise.all([
      fetch(`${url}/orders`, { method: 'POST', headers, body: JSON.stringify({ prompt: 'First prompt', source: 'app' }) }),
      fetch(`${url}/orders`, { method: 'POST', headers, body: JSON.stringify({ prompt: 'Second prompt', source: 'app' }) }),
    ]);
    const statuses = [r1.status, r2.status].sort((a, b) => a - b);
    assert.deepEqual(statuses, [202, 409]);
    const createdJson = await (r1.status === 202 ? r1 : r2).json();
    const orderId = createdJson.order.id;

    // Reply also blocked with 409 while busy
    const blocked = await fetch(`${url}/orders/${orderId}/reply`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ text: 'Concurrent message' }),
    });
    assert.equal(blocked.status, 409);

    releaseRunner();
    for (let i = 0; i < 40; i++) {
      const st = await (await fetch(`${url}/orders/${orderId}`, { headers })).json();
      if (st.order.status === 'done') break;
      await new Promise((r) => setTimeout(r, 15));
    }

    // 2. /reply synchronously marks order as running
    const replyRes = await fetch(`${url}/orders/${orderId}/reply`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ text: 'Follow-up' }),
    });
    assert.equal(replyRes.status, 202);
    const replyJson = await replyRes.json();
    assert.equal(replyJson.order.status, 'running');
    for (let i = 0; i < 40; i++) {
      const st = await (await fetch(`${url}/orders/${orderId}`, { headers })).json();
      if (st.order.status === 'done' && st.order.messages.length >= 4) break;
      await new Promise((r) => setTimeout(r, 15));
    }

    // 3. /uploads + /orders/:id/edit-last resets conversationId/summary and attaches uploaded file
    const uploadRes = await fetch(`${url}/uploads`, {
      method: 'POST',
      headers,
      body: JSON.stringify({
        filename: 'note.txt',
        mimeType: 'text/plain',
        dataBase64: Buffer.from('hello file').toString('base64'),
      }),
    });
    assert.equal(uploadRes.status, 200);
    const uploadJson = await uploadRes.json();
    assert.equal(uploadJson.ok, true);
    assert.ok(fs.existsSync(uploadJson.path));

    const editedRes = await fetch(`${url}/orders/${orderId}/edit-last`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ text: 'Edited follow-up', attachments: [uploadJson] }),
    });
    assert.equal(editedRes.status, 202);
    const editedJson = await editedRes.json();
    assert.equal(editedJson.ok, true);
    assert.equal(editedJson.order.conversationId, null);
    assert.equal(editedJson.order.summary, '');
    assert.equal(editedJson.order.messages.length, 3);
    assert.match(editedJson.order.messages[2].text, /Edited follow-up/);
    assert.match(editedJson.order.messages[2].text, /note\.txt/);

    // 4. /skills toggle requires explicit boolean enabled
    const badToggle = await fetch(`${url}/skills/paila-room-eyes/toggle`, {
      method: 'POST',
      headers,
      body: JSON.stringify({}),
    });
    assert.equal(badToggle.status, 400);
  } finally {
    if (prevPailaHome === undefined) delete process.env.PAILA_HOME;
    else process.env.PAILA_HOME = prevPailaHome;
    await rt.telegramChannel.stop();
    await rt.companionApi.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('POST /orders/:id/cancel marks a running order cancelled and the finishing turn keeps it cancelled', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-cancel-'));
  const prevPailaHome = process.env.PAILA_HOME;
  process.env.PAILA_HOME = tmpDir;

  let releaseRunner;
  const runnerGate = new Promise((resolve) => { releaseRunner = resolve; });
  let runnerFinished = false;
  const cfg = loadConfig({ env: { PAILA_STATE_DIR: path.join(tmpDir, 'state'), PAILA_BRIDGE_TOKEN: 'tok123' } });
  const rt = createBrainRuntime(
    { ...cfg, companionApi: { host: '127.0.0.1', port: 0 }, telegram: { botToken: '', ownerChatId: '' } },
    {
      agyRunner: {
        async checkAvailable() { return { installed: true, loggedIn: true }; },
        async runPrompt(_prompt, { onProgress } = {}) {
          onProgress?.({ type: 'text', text: 'Half-streamed draft' });
          await runnerGate;
          onProgress?.({ type: 'step', label: 'Late tool step' });
          onProgress?.({ type: 'text', text: 'Late draft after cancel' });
          runnerFinished = true;
          return { ok: true, text: 'Late reply', summary: 'Late reply', conversationId: 'conv_c' };
        },
      },
    }
  );
  const { url } = await rt.companionApi.start();
  const headers = { Authorization: 'Bearer tok123', 'Content-Type': 'application/json' };

  try {
    const created = await (await fetch(`${url}/orders`, {
      method: 'POST', headers, body: JSON.stringify({ prompt: 'Long task', source: 'app' }),
    })).json();
    const orderId = created.order.id;

    const unauth = await fetch(`${url}/orders/${orderId}/cancel`, { method: 'POST' });
    assert.equal(unauth.status, 401);
    const missing = await fetch(`${url}/orders/nope/cancel`, { method: 'POST', headers, body: '{}' });
    assert.equal(missing.status, 404);

    // Wait briefly so the initial draft has been persisted before cancel.
    await new Promise((r) => setTimeout(r, 25));

    const cancelRes = await fetch(`${url}/orders/${orderId}/cancel`, { method: 'POST', headers, body: '{}' });
    assert.equal(cancelRes.status, 200);
    const cancelledOrder = (await cancelRes.json()).order;
    assert.equal(cancelledOrder.status, 'cancelled');
    assert.equal(cancelledOrder.messages.some((m) => m.role === 'assistant'), false);

    releaseRunner();
    for (let i = 0; i < 40 && !runnerFinished; i++) await new Promise((r) => setTimeout(r, 15));
    await new Promise((r) => setTimeout(r, 30));
    const after = (await (await fetch(`${url}/orders/${orderId}`, { headers })).json()).order;
    assert.equal(after.status, 'cancelled');
    assert.equal(after.messages.some((m) => m.role === 'assistant'), false);
    assert.equal(after.steps.some((s) => /Late tool step/.test(s.label)), false);

    // Cancelling a finished order is a no-op that returns it unchanged.
    const again = await (await fetch(`${url}/orders/${orderId}/cancel`, { method: 'POST', headers, body: '{}' })).json();
    assert.equal(again.order.status, 'cancelled');
  } finally {
    if (prevPailaHome === undefined) delete process.env.PAILA_HOME;
    else process.env.PAILA_HOME = prevPailaHome;
    await rt.telegramChannel.stop();
    await rt.companionApi.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('provision-adb.mjs CLI accepts standalone --adb-tunnel-apk with --dry-run', async () => {
  const { stdout } = await execFileAsync(
    process.execPath,
    ['provisioning/src/provision-adb.mjs', '--adb-tunnel-apk', '/tmp/adb-tunnel.apk', '--dry-run'],
    { cwd: path.resolve('.') }
  );
  const parsed = JSON.parse(stdout);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.actions.some((a) => a.label === 'install-adb-tunnel-apk'), true);
});

test('CompanionApiServer exposes /devops/status upgradeState and routes /devops/run and /devops/upgrade', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-api-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const seenCalls = [];
  let verifiedCalls = 0;
  const fakeUpgradeMgr = {
    getState: () => ({ channel: 'stable', pendingVerification: false }),
    markCurrentVerified: () => { verifiedCalls++; },
    checkAndUpgrade: async (opts) => {
      seenCalls.push(opts);
      return {
        channel: 'stable',
        currentCommit: 'abc1234',
        targetRef: 'origin/stable',
        targetCommit: 'abc1234',
        behind: 0,
        updated: false,
        rolledBack: false,
        decision: 'none',
        risk: '',
        reason: '',
        stagingTestsPassed: null,
        bossNotified: false,
        error: '',
      };
    },
  };

  const devops = new PailaDevOpsService({
    stateDir: path.join(tmpDir, 'state'),
    pailaHome: tmpDir,
    repoRoot: path.join(tmpDir, 'no-git'),
    mcpConfigPath: path.join(tmpDir, 'mcp.json'),
    upgradeManager: fakeUpgradeMgr,
  });

  const api = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'devops-tok',
    devopsService: devops,
  });
  const { url } = await api.start();
  t.after(() => api.stop());

  const headers = { Authorization: 'Bearer devops-tok', 'Content-Type': 'application/json' };
  const unauth = await fetch(`${url}/devops/upgrade`, { method: 'POST', body: '{}' });
  assert.equal(unauth.status, 401);

  const st = await (await fetch(`${url}/devops/status`, { headers })).json();
  assert.equal(st.ok, true);
  assert.equal(st.upgradeState.channel, 'stable');

  const runRes = await (await fetch(`${url}/devops/run`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ applyUpdates: true, forceUpgrade: true, pruneArtifacts: false }),
  })).json();
  assert.equal(runRes.ok, true);
  assert.equal(seenCalls[0].applyUpdates, true);
  assert.equal(seenCalls[0].force, true);

  const upgRes = await (await fetch(`${url}/devops/upgrade`, {
    method: 'POST',
    headers,
    body: JSON.stringify({}),
  })).json();
  assert.equal(upgRes.ok, true);
  assert.equal(seenCalls[1].applyUpdates, true);
  assert.equal(seenCalls[1].force, true);

  const noForceRes = await (await fetch(`${url}/devops/upgrade`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ force: false }),
  })).json();
  assert.equal(noForceRes.ok, true);
  assert.equal(seenCalls[2].force, false);
  assert.equal(verifiedCalls, 3);
});

test('PailaDevOpsService and ModeController use LiHV-safe default voltage thresholds and surface onUpgradeApplied outcomes', async (t) => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-lihv-'));
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }));
  const stateDir = path.join(tmpRoot, 'state');

  assert.equal(DEFAULT_CONFIG.mode.chargeCapAlertPct, 90);
  assert.equal(DEFAULT_CONFIG.mode.batteryHighMv, 4480);
  assert.equal(DEFAULT_CONFIG.mode.batteryOverMaxMv, 4550);

  // ModeController default LiHV boundaries (Boox charges up to ~4457 mV)
  const mc = new ModeController();
  const t0 = 1_700_000_000_000;
  assert.equal(mc.evaluate({ batteryPct: 85, batteryVoltageMv: 4457, charging: true }, { nowMs: t0 }).alerts.some((a) => a.code === 'charge_cap_warning'), false);
  assert.equal(mc.evaluate({ batteryPct: 90, batteryVoltageMv: 4457, charging: true }, { nowMs: t0 }).alerts.some((a) => a.code === 'charge_cap_warning'), true);
  assert.equal(mc.evaluate({ batteryPct: 90, batteryVoltageMv: 4480, charging: false }, { nowMs: t0 }).alerts.some((a) => a.code === 'battery_overvoltage'), false);
  assert.equal(mc.evaluate({ batteryPct: 90, batteryVoltageMv: 4481, charging: false }, { nowMs: t0 }).alerts.some((a) => a.code === 'battery_overvoltage' && a.severity === 'medium'), true);
  assert.equal(mc.evaluate({ batteryPct: 90, batteryVoltageMv: 4550, charging: true }, { nowMs: t0 }).alerts.some((a) => a.code === 'battery_overvoltage'), false);
  assert.equal(mc.evaluate({ batteryPct: 90, batteryVoltageMv: 4551, charging: true }, { nowMs: t0 }).alerts.some((a) => a.code === 'battery_overvoltage' && a.severity === 'high'), true);

  let verifiedCount = 0;
  const makeDevops = ({ batteryVoltageMv, charging, updated = false, onUpgradeApplied = null }) => new PailaDevOpsService({
    stateDir,
    pailaHome: tmpRoot,
    mcpConfigPath: path.join(tmpRoot, 'mcp.json'),
    onUpgradeApplied,
    bridgeClient: {
      health: async () => ({ ok: true }),
      callTool: async () => ({
        ok: true,
        data: { batteryPct: 91, batteryVoltageMv, batteryTempC: 21.2, charging },
      }),
    },
    upgradeManager: {
      getState: () => ({ channel: 'main', pendingVerification: false }),
      markCurrentVerified: () => { verifiedCount += 1; },
      checkAndUpgrade: async () => ({
        channel: 'main',
        currentCommit: 'abcdef1',
        previousCommit: '1234567',
        behind: 0,
        updated,
        rolledBack: false,
        decision: updated ? 'install' : 'none',
        risk: updated ? 'low' : '',
        reason: updated ? 'ok' : '',
      }),
    },
  });

  // PailaDevOpsService default LiHV boundaries + battery warnings do not block markCurrentVerified
  assert.deepEqual((await makeDevops({ batteryVoltageMv: 4457, charging: true }).runCheck({ applyUpdates: false, pruneArtifacts: false })).warnings, []);
  assert.deepEqual((await makeDevops({ batteryVoltageMv: 4480, charging: false }).runCheck({ applyUpdates: false, pruneArtifacts: false })).warnings, []);
  const beforeWarnVerify = verifiedCount;
  assert.ok((await makeDevops({ batteryVoltageMv: 4481, charging: false }).runCheck({ applyUpdates: false, pruneArtifacts: false })).warnings.some((w) => w.includes('High battery voltage (4481 mV, unplugged)')));
  assert.equal(verifiedCount, beforeWarnVerify + 1);
  assert.deepEqual((await makeDevops({ batteryVoltageMv: 4550, charging: true }).runCheck({ applyUpdates: false, pruneArtifacts: false })).warnings, []);
  assert.ok((await makeDevops({ batteryVoltageMv: 4551, charging: true }).runCheck({ applyUpdates: false, pruneArtifacts: false })).warnings.some((w) => w.includes('High battery voltage (4551 mV, charging)')));

  // Successful onUpgradeApplied callback
  let upgradedSoftware = null;
  const devops = makeDevops({ batteryVoltageMv: 4310, charging: false, updated: true });
  devops.setOnUpgradeApplied(async (sw) => { upgradedSoftware = sw; });
  const report = await devops.runCheck({ applyUpdates: true, pruneArtifacts: false });
  assert.equal(report.ok, true);
  assert.deepEqual(report.warnings, []);
  assert.equal(upgradedSoftware?.currentCommit, 'abcdef1');

  // Missing callback emits recommendation
  const noCbReport = await makeDevops({ batteryVoltageMv: 4310, charging: false, updated: true }).runCheck({ applyUpdates: true, pruneArtifacts: false });
  assert.ok(noCbReport.recommendations.some((r) => r.includes('Restart Brain daemon')));

  // Failing callback is surfaced in report warnings and persisted report
  const failingReport = await makeDevops({
    batteryVoltageMv: 4310,
    charging: false,
    updated: true,
    onUpgradeApplied: async () => { throw new Error('restart boom'); },
  }).runCheck({ applyUpdates: true, pruneArtifacts: false });
  assert.equal(failingReport.ok, false);
  assert.ok(failingReport.warnings.some((w) => w.includes('restart callback failed: restart boom')));
  const persisted = JSON.parse(fs.readFileSync(path.join(stateDir, 'devops-report.json'), 'utf8'));
  assert.equal(persisted.ok, false);
  assert.ok(persisted.warnings.some((w) => w.includes('restart boom')));
});

test('TelegramChannel #pollLoop absorbs brief transient ECONNRESET blips and throttles persistent errors', async (t) => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tg-throttle-'));
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }));

  const errReset = Object.assign(new TypeError('fetch failed'), { cause: { code: 'ECONNRESET' } });
  const errDns = Object.assign(new TypeError('fetch failed'), { cause: { code: 'ENOTFOUND' } });
  // 2 transient blips + recovery (silent), then 4 consecutive ECONNRESET (logs on 3rd, suppresses 4th),
  // then 2 ENOTFOUND (logs 1st immediately, suppresses 2nd), then recovery.
  const sequence = [errReset, errReset, 'ok1', errReset, errReset, errReset, errReset, errDns, errDns, 'ok2'];
  let idx = 0;

  const tg = new TelegramChannel({
    botToken: '123456:TEST_TOKEN',
    ownerChatId: '42',
    stateDir: tmpRoot,
    fetchFn: async () => ({ ok: true, status: 200, json: async () => ({ ok: true, result: [] }) }),
  });

  let stopResolve;
  const done = new Promise((r) => { stopResolve = r; });
  tg.pollOnce = async () => {
    const next = sequence[idx++];
    if (next === 'ok1') return [];
    if (next === 'ok2' || next === undefined) {
      stopResolve();
      return [];
    }
    throw next;
  };

  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  const logged = [];
  const infos = [];
  tg.start({ onError: (err) => logged.push(err), onInfo: (msg) => infos.push(msg) });

  for (let i = 0; i < 12; i++) {
    await new Promise((r) => setImmediate(r));
    await new Promise((r) => setImmediate(r));
    t.mock.timers.tick(65_000);
  }
  await done;
  await tg.stop();
  t.mock.timers.reset();

  // Expect: (1) errReset on 3rd consecutive failure, (2) summary for 1 suppressed ECONNRESET, (3) original errDns untouched
  assert.equal(logged.length, 3);
  assert.equal(logged[0], errReset);
  assert.match(logged[1].message, /suppressed 1 repeated.*ECONNRESET/);
  assert.equal(logged[2], errDns);
  assert.equal(logged[2].message, 'fetch failed');
  assert.equal(infos.length, 1);
  assert.match(infos[0], /recovered after 1 suppressed.*ENOTFOUND/);
});

test('PailaDevOpsService forwards deviceContext.bridgeApi and recommends update on running mismatch', async (t) => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-compat-'));
  t.after(() => fs.rmSync(tmpRoot, { recursive: true, force: true }));
  const stateDir = path.join(tmpRoot, 'state');
  const repoDir = path.join(tmpRoot, 'repo');
  fs.mkdirSync(repoDir, { recursive: true });
  fs.writeFileSync(
    path.join(repoDir, 'compat.json'),
    JSON.stringify({ brainApi: 2, minBrainApi: 0, bridgeApi: 2, minBridgeApi: 2 })
  );

  const seenContexts = [];
  const makeSvc = (healthFn) => new PailaDevOpsService({
    stateDir,
    pailaHome: tmpRoot,
    repoRoot: repoDir,
    mcpConfigPath: path.join(tmpRoot, 'mcp.json'),
    bridgeClient: {
      health: healthFn,
      callTool: async () => ({ ok: true, data: { batteryPct: 85, charging: true } }),
    },
    upgradeManager: {
      getState: () => ({ channel: 'main' }),
      markCurrentVerified: () => {},
      checkAndUpgrade: async (opts) => {
        seenContexts.push(opts.deviceContext);
        return { channel: 'main', currentCommit: 'abc', behind: 0, updated: false, rolledBack: false, decision: 'none' };
      },
    },
  });

  // 1. apiLevel present and below minBridgeApi -> bridgeApi=1 and recommendation added
  const r1 = await makeSvc(async () => ({ ok: true, apiLevel: 1 })).runCheck({ applyUpdates: false, pruneArtifacts: false });
  assert.equal(seenContexts[0].bridgeApi, 1);
  assert.ok(r1.recommendations.some((m) => /too old/i.test(m)));

  // 2. health ok without apiLevel -> bridgeApi=0 and recommendation added
  const r2 = await makeSvc(async () => ({ ok: true })).runCheck({ applyUpdates: false, pruneArtifacts: false });
  assert.equal(seenContexts[1].bridgeApi, 0);
  assert.ok(r2.recommendations.some((m) => /too old/i.test(m)));

  // 3. bridge unreachable -> bridgeApi=null
  const r3 = await makeSvc(async () => { throw new Error('ECONNREFUSED'); }).runCheck({ applyUpdates: false, pruneArtifacts: false });
  assert.equal(seenContexts[2].bridgeApi, null);
  assert.ok(r3.warnings.some((w) => /Bridge unreachable/.test(w)));
});
