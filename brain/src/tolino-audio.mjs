import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

export const AUDIO_KEY_PATTERN = '(?:derbund|20min)-[0-9a-f]{12}-[0-9a-f]{12}';
const ARTICLES_PER_PAPER = 10;
const MAX_FAILURES = 3;
const RETRY_MS = 60_000;
const BATTERY_RECHECK_MS = 10 * 60_000;
const MIN_BATTERY_PCT = 50;
const MIN_BATTERY_PCT_URGENT = 15;
// A worn battery can report plenty of charge while its voltage collapses under load.
const MIN_BATTERY_MV = 3700;
const MIN_BATTERY_MV_URGENT = 3400;
const ADTS_RATES = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000];

/** Same key as AudioKey.of() in the reader app: article id plus a hash of the exact text. */
export function audioKey(article) {
  const text = [article.title, ...article.paragraphs].join('\n\n');
  return `${article.id}-${crypto.createHash('sha256').update(text, 'utf8').digest('hex').slice(0, 12)}`;
}

/** Duration of concatenated ADTS frames in ms; throws when the data is not clean ADTS. */
export function adtsDurationMs(buf) {
  let pos = 0;
  let ms = 0;
  while (pos < buf.length) {
    if (pos + 7 > buf.length || buf[pos] !== 0xff || (buf[pos + 1] & 0xf0) !== 0xf0) {
      throw new Error('Invalid AAC data');
    }
    const rate = ADTS_RATES[(buf[pos + 2] >> 2) & 0xf];
    const length = ((buf[pos + 3] & 3) << 11) | (buf[pos + 4] << 3) | (buf[pos + 5] >> 5);
    if (!rate || length < 7 || pos + length > buf.length) throw new Error('Invalid AAC data');
    ms += (1024 * 1000) / rate;
    pos += length;
  }
  return ms;
}

/**
 * Prepares article recordings for the Tolino. PAILA's voice engine writes them to files; nothing is
 * played here. Mode 'open' records articles opened on the reader, 'all' also prepares the first
 * articles of each paper ahead, and 'off' (the default) records nothing and removes old recordings.
 */
export class TolinoAudio {
  #mode;
  #dir;
  #editionBuilder;
  #bridgeClient;
  #isBusy;
  #retryMs;
  #running = false;
  #working = null;
  #timer = null;
  #urgentKey = '';
  #failures = new Map();
  // Paragraphs already recorded for unfinished articles, so an interruption costs nothing.
  #partial = new Map();

  constructor({ mode = 'off', stateDir, editionBuilder, bridgeClient, isBusy = () => false, retryMs = RETRY_MS }) {
    this.#mode = mode;
    this.#dir = path.join(stateDir, 'tolino-audio');
    this.#editionBuilder = editionBuilder;
    this.#bridgeClient = bridgeClient;
    this.#isBusy = isBusy;
    this.#retryMs = retryMs;
  }

