import crypto from 'node:crypto';

const DEFAULT_TTL_MS = 180_000;
const TOKEN_PREFIX = 'pas_';

function hashToken(rawToken) {
  return crypto.createHash('sha256').update(rawToken, 'utf8').digest('hex');
}

/**
 * In-memory per-order session token store for agy MCP calls.
 * Raw tokens (`pas_<32 random bytes, base64url>`) are never persisted or stored in memory;
 * only their SHA-256 digests are retained until expiry, turn completion, or cancellation.
 */
export class AgentSessionStore {
  #nowFn;
  #ttlMs;
  #sessions = new Map();

  constructor({ nowFn = () => Date.now(), ttlMs = DEFAULT_TTL_MS } = {}) {
    this.#nowFn = typeof nowFn === 'function' ? nowFn : () => Date.now();
    const parsed = Number(ttlMs);
    this.#ttlMs = Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : DEFAULT_TTL_MS;
  }

  get ttlMs() {
    return this.#ttlMs;
  }

  issue(orderId) {
    const cleanOrderId = String(orderId ?? '').trim();
    if (!cleanOrderId) {
      throw new TypeError('orderId is required to issue an agent session token');
    }
    this.#pruneExpired();
    const rawToken = `${TOKEN_PREFIX}${crypto.randomBytes(32).toString('base64url')}`;
    const digest = hashToken(rawToken);
    const expiresAtMs = this.#nowFn() + this.#ttlMs;
    this.#sessions.set(digest, { orderId: cleanOrderId, expiresAtMs });
    return rawToken;
  }

  resolve(rawToken) {
    if (typeof rawToken !== 'string' || !rawToken.startsWith(TOKEN_PREFIX) || rawToken.length < 16) {
      return null;
    }
    const digest = hashToken(rawToken);
    const entry = this.#sessions.get(digest);
    if (!entry) return null;
    if (this.#nowFn() > entry.expiresAtMs) {
      this.#sessions.delete(digest);
      return null;
    }
    return { orderId: entry.orderId };
  }

  revoke(rawToken) {
    if (typeof rawToken !== 'string' || !rawToken) return false;
    return this.#sessions.delete(hashToken(rawToken));
  }

  revokeForOrder(orderId) {
    const cleanOrderId = String(orderId ?? '').trim();
    if (!cleanOrderId) return 0;
    let removed = 0;
    for (const [digest, entry] of this.#sessions.entries()) {
      if (entry.orderId === cleanOrderId) {
        this.#sessions.delete(digest);
        removed += 1;
      }
    }
    return removed;
  }

  activeCount() {
    this.#pruneExpired();
    return this.#sessions.size;
  }

  #pruneExpired() {
    const now = this.#nowFn();
    for (const [digest, entry] of this.#sessions.entries()) {
      if (now > entry.expiresAtMs) {
        this.#sessions.delete(digest);
      }
    }
  }
}
