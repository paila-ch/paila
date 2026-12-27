import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const TOLINO_EDITION_FILE = 'tolino-edition.json';
export const TOLINO_EDITION_PREV_FILE = 'tolino-edition.prev.json';

export const PAPER_DEFS = Object.freeze([
  Object.freeze({ id: 'derbund', label: 'Der Bund', concurrency: 1 }),
  Object.freeze({ id: '20min', label: '20 Minuten', concurrency: 2 }),
]);

const MAX_CANDIDATES = 80;
const MAX_ARTICLES_PER_PAPER = 50;
const MIN_PARAGRAPHS = 2;
const MIN_ARTICLE_CHARS = 400;
const MAX_TITLE_CHARS = 200;
const MAX_ARTICLE_CHARS = 20_000;
const MAX_EDITION_BYTES = 1024 * 1024;
const MIN_USABLE_FOR_PUBLISH = 3;
const MAX_PARAGRAPH_CHARS = 1200;
const SPLIT_TARGET_CHARS = 900;
const BUILD_DEADLINE_MS = 10 * 60 * 1000;
const SCHEDULER_TICK_MS = 60_000;
const RETRY_BACKOFF_MINUTES = Object.freeze([10, 20, 40]);
const MAX_ATTEMPTS_PER_DAY = 6;

export const ARTICLE_ID_RE = /^(derbund|20min)-[0-9a-f]{12}$/;
export const EDITION_ID_RE = /^\d{4}-\d{2}-\d{2}-[0-9a-f]{12}$/;

function sha256Hex(input) {
  return crypto.createHash('sha256').update(String(input), 'utf8').digest('hex');
}