  start() {
    if (this.#mode === 'off') {
      fs.rmSync(this.#dir, { recursive: true, force: true });
      return;
    }
    this.#running = true;
    this.refresh();
  }

  stop() {
    this.#running = false;
    clearTimeout(this.#timer);
  }

  /** Call after a new edition: drops old recordings and prepares the new ones. */
  refresh() {
    if (!this.#running) return;
    this.#prune();
    this.#wake(0);
  }

  /** @returns {{status: 'ready', path: string, offsets: number[]} | {status: 'pending'|'missing'}} */
  request(key, { urgent = false } = {}) {
    if (this.#mode === 'off') return { status: 'missing' };
    const ready = this.#read(key);
    if (ready) return { status: 'ready', ...ready };
    if (!this.#articles().has(key) || (this.#failures.get(key) || 0) >= MAX_FAILURES) return { status: 'missing' };
    if (urgent && this.#urgentKey !== key) {
      this.#urgentKey = key;
      this.#wake(0);
    }
    return { status: this.#mode === 'all' || this.#urgentKey === key ? 'pending' : 'missing' };
  }

  /** Resolves when the current preparation round is over. */
  async idle() {
    await this.#working;
  }

  #articles() {
    const out = new Map();
    for (const edition of [this.#editionBuilder.getEdition(), this.#editionBuilder.getPreviousEdition()]) {
      for (const paper of edition?.papers || []) {
        for (const article of paper.articles || []) out.set(audioKey(article), article);
      }
    }
    return out;
  }

  #read(key) {
    try {
      const { offsets } = JSON.parse(fs.readFileSync(path.join(this.#dir, `${key}.json`), 'utf8'));
      const file = path.join(this.#dir, `${key}.aac`);
      return fs.existsSync(file) ? { path: file, offsets } : null;
    } catch {
      return null;
    }
  }

  #prune() {
    const valid = this.#articles();
    let names = [];
    try {
      names = fs.readdirSync(this.#dir);
    } catch {
      // Nothing recorded yet.
    }
    for (const name of names) {
      if (!valid.has(name.split('.')[0])) fs.rmSync(path.join(this.#dir, name), { force: true });
    }
    for (const map of [this.#failures, this.#partial]) {
      for (const key of map.keys()) if (!valid.has(key)) map.delete(key);
    }
  }

  #wake(delayMs) {
    if (!this.#running || this.#working) return;
    clearTimeout(this.#timer);
    this.#timer = setTimeout(() => {
      this.#working = this.#work()
        .catch((err) => {
          console.error(`[paila-tolino] audio: ${err?.message || err}`);
          return this.#retryMs;
        })
        .then((nextMs) => {
          this.#working = null;
          if (nextMs !== null) this.#wake(nextMs);
        });
    }, delayMs);
    this.#timer.unref?.();
  }

  #nextKey() {
    const open = (key) => (this.#failures.get(key) || 0) < MAX_FAILURES && !this.#read(key);
    if (this.#urgentKey && this.#articles().has(this.#urgentKey) && open(this.#urgentKey)) {
      return { key: this.#urgentKey, urgent: true };
    }
    this.#urgentKey = '';
    if (this.#mode !== 'all') return null;
    for (const paper of this.#editionBuilder.getEdition()?.papers || []) {
      for (const article of (paper.articles || []).slice(0, ARTICLES_PER_PAPER)) {
        const key = audioKey(article);
        if (open(key)) return { key, urgent: false };
      }
    }
    return null;
  }

  /** Works through the queue; returns ms until the next try, or null when there is nothing left to do. */
  async #work() {
    for (;;) {
      if (!this.#running) return null;
      const next = this.#nextKey();
      if (!next) return null;
      if (this.#isBusy()) return this.#retryMs;
      const outcome = await this.#record(next.key, this.#articles().get(next.key), next.urgent);
      if (outcome === 'retry') return this.#retryMs;
      if (outcome === 'battery') return BATTERY_RECHECK_MS;
    }
  }

  async #batteryAllows(urgent) {
    const res = await this.#bridgeClient.callTool('phone.device_status', {}, { source: 'trusted' });
    const pct = res?.data?.batteryPct;
    if (res?.data?.charging) return true;
    const mv = res?.data?.batteryVoltageMv;
    if (Number.isFinite(mv) && mv < (urgent ? MIN_BATTERY_MV_URGENT : MIN_BATTERY_MV)) return false;
    return Number.isFinite(pct) && pct >= (urgent ? MIN_BATTERY_PCT_URGENT : MIN_BATTERY_PCT);
  }

  /** @returns {Promise<'done'|'failed'|'retry'|'battery'>} */
  async #record(key, article, urgent) {
    const progress = this.#partial.get(key) || { next: 0, parts: [], offsets: [], ms: 0, sampleRate: 0 };
    this.#partial.set(key, progress);
    const { parts, offsets } = progress;
    const texts = [article.title, ...article.paragraphs];
    for (; progress.next < texts.length; progress.next++) {
      const i = progress.next;
      // Another article was just opened: this one continues later.
      if (this.#urgentKey && this.#urgentKey !== key) return 'done';
      if (!this.#running || this.#isBusy()) return 'retry';
      if (!(await this.#batteryAllows(urgent))) return 'battery';
      if (i > 0) offsets[i - 1] = Math.round(progress.ms);
      let res;
      try {
        res = await this.#bridgeClient.callTool(
          'phone.audio_synthesize',
          { text: texts[i], locale: 'de-CH' },
          { source: 'trusted' }
        );
      } catch {
        return 'retry';
      }
      const error = String(res?.data?.error || '');
      if (error === 'busy') return 'retry';
      // Punctuation-only paragraphs have nothing to say.
      if (error === 'No speakable text') continue;
      try {
        if (!res?.ok || !res.data?.audioBase64) throw new Error(error || 'Synthesis failed');
        if (progress.sampleRate && res.data.sampleRate !== progress.sampleRate) throw new Error('Sample rate changed');
        progress.sampleRate = res.data.sampleRate;
        const buf = Buffer.from(res.data.audioBase64, 'base64');
        progress.ms += adtsDurationMs(buf);
        parts.push(buf);
      } catch (err) {
        this.#partial.delete(key);
        const count = (this.#failures.get(key) || 0) + 1;
        this.#failures.set(key, count);
        console.error(`[paila-tolino] audio for ${key} failed (${count}/${MAX_FAILURES}): ${err.message}`);
        return count >= MAX_FAILURES ? 'failed' : 'retry';
      }
    }
    this.#partial.delete(key);
    if (parts.length === 0) {
      this.#failures.set(key, MAX_FAILURES);
      return 'failed';
    }
    fs.mkdirSync(this.#dir, { recursive: true, mode: 0o700 });
    const file = path.join(this.#dir, `${key}.aac`);
    fs.writeFileSync(`${file}.tmp`, Buffer.concat(parts), { mode: 0o600 });
    fs.renameSync(`${file}.tmp`, file);
    // Written last: a recording counts as ready only once its offsets exist.
    fs.writeFileSync(path.join(this.#dir, `${key}.json`), JSON.stringify({ offsets }), { mode: 0o600 });
    return 'done';
  }
}
