import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const TOLINO_USAGE_FILE = 'tolino-usage.json';

const KEEP_DAYS = 35;
const MAX_DAYS_PER_UPLOAD = 7;
const MAX_VALUE = 1_000_000;
const DAY_RE = /^\d{4}-\d{2}-\d{2}$/;

/**
 * The only names that are accepted: counts, never titles, article IDs or times of day.
 * Keep in step with `UsageLog.kt` (reader) and `GameStats.kt` (Bergretter).
 */
const KEYS = new Set([
  'open.derbund', 'open.20min', 'open.linkedin', 'open.other',
  'finished.derbund', 'finished.20min', 'finished.linkedin', 'finished.other',
  'edition.morgen', 'edition.mittag', 'edition.abend',
  'read.seconds', 'read.aloud', 'turn.touch', 'turn.key',
  'font.change', 'font.size',
  'quirk.dead', 'quirk.repeat', 'quirk.bounce',
  'sync.ok', 'sync.fail', 'crash.reader', 'battery', 'version',
  'game.easy', 'game.medium', 'game.hard', 'game.won', 'game.lost',
  'game.seconds', 'game.wrong', 'game.joker', 'game.crash',
]);
/** Hardware buttons, whose codes are not documented: key and scan code. */
const BUTTON_RE = /^button\.\d{1,4}_\d{1,4}$/;
const MAX_BUTTONS = 12;

/** @returns {Record<string, Record<string, number>> | null} null if anything is out of shape */
export function parseUsageUpload(body) {
  const isObject = (v) => Boolean(v) && typeof v === 'object' && !Array.isArray(v);
  if (!isObject(body) || Object.keys(body).length !== 1 || !isObject(body.days)) return null;
  const days = Object.entries(body.days);
  if (days.length === 0 || days.length > MAX_DAYS_PER_UPLOAD) return null;
  for (const [day, counts] of days) {
    if (!DAY_RE.test(day) || !Number.isFinite(Date.parse(day)) || !isObject(counts)) return null;
    const names = Object.keys(counts);
    if (names.filter((name) => BUTTON_RE.test(name)).length > MAX_BUTTONS) return null;
    if (!names.every((name) => KEYS.has(name) || BUTTON_RE.test(name))) return null;
    if (!Object.values(counts).every((n) => Number.isInteger(n) && n >= 0 && n <= MAX_VALUE)) return null;
  }
  return Object.fromEntries(days);
}

/** Daily counters of the Tolino. A later upload of a day replaces the earlier one, so repeats never add up. */
export class TolinoUsageStore {
  #file;
  #now;

  constructor({ stateDir, now = () => Date.now() }) {
    this.#file = path.join(stateDir, TOLINO_USAGE_FILE);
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
