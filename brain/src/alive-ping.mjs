import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

const INITIAL_DELAY_MS = 60_000;
const DEFAULT_INTERVAL_MS = 15 * 60_000;
const REQUEST_TIMEOUT_MS = 10_000;
const BACKOFF_STATUS_CODES = new Set([401, 403, 404, 410]);
const BACKOFF_MS = 6 * 3_600_000;
const LOOPBACK_HOSTS = new Set(['127.0.0.1', '::1', '[::1]', 'localhost']);
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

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

function validateAliveConfig({ enabled, hubUrl, token }) {
  if (!enabled) {
    return { cleanHubUrl: '', cleanToken: '', configError: '' };
  }
  const cleanToken = String(token || '').trim();
  if (!cleanToken) {
    return {
      cleanHubUrl: '',
      cleanToken: '',
      configError: 'PAILA_SUPPORT_TOKEN is required when PAILA_ALIVE_PING is enabled',
    };
  }
  const rawUrl = String(hubUrl || '').trim();
  if (!rawUrl) {
    return {
      cleanHubUrl: '',
      cleanToken: '',
      configError: 'PAILA_SUPPORT_HUB_URL is required when PAILA_ALIVE_PING is enabled',
    };
  }
  let parsed;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return {
      cleanHubUrl: '',
      cleanToken: '',
      configError: 'PAILA_SUPPORT_HUB_URL must be a valid URL',
    };
  }
  const isHttps = parsed.protocol === 'https:';
  const isLoopbackHttp = parsed.protocol === 'http:' && LOOPBACK_HOSTS.has(parsed.hostname.toLowerCase());
  if (!isHttps && !isLoopbackHttp) {
    return {
      cleanHubUrl: '',
      cleanToken: '',
      configError: 'PAILA_SUPPORT_HUB_URL must use https: (http: is allowed only for loopback hosts)',
    };
  }
  return {
    cleanHubUrl: parsed.toString().replace(/\/+$/, ''),
    cleanToken,
    configError: '',
  };
}

/**
 * Opt-in anonymous "I am alive" heartbeat ping to the Support Hub.
 * Sends strictly {"v":1,"id":"<random UUID>"} and ignores the response body.
 */
export class AlivePing {
  #stateDir;
  #stateFile;
  #enabled;
  #hubUrl;
  #token;
  #configError;
  #intervalMs;
  #isHealthyFn;
  #fetchFn;
  #nowFn;
  #randomFn;
  #id = '';
  #lastSuccessAtMs = null;
  #lastStatus = null;
  #lastStateKey = '';
  #backoffUntilMs = 0;
  #running = false;
  #inFlight = false;
  #timer = null;
  #loopId = 0;

