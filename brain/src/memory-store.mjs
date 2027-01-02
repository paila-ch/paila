import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

const VALID_SOURCES = new Set(['trusted', 'untrusted']);

function tokenize(text) {
  return String(text || '')
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .trim()
    .split(/\s+/)
    .filter((t) => t.length >= 2);
}

function cosineSimilarity(a, b) {
  if (!Array.isArray(a) || !Array.isArray(b) || a.length === 0 || a.length !== b.length) {
    return 0;
  }
  let dot = 0;
  let normA = 0;
  let normB = 0;
  for (let i = 0; i < a.length; i++) {
    const x = a[i];
    const y = b[i];
    if (typeof x !== 'number' || typeof y !== 'number' || !Number.isFinite(x) || !Number.isFinite(y)) return 0;
    dot += x * y;
    normA += x * x;
    normB += y * y;
  }
  if (normA === 0 || normB === 0) return 0;
  return dot / (Math.sqrt(normA) * Math.sqrt(normB));
}

/**
 * Local-first episodic + semantic memory store backed by append-only JSONL.
 * Zero native dependencies so it installs cleanly on Termux ARM64 and Pixel AVF Linux.
 */
export class LocalMemoryStore {
  #filePath;
  #maxEntries;
  #entries = [];
  #dedupeIndex = new Map();
  #loaded = false;
  #corruptLinesSkipped = 0;

