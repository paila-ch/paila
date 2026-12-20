import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  UiProfileStore,
  sanitizePinnedActions,
  MAX_PINNED_ACTIONS,
  MAX_PINNED_LABEL_CHARS,
  MAX_PINNED_PROMPT_CHARS,
} from '../brain/src/ui-profile-store.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { createBrainRuntime } from '../brain/src/index.mjs';
import { loadConfig } from '../brain/src/config.mjs';

function makeTmpDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'paila-ui-profile-test-'));
}

function makeFakeTelegramFetch() {
  const calls = [];
  const fetchFn = async (url, init = {}) => {
    const body = init.body ? JSON.parse(init.body) : null;
    calls.push({ url: String(url), method: init.method || 'GET', body });
    return {
      ok: true,
      status: 200,
      async json() {
        return { ok: true, result: { message_id: calls.length } };
      },
    };
  };
  return { fetchFn, calls };
}

test('UiProfileStore persists atomically (0600), validates inputs, and sanitizes pinnedActions', () => {
  const dir = makeTmpDir();
  try {
    const store = new UiProfileStore({ stateDir: dir }).load();
    assert.deepEqual(store.getProfile(), {
      profile: 'standard',
      theme: 'auto',
      pinnedActions: [],
      updatedAt: 0,
    });

    const updated = store.update(
      {
        profile: 'SIMPLE',
        theme: 'AMBER_NIGHT',
        pinnedActions: [
          { label: '  \u202E ', prompt: 'dropped because label is empty' },
          { label: 'Wetter\nheute\u202E\u0085', prompt: 'Wie wird das Wetter\t\u0007\u009b heute?' },
          { label: 'L'.repeat(50), prompt: 'P'.repeat(400) },
          { label: 'Termine', prompt: 'Was steht heute im Kalender?' },
          { label: 'Extra fourth', prompt: 'Must be dropped by max-3 cap' },
        ],
      },
      { nowMs: 1_700_000_000_000 }
    );

    assert.equal(updated.profile, 'simple');
    assert.equal(updated.theme, 'amber_night');
    assert.equal(updated.updatedAt, 1_700_000_000_000);
    assert.equal(updated.pinnedActions.length, MAX_PINNED_ACTIONS);
    assert.deepEqual(updated.pinnedActions[0], {
      label: 'Wetter heute',
      prompt: 'Wie wird das Wetter heute?',
    });
    assert.equal(updated.pinnedActions[1].label.length, MAX_PINNED_LABEL_CHARS);
    assert.equal(updated.pinnedActions[1].prompt.length, MAX_PINNED_PROMPT_CHARS);
    assert.equal(updated.pinnedActions[2].label, 'Termine');

    const mode = fs.statSync(store.filePath).mode & 0o777;
    assert.equal(mode, 0o600);

    const reloaded = new UiProfileStore({ stateDir: dir }).load();
    assert.deepEqual(reloaded.getProfile(), updated);

    assert.throws(() => reloaded.update({ profile: 'kiosk' }), /Invalid profile/);
    assert.throws(() => reloaded.update({ theme: 'neon_pink' }), /Invalid theme/);
    assert.throws(() => reloaded.update({ pinnedActions: 'not-an-array' }), /must be an array/);
    assert.throws(() => reloaded.update({}), /At least one of/);

    // Monotonic updatedAt even if clock steps backward, and pinnedActions can be cleared
    const cleared = reloaded.update({ pinnedActions: [] }, { nowMs: 1_600_000_000_000 });
    assert.deepEqual(cleared.pinnedActions, []);
    assert.equal(cleared.updatedAt, updated.updatedAt + 1);

    // Non-numeric updatedAt in persisted file falls back to 0 instead of coercing booleans
    fs.writeFileSync(reloaded.filePath, JSON.stringify({ profile: 'simple', theme: 'night', updatedAt: true }));
    const coerced = new UiProfileStore({ stateDir: dir }).load();
    assert.equal(coerced.getProfile().updatedAt, 0);
    assert.equal(coerced.getProfile().profile, 'simple');
    assert.equal(coerced.getProfile().theme, 'night');

    // sanitizePinnedActions standalone safety check
    assert.deepEqual(sanitizePinnedActions(null), []);

    // An emoji split by the length cap is dropped instead of leaving a lone surrogate
    const [cut] = sanitizePinnedActions([{ label: `${'L'.repeat(MAX_PINNED_LABEL_CHARS - 1)}📞`, prompt: 'Ruf an' }]);
    assert.equal(cut.label, 'L'.repeat(MAX_PINNED_LABEL_CHARS - 1));
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('UiProfileStore keeps its state and the API answers 500 when the profile cannot be saved', async () => {
  const dir = makeTmpDir();
  // A regular file in place of the state dir makes every save fail, even as root.
  const blocked = path.join(dir, 'blocked');
  fs.writeFileSync(blocked, '');
  const uiProfileStore = new UiProfileStore({ stateDir: blocked }).load();
  const server = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'secret-ui-token',
    uiProfileStore,
  });
  try {
    assert.throws(() => uiProfileStore.update({ profile: 'simple' }));
    assert.equal(uiProfileStore.getProfile().profile, 'standard');
    assert.equal(uiProfileStore.getProfile().updatedAt, 0);

    const { url } = await server.start();
    const res = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: { Authorization: 'Bearer secret-ui-token', 'Content-Type': 'application/json' },
      body: JSON.stringify({ profile: 'simple' }),
    });
    assert.equal(res.status, 500);
    assert.deepEqual(await res.json(), { ok: false, error: 'Could not save UI profile' });
  } finally {
    await server.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('CompanionApiServer GET/POST /ui-profile enforces Bearer auth and validation', async () => {
  const dir = makeTmpDir();
  const uiProfileStore = new UiProfileStore({ stateDir: dir }).load();
  const server = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'secret-ui-token',
    uiProfileStore,
  });

  try {
    const { url } = await server.start();

    // Unauthenticated requests rejected, for reads and writes
    const unauthPost = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ profile: 'simple' }),
    });
    assert.equal(unauthPost.status, 401);
    assert.equal(uiProfileStore.getProfile().profile, 'standard');

    const unauth = await fetch(`${url}/ui-profile`);
    assert.equal(unauth.status, 401);

    const wrongAuth = await fetch(`${url}/ui-profile`, {
      headers: { Authorization: 'Bearer wrong-token' },
    });
    assert.equal(wrongAuth.status, 401);

    const authHeaders = {
      Authorization: 'Bearer secret-ui-token',
      'Content-Type': 'application/json',
    };

    // Initial GET returns defaults
    const get1 = await fetch(`${url}/ui-profile`, { headers: authHeaders });
    assert.equal(get1.status, 200);
    const body1 = await get1.json();
    assert.equal(body1.ok, true);
    assert.equal(body1.uiProfile.profile, 'standard');
    assert.equal(body1.uiProfile.theme, 'auto');
    assert.deepEqual(body1.uiProfile.pinnedActions, []);

    // POST updates profile, theme, and pinnedActions
    const post1 = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({
        profile: 'simple',
        theme: 'warm_day',
        pinnedActions: [
          { label: 'Anrufen', prompt: 'Rufe Anna an' },
          { label: 'Wetter', prompt: 'Wie ist das Wetter?' },
          { label: 'Musik', prompt: 'Spiele Radio SRF 1' },
          { label: 'Vierte', prompt: 'Wird verworfen' },
        ],
      }),
    });
    assert.equal(post1.status, 200);
    const body2 = await post1.json();
    assert.equal(body2.ok, true);
    assert.equal(body2.uiProfile.profile, 'simple');
    assert.equal(body2.uiProfile.theme, 'warm_day');
    assert.equal(body2.uiProfile.pinnedActions.length, 3);
    assert.ok(body2.uiProfile.updatedAt > 0);

    // Invalid payloads rejected with 400
    const badProfile = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ profile: 'expert' }),
    });
    assert.equal(badProfile.status, 400);

    const badTheme = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ theme: 'rainbow' }),
    });
    assert.equal(badTheme.status, 400);

    const badPinned = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ pinnedActions: { label: 'x', prompt: 'y' } }),
    });
    assert.equal(badPinned.status, 400);

    const emptyPost = await fetch(`${url}/ui-profile`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({}),
    });
    assert.equal(emptyPost.status, 400);
  } finally {
    await server.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('Telegram /mode and /theme commands are owner-only and update UiProfileStore', async () => {
  const dir = makeTmpDir();
  const { fetchFn, calls } = makeFakeTelegramFetch();
  const cfg = loadConfig({
    env: {
      PAILA_STATE_DIR: dir,
      PAILA_BRIDGE_TOKEN: 'bridge-tok',
      PAILA_TELEGRAM_BOT_TOKEN: '123456:ABCDEF_test_token_12345678901234567890',
      PAILA_TELEGRAM_OWNER_CHAT_ID: '10001',
      PAILA_TELEGRAM_HELPERS: '20002:Anna',
    },
  });
  const runtime = createBrainRuntime(cfg, {
    fetchFn,
    httpRunner: {
      isConfigured: () => false,
      getStatus: () => ({ configured: false, provider: 'gemini', model: '', endpoint: '' }),
    },
  });

  try {
    // Owner sets mode to simple
    const resMode = await runtime.telegramChannel.handleUpdate({
      update_id: 1,
      message: { chat: { id: 10001 }, text: '/mode simple' },
    });
    assert.equal(resMode.accepted, true);
    assert.equal(resMode.command, 'mode_set');
    assert.equal(runtime.uiProfileStore.getProfile().profile, 'simple');

    // Owner sets theme to amber_night
    const resTheme = await runtime.telegramChannel.handleUpdate({
      update_id: 2,
      message: { chat: { id: 10001 }, text: '/theme amber_night' },
    });
    assert.equal(resTheme.accepted, true);
    assert.equal(resTheme.command, 'theme_set');
    assert.equal(runtime.uiProfileStore.getProfile().theme, 'amber_night');

    // Invalid args return usage error and do NOT create an order or mutate state
    const badMode = await runtime.telegramChannel.handleUpdate({
      update_id: 3,
      message: { chat: { id: 10001 }, text: '/mode simple extra' },
    });
    assert.equal(badMode.accepted, false);
    assert.equal(badMode.reason, 'invalid_mode_arg');
    assert.equal(runtime.orderStore.listOrders({ limit: 10 }).length, 0);

    const badTheme = await runtime.telegramChannel.handleUpdate({
      update_id: 4,
      message: { chat: { id: 10001 }, text: '/theme ultraviolet' },
    });
    assert.equal(badTheme.accepted, false);
    assert.equal(badTheme.reason, 'invalid_theme_arg');
    assert.equal(runtime.uiProfileStore.getProfile().theme, 'amber_night');

    // Querying current mode/theme works
    const getMode = await runtime.telegramChannel.handleUpdate({
      update_id: 5,
      message: { chat: { id: 10001 }, text: '/mode' },
    });
    assert.equal(getMode.accepted, true);
    assert.equal(getMode.command, 'mode_get');
    assert.match(calls.at(-1).body.text, /Current UI mode: simple/);

    const getTheme = await runtime.telegramChannel.handleUpdate({
      update_id: 6,
      message: { chat: { id: 10001 }, text: '/theme' },
    });
    assert.equal(getTheme.accepted, true);
    assert.equal(getTheme.command, 'theme_get');
    assert.match(calls.at(-1).body.text, /Current theme: amber_night/);

    // Unauthorized stranger cannot run /mode or /theme
    const stranger = await runtime.telegramChannel.handleUpdate({
      update_id: 7,
      message: { chat: { id: 99999 }, text: '/mode standard' },
    });
    assert.equal(stranger.accepted, false);
    assert.equal(stranger.reason, 'unauthorized_chat');
    assert.equal(runtime.uiProfileStore.getProfile().profile, 'simple');

    // Helper cannot run /mode or /theme to bypass owner control
    const helperAttempt = await runtime.telegramChannel.handleUpdate({
      update_id: 8,
      message: { chat: { id: 20002 }, text: '/mode standard' },
    });
    assert.equal(helperAttempt.role, 'helper');
    assert.equal(runtime.uiProfileStore.getProfile().profile, 'simple');
    assert.equal(runtime.uiProfileStore.getProfile().theme, 'amber_night');

    // A failed save is reported without leaking the filesystem error (state path) to Telegram
    fs.rmSync(runtime.uiProfileStore.filePath);
    fs.mkdirSync(runtime.uiProfileStore.filePath);
    const failedSave = await runtime.telegramChannel.handleUpdate({
      update_id: 9,
      message: { chat: { id: 10001 }, text: '/mode standard' },
    });
    assert.equal(failedSave.reason, 'mode_update_failed');
    assert.equal(calls.at(-1).body.text, 'Could not save UI profile');
    assert.equal(runtime.uiProfileStore.getProfile().profile, 'simple');
  } finally {
    await runtime.telegramChannel.stop();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