  constructor({
    stateDir,
    enabled = false,
    hubUrl = '',
    token = '',
    intervalMs = DEFAULT_INTERVAL_MS,
    isHealthyFn = () => true,
    fetchFn = fetch,
    nowFn = Date.now,
    randomFn = Math.random,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#stateFile = path.join(stateDir, 'alive-state.json');
    this.#enabled = Boolean(enabled);
    this.#intervalMs = Math.max(60_000, Number(intervalMs) || DEFAULT_INTERVAL_MS);
    this.#isHealthyFn = typeof isHealthyFn === 'function' ? isHealthyFn : () => true;
    this.#fetchFn = fetchFn;
    this.#nowFn = typeof nowFn === 'function' ? nowFn : Date.now;
    this.#randomFn = typeof randomFn === 'function' ? randomFn : Math.random;

    const validated = validateAliveConfig({
      enabled: this.#enabled,
      hubUrl,
      token,
    });
    this.#hubUrl = validated.cleanHubUrl;
    this.#token = validated.cleanToken;
    this.#configError = validated.configError;

    if (this.#enabled && !this.#configError) {
      this.#id = this.#loadOrCreateId();
    }
  }

  getStatus() {
    return {
      enabled: this.#enabled,
      configError: this.#configError,
      lastSuccessAtMs: this.#lastSuccessAtMs,
      lastStatus: this.#lastStatus,
    };
  }

  async pingOnce() {
    if (!this.#enabled) {
      return { sent: false, status: null, reason: 'disabled' };
    }
    if (this.#configError) {
      return { sent: false, status: null, reason: 'config_error' };
    }
    if (this.#inFlight) {
      return { sent: false, status: null, reason: 'in_flight' };
    }
    if (!this.#isHealthyFn()) {
      this.#logStateChange('unhealthy', 'skipping alive ping while local loop is unhealthy');
      return { sent: false, status: null, reason: 'unhealthy' };
    }

    this.#inFlight = true;
    try {
      const endpoint = `${this.#hubUrl}/api/paila/alive`;
      const res = await this.#fetchFn(endpoint, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${this.#token}`,
        },
        body: JSON.stringify({ v: 1, id: this.#id }),
        redirect: 'error',
        signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
      });
      // Ignore the response body completely so the hub cannot inject payloads/commands.
      try { res?.body?.cancel?.().catch?.(() => {}); } catch { /* ignore */ }

      const status = Number(res?.status) || 0;
      this.#lastStatus = status || null;
      if (status >= 200 && status < 300) {
        this.#lastSuccessAtMs = this.#nowFn();
        this.#backoffUntilMs = 0;
        this.#logStateChange('ok', `alive ping succeeded (HTTP ${status})`);
        return { sent: true, status, reason: 'ok' };
      }
      if (BACKOFF_STATUS_CODES.has(status)) {
        this.#backoffUntilMs = this.#nowFn() + BACKOFF_MS;
        this.#logStateChange(`http_${status}`, `alive ping rejected (HTTP ${status}); backing off 6h`);
        return { sent: true, status, reason: 'backoff' };
      }
      this.#backoffUntilMs = 0;
      this.#logStateChange(`http_${status}`, `alive ping returned HTTP ${status}`);
      return { sent: true, status, reason: 'http_error' };
    } catch {
      this.#lastStatus = 'error';
      this.#backoffUntilMs = 0;
      this.#logStateChange('network_error', 'alive ping failed (network or timeout error)');
      return { sent: true, status: null, reason: 'network_error' };
    } finally {
      this.#inFlight = false;
    }
  }

  start() {
    if (!this.#enabled || this.#configError || this.#running) {
      return false;
    }
    this.#running = true;
    const loopId = ++this.#loopId;

    const scheduleNext = (delayMs) => {
      if (!this.#running || this.#loopId !== loopId) return;
      this.#timer = setTimeout(async () => {
        if (!this.#running || this.#loopId !== loopId) return;
        await this.pingOnce();
        if (!this.#running || this.#loopId !== loopId) return;
        const jitterFactor = 0.9 + Math.min(1, Math.max(0, Number(this.#randomFn()) || 0)) * 0.2;
        const baseDelay = Math.round(this.#intervalMs * jitterFactor);
        const remainingBackoff = Math.max(0, this.#backoffUntilMs - this.#nowFn());
        scheduleNext(Math.max(baseDelay, remainingBackoff));
      }, delayMs);
      this.#timer.unref?.();
    };

    scheduleNext(INITIAL_DELAY_MS);
    return true;
  }

  stop() {
    this.#running = false;
    this.#loopId++;
    if (this.#timer) {
      clearTimeout(this.#timer);
      this.#timer = null;
    }
  }

  #loadOrCreateId() {
    try {
      if (fs.existsSync(this.#stateFile)) {
        const parsed = JSON.parse(fs.readFileSync(this.#stateFile, 'utf8'));
        if (parsed && typeof parsed === 'object' && typeof parsed.id === 'string' && UUID_RE.test(parsed.id)) {
          return parsed.id;
        }
      }
    } catch {
      // Fall through and regenerate cleanly.
    }
    const id = crypto.randomUUID();
    writeJsonAtomic(this.#stateFile, { v: 1, id });
    return id;
  }

  #logStateChange(stateKey, message) {
    if (stateKey === this.#lastStateKey) return;
    this.#lastStateKey = stateKey;
    console.log(`[paila-alive] ${message}`);
  }
}
