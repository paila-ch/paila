import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { computeArticleId } from './tolino-edition-builder.mjs';
import { chunkStartOffset, chunkIndexAtOffset } from './newspaper-reader.mjs';

export const TOLINO_HANDOFF_FILE = 'tolino-handoff.json';

const HANDOFF_TTL_MS = 24 * 60 * 60 * 1000;
const MAX_READ_ALOUD_CHARS = 6_000;
const DEFAULT_SPEAK_TIMEOUT_MS = 8_000;

const DEVICE_WORD_RE = /(?<!\p{L})(?:tolino|e-?reader|lesegerät)(?!\p{L})/iu;
const ACTION_WORD_RE = /(?<!\p{L})(?:zeig\p{L}*|öffne\p{L}*|schick\p{L}*|send\p{L}*|leg\p{L}*|bring\p{L}*|lese(?:n)?)(?!\p{L})/iu;
const EXCLUDED_DOMAIN_RE = /(?<!\p{L})(?:e-?mails?|mails?|fotos?|photos?|kalender|termin\p{L}*|sms|telegram)(?!\p{L})/iu;

const STOP_WORDS = new Set([
  'der', 'die', 'das', 'den', 'dem', 'des', 'ein', 'eine', 'einen', 'einer', 'einem',
  'und', 'oder', 'aber', 'mit', 'von', 'für', 'aus', 'über', 'auf', 'bei', 'nach', 'zu',
  'ich', 'mir', 'mich', 'dir', 'du', 'wir', 'sie', 'es', 'ist', 'sind', 'war', 'hat', 'haben',
  'bitte', 'zeig', 'zeige', 'öffne', 'schick', 'schicke', 'sende', 'leg', 'lege', 'bring', 'bringe',
  'lesen', 'lies', 'tolino', 'reader', 'lesegerät', 'artikel', 'nummer', 'heute', 'zeitung', 'bund', 'minuten',
]);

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

function withTimeout(promise, ms) {
  let timer;
  return new Promise((resolve, reject) => {
    timer = setTimeout(() => {
      reject(new Error('TIMEOUT'));
    }, ms);
    timer.unref?.();
    Promise.resolve(promise).then(
      (val) => {
        clearTimeout(timer);
        resolve(val);
      },
      (err) => {
        clearTimeout(timer);
        reject(err);
      }
    );
  });
}

function paragraphCharOffset(paragraphs, paragraphIndex) {
  let offset = 0;
  for (let i = 0; i < paragraphIndex && i < paragraphs.length; i++) {
    offset += paragraphs[i].length + 2; // "\n\n" separator
  }
  return offset;
}

function paragraphIndexAtOffset(paragraphs, offset) {
  if (!Array.isArray(paragraphs) || paragraphs.length === 0) return 0;
  const target = Math.max(0, Number(offset) || 0);
  let cursor = 0;
  for (let i = 0; i < paragraphs.length; i++) {
    const end = cursor + paragraphs[i].length;
    if (target < end) return i;
    cursor = end + 2;
  }
  return paragraphs.length - 1;
}

/**
 * Single-slot persisted handoff store for PAILA -> Tolino (D4).
 * No ack endpoint: server expires entries after 24 h; Tolino tracks last_handoff_id (D3).
 */
export class TolinoHandoffStore {
  #filePath;
  #now;
  #current = null;