  constructor({ stateDir, filename = 'memory.jsonl', maxEntries = 5_000 } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, filename);
    this.#maxEntries = Math.max(100, Number(maxEntries) || 5_000);
  }

  get filePath() {
    return this.#filePath;
  }

  get corruptLinesSkipped() {
    return this.#corruptLinesSkipped;
  }

  load() {
    if (this.#loaded) return this;
    this.#entries = [];
    this.#dedupeIndex.clear();
    this.#corruptLinesSkipped = 0;
    if (fs.existsSync(this.#filePath)) {
      const raw = fs.readFileSync(this.#filePath, 'utf8');
      for (const line of raw.split('\n')) {
        const trimmed = line.trim();
        if (!trimmed) continue;
        try {
          const parsed = JSON.parse(trimmed);
          if (parsed && typeof parsed === 'object' && !Array.isArray(parsed) && typeof parsed.text === 'string') {
            parsed.source = VALID_SOURCES.has(parsed.source) ? parsed.source : 'untrusted';
            parsed.ts = Number.isFinite(parsed.ts) ? parsed.ts : 0;
            parsed.kind = typeof parsed.kind === 'string' && parsed.kind.trim() ? parsed.kind : 'note';
            this.#entries.push(parsed);
          } else {
            this.#corruptLinesSkipped++;
          }
        } catch {
          this.#corruptLinesSkipped++;
        }
      }
      this.#trimToMaxEntries();
      this.#rebuildDedupeIndex();
    }
    this.#loaded = true;
    return this;
  }

  #trimToMaxEntries() {
    if (this.#entries.length <= this.#maxEntries) return;
    let excess = this.#entries.length - this.#maxEntries;
    const kept = [];
    for (const e of this.#entries) {
      if (excess > 0 && e.kind !== 'fact') {
        excess--;
        continue;
      }
      kept.push(e);
    }
    this.#entries = excess > 0 ? kept.slice(excess) : kept;
  }

  hasDedupeKey(dedupeKey) {
    this.load();
    if (!dedupeKey) return false;
    return this.#dedupeIndex.has(String(dedupeKey));
  }

  #rebuildDedupeIndex() {
    this.#dedupeIndex.clear();
    for (const e of this.#entries) {
      if (e.dedupeKey) {
        this.#dedupeIndex.set(String(e.dedupeKey), e);
      }
    }
  }

  remember({
    kind = 'note',
    source = 'untrusted',
    text = '',
    metadata = {},
    embedding = null,
    dedupeKey = null,
    ts = Date.now(),
  }) {
    this.load();
    const cleanText = String(text || '').trim();
    if (!cleanText) {
      throw new TypeError('Memory text must be non-empty');
    }
    const normalizedSource = VALID_SOURCES.has(source) ? source : 'untrusted';
    const normalizedDedupeKey = dedupeKey ? String(dedupeKey) : null;
    if (normalizedDedupeKey) {
      const existing = this.#dedupeIndex.get(normalizedDedupeKey);
      if (existing) return existing;
    }

    const entry = {
      id: `mem_${crypto.randomBytes(6).toString('hex')}`,
      ts: Number.isFinite(ts) ? ts : Date.now(),
      kind: String(kind || 'note'),
      source: normalizedSource,
      text: cleanText,
      metadata: metadata && typeof metadata === 'object' && !Array.isArray(metadata) ? metadata : {},
      ...(normalizedDedupeKey ? { dedupeKey: normalizedDedupeKey } : {}),
      ...(Array.isArray(embedding) ? { embedding } : {}),
    };

    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    fs.appendFileSync(this.#filePath, `${JSON.stringify(entry)}\n`, { encoding: 'utf8', mode: 0o600 });
    this.#entries.push(entry);
    if (normalizedDedupeKey) {
      this.#dedupeIndex.set(normalizedDedupeKey, entry);
    }

    if (this.#entries.length > this.#maxEntries) {
      this.#trimToMaxEntries();
      this.#rebuildDedupeIndex();
      this.compact();
    }
    return entry;
  }

  get(id) {
    this.load();
    if (typeof id !== 'string' || !id) return null;
    const entry = this.#entries.find((e) => e.id === id);
    return entry ? { ...entry, metadata: { ...(entry.metadata || {}) } } : null;
  }

  update(id, patch = {}) {
    if (typeof id !== 'string' || !id) return null;
    this.#loaded = false;
    this.load();
    const idx = this.#entries.findIndex((e) => e.id === id);
    if (idx === -1) return null;
    const current = this.#entries[idx];
    const next = { ...current };
    if (patch && typeof patch === 'object') {
      if (patch.text !== undefined) {
        const cleanText = String(patch.text || '').trim();
        if (!cleanText) {
          throw new TypeError('Memory text must be non-empty');
        }
        next.text = cleanText;
      }
      if (patch.metadata && typeof patch.metadata === 'object' && !Array.isArray(patch.metadata)) {
        next.metadata = { ...(current.metadata || {}), ...patch.metadata };
      }
    }
    this.#entries[idx] = next;
    this.#rebuildDedupeIndex();
    this.compact();
    return { ...next, metadata: { ...(next.metadata || {}) } };
  }

  delete(id) {
    if (typeof id !== 'string' || !id) return false;
    this.#loaded = false;
    this.load();
    const before = this.#entries.length;
    this.#entries = this.#entries.filter((e) => e.id !== id);
    if (this.#entries.length === before) return false;
    this.#rebuildDedupeIndex();
    this.compact();
    return true;
  }

  listByKind(kind) {
    this.load();
    const targetKind = String(kind || '');
    return this.#entries
      .filter((e) => e.kind === targetKind)
      .reverse()
      .sort((a, b) => (b.ts || 0) - (a.ts || 0))
      .map((e) => ({ ...e, metadata: { ...(e.metadata || {}) } }));
  }

  compact() {
    this.load();
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    try {
      fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
      const body = this.#entries.map((e) => JSON.stringify(e)).join('\n') + (this.#entries.length ? '\n' : '');
      fs.writeFileSync(tmp, body, { encoding: 'utf8', mode: 0o600 });
      fs.renameSync(tmp, this.#filePath);
    } catch (err) {
      try { fs.unlinkSync(tmp); } catch { /* ignore */ }
      this.#loaded = false;
      throw err;
    }
  }

  #isVisibleInRecall(entry) {
    if (entry.kind !== 'fact') return true;
    return entry.metadata?.status === 'approved';
  }

  recent(limit = 20, { kinds = null } = {}) {
    this.load();
    const safeLimit = Math.max(1, Math.min(200, Number(limit) || 20));
    const kindSet = Array.isArray(kinds) && kinds.length > 0 ? new Set(kinds) : null;
    const filtered = this.#entries.filter(
      (e) => this.#isVisibleInRecall(e) && (!kindSet || kindSet.has(e.kind))
    );
    return filtered.slice(-safeLimit).reverse();
  }

  /**
   * Hybrid lexical + optional dense-embedding recall with recency tie-breaker.
   */
  recall(query, { limit = 5, kinds = null, embedding = null } = {}) {
    this.load();
    const safeLimit = Math.max(1, Math.min(50, Number(limit) || 5));
    const queryTokens = tokenize(query);
    const kindSet = Array.isArray(kinds) && kinds.length > 0 ? new Set(kinds) : null;

    if (queryTokens.length === 0 && !Array.isArray(embedding)) {
      return this.recent(safeLimit, { kinds });
    }

    const candidates = this.#entries.filter(
      (e) => this.#isVisibleInRecall(e) && (!kindSet || kindSet.has(e.kind))
    );
    const scored = [];
    for (const entry of candidates) {
      let lexicalScore = 0;
      if (queryTokens.length > 0) {
        const entryTokens = new Set(tokenize(`${entry.kind} ${entry.text}`));
        let hits = 0;
        for (const t of queryTokens) {
          if (entryTokens.has(t)) hits++;
        }
        lexicalScore = hits / queryTokens.length;
      }
      const semanticScore = Array.isArray(embedding) && Array.isArray(entry.embedding)
        ? Math.max(0, cosineSimilarity(embedding, entry.embedding))
        : 0;

      const score = Array.isArray(embedding)
        ? (semanticScore * 0.7 + lexicalScore * 0.3)
        : lexicalScore;

      if (score > 0) {
        scored.push({ entry, score });
      }
    }

    scored.sort((a, b) => (b.score - a.score) || (b.entry.ts - a.entry.ts));
    return scored.slice(0, safeLimit).map(({ entry, score }) => ({ ...entry, score: Number(score.toFixed(4)) }));
  }

  count() {
    this.load();
    return this.#entries.length;
  }
}
