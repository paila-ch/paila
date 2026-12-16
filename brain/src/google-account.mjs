import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

export const GOOGLE_FULL_SCOPES = Object.freeze([
  'openid',
  'email',
  'profile',
  'https://mail.google.com/',
  'https://www.googleapis.com/auth/calendar',
  'https://www.googleapis.com/auth/drive',
  'https://www.googleapis.com/auth/contacts',
  'https://www.googleapis.com/auth/tasks',
]);

export const GOOGLE_SIGNUP_URL = 'https://accounts.google.com/signup';
const GOOGLE_AUTH_ENDPOINT = 'https://accounts.google.com/o/oauth2/v2/auth';
const GOOGLE_TOKEN_ENDPOINT = 'https://oauth2.googleapis.com/token';
const GOOGLE_USERINFO_ENDPOINT = 'https://openidconnect.googleapis.com/v1/userinfo';
const GOOGLE_REVOKE_ENDPOINT = 'https://oauth2.googleapis.com/revoke';

const STATE_TTL_MS = 10 * 60 * 1000;
const MAX_PENDING_STATES = 8;
const TOKEN_REFRESH_MARGIN_MS = 60 * 1000;

function base64Url(buf) {
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function createPkcePair() {
  const verifier = base64Url(crypto.randomBytes(32));
  const challenge = base64Url(crypto.createHash('sha256').update(verifier, 'ascii').digest());
  return { verifier, challenge };
}

function summarizeScopes(scopes) {
  const list = Array.isArray(scopes) ? scopes : String(scopes || '').split(/\s+/).filter(Boolean);
  const labels = [];
  const joined = list.join(' ');
  if (joined.includes('mail.google.com') || joined.includes('gmail')) labels.push('Gmail');
  if (joined.includes('/calendar')) labels.push('Calendar');
  if (joined.includes('/drive')) labels.push('Drive');
  if (joined.includes('/contacts')) labels.push('Contacts');
  if (joined.includes('/tasks')) labels.push('Tasks');
  return labels;
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString('hex')}`;
  try {
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, filePath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) return null;
    const parsed = JSON.parse(fs.readFileSync(filePath, 'utf8'));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

export function escapeHtml(raw) {
  return String(raw ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

/**
 * Manages PAILA's own dedicated Google Account via 1-button RFC 8252 loopback OAuth2 + PKCE.
 * Requests full scopes (Gmail, Calendar, Drive, Contacts, Tasks, email) so PAILA has
 * complete control over its own account while never touching its owner's personal account.
 */
export class GoogleAccountManager {
  #stateDir;
  #accountFile;
  #clientFile;
  #envClientId;
  #envClientSecret;
  #fetchFn;
  #nowFn;
  #pending = new Map();

  constructor({
    stateDir,
    clientId = '',
    clientSecret = '',
    fetchFn = fetch,
    nowFn = () => Date.now(),
  } = {}) {
    if (!stateDir) {
      throw new TypeError('stateDir is required for GoogleAccountManager');
    }
    this.#stateDir = stateDir;
    this.#accountFile = path.join(stateDir, 'google-account.json');
    this.#clientFile = path.join(stateDir, 'google-oauth-client.json');
    this.#envClientId = String(clientId || '').trim();
    this.#envClientSecret = String(clientSecret || '').trim();
    this.#fetchFn = fetchFn;
    this.#nowFn = nowFn;
  }

  get accountFile() {
    return this.#accountFile;
  }

  get clientFile() {
    return this.#clientFile;
  }

  #getClientConfig() {
    if (this.#envClientId) {
      return { clientId: this.#envClientId, clientSecret: this.#envClientSecret };
    }
    const stored = readJsonSafe(this.#clientFile);
    return {
      clientId: String(stored?.clientId || stored?.client_id || '').trim(),
      clientSecret: String(stored?.clientSecret || stored?.client_secret || '').trim(),
    };
  }

  configureClient({ clientId, clientSecret = '' } = {}) {
    const cleanId = String(clientId || '').trim();
    const cleanSecret = String(clientSecret || '').trim();
    if (!cleanId) {
      throw new TypeError('clientId is required');
    }
    writeJsonAtomic(this.#clientFile, {
      clientId: cleanId,
      clientSecret: cleanSecret,
      updatedAt: new Date(this.#nowFn()).toISOString(),
    });
    return this.getStatus();
  }

  getStatus() {
    const { clientId } = this.#getClientConfig();
    const account = readJsonSafe(this.#accountFile);
    const connected = Boolean(account?.email && (account?.refreshToken || account?.accessToken));
    const scopes = Array.isArray(account?.scopes) ? account.scopes : [];
    return {
      connected,
      email: connected ? String(account.email) : '',
      name: connected ? String(account.name || '') : '',
      scopes: connected ? summarizeScopes(scopes) : [],
      rawScopes: connected ? scopes : [],
      connectedAt: connected ? (account.connectedAt || '') : '',
      oauthConfigured: Boolean(clientId),
    };
  }

  #pruneExpiredPending() {
    const now = this.#nowFn();
    for (const [key, entry] of this.#pending.entries()) {
      if (entry.expiresAt <= now) {
        this.#pending.delete(key);
      }
    }
    while (this.#pending.size >= MAX_PENDING_STATES) {
      const oldestKey = this.#pending.keys().next().value;
      if (oldestKey === undefined) break;
      this.#pending.delete(oldestKey);
    }
  }

  /**
   * Starts a 1-tap Google OAuth2 + PKCE flow on loopback.
   * Google's auth screen includes "Create account", so both new-account creation and
   * granting full rights happen in one continuous browser flow.
   */
  startAuth({ redirectUri, scopes = GOOGLE_FULL_SCOPES } = {}) {
    const { clientId } = this.#getClientConfig();
    if (!clientId) {
      return {
        mode: 'signup_only',
        oauthConfigured: false,
        authUrl: GOOGLE_SIGNUP_URL,
        expiresAt: 0,
      };
    }
    const cleanRedirect = String(redirectUri || '').trim();
    if (!cleanRedirect) {
      throw new TypeError('redirectUri is required');
    }

    this.#pruneExpiredPending();
    const state = crypto.randomBytes(24).toString('hex');
    const { verifier, challenge } = createPkcePair();
    const expiresAt = this.#nowFn() + STATE_TTL_MS;
    const scopeList = Array.isArray(scopes) && scopes.length > 0 ? scopes : [...GOOGLE_FULL_SCOPES];

    this.#pending.set(state, {
      verifier,
      redirectUri: cleanRedirect,
      scopes: scopeList,
      expiresAt,
    });

    const params = new URLSearchParams({
      client_id: clientId,
      redirect_uri: cleanRedirect,
      response_type: 'code',
      scope: scopeList.join(' '),
      access_type: 'offline',
      include_granted_scopes: 'true',
      prompt: 'select_account consent',
      state,
      code_challenge: challenge,
      code_challenge_method: 'S256',
    });

    return {
      mode: 'oauth',
      oauthConfigured: true,
      authUrl: `${GOOGLE_AUTH_ENDPOINT}?${params.toString()}`,
      state,
      expiresAt,
    };
  }

  async handleCallback({ code = '', state = '', error = '' } = {}) {
    if (error) {
      return { ok: false, status: 400, error: `Google authorization cancelled: ${String(error)}` };
    }
    const cleanState = String(state || '').trim();
    const cleanCode = String(code || '').trim();
    if (!cleanState || !cleanCode) {
      return { ok: false, status: 400, error: 'Missing authorization code or state' };
    }

    this.#pruneExpiredPending();
    const pending = this.#pending.get(cleanState);
    if (!pending) {
      return { ok: false, status: 400, error: 'Authorization link expired or already used. Please try again from PAILA.' };
    }
    // Single-use: consume immediately before network calls.
    this.#pending.delete(cleanState);

    const { clientId, clientSecret } = this.#getClientConfig();
    if (!clientId) {
      return { ok: false, status: 500, error: 'Google OAuth client is not configured' };
    }

    const body = new URLSearchParams({
      client_id: clientId,
      code: cleanCode,
      code_verifier: pending.verifier,
      grant_type: 'authorization_code',
      redirect_uri: pending.redirectUri,
    });
    if (clientSecret) {
      body.set('client_secret', clientSecret);
    }

    const tokenRes = await this.#fetchFn(GOOGLE_TOKEN_ENDPOINT, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
      body: body.toString(),
    });
    const tokenJson = await tokenRes.json().catch(() => ({}));
    if (!tokenRes.ok || !tokenJson?.access_token) {
      const msg = tokenJson?.error_description || tokenJson?.error || `Token exchange HTTP ${tokenRes.status}`;
      return { ok: false, status: 502, error: String(msg) };
    }

    const userRes = await this.#fetchFn(GOOGLE_USERINFO_ENDPOINT, {
      method: 'GET',
      headers: { Authorization: `Bearer ${tokenJson.access_token}`, Accept: 'application/json' },
    });
    const userJson = await userRes.json().catch(() => ({}));
    const email = String(userJson?.email || '').trim();
    if (!userRes.ok || !email) {
      return { ok: false, status: 502, error: 'Could not read email address from Google account' };
    }

    const existing = readJsonSafe(this.#accountFile);
    const refreshToken = String(
      tokenJson.refresh_token || (existing?.email === email ? existing?.refreshToken : '') || ''
    ).trim();
    const grantedScopes = typeof tokenJson.scope === 'string' && tokenJson.scope.trim()
      ? tokenJson.scope.trim().split(/\s+/)
      : pending.scopes;
    const expiresInSec = Number(tokenJson.expires_in) || 3600;
    const now = this.#nowFn();

    const record = {
      email,
      name: String(userJson?.name || '').trim(),
      sub: String(userJson?.sub || '').trim(),
      scopes: grantedScopes,
      accessToken: String(tokenJson.access_token),
      refreshToken,
      expiresAt: now + expiresInSec * 1000,
      connectedAt: new Date(now).toISOString(),
    };
    writeJsonAtomic(this.#accountFile, record);

    return {
      ok: true,
      status: 200,
      account: this.getStatus(),
    };
  }

  /** Returns a valid access token, refreshing automatically via refresh_token when near expiry. */
  async getAccessToken() {
    const account = readJsonSafe(this.#accountFile);
    if (!account) return '';
    const now = this.#nowFn();
    if (account.accessToken && Number(account.expiresAt || 0) - now > TOKEN_REFRESH_MARGIN_MS) {
      return String(account.accessToken);
    }
    if (!account.refreshToken) {
      return String(account.accessToken || '');
    }

    const { clientId, clientSecret } = this.#getClientConfig();
    if (!clientId) {
      throw new Error('Google OAuth client is not configured');
    }

    const body = new URLSearchParams({
      client_id: clientId,
      grant_type: 'refresh_token',
      refresh_token: account.refreshToken,
    });
    if (clientSecret) {
      body.set('client_secret', clientSecret);
    }

    const res = await this.#fetchFn(GOOGLE_TOKEN_ENDPOINT, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
      body: body.toString(),
    });
    const json = await res.json().catch(() => ({}));
    if (!res.ok || !json?.access_token) {
      const msg = json?.error_description || json?.error || `Token refresh HTTP ${res.status}`;
      throw new Error(`Google token refresh failed: ${msg}`);
    }

    const expiresInSec = Number(json.expires_in) || 3600;
    const updated = {
      ...account,
      accessToken: String(json.access_token),
      expiresAt: now + expiresInSec * 1000,
      updatedAt: new Date(now).toISOString(),
    };
    writeJsonAtomic(this.#accountFile, updated);
    return updated.accessToken;
  }

  async disconnect() {
    const account = readJsonSafe(this.#accountFile);
    const tokenToRevoke = account?.refreshToken || account?.accessToken || '';
    if (tokenToRevoke) {
      try {
        await this.#fetchFn(GOOGLE_REVOKE_ENDPOINT, {
          method: 'POST',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
          body: new URLSearchParams({ token: tokenToRevoke }).toString(),
        });
      } catch {
        // Best-effort revoke; still remove local credentials.
      }
    }
    try { fs.unlinkSync(this.#accountFile); } catch { /* ignore */ }
    return this.getStatus();
  }

  renderCallbackHtml(result) {
    if (result?.ok) {
      const email = escapeHtml(result.account?.email || '');
      const scopes = escapeHtml((result.account?.scopes || []).join(', ') || 'Google Account');
      return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>PAILA Connected</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; background: #FAF7F2; color: #1F1D1A; display: flex; min-height: 100vh; margin: 0; align-items: center; justify-content: center; padding: 24px; }
    .card { max-width: 440px; width: 100%; background: #FFFFFF; border-radius: 20px; padding: 28px; box-shadow: 0 8px 30px rgba(0,0,0,0.08); text-align: center; }
    .ok { font-size: 42px; color: #2D7A4F; margin-bottom: 10px; }
    h1 { font-size: 22px; margin: 0 0 10px; }
    p { font-size: 15px; line-height: 1.5; color: #524D46; margin: 8px 0; }
    .email { font-weight: 700; color: #1F1D1A; word-break: break-all; }
    .scopes { font-size: 13px; color: #6E685F; margin-top: 12px; }
  </style>
</head>
<body>
  <div class="card">
    <div class="ok">&#10003;</div>
    <h1>PAILA's Google account is ready</h1>
    <p class="email">${email}</p>
    <p>PAILA now has full access to its own account and knows its own email address.</p>
    <p class="scopes">Connected: ${scopes}</p>
    <p style="margin-top:18px;">You can switch back to the <strong>PAILA</strong> app now.</p>
  </div>
</body>
</html>`;
    }
    const errText = escapeHtml(result?.error || 'Could not finish Google sign-in.');
    return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>PAILA Google Setup</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; background: #FAF7F2; color: #1F1D1A; display: flex; min-height: 100vh; margin: 0; align-items: center; justify-content: center; padding: 24px; }
    .card { max-width: 440px; width: 100%; background: #FFFFFF; border-radius: 20px; padding: 28px; box-shadow: 0 8px 30px rgba(0,0,0,0.08); text-align: center; }
    h1 { font-size: 20px; margin: 0 0 10px; color: #A63A2B; }
    p { font-size: 15px; line-height: 1.5; color: #524D46; }
  </style>
</head>
<body>
  <div class="card">
    <h1>Google setup didn't finish</h1>
    <p>${errText}</p>
    <p>Switch back to the <strong>PAILA</strong> app and tap the button again.</p>
  </div>
</body>
</html>`;
  }
}
