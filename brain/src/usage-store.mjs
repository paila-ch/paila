import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

const KEEP_DAYS = 35;
const MAX_DAYS_PER_UPLOAD = 7;
const MAX_VALUE = 1_000_000;
const DAY_RE = /^\d{4}-\d{2}-\d{2}$/;

/**
 * Checks an upload of `UsageLog.kt`. Only names in `keys` pass, so counts can never carry content.
 * @returns {Record<string, Record<string, number>> | null} null if anything is out of shape
 */
export function parseCounters(body, keys, { extraRe = null, maxExtra = 0 } = {}) {
  const isObject = (v) => Boolean(v) && typeof v === 'object' && !Array.isArray(v);
  if (!isObject(body) || Object.keys(body).length !== 1 || !isObject(body.days)) return null;
  const days = Object.entries(body.days);
  if (days.length === 0 || days.length > MAX_DAYS_PER_UPLOAD) return null;
  for (const [day, counts] of days) {
    if (!DAY_RE.test(day) || !Number.isFinite(Date.parse(day)) || !isObject(counts)) return null;
    const extra = Object.keys(counts).filter((name) => !keys.has(name));
    if (extra.length > maxExtra || !extra.every((name) => extraRe?.test(name))) return null;
    if (!Object.values(counts).every((n) => Number.isInteger(n) && n >= 0 && n <= MAX_VALUE)) return null;
  }
  return Object.fromEntries(days);
}

/** Daily counters in one 0600 file. A later upload of a day replaces the earlier one, so repeats never add up. */
export class UsageStore {
  #file;
  #now;

  constructor({ stateDir, fileName, now = () => Date.now() }) {
    this.#file = path.join(stateDir, fileName);
    this.#now = now;
  }

  #load() {
    try {
      const saved = JSON.parse(fs.readFileSync(this.#file, 'utf8'));
      if (saved?.days && typeof saved.days === 'object') return saved;
    } catch { /* first upload, or damaged */ }
    return { days: {}, updatedAt: null };
  }

  record(days) {
    const merged = { ...this.#load().days, ...days };
    const kept = Object.keys(merged).sort().slice(-KEEP_DAYS);
    const content = JSON.stringify({
      updatedAt: new Date(this.#now()).toISOString(),
      days: Object.fromEntries(kept.map((day) => [day, merged[day]])),
    });
    fs.mkdirSync(path.dirname(this.#file), { recursive: true, mode: 0o700 });
    const tmp = `${this.#file}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
    try {
      fs.writeFileSync(tmp, content, { mode: 0o600, flag: 'wx' });
      fs.renameSync(tmp, this.#file);
    } catch (err) {
      fs.rmSync(tmp, { force: true });
      throw err;
    }
  }

  getRecent(count = 8) {
    const { days, updatedAt } = this.#load();
    const recent = Object.keys(days).sort().slice(-count);
    return { updatedAt, days: Object.fromEntries(recent.map((day) => [day, days[day]])) };
  }
}
