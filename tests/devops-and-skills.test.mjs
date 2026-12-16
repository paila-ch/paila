import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { PailaDevOpsService } from '../brain/src/devops-service.mjs';
import { PailaSkillManager, PAILA_SKILL_CATALOG } from '../brain/src/skill-manager.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';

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

    const variantOn = mgr.setVariantEnabled('care', true);
    assert.equal(variantOn.ok, true);
    assert.ok(fs.lstatSync(path.join(activeDir, 'paila-letter-reader')).isSymbolicLink());
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PailaDevOpsService prunes stale captures and writes report', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-devops-'));
  const stateDir = path.join(tmpDir, 'state');
  const capturesDir = path.join(tmpDir, 'captures');
  fs.mkdirSync(capturesDir, { recursive: true });
  const oldFile = path.join(capturesDir, 'old.jpg');
  fs.writeFileSync(oldFile, Buffer.alloc(4096, 1));
  const oldTime = new Date(Date.now() - 10 * 24 * 60 * 60 * 1000);
  fs.utimesSync(oldFile, oldTime, oldTime);

  try {
    const devops = new PailaDevOpsService({
      stateDir,
      pailaHome: tmpDir,
      repoRoot: tmpDir, // no .git
      bridgeClient: {
        async health() { return { ok: true }; },
        async callTool() { return { ok: true, batteryPct: 82, charging: false }; },
      },
    });
    const report = await devops.runCheck({ applyUpdates: false, pruneArtifacts: true });
    assert.equal(report.ok, true);
    assert.equal(report.bridgeOk, true);
    assert.equal(report.batteryPct, 82);
    assert.ok(report.bytesFreed >= 4096);
    assert.equal(fs.existsSync(oldFile), false);
    assert.ok(fs.existsSync(path.join(stateDir, 'devops-report.json')));
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('OrderStore.editLastUserMessage and CompanionApiServer single-flight 409 lock', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-lock-'));
  const store = new OrderStore({ stateDir: tmpDir });
  const order = store.createOrder({ prompt: 'First prompt', source: 'app' });
  store.appendMessage(order.id, { role: 'assistant', text: 'First reply' });

  let busy = true;
  const api = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'tok123',
    orderStore: store,
    isOrderBusy: () => busy,
  });
  const { url } = await api.start();

  try {
    // 1. Blocked with 409 while busy
    const blocked = await fetch(`${url}/orders/${order.id}/reply`, {
      method: 'POST',
      headers: { Authorization: 'Bearer tok123', 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: 'Concurrent message' }),
    });
    assert.equal(blocked.status, 409);

    // 2. Edit last prompt succeeds once idle
    busy = false;
    const editedRes = await fetch(`${url}/orders/${order.id}/edit-last`, {
      method: 'POST',
      headers: { Authorization: 'Bearer tok123', 'Content-Type': 'application/json' },
      body: JSON.stringify({ text: 'Edited first prompt' }),
    });
    assert.equal(editedRes.status, 202);
    const editedJson = await editedRes.json();
    assert.equal(editedJson.ok, true);
    assert.equal(editedJson.order.messages.length, 1);
    assert.equal(editedJson.order.messages[0].text, 'Edited first prompt');
    assert.equal(editedJson.order.title, 'Edited first prompt');
  } finally {
    await api.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
