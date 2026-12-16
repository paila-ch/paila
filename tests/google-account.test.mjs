import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { GoogleAccountManager, GOOGLE_FULL_SCOPES, GOOGLE_SIGNUP_URL } from '../brain/src/google-account.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';
import { loadConfig, redactConfig } from '../brain/src/config.mjs';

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
    assert.equal(authUrl.searchParams.get('include_granted_scopes'), null);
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

    // /setup/google/disconnect revokes and clears connected Google account.
    const discRes = await fetch(`${url}/setup/google/disconnect`, { method: 'POST', headers: authHeaders, body: '{}' });
    assert.equal(discRes.status, 200);
    const discJson = await discRes.json();
    assert.equal(discJson.ok, true);
    assert.equal(discJson.googleAccount.connected, false);
  } finally {
    await server.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('GoogleAccountManager preserves pending capacity, consumes state on error, rejects unverified error spoofing, and persists mode 0600', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-sec-'));
  try {
    const mgr = new GoogleAccountManager({
      stateDir: tmpDir,
      clientId: 'cid-initial',
      clientSecret: 'csec-initial',
      fetchFn: async (url) => {
        if (url.includes('/token')) {
          return mkJsonResponse({ access_token: 'tok-1', refresh_token: 'ref-1', expires_in: 3600 });
        }
        return mkJsonResponse({ email: '<script>alert(1)</script>@gmail.com' });
      },
    });

    // configureClient overrides initial clientId immediately and writes mode 0600 file.
    const configured = mgr.configureClient({ clientId: 'cid-updated', clientSecret: 'csec-updated' });
    assert.equal(configured.oauthConfigured, true);
    assert.equal(fs.statSync(mgr.clientFile).mode & 0o777, 0o600);

    // 8 pending states fit without callback evicting the 1st valid state.
    const starts = [];
    for (let i = 0; i < 8; i++) {
      starts.push(mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' }));
    }
    assert.equal(new URL(starts[0].authUrl).searchParams.get('client_id'), 'cid-updated');

    // Unauthenticated error without valid state must not reflect spoofed error text.
    const spoofed = await mgr.handleCallback({ error: 'spoofed-phish-msg' });
    assert.equal(spoofed.ok, false);
    assert.equal(spoofed.status, 400);
    assert.equal(spoofed.error.includes('spoofed-phish-msg'), false);

    // Valid state with OAuth error consumes that state so it cannot be replayed.
    const cancelled = await mgr.handleCallback({ error: 'access_denied', state: starts[1].state });
    assert.equal(cancelled.ok, false);
    assert.match(cancelled.error, /access_denied/);
    const afterCancel = await mgr.handleCallback({ code: 'abc', state: starts[1].state });
    assert.equal(afterCancel.ok, false);
    assert.match(afterCancel.error, /expired or already used/);

    // First of 8 pending states still succeeds and escapes HTML safely.
    const ok = await mgr.handleCallback({ code: 'code-0', state: starts[0].state });
    assert.equal(ok.ok, true);
    assert.equal(fs.statSync(mgr.accountFile).mode & 0o777, 0o600);
    const html = mgr.renderCallbackHtml(ok);
    assert.equal(html.includes('<script>'), false);
    assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;@gmail.com'));
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('GoogleAccountManager deduplicates refresh, persists rotated refresh_token, prevents disconnect resurrection race, and rejects expired token without refresh_token', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-race-'));
  let nowMs = 1_700_000_000_000;
  let refreshCalls = 0;
  let resolveRefresh;
  let refreshStarted = new Promise((r) => { resolveRefresh = r; });
  let releaseRefresh;
  let gateRefresh = new Promise((r) => { releaseRefresh = r; });

  const fetchFn = async (url, init) => {
    if (url.includes('/token')) {
      const params = new URLSearchParams(init.body);
      if (params.get('grant_type') === 'authorization_code') {
        return mkJsonResponse({ access_token: 'acc-1', refresh_token: 'ref-1', expires_in: 60 });
      }
      if (params.get('grant_type') === 'refresh_token') {
        refreshCalls++;
        resolveRefresh();
        await gateRefresh;
        return mkJsonResponse({ access_token: 'acc-2', refresh_token: 'ref-rotated', expires_in: 3600 });
      }
    }
    if (url.includes('/userinfo')) {
      return mkJsonResponse({ email: 'race@gmail.com' });
    }
    return mkJsonResponse({}, 200);
  };

  try {
    const mgr = new GoogleAccountManager({
      stateDir: tmpDir,
      clientId: 'cid',
      fetchFn,
      nowFn: () => nowMs,
    });
    const start = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    await mgr.handleCallback({ code: 'c1', state: start.state });

    // Expire token and start two concurrent refreshes, then disconnect before fetch resolves.
    nowMs += 120_000;
    const p1 = mgr.getAccessToken();
    const p2 = mgr.getAccessToken();
    await refreshStarted;
    assert.equal(refreshCalls, 1);

    await mgr.disconnect();
    releaseRefresh();
    const [t1, t2] = await Promise.all([p1, p2]);
    assert.equal(t1, '');
    assert.equal(t2, '');
    assert.equal(fs.existsSync(mgr.accountFile), false);

    // Reconnect and verify rotated refresh_token is saved on normal refresh.
    refreshStarted = new Promise((r) => { resolveRefresh = r; });
    gateRefresh = Promise.resolve();
    const start2 = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    await mgr.handleCallback({ code: 'c2', state: start2.state });
    nowMs += 120_000;
    assert.equal(await mgr.getAccessToken(), 'acc-2');
    const saved = JSON.parse(fs.readFileSync(mgr.accountFile, 'utf8'));
    assert.equal(saved.refreshToken, 'ref-rotated');

    // Expired access token without refreshToken must throw instead of returning stale token.
    fs.writeFileSync(mgr.accountFile, JSON.stringify({ email: 'no-ref@gmail.com', accessToken: 'stale', expiresAt: nowMs - 1000 }));
    await assert.rejects(() => mgr.getAccessToken(), /expired and no refresh token/i);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('CompanionApiServer /setup/google/client validates inputs and /setup/google/callback returns HTML error page with security headers on fetch failure', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-google-http-'));
  const googleAccount = new GoogleAccountManager({
    stateDir: tmpDir,
    fetchFn: async () => { throw new Error('upstream down'); },
  });
  const server = new CompanionApiServer({
    port: 0,
    bridgeToken: 'tok-xyz',
    googleAccount,
  });

  try {
    const { url } = await server.start();
    const authHeaders = { Authorization: 'Bearer tok-xyz', 'Content-Type': 'application/json' };

    const badClient = await fetch(`${url}/setup/google/client`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ clientId: 'cid', clientSecret: 123 }),
    });
    assert.equal(badClient.status, 400);

    const okClient = await fetch(`${url}/setup/google/client`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ clientId: 'cid-api', clientSecret: 'csec-api' }),
    });
    assert.equal(okClient.status, 200);
    const clientJson = await okClient.json();
    assert.equal(clientJson.googleAccount.oauthConfigured, true);

    const startRes = await fetch(`${url}/setup/google/start`, { method: 'POST', headers: authHeaders, body: '{}' });
    const startJson = await startRes.json();
    const state = new URL(startJson.googleAuth.authUrl).searchParams.get('state');

    const cbRes = await fetch(`${url}/setup/google/callback?code=mycode&state=${encodeURIComponent(state)}`);
    assert.equal(cbRes.status, 502);
    assert.match(cbRes.headers.get('content-type') || '', /text\/html/);
    assert.equal(cbRes.headers.get('x-frame-options'), 'DENY');
    assert.equal(cbRes.headers.get('referrer-policy'), 'no-referrer');
    assert.match(cbRes.headers.get('content-security-policy') || '', /default-src 'none'/);
    const html = await cbRes.text();
    assert.ok(html.includes('upstream down'));
  } finally {
    await server.stop();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('loadConfig reads Google OAuth client env vars and redactConfig masks clientSecret', () => {
  const cfg = loadConfig({
    env: {
      PAILA_GOOGLE_CLIENT_ID: 'google-cid-123',
      PAILA_GOOGLE_CLIENT_SECRET: 'super-secret-google',
    },
  });
  assert.equal(cfg.google.clientId, 'google-cid-123');
  assert.equal(cfg.google.clientSecret, 'super-secret-google');
  const redacted = redactConfig(cfg);
  assert.equal(redacted.google.clientId, 'google-cid-123');
  assert.equal(redacted.google.clientSecret, '<REDACTED>');
  assert.equal(JSON.stringify(redacted).includes('super-secret-google'), false);
});