function atomicWriteWithFsync(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
  let fd = null;
  try {
    fd = fs.openSync(tmp, 'wx', 0o600);
    const buf = Buffer.from(content, 'utf8');
    fs.writeSync(fd, buf, 0, buf.length);
    fs.fsyncSync(fd);
    fs.closeSync(fd);
    fd = null;
    fs.renameSync(tmp, filePath);
  } catch (err) {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch { /* ignore */ }
    }
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

export function computeArticleId(paperId, rawUrl) {
  const cleanPaperId = String(paperId || '').trim().toLowerCase();
  const parsed = new URL(String(rawUrl || '').trim());
  const canonical = `${parsed.origin}${parsed.pathname}`;
  return `${cleanPaperId}-${sha256Hex(canonical).slice(0, 12)}`;
}

export function computeEditionId(date, papers) {
  const hash = sha256Hex(JSON.stringify({ date, papers })).slice(0, 12);
  return `${date}-${hash}`;
}

export function formatLocalDate(ms, timezone = 'Europe/Zurich') {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: timezone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(new Date(ms));
  const get = (t) => parts.find((p) => p.type === t)?.value || '';
  return `${get('year')}-${get('month')}-${get('day')}`;
}

export function formatLocalTimeHHMM(ms, timezone = 'Europe/Zurich') {
  const parts = new Intl.DateTimeFormat('en-GB', {
    timeZone: timezone,
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).formatToParts(new Date(ms));
  let hour = parts.find((p) => p.type === 'hour')?.value || '00';
  const minute = parts.find((p) => p.type === 'minute')?.value || '00';
  if (hour === '24') hour = '00';
  return `${hour.padStart(2, '0')}:${minute.padStart(2, '0')}`;
}

function stripControlAndBidi(raw) {
  return String(raw || '')
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]+/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function splitLongParagraph(text, targetChars = SPLIT_TARGET_CHARS) {
  const parts = [];
  let remaining = text.trim();
  while (remaining.length > MAX_PARAGRAPH_CHARS) {
    let splitAt = -1;
    // Look for sentence-ending punctuation followed by whitespace within targetChars.
    const window = remaining.slice(0, targetChars + 1);
    const matches = [...window.matchAll(/[.!?…](?=\s)/g)];
    if (matches.length > 0) {
      splitAt = matches[matches.length - 1].index + 1;
    } else {
      const spaceIdx = remaining.lastIndexOf(' ', targetChars);
      splitAt = spaceIdx > Math.floor(targetChars * 0.4) ? spaceIdx : targetChars;
    }
    const piece = remaining.slice(0, splitAt).trim();
    if (piece) parts.push(piece);
    remaining = remaining.slice(splitAt).trim();
  }
  if (remaining) parts.push(remaining);
  return parts;
}

export function normalizeParagraphs(rawText, title = '') {
  const cleanTitle = stripControlAndBidi(title).toLowerCase();
  const rawBlocks = String(rawText || '').replace(/\r\n?/g, '\n').split(/\n\s*\n/);
  const paragraphs = [];
  for (const block of rawBlocks) {
    const cleaned = stripControlAndBidi(block);
    if (!cleaned) continue;
    if (paragraphs.length === 0 && cleanTitle && cleaned.toLowerCase() === cleanTitle) {
      continue;
    }
    if (cleaned.length > MAX_PARAGRAPH_CHARS) {
      paragraphs.push(...splitLongParagraph(cleaned, SPLIT_TARGET_CHARS));
    } else {
      paragraphs.push(cleaned);
    }
  }
  return paragraphs;
}

const VALID_PUBLISHED_DATE_RE = /^(?:\d{4}-\d{2}-\d{2}(?:[T\s]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?)?|(?:[A-Za-z]{3},\s+)?\d{1,2}\s+[A-Za-z]{3}\s+\d{4}\s+\d{2}:\d{2}(?::\d{2})?\s+(?:GMT|UTC|CET|CEST|UT|[+-]\d{4}))$/;

function normalizePublishedAt(raw) {
  const clean = stripControlAndBidi(raw || '');
  if (!clean || !VALID_PUBLISHED_DATE_RE.test(clean)) {
    return { publishedAt: '', publishedMs: null };
  }
  const isoPrefix = clean.match(/^(\d{4})-(\d{2})-(\d{2})/);
  if (isoPrefix) {
    const y = Number(isoPrefix[1]);
    const m = Number(isoPrefix[2]);
    const d = Number(isoPrefix[3]);
    const dt = new Date(Date.UTC(y, m - 1, d));
    if (dt.getUTCFullYear() !== y || dt.getUTCMonth() !== m - 1 || dt.getUTCDate() !== d) {
      return { publishedAt: '', publishedMs: null };
    }
  }
  const parsed = Date.parse(clean);
  if (!Number.isFinite(parsed)) {
    return { publishedAt: '', publishedMs: null };
  }
  if (/^\d{4}-\d{2}-\d{2}$/.test(clean)) {
    return { publishedAt: clean, publishedMs: parsed };
  }
  return { publishedAt: new Date(parsed).toISOString(), publishedMs: parsed };
}

function capArticleParagraphs(paragraphs, maxChars = MAX_ARTICLE_CHARS) {
  const out = [];
  let total = 0;
  for (const p of paragraphs) {
    if (total >= maxChars) break;
    if (total + p.length <= maxChars) {
      out.push(p);
      total += p.length;
    } else {
      const room = maxChars - total;
      if (room >= 20) {
        out.push(p.slice(0, room).trim());
        total += room;
      }
      break;
    }
  }
  return out;
}

function enforceEditionSizeCap(edition) {
  let serialized = JSON.stringify(edition);
  while (Buffer.byteLength(serialized, 'utf8') > MAX_EDITION_BYTES) {
    let longest = null;
    for (const p of edition.papers) {
      if (p.articles.length > 0 && (!longest || p.articles.length > longest.articles.length)) {
        longest = p;
      }
    }
    if (!longest) break;
    longest.articles.pop();
    edition.editionId = computeEditionId(edition.date, edition.papers);
    serialized = JSON.stringify(edition);
  }
  return serialized;
}

function readJsonFile(filePath) {
  if (!fs.existsSync(filePath)) return null;
  try {
    const parsed = JSON.parse(fs.readFileSync(filePath, 'utf8'));
    if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.papers)) return null;
    return parsed;
  } catch {
    return null;
  }
}