  constructor({ stateDir = '', now = () => Date.now() } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, TOLINO_HANDOFF_FILE);
    this.#now = typeof now === 'function' ? now : () => Date.now();
  }

  get filePath() {
    return this.#filePath;
  }

  load() {
    if (!fs.existsSync(this.#filePath)) {
      this.#current = null;
      return this;
    }
    try {
      const parsed = JSON.parse(fs.readFileSync(this.#filePath, 'utf8'));
      if (
        parsed
        && typeof parsed.id === 'string'
        && typeof parsed.editionId === 'string'
        && typeof parsed.articleId === 'string'
        && Number.isInteger(parsed.paragraph)
        && typeof parsed.expiresAt === 'string'
      ) {
        this.#current = parsed;
      } else {
        this.#current = null;
      }
    } catch {
      this.#current = null;
    }
    return this;
  }

  getPending() {
    if (!this.#current) return null;
    const expiresMs = Date.parse(this.#current.expiresAt);
    if (!Number.isFinite(expiresMs) || this.#now() >= expiresMs) {
      return null;
    }
    return { ...this.#current };
  }

  set({ editionId, articleId, paragraph = 0 }) {
    const nowMs = this.#now();
    const handoff = {
      id: `h_${crypto.randomBytes(8).toString('hex')}`,
      editionId: String(editionId),
      articleId: String(articleId),
      paragraph: Math.max(0, Math.floor(Number(paragraph) || 0)),
      createdAt: new Date(nowMs).toISOString(),
      expiresAt: new Date(nowMs + HANDOFF_TTL_MS).toISOString(),
    };
    atomicWriteWithFsync(this.#filePath, JSON.stringify(handoff, null, 2));
    this.#current = handoff;
    return { ...handoff };
  }

  clear() {
    this.#current = null;
    try {
      fs.rmSync(this.#filePath, { force: true });
    } catch {
      // ignore
    }
  }

  remapToEdition(edition) {
    const pending = this.getPending();
    if (!pending) {
      if (this.#current) this.clear();
      return null;
    }
    if (!edition || !Array.isArray(edition.papers)) return null;
    let matchedArticle = null;
    for (const paper of edition.papers) {
      const found = (paper.articles || []).find((a) => a.id === pending.articleId);
      if (found) {
        matchedArticle = found;
        break;
      }
    }
    if (!matchedArticle) {
      this.clear();
      return null;
    }
    const maxParagraph = Math.max(0, (matchedArticle.paragraphs?.length || 1) - 1);
    const updated = {
      ...pending,
      editionId: edition.editionId,
      paragraph: Math.max(0, Math.min(maxParagraph, pending.paragraph)),
    };
    atomicWriteWithFsync(this.#filePath, JSON.stringify(updated, null, 2));
    this.#current = updated;
    return { ...updated };
  }
}

/**
 * Verbatim Tolino -> PAILA read-aloud handler (D2).
 * Must never receive or import orderStore, memory, agyRunner, or httpRunner.
 */
export function createReadAloudHandler({
  editionBuilder,
  bridgeClient,
  newspaperStore = null,
  isBusy = () => false,
  speakTimeoutMs = DEFAULT_SPEAK_TIMEOUT_MS,
} = {}) {
  return async function readAloud({ editionId, articleId, paragraph = 0 } = {}) {
    const found = editionBuilder?.findArticle?.(editionId, articleId);
    if (!found) {
      return { ok: false, status: 404, code: 'UNKNOWN_ARTICLE' };
    }
    const { paper, article } = found;
    const paragraphs = Array.isArray(article.paragraphs) ? article.paragraphs : [];
    const pIdx = Number(paragraph);
    if (!Number.isInteger(pIdx) || pIdx < 0 || pIdx >= paragraphs.length) {
      return { ok: false, status: 400, code: 'INVALID_REQUEST' };
    }
    if (isBusy?.()) {
      return { ok: false, status: 409, code: 'BUSY' };
    }

    const parts = [];
    let totalChars = 0;
    if (pIdx === 0 && article.title) {
      const title = String(article.title).trim();
      if (title) {
        parts.push(title);
        totalChars += title.length;
      }
    }
    for (let i = pIdx; i < paragraphs.length; i++) {
      const para = String(paragraphs[i] || '').trim();
      if (!para) continue;
      const sep = parts.length > 0 ? 2 : 0;
      if (parts.length > 0 && totalChars + sep + para.length > MAX_READ_ALOUD_CHARS) {
        break;
      }
      if (parts.length === 0 && para.length > MAX_READ_ALOUD_CHARS) {
        parts.push(para.slice(0, MAX_READ_ALOUD_CHARS));
        break;
      }
      parts.push(para);
      totalChars += sep + para.length;
    }
    const text = parts.join('\n\n').trim();
    if (!text) {
      return { ok: false, status: 400, code: 'INVALID_REQUEST' };
    }

    if (!bridgeClient?.callTool) {
      return { ok: false, status: 503, code: 'SPEAK_UNAVAILABLE' };
    }

    try {
      // One shared budget: the reader gives up after 10 s, so never start speech later than that.
      const deadline = Date.now() + speakTimeoutMs;
      await withTimeout(
        bridgeClient.callTool('phone.audio_stop', {}, { source: 'trusted' }),
        speakTimeoutMs
      ).catch(() => null);

      const remainingMs = deadline - Date.now();
      if (remainingMs <= 0) {
        return { ok: false, status: 503, code: 'SPEAK_UNAVAILABLE' };
      }
      const speakRes = await withTimeout(
        bridgeClient.callTool('phone.audio_speak', { text }, { source: 'trusted' }),
        remainingMs
      );
      if (!speakRes?.ok || speakRes?.data?.ok === false) {
        return { ok: false, status: 503, code: 'SPEAK_UNAVAILABLE' };
      }
    } catch {
      return { ok: false, status: 503, code: 'SPEAK_UNAVAILABLE' };
    }

    // Best-effort bookmark sync so "Lies weiter" picks up from here.
    try {
      const storePaper = newspaperStore?.getPaper?.(paper.id);
      if (storePaper && Array.isArray(storePaper.articles)) {
        const match = storePaper.articles.find((a) => {
          try {
            return a.url && computeArticleId(storePaper.id, a.url) === article.id;
          } catch {
            return false;
          }
        });
        if (match) {
          const joined = paragraphs.join('\n\n');
          const offset = paragraphCharOffset(paragraphs, pIdx);
          const chunkIndex = chunkIndexAtOffset(joined, offset);
          newspaperStore.setReadingState({
            paperId: storePaper.id,
            articleIndex: match.index,
            chunkIndex,
          });
        }
      }
    } catch {
      // Bookmark update is best-effort only.
    }

    return { ok: true, status: 200 };
  };
}

export function isShowOnTolinoRequest(text) {
  const clean = String(text || '').trim();
  if (!clean) return false;
  if (EXCLUDED_DOMAIN_RE.test(clean)) return false;
  return DEVICE_WORD_RE.test(clean) && ACTION_WORD_RE.test(clean);
}

function tokenizeTitle(text) {
  return String(text || '')
    .toLowerCase()
    .split(/[^\p{L}\p{N}]+/u)
    .filter((t) => t.length >= 3 && !STOP_WORDS.has(t));
}

function pickStorePaperId(prompt, newspaperStore) {
  const lower = String(prompt || '').toLowerCase();
  if (/\b20\s*min(?:uten)?\b/.test(lower)) return '20min';
  // Also covers declined forms such as "aus dem Bund" and "im Bund".
  if (/\b(?:der)?bund\b/.test(lower)) return 'derbund';
  const bookmark = newspaperStore?.getReadingState?.();
  if (bookmark?.paperId === 'derbund' || bookmark?.paperId === '20min') {
    return bookmark.paperId;
  }
  return '';
}

function findArticleInEdition(edition, articleId) {
  if (!edition || !Array.isArray(edition.papers)) return null;
  for (const paper of edition.papers) {
    const article = (paper.articles || []).find((a) => a.id === articleId);
    if (article) return { paper, article };
  }
  return null;
}

export function resolveHandoffTarget({
  prompt = '',
  articleId = '',
  paragraph = undefined,
  edition = null,
  newspaperStore = null,
} = {}) {
  if (!edition || !Array.isArray(edition.papers)) return null;

  // Explicit articleId lookup
  if (articleId) {
    const found = findArticleInEdition(edition, articleId);
    if (!found) return null;
    const maxP = Math.max(0, (found.article.paragraphs?.length || 1) - 1);
    const p = typeof paragraph === 'number' && Number.isInteger(paragraph)
      ? Math.max(0, Math.min(maxP, paragraph))
      : 0;
    return {
      editionId: edition.editionId,
      articleId: found.article.id,
      paragraph: p,
      title: found.article.title,
    };
  }

  const cleanPrompt = String(prompt || '').trim();
  const bookmark = newspaperStore?.getReadingState?.() || null;

  // 1. "Artikel N" within the named or bookmarked paper
  const numMatch = cleanPrompt.match(/(?<!\p{L})(?:artikel|nummer)\s*(\d{1,2})(?!\p{L})/iu);
  if (numMatch) {
    const idx = Number(numMatch[1]);
    const paperId = pickStorePaperId(cleanPrompt, newspaperStore);
    if (paperId) {
      const storePaper = newspaperStore?.getPaper?.(paperId);
      const storeArt = storePaper?.articles?.find((a) => a.index === idx);
      if (storeArt?.url) {
        try {
          const aid = computeArticleId(paperId, storeArt.url);
          const found = findArticleInEdition(edition, aid);
          if (found) {
            return {
              editionId: edition.editionId,
              articleId: found.article.id,
              paragraph: 0,
              title: found.article.title,
            };
          }
        } catch {
          // ignore invalid URL
        }
      }
    }
    return null;
  }

  // 2. Title word overlap within the current edition
  const queryTokens = tokenizeTitle(cleanPrompt);
  if (queryTokens.length > 0) {
    let best = null;
    let bestScore = 0;
    for (const paper of edition.papers) {
      for (const article of paper.articles || []) {
        const titleTokens = new Set(tokenizeTitle(article.title));
        let score = 0;
        for (const tok of queryTokens) {
          if (titleTokens.has(tok)) score += 1;
        }
        if (score > bestScore) {
          bestScore = score;
          best = article;
        }
      }
    }
    if (best && bestScore >= 1) {
      return {
        editionId: edition.editionId,
        articleId: best.id,
        paragraph: 0,
        title: best.title,
      };
    }
  }

  // 3. Current reading bookmark (including paragraph mapped via chunkStartOffset)
  if (bookmark?.paperId) {
    const storePaper = newspaperStore?.getPaper?.(bookmark.paperId);
    const storeArt = storePaper?.articles?.find((a) => a.index === bookmark.articleIndex);
    if (storeArt?.url) {
      try {
        const aid = computeArticleId(storePaper.id, storeArt.url);
        const found = findArticleInEdition(edition, aid);
        if (found) {
          const joined = (found.article.paragraphs || []).join('\n\n');
          const offset = chunkStartOffset(joined, bookmark.chunkIndex || 0);
          const pIdx = paragraphIndexAtOffset(found.article.paragraphs || [], offset);
          return {
            editionId: edition.editionId,
            articleId: found.article.id,
            paragraph: pIdx,
            title: found.article.title,
          };
        }
      } catch {
        // ignore
      }
    }
  }

  return null;
}

/** Tries the newest edition first, then the day's earlier ones. */
export function resolveHandoffInDay(editionBuilder, request) {
  for (const { edition } of (editionBuilder?.getEditions?.() || []).reverse()) {
    const target = resolveHandoffTarget({ ...request, edition });
    if (target) return target;
  }
  return null;
}

export function handleShowOnTolino({
  prompt,
  editionBuilder,
  handoffStore,
  newspaperStore,
} = {}) {
  const target = resolveHandoffInDay(editionBuilder, { prompt, newspaperStore });
  if (!target) {
    const msg = 'Diesen Artikel habe ich heute nicht auf dem Tolino. Soll ich ihn dir vorlesen?';
    return { ok: true, isolated: true, text: msg, summary: msg };
  }
  const handoff = handoffStore.set({
    editionId: target.editionId,
    articleId: target.articleId,
    paragraph: target.paragraph,
  });
  const msg = `Ich habe «${target.title}» auf den Tolino gelegt.`;
  return { ok: true, isolated: true, handoff, text: msg, summary: msg };
}
