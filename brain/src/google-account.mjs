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
const OAUTH_HTTP_TIMEOUT_MS = 15_000;

function validateRedirectUri(raw) {
  const clean = String(raw || '').trim();
  if (!clean) {
    throw new TypeError('redirectUri is required');
  }
  let parsed;
  try {
    parsed = new URL(clean);
  } catch {
    throw new TypeError('redirectUri must be a valid HTTP(S) URL');
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new TypeError('redirectUri must use http: or https:');
  }
  return clean;
}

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
  #clientId;
  #clientSecret;
  #fetchFn;
  #nowFn;
  #pending = new Map();
  #accountGeneration = 0;
  #refreshInFlight = null;
  #eventsCache = { ts: 0, items: [] };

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
    this.#clientId = String(clientId || '').trim();
    this.#clientSecret = String(clientSecret || '').trim();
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
    if (this.#clientId) {
      return { clientId: this.#clientId, clientSecret: this.#clientSecret };
    }
    const stored = readJsonSafe(this.#clientFile);
    const src = (stored?.installed && typeof stored.installed === 'object' ? stored.installed : null)
      || (stored?.web && typeof stored.web === 'object' ? stored.web : null)
      || stored;
    return {
      clientId: String(src?.clientId || src?.client_id || '').trim(),
      clientSecret: String(src?.clientSecret || src?.client_secret || '').trim(),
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
    this.#clientId = cleanId;
    this.#clientSecret = cleanSecret;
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

  #pruneExpiredPending({ evictForNew = false } = {}) {
    const now = this.#nowFn();
    for (const [key, entry] of this.#pending.entries()) {
      if (entry.expiresAt <= now) {
        this.#pending.delete(key);
      }
    }
    if (evictForNew) {
      while (this.#pending.size >= MAX_PENDING_STATES) {
        const oldestKey = this.#pending.keys().next().value;
        if (oldestKey === undefined) break;
        this.#pending.delete(oldestKey);
      }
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
    const cleanRedirect = validateRedirectUri(redirectUri);

    this.#pruneExpiredPending({ evictForNew: true });
    const state = crypto.randomBytes(24).toString('hex');
    const { verifier, challenge } = createPkcePair();
    const expiresAt = this.#nowFn() + STATE_TTL_MS;
    const normalizedScopes = Array.isArray(scopes)
      ? scopes.map((s) => String(s || '').trim()).filter(Boolean)
      : [];
    const scopeList = normalizedScopes.length > 0 ? normalizedScopes : [...GOOGLE_FULL_SCOPES];

    this.#pending.set(state, {
      verifier,
      redirectUri: cleanRedirect,
      scopes: scopeList,
      expiresAt,
    });

    // Omit include_granted_scopes: on unverified OAuth apps it triggers HTTP 400
    // on Google's "Continue to <app> (unsafe)" interstitial redirect.
    const params = new URLSearchParams({
      client_id: clientId,
      redirect_uri: cleanRedirect,
      response_type: 'code',
      scope: scopeList.join(' '),
      access_type: 'offline',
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
    const cleanState = String(state || '').trim();
    const cleanCode = String(code || '').trim();
    if (!cleanState) {
      return { ok: false, status: 400, error: 'Missing authorization state' };
    }

    this.#pruneExpiredPending();
    const pending = this.#pending.get(cleanState);
    if (!pending) {
      return { ok: false, status: 400, error: 'Authorization link expired or already used. Please try again from PAILA.' };
    }
    // Single-use: consume immediately before network calls or error exit.
    this.#pending.delete(cleanState);

    if (error) {
      return { ok: false, status: 400, error: `Google authorization cancelled: ${String(error).slice(0, 200)}` };
    }
    if (!cleanCode) {
      return { ok: false, status: 400, error: 'Missing authorization code' };
    }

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

    let tokenRes;
    try {
      tokenRes = await this.#fetchFn(GOOGLE_TOKEN_ENDPOINT, {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
        body: body.toString(),
        signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
      });
    } catch (err) {
      return { ok: false, status: 502, error: `Google token exchange failed: ${err?.message || 'network error'}` };
    }
    const tokenJson = await tokenRes.json().catch(() => ({}));
    if (!tokenRes.ok || !tokenJson?.access_token) {
      const msg = tokenJson?.error_description || tokenJson?.error || `Token exchange HTTP ${tokenRes.status}`;
      return { ok: false, status: 502, error: String(msg) };
    }

    let userRes;
    try {
      userRes = await this.#fetchFn(GOOGLE_USERINFO_ENDPOINT, {
        method: 'GET',
        headers: { Authorization: `Bearer ${tokenJson.access_token}`, Accept: 'application/json' },
        signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
      });
    } catch (err) {
      return { ok: false, status: 502, error: `Google userinfo request failed: ${err?.message || 'network error'}` };
    }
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
    const rawExpires = Number(tokenJson.expires_in);
    const expiresInSec = Number.isFinite(rawExpires) && rawExpires > 0 ? rawExpires : 3600;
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
    this.#accountGeneration++;
    this.#refreshInFlight = null;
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
      if (account.accessToken && Number(account.expiresAt || 0) > now) {
        return String(account.accessToken);
      }
      throw new Error('Google access token expired and no refresh token is available');
    }

    if (this.#refreshInFlight) {
      return this.#refreshInFlight;
    }

    const gen = this.#accountGeneration;
    const refreshPromise = this.#refreshAccessToken(account, gen).finally(() => {
      if (this.#refreshInFlight === refreshPromise) {
        this.#refreshInFlight = null;
      }
    });
    this.#refreshInFlight = refreshPromise;
    return refreshPromise;
  }

  async #refreshAccessToken(account, gen) {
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
      signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
    });
    const json = await res.json().catch(() => ({}));
    if (!res.ok || !json?.access_token) {
      const msg = json?.error_description || json?.error || `Token refresh HTTP ${res.status}`;
      throw new Error(`Google token refresh failed: ${msg}`);
    }

    if (gen !== this.#accountGeneration) {
      const current = readJsonSafe(this.#accountFile);
      return current?.accessToken ? String(current.accessToken) : '';
    }

    const now = this.#nowFn();
    const rawExpires = Number(json.expires_in);
    const expiresInSec = Number.isFinite(rawExpires) && rawExpires > 0 ? rawExpires : 3600;
    const updated = {
      ...account,
      accessToken: String(json.access_token),
      refreshToken: String(json.refresh_token || account.refreshToken || '').trim(),
      expiresAt: now + expiresInSec * 1000,
      updatedAt: new Date(now).toISOString(),
    };
    writeJsonAtomic(this.#accountFile, updated);
    return updated.accessToken;
  }

  async disconnect() {
    this.#accountGeneration++;
    this.#refreshInFlight = null;
    const account = readJsonSafe(this.#accountFile);
    try { fs.unlinkSync(this.#accountFile); } catch { /* ignore */ }
    const tokenToRevoke = account?.refreshToken || account?.accessToken || '';
    if (tokenToRevoke) {
      try {
        await this.#fetchFn(GOOGLE_REVOKE_ENDPOINT, {
          method: 'POST',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
          body: new URLSearchParams({ token: tokenToRevoke }).toString(),
          signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
        });
      } catch {
        // Best-effort revoke; local credentials already removed.
      }
    }
    return this.getStatus();
  }

  /**
   * Universal Google Workspace Meta-Interface: authenticated REST proxy to *.googleapis.com
   * using PAILA's auto-refreshed OAuth access token.
   */
  async callGoogleApi({ url, method = 'GET', body = null } = {}) {
    const cleanUrl = String(url || '').trim();
    let parsed;
    try {
      parsed = new URL(cleanUrl);
    } catch {
      return { ok: false, status: 400, error: 'Invalid URL' };
    }
    if (parsed.protocol !== 'https:' || parsed.username || parsed.password || !(parsed.hostname === 'googleapis.com' || parsed.hostname.endsWith('.googleapis.com'))) {
      return { ok: false, status: 400, error: 'Only https://*.googleapis.com endpoints are allowed' };
    }
    const cleanMethod = String(method || 'GET').trim().toUpperCase();
    if (!['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE'].includes(cleanMethod)) {
      return { ok: false, status: 400, error: `Unsupported HTTP method: ${cleanMethod}` };
    }
    let accessToken = '';
    try {
      accessToken = await this.getAccessToken();
    } catch (err) {
      return { ok: false, status: 401, error: err?.message || 'Google access token refresh failed' };
    }
    if (!accessToken) {
      return { ok: false, status: 401, error: 'Google account not connected' };
    }
    const headers = {
      Authorization: `Bearer ${accessToken}`,
      Accept: 'application/json',
    };
    let reqBody;
    if (body !== null && body !== undefined && cleanMethod !== 'GET' && cleanMethod !== 'HEAD' && cleanMethod !== 'DELETE') {
      headers['Content-Type'] = 'application/json';
      reqBody = typeof body === 'string' ? body : JSON.stringify(body);
    }
    try {
      const res = await this.#fetchFn(parsed.toString(), {
        method: cleanMethod,
        headers,
        body: reqBody,
        signal: AbortSignal.timeout(25_000),
      });
      const text = await res.text();
      let data = null;
      try {
        data = text ? JSON.parse(text) : null;
      } catch {
        data = text.slice(0, 4000);
      }
      return { ok: res.ok, status: res.status, data };
    } catch (err) {
      return { ok: false, status: 502, error: err?.message || 'Google API request failed' };
    }
  }

  /**
   * Sends an email (with optional local file attachments such as camera photos or audio recordings)
   * from PAILA's own connected Google account via Gmail API.
   */
  async sendGmail({ to, subject = '', body = '', attachmentPaths = [], allowSnapshotDir = '' } = {}) {
    const cleanTo = String(to || '').replace(/[\r\n]+/g, ' ').trim();
    const cleanSubject = String(subject || '').replace(/[\r\n]+/g, ' ').trim();
    const cleanBody = String(body || '');
    if (!cleanTo) {
      return { ok: false, status: 400, error: 'Recipient "to" is required' };
    }
    const status = this.getStatus();
    if (!status.connected || !status.email) {
      return { ok: false, status: 401, error: 'Google account is not connected' };
    }
    const paths = Array.isArray(attachmentPaths)
      ? attachmentPaths.map((p) => String(p || '').trim()).filter(Boolean).slice(0, 5)
      : [];

    const guessMime = (filePath) => {
      const ext = path.extname(filePath).toLowerCase();
      if (ext === '.jpg' || ext === '.jpeg') return 'image/jpeg';
      if (ext === '.png') return 'image/png';
      if (ext === '.wav') return 'audio/wav';
      if (ext === '.mp3') return 'audio/mpeg';
      if (ext === '.pdf') return 'application/pdf';
      if (ext === '.txt' || ext === '.log') return 'text/plain';
      return 'application/octet-stream';
    };

    const PROTECTED_STATE_FILES = new Set([
      'google-account.json',
      'google-oauth-client.json',
      'telegram.json',
      'llm.json',
      'paila.env',
      'derbund-session.json',
      'tolino-linkedin.json',
      'tolino-edition.json',
      'tolino-edition.morgen.json',
      'tolino-edition.mittag.json',
      'tolino-edition.abend.json',
      'tolino-edition.prev.json',
      'tolino-handoff.json',
      'tolino-usage.json',
      'app-usage.json',
      'telegram-updates.json',
      'backup-state.json',
      'alive-state.json',
    ]);

    let rawMime;
    const cleanFrom = String(status.email).replace(/[\r\n]+/g, '').trim();
    if (paths.length === 0) {
      rawMime = [
        `From: ${cleanFrom}`,
        `To: ${cleanTo}`,
        `Subject: =?UTF-8?B?${Buffer.from(cleanSubject, 'utf8').toString('base64')}?=`,
        'MIME-Version: 1.0',
        'Content-Type: text/plain; charset=UTF-8',
        '',
        cleanBody.replace(/\r?\n/g, '\r\n'),
      ].join('\r\n');
    } else {
      const boundary = `paila_${crypto.randomBytes(12).toString('hex')}`;
      const parts = [
        `From: ${cleanFrom}`,
        `To: ${cleanTo}`,
        `Subject: =?UTF-8?B?${Buffer.from(cleanSubject, 'utf8').toString('base64')}?=`,
        'MIME-Version: 1.0',
        `Content-Type: multipart/mixed; boundary="${boundary}"`,
        '',
        `--${boundary}`,
        'Content-Type: text/plain; charset=UTF-8',
        'Content-Transfer-Encoding: base64',
        '',
        Buffer.from(cleanBody, 'utf8').toString('base64'),
      ];
      let stateReal = '';
      try { stateReal = fs.realpathSync(this.#stateDir); } catch { stateReal = path.resolve(this.#stateDir); }
      let snapshotReal = '';
      if (allowSnapshotDir) {
        const approvalFilesRoot = path.join(stateReal, 'approval-files');
        try {
          const cand = fs.realpathSync(path.resolve(allowSnapshotDir));
          if (cand.startsWith(approvalFilesRoot + path.sep)) {
            snapshotReal = cand;
          }
        } catch {
          snapshotReal = '';
        }
      }
      for (const filePath of paths) {
        if (!fs.existsSync(filePath)) {
          return { ok: false, status: 400, error: `Attachment not found: ${filePath}` };
        }
        // Resolve symlinks so a link named e.g. photo.jpg cannot smuggle out credentials.
        const resolved = fs.realpathSync(path.resolve(filePath));
        const inAllowedSnapshot = Boolean(snapshotReal && resolved.startsWith(snapshotReal + path.sep));
        if (PROTECTED_STATE_FILES.has(path.basename(resolved))
          || (!inAllowedSnapshot && (resolved === stateReal || resolved.startsWith(stateReal + path.sep)))) {
          return { ok: false, status: 400, error: `Refusing to attach protected credential file: ${path.basename(resolved)}` };
        }
        const stat = fs.statSync(resolved);
        if (!stat.isFile()) {
          return { ok: false, status: 400, error: `Attachment is not a regular file: ${filePath}` };
        }
        if (stat.size > 12 * 1024 * 1024) {
          return { ok: false, status: 400, error: `Attachment exceeds 12MB limit: ${filePath}` };
        }
        const fileBuf = fs.readFileSync(resolved);
        const filename = path.basename(resolved).replace(/["\\\r\n;]/g, '_');
        parts.push(
          `--${boundary}`,
          `Content-Type: ${guessMime(resolved)}; name="${filename}"`,
          `Content-Disposition: attachment; filename="${filename}"`,
          'Content-Transfer-Encoding: base64',
          '',
          fileBuf.toString('base64')
        );
      }
      parts.push(`--${boundary}--`, '');
      rawMime = parts.join('\r\n');
    }

    const rawEncoded = Buffer.from(rawMime, 'utf8')
      .toString('base64')
      .replace(/\+/g, '-')
      .replace(/\//g, '_')
      .replace(/=+$/g, '');

    const res = await this.callGoogleApi({
      url: 'https://gmail.googleapis.com/gmail/v1/users/me/messages/send',
      method: 'POST',
      body: { raw: rawEncoded },
    });
    if (!res.ok) return res;
    return {
      ok: true,
      status: 200,
      from: status.email,
      to: cleanTo,
      subject: cleanSubject,
      attachments: paths.map((p) => path.basename(p)),
      messageId: res.data?.id || '',
    };
  }

  /**
   * Lists upcoming events merged across the account's own (primary) calendar and
   * any non-hidden secondary calendars (e.g. shared "Wir für Mämeli"), excluding
   * public holiday calendars. Results are cached for 2 minutes.
   */
  async listUpcomingEvents({ maxResults = 3, force = false } = {}) {
    const limit = Math.max(1, Math.min(20, Number(maxResults) || 3));
    const status = this.getStatus();
    if (!status.connected) return [];

    const nowMs = this.#nowFn();
    if (!force && this.#eventsCache.ts > 0 && nowMs - this.#eventsCache.ts < 120_000) {
      return this.#eventsCache.items.slice(0, limit);
    }

    const token = await this.getAccessToken();
    if (!token) return [];
    const headers = { Authorization: `Bearer ${token}`, Accept: 'application/json' };

    const listRes = await this.#fetchFn('https://www.googleapis.com/calendar/v3/users/me/calendarList', {
      headers,
      signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
    });
    if (!listRes.ok) {
      throw new Error(`Calendar list failed (${listRes.status})`);
    }
    const listData = await listRes.json().catch(() => ({}));
    const calendars = Array.isArray(listData?.items) ? listData.items : [];
    const activeCalendars = calendars.filter((cal) => {
      if (!cal?.id) return false;
      if (cal.id.includes('#holiday@group.v.calendar.google.com')) return false;
      if (cal.primary) return true;
      return cal.hidden !== true;
    });
    if (activeCalendars.length === 0) {
      activeCalendars.push({ id: 'primary', summary: '', primary: true });
    }

    const timeMin = new Date(nowMs).toISOString();
    const perCalLimit = Math.max(limit, 5);
    const results = await Promise.all(activeCalendars.map(async (cal) => {
      try {
        const url = `https://www.googleapis.com/calendar/v3/calendars/${encodeURIComponent(cal.id)}/events`
          + `?singleEvents=true&orderBy=startTime&timeMin=${encodeURIComponent(timeMin)}&maxResults=${perCalLimit}`;
        const res = await this.#fetchFn(url, {
          headers,
          signal: AbortSignal.timeout(OAUTH_HTTP_TIMEOUT_MS),
        });
        if (!res.ok) return [];
        const data = await res.json().catch(() => ({}));
        const items = Array.isArray(data?.items) ? data.items : [];
        const calName = cal.primary ? '' : String(cal.summaryOverride || cal.summary || '').trim();
        return items
          .filter((ev) => ev?.status !== 'cancelled' && (ev?.start?.dateTime || ev?.start?.date))
          .map((ev) => {
            const allDay = Boolean(!ev.start?.dateTime && ev.start?.date);
            const start = String(ev.start?.dateTime || ev.start?.date || '');
            const end = String(ev.end?.dateTime || ev.end?.date || '');
            return {
              id: String(ev.id || `${cal.id}:${start}`),
              summary: String(ev.summary || '(Ohne Titel)').trim(),
              start,
              end,
              allDay,
              calendarName: calName,
              primary: Boolean(cal.primary),
            };
          });
      } catch {
        return [];
      }
    }));

    const seen = new Set();
    const merged = results
      .flat()
      .sort((a, b) => Date.parse(a.start) - Date.parse(b.start))
      .filter((ev) => {
        const key = `${ev.summary.toLowerCase()}|${ev.start}`;
        if (seen.has(key)) return false;
        seen.add(key);
        return true;
      });

    this.#eventsCache = { ts: nowMs, items: merged };
    return merged.slice(0, limit);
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
