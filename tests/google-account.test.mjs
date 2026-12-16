import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { GoogleAccountManager, GOOGLE_FULL_SCOPES, GOOGLE_SIGNUP_URL } from '../brain/src/google-account.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';

function mkJsonResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() { return body; },
  };
}

test('GoogleAccountManager falls back to consumer signup URL when OAuth client is not configured', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-'));
  try {
    const mgr = new GoogleAccountManager({ stateDir: tmpDir });
    const status = mgr.getStatus();
    assert.equal(status.connected, false);
    assert.equal(status.oauthConfigured, false);

    const start = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    assert.equal(start.mode, 'signup_only');
    assert.equal(start.authUrl, GOOGLE_SIGNUP_URL);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('GoogleAccountManager completes PKCE OAuth flow, discovers email, refreshes tokens, and disconnects', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-'));
  let nowMs = 1_700_000_000_000;
  const calls = [];
  const fetchFn = async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', body: init?.body || '' });
    if (url.includes('oauth2.googleapis.com/token')) {
      const params = new URLSearchParams(init.body);
      if (params.get('grant_type') === 'authorization_code') {
        assert.equal(params.get('client_id'), 'test-client-id');
        assert.equal(params.get('client_secret'), 'test-client-secret');
        assert.ok(params.get('code_verifier'));
        return mkJsonResponse({
          access_token: 'access-1',
          refresh_token: 'refresh-1',
          expires_in: 3600,
          scope: GOOGLE_FULL_SCOPES.join(' '),
        });
      }
      if (params.get('grant_type') === 'refresh_token') {
        assert.equal(params.get('refresh_token'), 'refresh-1');
        return mkJsonResponse({
          access_token: 'access-2',
          expires_in: 3600,
        });
      }
    }
    if (url.includes('openidconnect.googleapis.com/v1/userinfo')) {
      return mkJsonResponse({
        sub: '12345',
        email: 'paila.bot@gmail.com',
        name: 'PAILA Bot',
      });
    }
    if (url.includes('oauth2.googleapis.com/revoke')) {
      return mkJsonResponse({}, 200);
    }
    return mkJsonResponse({ error: 'unexpected_url' }, 404);
  };

  try {
    const mgr = new GoogleAccountManager({
      stateDir: tmpDir,
      clientId: 'test-client-id',
      clientSecret: 'test-client-secret',
      fetchFn,
      nowFn: () => nowMs,
    });

    const start = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    assert.equal(start.mode, 'oauth');
    assert.equal(start.oauthConfigured, true);
    const authUrl = new URL(start.authUrl);
    assert.equal(authUrl.searchParams.get('client_id'), 'test-client-id');
    assert.equal(authUrl.searchParams.get('access_type'), 'offline');
    assert.equal(authUrl.searchParams.get('prompt'), 'select_account consent');
    assert.equal(authUrl.searchParams.get('code_challenge_method'), 'S256');
    assert.ok(authUrl.searchParams.get('scope').includes('https://mail.google.com/'));

    const res = await mgr.handleCallback({ code: 'auth-code-123', state: start.state });
    assert.equal(res.ok, true);
    assert.equal(res.account.connected, true);
    assert.equal(res.account.email, 'paila.bot@gmail.com');
    assert.deepEqual(res.account.scopes, ['Gmail', 'Calendar', 'Drive', 'Contacts', 'Tasks']);

    // Replay of consumed state must be rejected.
    const replay = await mgr.handleCallback({ code: 'auth-code-123', state: start.state });
    assert.equal(replay.ok, false);
    assert.equal(replay.status, 400);

    // Token is valid before expiry, then auto-refreshes after expiry.
    assert.equal(await mgr.getAccessToken(), 'access-1');
    nowMs += 3600 * 1000;
    assert.equal(await mgr.getAccessToken(), 'access-2');

    // Disconnect revokes and removes local file.
    const after = await mgr.disconnect();
    assert.equal(after.connected, false);
    assert.equal(after.email, '');
    assert.equal(fs.existsSync(mgr.accountFile), false);
    assert.ok(calls.some((c) => c.url.includes('/revoke')));
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('CompanionApiServer exposes /setup/google/start, unauthenticated state-verified callback, and /setup/status', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-api-'));
  const fetchFn = async (url) => {
    if (url.includes('oauth2.googleapis.com/token')) {
      return mkJsonResponse({
        access_token: 'tok-abc',
        refresh_token: 'ref-abc',
        expires_in: 3600,
        scope: GOOGLE_FULL_SCOPES.join(' '),
      });
    }
    if (url.includes('userinfo')) {
      return mkJsonResponse({ email: 'paila.home@gmail.com', name: 'PAILA Home' });
    }
    return mkJsonResponse({}, 200);
  };

  const googleAccount = new GoogleAccountManager({
    stateDir: tmpDir,
    clientId: 'cid-1',
    clientSecret: 'csec-1',
    fetchFn,
  });
  const server = new CompanionApiServer({
    port: 0,
    bridgeToken: 'secret-token',
    googleAccount,
  });

  try {
    const { url } = await server.start();
    const authHeaders = { Authorization: 'Bearer secret-token', 'Content-Type': 'application/json' };

    // /setup/google/start requires bearer auth.
    const unauth = await fetch(`${url}/setup/google/start`, { method: 'POST' });
    assert.equal(unauth.status, 401);

    const startRes = await fetch(`${url}/setup/google/start`, { method: 'POST', headers: authHeaders, body: '{}' });
    assert.equal(startRes.status, 200);
    const startJson = await startRes.json();
    assert.equal(startJson.ok, true);
    assert.equal(startJson.googleAuth.mode, 'oauth');
    const state = new URL(startJson.googleAuth.authUrl).searchParams.get('state');
    assert.ok(state);

    // Browser callback works without Bearer header, gated by single-use state.
    const cbRes = await fetch(`${url}/setup/google/callback?code=mycode&state=${encodeURIComponent(state)}`);
    assert.equal(cbRes.status, 200);
    const html = await cbRes.text();
    assert.ok(html.includes('paila.home@gmail.com'));

    // /setup/status now reports connected Google account.
    const statusRes = await fetch(`${url}/setup/status`, { headers: authHeaders });
    const statusJson = await statusRes.json();
    assert.equal(statusJson.googleAccount.connected, true);
    assert.equal(statusJson.googleAccount.email, 'paila.home@gmail.com');
  } finally {
    await server.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