export class TolinoEditionBuilder {
  #stateDir;
  #editionPath;
  #prevPath;
  #newspaperStore;
  #timezone;
  #editionTime;
  #now;
  #onPublished;
  #current = null;
  #previous = null;
  #inFlight = null;
  #timer = null;
  #lastError = '';
  #lastPaperStats = [];
  #attemptDate = '';
  #attemptsToday = 0;
  #nextRetryAt = 0;

  constructor({
    stateDir = '',
    newspaperStore = null,
    timezone = 'Europe/Zurich',
    editionTime = '06:15',
    now = () => Date.now(),
    onPublished = null,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#editionPath = path.join(stateDir, TOLINO_EDITION_FILE);
    this.#prevPath = path.join(stateDir, TOLINO_EDITION_PREV_FILE);
    this.#newspaperStore = newspaperStore;
    this.#timezone = timezone || 'Europe/Zurich';
    this.#editionTime = editionTime || '06:15';
    this.#now = typeof now === 'function' ? now : () => Date.now();
    this.#onPublished = typeof onPublished === 'function' ? onPublished : null;
  }

  get editionPath() {
    return this.#editionPath;
  }

  get prevPath() {
    return this.#prevPath;
  }

  load() {
    this.#current = readJsonFile(this.#editionPath);
    this.#previous = readJsonFile(this.#prevPath);
    return this;
  }

  getEdition() {
    return this.#current ? structuredClone(this.#current) : null;
  }

  getPreviousEdition() {
    return this.#previous ? structuredClone(this.#previous) : null;
  }

  findArticle(editionId, articleId) {
    const cleanArticleId = String(articleId || '').trim();
    if (!cleanArticleId) return null;
    const cleanEditionId = String(editionId || '').trim();
    const candidates = [this.#current, this.#previous].filter(Boolean);
    for (const edition of candidates) {
      if (cleanEditionId && edition.editionId !== cleanEditionId) continue;
      for (const paper of edition.papers || []) {
        const article = (paper.articles || []).find((a) => a.id === cleanArticleId);
        if (article) {
          return { edition, paper, article };
        }
      }
    }
    return null;
  }

  getStatus() {
    const statsById = new Map(this.#lastPaperStats.map((s) => [s.id, s]));
    const papers = PAPER_DEFS.map((def) => {
      const stat = statsById.get(def.id);
      const currentPaper = this.#current?.papers?.find((p) => p.id === def.id);
      return {
        id: def.id,
        date: currentPaper?.date || stat?.date || '',
        usable: currentPaper ? currentPaper.articles.length : (stat?.usable ?? 0),
        paywalled: stat?.paywalled ?? 0,
        failed: stat?.failed ?? 0,
        carriedForward: Boolean(stat?.carriedForward),
      };
    });
    return {
      building: Boolean(this.#inFlight),
      editionId: this.#current?.editionId || '',
      date: this.#current?.date || '',
      generatedAt: this.#current?.generatedAt || '',
      lastError: this.#lastError,
      papers,
    };
  }

  build({ reason = 'manual' } = {}) {
    if (this.#inFlight) {
      return this.#inFlight;
    }
    this.#inFlight = this.#runBuild({ reason }).finally(() => {
      this.#inFlight = null;
    });
    return this.#inFlight;
  }

  async #fetchPaper(def, today, deadlineMs) {
    const stat = {
      id: def.id,
      date: today,
      usable: 0,
      paywalled: 0,
      failed: 0,
      carriedForward: false,
    };

    const prevPaper = this.#current?.papers?.find((p) => p.id === def.id) || null;
    let candidates = [];
    try {
      candidates = await this.#newspaperStore.fetchFeedItems(def.id, { limit: MAX_CANDIDATES });
    } catch {
      stat.failed += 1;
      if (prevPaper && prevPaper.articles.length > 0) {
        stat.carriedForward = true;
        stat.date = prevPaper.date;
        stat.usable = prevPaper.articles.length;
        return { paper: structuredClone(prevPaper), stat, incomplete: true };
      }
      return { paper: { id: def.id, label: def.label, date: today, articles: [] }, stat, incomplete: true };
    }

    const uniqueCandidates = [];
    const seenCandidateIds = new Set();
    for (const [order, item] of candidates.entries()) {
      if (uniqueCandidates.length >= MAX_CANDIDATES) break;
      let articleId = '';
      try {
        articleId = computeArticleId(def.id, item?.url);
      } catch {
        stat.failed += 1;
        continue;
      }
      if (seenCandidateIds.has(articleId)) continue;
      seenCandidateIds.add(articleId);
      uniqueCandidates.push({ item, order, articleId });
    }

    const accepted = [];
    let nextIdx = 0;

    const processCandidate = async ({ item, order, articleId }) => {
      if (this.#now() >= deadlineMs) return;
      let fetched;
      try {
        fetched = await this.#newspaperStore.fetchArticleText(item.url);
      } catch {
        stat.failed += 1;
        return;
      }
      if (fetched?.paywalled === true) {
        stat.paywalled += 1;
        return;
      }
      const title = stripControlAndBidi(item.title).slice(0, MAX_TITLE_CHARS);
      if (!title) {
        stat.failed += 1;
        return;
      }
      const normalized = normalizeParagraphs(fetched?.text || '', title);
      const totalChars = normalized.reduce((sum, p) => sum + p.length, 0);
      if (normalized.length < MIN_PARAGRAPHS || totalChars < MIN_ARTICLE_CHARS) {
        stat.failed += 1;
        return;
      }
      const paragraphs = capArticleParagraphs(normalized, MAX_ARTICLE_CHARS);
      const itemPub = normalizePublishedAt(item.publishedAt);
      const { publishedAt, publishedMs } = itemPub.publishedMs !== null
        ? itemPub
        : normalizePublishedAt(fetched?.publishedAt);
      accepted.push({
        order,
        publishedMs,
        article: {
          id: articleId,
          title,
          publishedAt,
          paragraphs,
        },
      });
    };

    if (def.concurrency <= 1) {
      for (const candidate of uniqueCandidates) {
        if (this.#now() >= deadlineMs) break;
        await processCandidate(candidate);
      }
    } else {
      const worker = async () => {
        while (this.#now() < deadlineMs) {
          const idx = nextIdx++;
          if (idx >= uniqueCandidates.length) break;
          await processCandidate(uniqueCandidates[idx]);
        }
      };
      const workers = [];
      for (let i = 0; i < def.concurrency; i++) workers.push(worker());
      await Promise.all(workers);
    }

    // Sort newest publication timestamp first; undated articles follow in feed order.
    accepted.sort((a, b) => {
      const aHas = Number.isFinite(a.publishedMs);
      const bHas = Number.isFinite(b.publishedMs);
      if (aHas && bHas && a.publishedMs !== b.publishedMs) {
        return b.publishedMs - a.publishedMs;
      }
      if (aHas !== bHas) return aHas ? -1 : 1;
      if (a.order !== b.order) return a.order - b.order;
      return a.article.id < b.article.id ? -1 : a.article.id > b.article.id ? 1 : 0;
    });
    const unique = accepted.slice(0, MAX_ARTICLES_PER_PAPER).map(({ article }) => article);

    stat.usable = unique.length;
    if (unique.length < MIN_USABLE_FOR_PUBLISH && prevPaper && prevPaper.articles.length > 0) {
      stat.carriedForward = true;
      stat.date = prevPaper.date;
      stat.usable = prevPaper.articles.length;
      return { paper: structuredClone(prevPaper), stat, incomplete: true };
    }

    return {
      paper: { id: def.id, label: def.label, date: today, articles: unique },
      stat,
      incomplete: unique.length < MIN_USABLE_FOR_PUBLISH,
    };
  }

  async #runBuild({ reason }) {
    const startMs = this.#now();
    const today = formatLocalDate(startMs, this.#timezone);
    const deadlineMs = startMs + BUILD_DEADLINE_MS;

    if (this.#attemptDate !== today) {
      this.#attemptDate = today;
      this.#attemptsToday = 0;
      this.#nextRetryAt = 0;
    }
    this.#attemptsToday += 1;

    const papers = [];
    const stats = [];
    let anyIncomplete = false;

    for (const [i, def] of PAPER_DEFS.entries()) {
      // Split the remaining time so a slow first paper cannot starve the following ones.
      const nowMs = this.#now();
      const paperDeadlineMs = nowMs + (deadlineMs - nowMs) / (PAPER_DEFS.length - i);
      const result = await this.#fetchPaper(def, today, paperDeadlineMs);
      papers.push(result.paper);
      stats.push(result.stat);
      if (result.incomplete || result.paper.date !== today) {
        anyIncomplete = true;
      }
    }

    this.#lastPaperStats = stats;

    const hasAnyContent = papers.some((p) => p.articles.length > 0);
    if (!hasAnyContent) {
      this.#lastError = 'No paper has usable articles';
      this.#scheduleRetry(startMs);
      return { ok: false, reason, error: 'NO_CONTENT', papers: stats };
    }

    const edition = {
      schemaVersion: 1,
      editionId: computeEditionId(today, papers),
      date: today,
      generatedAt: new Date(this.#now()).toISOString(),
      papers,
    };

    const serialized = enforceEditionSizeCap(edition);
    this.#lastError = '';

    if (anyIncomplete) {
      this.#scheduleRetry(startMs);
    } else {
      this.#nextRetryAt = 0;
    }

    if (this.#current && this.#current.editionId === edition.editionId) {
      return { ok: true, reason, unchanged: true, editionId: edition.editionId, incomplete: anyIncomplete };
    }

    if (this.#current && fs.existsSync(this.#editionPath)) {
      const prevContent = fs.readFileSync(this.#editionPath, 'utf8');
      atomicWriteWithFsync(this.#prevPath, prevContent);
      this.#previous = structuredClone(this.#current);
    }
    atomicWriteWithFsync(this.#editionPath, serialized);
    this.#current = JSON.parse(serialized);

    if (this.#onPublished) {
      try {
        await this.#onPublished(this.getEdition());
      } catch (err) {
        console.error(`[paila-tolino] onPublished callback error: ${err?.message || err}`);
      }
    }

    return { ok: true, reason, unchanged: false, editionId: edition.editionId, incomplete: anyIncomplete };
  }

  #scheduleRetry(nowMs) {
    if (this.#attemptsToday >= MAX_ATTEMPTS_PER_DAY) {
      this.#nextRetryAt = 0;
      return;
    }
    const idx = Math.min(this.#attemptsToday - 1, RETRY_BACKOFF_MINUTES.length - 1);
    this.#nextRetryAt = nowMs + RETRY_BACKOFF_MINUTES[idx] * 60_000;
  }

  shouldBuildNow(nowMs = this.#now()) {
    if (this.#inFlight) return false;
    const today = formatLocalDate(nowMs, this.#timezone);
    const localHHMM = formatLocalTimeHHMM(nowMs, this.#timezone);
    if (localHHMM < this.#editionTime) return false;

    if (this.#attemptDate !== today) {
      this.#attemptDate = today;
      this.#attemptsToday = 0;
      this.#nextRetryAt = 0;
    }

    if (this.#attemptsToday >= MAX_ATTEMPTS_PER_DAY) return false;
    if (this.#nextRetryAt > 0 && nowMs < this.#nextRetryAt) return false;

    const papers = this.#current?.papers || [];
    if (papers.length < PAPER_DEFS.length) return true;
    return PAPER_DEFS.some((def) => {
      const p = papers.find((x) => x.id === def.id);
      // A sparse paper without a predecessor to carry forward is dated today but incomplete.
      return !p || p.date !== today || p.articles.length < MIN_USABLE_FOR_PUBLISH;
    });
  }

  tick() {
    if (!this.shouldBuildNow()) return null;
    return this.build({ reason: 'schedule' });
  }

  start() {
    if (this.#timer) return;
    this.#timer = setInterval(() => {
      const p = this.tick();
      if (p) {
        p.catch((err) => {
          console.error(`[paila-tolino] scheduled edition build failed: ${err?.message || err}`);
        });
      }
    }, SCHEDULER_TICK_MS);
    this.#timer.unref?.();
  }

  stop() {
    if (this.#timer) {
      clearInterval(this.#timer);
      this.#timer = null;
    }
  }
}
