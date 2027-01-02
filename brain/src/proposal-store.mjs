import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const DEFAULT_PROPOSAL_TTL_MS = 24 * 60 * 60 * 1000;
export const MAX_PENDING_PER_HELPER = 3;

const VALID_STATUSES = new Set([
  'pending',
  'approved',
  'running',
  'done',
  'declined',
  'expired',
  'error',
]);

function cleanLine(value, maxLen = 400) {
  return String(value ?? '')
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g, '')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, maxLen);
}

/**
 * Atomic JSON store for helper proposals awaiting owner approval.
 * Persists to `<stateDir>/proposals.json` with 0600 permissions.
 */
export class ProposalStore {
  #filePath;
  #maxProposals;
  #defaultTtlMs;
  #proposals = [];
  #loaded = false;

  constructor({
    stateDir,
    maxProposals = 100,
    defaultTtlMs = DEFAULT_PROPOSAL_TTL_MS,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, 'proposals.json');
    this.#maxProposals = Math.max(1, Number(maxProposals) || 100);
    this.#defaultTtlMs = Math.max(1_000, Number(defaultTtlMs) || DEFAULT_PROPOSAL_TTL_MS);
  }

  get filePath() {
    return this.#filePath;
  }

  load() {
    if (this.#loaded) return this;
    this.#proposals = [];
    if (fs.existsSync(this.#filePath)) {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (raw) {
        const parsed = JSON.parse(raw);
        const list = Array.isArray(parsed)
          ? parsed
          : (Array.isArray(parsed?.proposals) ? parsed.proposals : []);
        for (const item of list) {
          if (item && typeof item === 'object' && typeof item.id === 'string' && typeof item.draftAction === 'string') {
            this.#proposals.push(this.#normalize(item));
          }
        }
        this.#prune();
      }
    }
    this.#loaded = true;
    return this;
  }

  createProposal({
    helperChatId,
    helperName,
    rawText,
    draftAction,
    ttlMs = this.#defaultTtlMs,
    nowMs = Date.now(),
  } = {}) {
    this.load();
    const cleanChatId = String(helperChatId ?? '').trim();
    if (!cleanChatId) throw new TypeError('helperChatId is required');
    const cleanName = cleanLine(helperName || 'Helper', 40) || 'Helper';
    const cleanDraft = cleanLine(draftAction, 400);
    if (!cleanDraft) throw new TypeError('draftAction must be non-empty');
    const cleanRaw = String(rawText ?? '').trim().slice(0, 2000);
    const safeTtl = Math.max(1_000, Number(ttlMs) || this.#defaultTtlMs);

    const proposal = {
      id: `prop_${crypto.randomBytes(6).toString('hex')}`,
      helperChatId: cleanChatId,
      helperName: cleanName,
      rawText: cleanRaw,
      draftAction: cleanDraft,
      status: 'pending',
      decidedBy: '',
      orderId: null,
      summary: '',
      error: '',
      createdAt: nowMs,
      updatedAt: nowMs,
      expiresAt: nowMs + safeTtl,
    };

    this.#proposals.push(proposal);
    this.#prune();
    this.#save();
    return structuredClone(proposal);
  }

  getProposal(id) {
    this.load();
    const key = String(id || '').trim();
    if (!key) return null;
    const found = this.#proposals.find((p) => p.id === key);
    return found ? structuredClone(found) : null;
  }

  listProposals({ status = '', limit = 20 } = {}) {
    this.load();
    const safeLimit = Math.max(1, Math.min(this.#maxProposals, Number(limit) || 20));
    const filterStatus = String(status || '').trim().toLowerCase();
    const filtered = filterStatus
      ? this.#proposals.filter((p) => p.status === filterStatus)
      : this.#proposals;
    return [...filtered]
      .sort((a, b) => b.createdAt - a.createdAt)
      .slice(0, safeLimit)
      .map((p) => structuredClone(p));
  }

  listPending(nowMs = Date.now()) {
    this.expireStale(nowMs);
    return this.listProposals({ status: 'pending', limit: this.#maxProposals })
      .sort((a, b) => a.createdAt - b.createdAt);
  }

  countPendingByHelper(helperChatId, nowMs = Date.now()) {
    this.expireStale(nowMs);
    const target = String(helperChatId ?? '').trim();
    if (!target) return 0;
    return this.#proposals.filter((p) => p.status === 'pending' && p.helperChatId === target).length;
  }

  /**
   * Marks overdue pending proposals as expired. Returns the newly expired entries.
   */
  expireStale(nowMs = Date.now()) {
    this.load();
    const expired = [];
    for (const p of this.#proposals) {
      if (p.status === 'pending' && p.expiresAt <= nowMs) {
        p.status = 'expired';
        p.updatedAt = nowMs;
        expired.push(structuredClone(p));
      }
    }
    if (expired.length > 0) {
      this.#save();
    }
    return expired;
  }

  /**
   * Atomically transitions a pending proposal to `running` (approve) or `declined`.
   * Prevents duplicate execution if owner taps both the tablet UI and Telegram.
   */
  claimDecision(id, { approve, decidedBy = 'app', nowMs = Date.now() } = {}) {
    this.load();
    this.expireStale(nowMs);
    const p = this.#proposals.find((item) => item.id === String(id || '').trim());
    if (!p) return { ok: false, status: 404, error: 'Proposal not found' };
    if (p.status === 'expired') {
      return { ok: false, status: 409, error: 'Proposal has expired', proposal: structuredClone(p) };
    }
    if (p.status !== 'pending') {
      return { ok: false, status: 409, error: `Proposal already ${p.status}`, proposal: structuredClone(p) };
    }
    p.status = approve ? 'running' : 'declined';
    p.decidedBy = decidedBy === 'telegram' ? 'telegram' : 'app';
    p.updatedAt = nowMs;
    this.#save();
    return { ok: true, proposal: structuredClone(p) };
  }

  recoverInterrupted({ beforeMs = Date.now() } = {}) {
    this.load();
    const recovered = [];
    const now = Date.now();
    for (const p of this.#proposals) {
      if (p.status !== 'running') continue;
      if (Number.isFinite(beforeMs) && !(p.updatedAt < beforeMs)) continue;
      p.status = 'error';
      p.error = 'interrupted';
      p.updatedAt = now;
      recovered.push(structuredClone(p));
    }
    if (recovered.length > 0) {
      this.#save();
    }
    return recovered;
  }

  claimRetry(orderId) {
    this.load();
    const target = String(orderId || '').trim();
    if (!target) return null;
    const p = this.#proposals.find(
      (item) => item.orderId === target && item.status === 'error' && item.error === 'interrupted'
    );
    if (!p) return null;
    p.status = 'running';
    p.error = '';
    p.updatedAt = Date.now();
    this.#save();
    return structuredClone(p);
  }

  updateProposal(id, patch = {}) {
    this.load();
    const p = this.#proposals.find((item) => item.id === String(id || '').trim());
    if (!p) return null;
    if (patch.status !== undefined) {
      const nextStatus = String(patch.status).trim().toLowerCase();
      if (!VALID_STATUSES.has(nextStatus)) {
        throw new TypeError(`Invalid proposal status "${patch.status}"`);
      }
      p.status = nextStatus;
    }
    if (patch.orderId !== undefined) {
      p.orderId = patch.orderId ? String(patch.orderId) : null;
    }
    if (patch.summary !== undefined) {
      p.summary = String(patch.summary ?? '').trim();
    }
    if (patch.error !== undefined) {
      p.error = String(patch.error ?? '').trim();
    }
    if (patch.decidedBy !== undefined) {
      p.decidedBy = String(patch.decidedBy ?? '').trim();
    }
    p.updatedAt = Date.now();
    this.#save();
    return structuredClone(p);
  }

  #prune() {
    if (this.#proposals.length <= this.#maxProposals) return;
    // Prefer dropping oldest non-pending entries first so live pending decisions survive.
    const keepPending = this.#proposals.filter((p) => p.status === 'pending' || p.status === 'running');
    const finished = this.#proposals.filter((p) => p.status !== 'pending' && p.status !== 'running');
    const allowedFinished = Math.max(0, this.#maxProposals - keepPending.length);
    const trimmedFinished = allowedFinished > 0 ? finished.slice(-allowedFinished) : [];
    this.#proposals = [...trimmedFinished, ...keepPending]
      .sort((a, b) => a.createdAt - b.createdAt)
      .slice(-this.#maxProposals);
  }

  #normalize(raw) {
    const status = VALID_STATUSES.has(String(raw.status || '').toLowerCase())
      ? String(raw.status).toLowerCase()
      : 'pending';
    const createdAt = Number(raw.createdAt) || Date.now();
    return {
      id: String(raw.id),
      helperChatId: String(raw.helperChatId || '').trim(),
      helperName: cleanLine(raw.helperName || 'Helper', 40) || 'Helper',
      rawText: String(raw.rawText || '').trim().slice(0, 2000),
      draftAction: cleanLine(raw.draftAction || '', 400),
      status,
      decidedBy: String(raw.decidedBy || ''),
      orderId: raw.orderId ? String(raw.orderId) : null,
      summary: String(raw.summary || ''),
      error: String(raw.error || ''),
      createdAt,
      updatedAt: Number(raw.updatedAt) || createdAt,
      expiresAt: Number(raw.expiresAt) || (createdAt + this.#defaultTtlMs),
    };
  }

  #save() {
    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    const payload = { proposals: this.#proposals };
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#filePath);
  }
}
