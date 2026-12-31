import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFile as execFileCb } from 'node:child_process';
import { promisify } from 'node:util';
import { MAX_PINNED_ACTIONS } from './ui-profile-store.mjs';

const execFile = promisify(execFileCb);

export const MAX_LIVE_DIGEST_CHARS = 3600;
export const MAX_PDF_FILE_BYTES = 50 * 1024 * 1024;
export const PAPER_ID_RE = /^[a-z0-9][a-z0-9-]{0,63}$/;
export const DEFAULT_20MIN_RSS_URL = 'https://partner-feeds.20min.ch/rss/20minuten';
export const DEFAULT_20MIN_SCHWEIZ_RSS_URL = 'https://partner-feeds.20min.ch/rss/20minuten/schweiz';
export const DEFAULT_DERBUND_NEWS_XML_URL = 'https://www.derbund.ch/news.xml';
export const DEFAULT_DERBUND_HOME_URL = 'https://www.derbund.ch/';

const DERBUND_UTILITY_SLUG_RE = /(?:impressum|leserbrief|marktplatz|kreuzwortraetsel|archiv-von-tamedia|datenschutz|agb|kontakt|abo-|newsletter)/i;
const DERBUND_HOSTS = new Set(['derbund.ch', 'www.derbund.ch']);

const PAPER_PILL_RE = /^📰\s.*\bbereit$/;
const FEED_IDS = new Set(['20min', 'derbund']);
const PROTECTED_CREDENTIAL_FILES = new Set([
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
]);

export function isValidPaperId(id) {
  const clean = String(id || '').trim().toLowerCase();
  return PAPER_ID_RE.test(clean);
}

function stripControlChars(raw) {
  return String(raw || '').replace(/[\r\n\t\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim();
}

function hasPdfMagicHeader(filePath) {
  const fd = fs.openSync(filePath, 'r');
  try {
    const header = Buffer.alloc(5);
    const bytesRead = fs.readSync(fd, header, 0, 5, 0);
    return bytesRead === 5 && header.toString('ascii') === '%PDF-';
  } finally {
    fs.closeSync(fd);
  }
}

function atomicWrite(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
  try {
    fs.writeFileSync(tmp, content, { mode: 0o600, flag: 'wx' });
    fs.renameSync(tmp, filePath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

function cleanText(raw) {
  return String(raw || '')
    .replace(/\u00a0/g, ' ')
    .replace(/\r\n?/g, '\n')
    .replace(/[ \t]+\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

function decodeXmlEntities(str) {
  return String(str || '')
    .replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, '$1')
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, n) => {
      const cp = Number(n);
      return Number.isInteger(cp) && cp >= 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
    })
    .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => {
      const cp = parseInt(h, 16);
      return Number.isInteger(cp) && cp >= 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : '';
    })
    .replace(/<[^>]+>/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

/**
 * Infers canonical paper identity, display label, quiet pill label, and issue date
 * from a filename or explicit title.
 */
export function detectPaperMeta(filename = '', explicitTitle = '') {
  const base = path.basename(String(filename || '')).normalize('NFC');
  const combined = `${explicitTitle} ${base}`.normalize('NFC').toLowerCase();
  const dateMatch = combined.match(/(?:^|[^0-9])(20\d{2}-\d{2}-\d{2})(?:[^0-9]|$)/);
  const date = dateMatch ? dateMatch[1] : new Date().toISOString().slice(0, 10);

  if (/(?:^|[^a-z])nzz(?:[^a-z]|$)|neue[_\s-]*z[üu]rcher[_\s-]*zeitung/.test(combined)) {
    return { id: 'nzz', label: 'NZZ', pillLabel: '📰 NZZ bereit', date };
  }
  if (/(?:^|[^a-z])der[_\s-]*bund(?:[^a-z]|$)|derbund/.test(combined)) {
    return { id: 'derbund-pdf', label: 'Der Bund', pillLabel: '📰 Bund bereit', date };
  }
  if (/(?:^|[^0-9])20[_\s-]*min(?:uten)?(?:[^a-z]|$)/.test(combined)) {
    return { id: '20min-pdf', label: '20 Minuten', pillLabel: '📰 20 Min bereit', date };
  }
  const cleanTitle = stripControlChars(explicitTitle || base.replace(/\.pdf$/i, ''))
    .replace(/[_-]+/g, ' ')
    .replace(/\b20\d{2}\s*\d{2}\s*\d{2}\b/g, '')
    .replace(/\s+/g, ' ')
    .trim();
  const shortLabel = cleanTitle ? cleanTitle.slice(0, 18).trim() : 'Zeitung';
  const rawId = shortLabel.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '') || 'paper';
  const id = FEED_IDS.has(rawId) ? `${rawId}-pdf` : rawId;
  return {
    id,
    label: shortLabel,
    pillLabel: `📰 ${shortLabel} bereit`.slice(0, 28).trim(),
    date,
  };
}

/**
 * Splits extracted newspaper PDF text (form-feed separated pages) into navigable sections/articles.
 */
export function extractSectionsFromPdfText(rawText, { maxSections = 40 } = {}) {
  const pages = String(rawText || '').split('\f');
  const sections = [];

  for (let pIdx = 0; pIdx < pages.length; pIdx++) {
    const pageText = cleanText(pages[pIdx]);
    if (pageText.length < 80) continue;

    const lines = pageText
      .split('\n')
      .map((l) => l.replace(/\s+/g, ' ').trim())
      .filter(Boolean);

    // Pick a meaningful headline candidate from the top lines of the page.
    let headline = '';
    for (const line of lines.slice(0, 12)) {
      if (line.length < 14 || line.length > 130) continue;
      if (/^(seite|page|\d+|www\.|http|neue zürcher zeitung|donnerstag|freitag|samstag|sonntag|montag|dienstag|mittwoch)/i.test(line)) {
        continue;
      }
      if (/^[\d\s.,:/-]+$/.test(line)) continue;
      headline = line;
      break;
    }
    if (!headline) {
      headline = lines.find((l) => l.length >= 10)?.slice(0, 100) || `Seite ${pIdx + 1}`;
    }

    const bodyLines = lines.filter((l) => l !== headline);
    const summary = bodyLines.join(' ').slice(0, 220).trim();

    sections.push({
      index: sections.length + 1,
      page: pIdx + 1,
      title: headline.slice(0, 120),
      summary,
      text: pageText,
    });

    if (sections.length >= maxSections) break;
  }

  return sections;
}

/**
 * Default PDF text extraction via poppler's `pdftotext`.
 */
export async function defaultExtractPdfText(pdfPath, { timeoutMs = 45_000 } = {}) {
  try {
    const { stdout } = await execFile('pdftotext', ['-enc', 'UTF-8', '--', pdfPath, '-'], {
      timeout: timeoutMs,
      maxBuffer: 32 * 1024 * 1024,
    });
    return String(stdout || '');
  } catch (err) {
    if (err?.code === 'ENOENT') {
      throw new Error('pdftotext is not installed (install poppler in Termux: pkg install poppler)');
    }
    throw new Error(`pdftotext failed: ${err?.message || err}`);
  }
}

/**
 * Parses 20 Minuten RSS XML into normalized article items.
 */
export function parseRssItems(xml, { source = '20min', limit = 12 } = {}) {
  const items = [];
  const matches = String(xml || '').matchAll(/<item\b[^>]*>([\s\S]*?)<\/item>/gi);
  for (const m of matches) {
    if (items.length >= limit) break;
    const block = m[1];
    const titleMatch = block.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
    const linkMatch = block.match(/<link[^>]*>([\s\S]*?)<\/link>/i);
    const descMatch = block.match(/<description[^>]*>([\s\S]*?)<\/description>/i);
    const dateMatch = block.match(/<pubDate[^>]*>([\s\S]*?)<\/pubDate>/i);
    const title = decodeXmlEntities(titleMatch?.[1] || '');
    const url = decodeXmlEntities(linkMatch?.[1] || '');
    const summary = decodeXmlEntities(descMatch?.[1] || '').slice(0, 240);
    if (!title || !url) continue;
    items.push({
      index: items.length + 1,
      source,
      title,
      url,
      summary,
      publishedAt: decodeXmlEntities(dateMatch?.[1] || ''),
    });
  }
  return items;
}

/**
 * Parses Der Bund Google News sitemap (`news.xml`) into normalized article items.
 */
export function parseNewsSitemapItems(xml, { source = 'derbund', limit = 12 } = {}) {
  const items = [];
  const matches = String(xml || '').matchAll(/<url\b[^>]*>([\s\S]*?)<\/url>/gi);
  for (const m of matches) {
    if (items.length >= limit) break;
    const block = m[1];
    const locMatch = block.match(/<loc[^>]*>([\s\S]*?)<\/loc>/i);
    const titleMatch = block.match(/<news:title[^>]*>([\s\S]*?)<\/news:title>/i);
    const dateMatch = block.match(/<news:publication_date[^>]*>([\s\S]*?)<\/news:publication_date>/i)
      || block.match(/<lastmod[^>]*>([\s\S]*?)<\/lastmod>/i);
    const url = decodeXmlEntities(locMatch?.[1] || '');
    const title = decodeXmlEntities(titleMatch?.[1] || '');
    if (!title || !url) continue;
    items.push({
      index: items.length + 1,
      source,
      title,
      url,
      summary: '',
      publishedAt: decodeXmlEntities(dateMatch?.[1] || ''),
    });
  }
  return items;
}

/**
 * Parses top article headlines and links from the Der Bund homepage HTML as a fallback/supplement
 * when `news.xml` returns few items (e.g. holidays).
 */
export function parseDerBundHomepageItems(html, { source = 'derbund', limit = 12 } = {}) {
  const items = [];
  const seen = new Set();
  const matches = String(html || '').matchAll(/<a\b[^>]*href="(\/[a-z0-9-]+-\d{12})"[^>]*>([\s\S]*?)<\/a>/gi);
  for (const m of matches) {
    if (items.length >= limit) break;
    const relPath = m[1];
    if (DERBUND_UTILITY_SLUG_RE.test(relPath)) continue;
    const url = `https://www.derbund.ch${relPath}`;
    if (seen.has(url)) continue;
    const inner = m[2];
    const headingMatch = inner.match(/<h[1-4]\b[^>]*>([\s\S]*?)<\/h[1-4]>/i);
    const title = decodeXmlEntities(headingMatch ? headingMatch[1] : inner)
      .replace(/\u00ad/g, '')
      .replace(/\s+/g, ' ')
      .trim();
    if (title.length < 18) continue;
    seen.add(url);
    items.push({
      index: items.length + 1,
      source,
      title: title.slice(0, 140),
      url,
      summary: '',
      publishedAt: '',
    });
  }
  return items;
}

/**
 * Extracts readable paragraphs from a 20min.ch article HTML page (`__NEXT_DATA__`).
 */
export function extract20MinArticleText(html) {
  const match = String(html || '').match(/<script id="__NEXT_DATA__"[^>]*>([\s\S]*?)<\/script>/i);
  if (!match) return '';
  try {
    const data = JSON.parse(match[1]);
    const texts = [];
    const seen = new Set();
    const pushClean = (raw, minLength = 20) => {
      const strippedInline = String(raw || '').replace(/<\/?(?:a|strong|b|em|i|span|u|mark|sup|sub)\b[^>]*>/gi, '');
      const t = decodeXmlEntities(strippedInline)
        .replace(/\u00ad/g, '')
        .replace(/\s+/g, ' ')
        .trim();
      if (t.length >= minLength && !seen.has(t)) {
        seen.add(t);
        texts.push(t);
      }
    };

    const visit = (node) => {
      if (!node || typeof node !== 'object') return;
      if (Array.isArray(node)) {
        for (const item of node) visit(item);
        return;
      }
      if (node.type === 'text' && typeof node.text === 'string') {
        const t = node.text.trim();
        if (t.length >= 20 && !seen.has(t)) {
          seen.add(t);
          texts.push(t);
        }
      }
      if (typeof node.html === 'string' && node.type === 'paragraph') {
        const t = decodeXmlEntities(node.html);
        if (t.length >= 20 && !seen.has(t)) {
          seen.add(t);
          texts.push(t);
        }
      }
      for (const v of Object.values(node)) visit(v);
    };

    const elements = data?.props?.pageProps?.data?.content?.article?.elements;
    if (Array.isArray(elements)) {
      const blockItemTypes = new Set(['paragraph', 'crosshead', 'lead', 'blockquote']);
      for (const el of elements) {
        if (!el || typeof el !== 'object') continue;
        const elRawText = typeof el.htmlText === 'string'
          ? el.htmlText
          : (typeof el.text === 'string' ? el.text : null);
        if ((el.type === 'lead' || el.type === 'crosshead') && elRawText !== null) {
          pushClean(elRawText, el.type === 'crosshead' ? 3 : 20);
        } else if (el.type === 'textBlockArray' && Array.isArray(el.items)) {
          let buf = '';
          const flushBuf = () => {
            if (buf) {
              pushClean(buf);
              buf = '';
            }
          };
          for (const it of el.items) {
            if (!it || typeof it !== 'object') continue;
            const part = typeof it.htmlText === 'string'
              ? it.htmlText
              : (typeof it.text === 'string' ? it.text : '');
            if (!part) {
              // Items without htmlText/text (e.g. `html` paragraphs) use the generic walk.
              flushBuf();
              visit(it);
              continue;
            }
            if (blockItemTypes.has(it.type)) {
              flushBuf();
              pushClean(part, it.type === 'crosshead' ? 3 : 20);
            } else {
              buf += part;
            }
          }
          flushBuf();
        } else {
          visit(el);
        }
      }
      if (texts.length > 0) {
        return texts.join('\n\n').trim();
      }
    }

    visit(data?.props?.pageProps?.data?.content || data?.props?.pageProps || data);
    return texts.join('\n\n').trim();
  } catch {
    return '';
  }
}

const VALID_PUBLISHED_DATE_RE = /^(?:\d{4}-\d{2}-\d{2}(?:[T\s]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?)?|(?:[A-Za-z]{3},\s+)?\d{1,2}\s+[A-Za-z]{3}\s+\d{4}\s+\d{2}:\d{2}(?::\d{2})?\s+(?:GMT|UTC|CET|CEST|UT|[+-]\d{4}))$/;

function isValidPublishedDate(raw) {
  const clean = String(raw || '').trim();
  if (!clean || !VALID_PUBLISHED_DATE_RE.test(clean)) return false;
  const isoPrefix = clean.match(/^(\d{4})-(\d{2})-(\d{2})/);
  if (isoPrefix) {
    const y = Number(isoPrefix[1]);
    const m = Number(isoPrefix[2]);
    const d = Number(isoPrefix[3]);
    const dt = new Date(Date.UTC(y, m - 1, d));
    if (dt.getUTCFullYear() !== y || dt.getUTCMonth() !== m - 1 || dt.getUTCDate() !== d) {
      return false;
    }
  }
  return Number.isFinite(Date.parse(clean));
}

function extractDerBundPublishedAt(raw) {
  const ldMatches = raw.matchAll(/<script[^>]+type=["']application\/ld\+json["'][^>]*>([\s\S]*?)<\/script>/gi);
  let fallbackDateModified = '';
  for (const m of ldMatches) {
    try {
      const parsed = JSON.parse(m[1]);
      const queue = Array.isArray(parsed) ? [...parsed] : [parsed];
      const visited = new Set();
      while (queue.length > 0) {
        const item = queue.shift();
        if (!item || typeof item !== 'object' || visited.has(item)) continue;
        visited.add(item);
        if (typeof item.datePublished === 'string') {
          const candidate = item.datePublished.trim();
          if (isValidPublishedDate(candidate)) return candidate;
        }
        if (!fallbackDateModified && typeof item.dateModified === 'string') {
          const candidate = item.dateModified.trim();
          if (isValidPublishedDate(candidate)) fallbackDateModified = candidate;
        }
        if (Array.isArray(item['@graph'])) {
          queue.push(...item['@graph']);
        }
        if (item.mainEntity && typeof item.mainEntity === 'object') {
          if (Array.isArray(item.mainEntity)) queue.push(...item.mainEntity);
          else queue.push(item.mainEntity);
        }
      }
    } catch {
      // ignore invalid JSON-LD block
    }
  }
  const metaPatterns = [
    /<meta\b[^>]*property=["']article:published_time["'][^>]*content=["']([^"']+)["']/gi,
    /<meta\b[^>]*content=["']([^"']+)["'][^>]*property=["']article:published_time["']/gi,
  ];
  for (const re of metaPatterns) {
    for (const m of raw.matchAll(re)) {
      const candidate = decodeXmlEntities(m[1]).trim();
      if (isValidPublishedDate(candidate)) return candidate;
    }
  }
  if (fallbackDateModified) return fallbackDateModified;
  const articleMatch = raw.match(/<article\b[^>]*>([\s\S]*?)<\/article>/i);
  const timeScope = articleMatch ? articleMatch[1] : raw;
  for (const m of timeScope.matchAll(/<time\b[^>]*datetime=["']([^"']+)["']/gi)) {
    const candidate = decodeXmlEntities(m[1]).trim();
    if (isValidPublishedDate(candidate)) return candidate;
  }
  return '';
}

/**
 * Extracts article text and paywall flag from a Der Bund HTML page.
 * Prefers unlocked `<p class="...lead|articleParagraph...">` elements (present for free and
 * subscriber-authenticated fetches), falling back to JSON-LD `articleBody`/`description`.
 */
export function extractDerBundArticleText(html) {
  const raw = String(html || '');
  const paywalled = /"isAccessibleForFree"\s*:\s*(?:false|"False")/i.test(raw);
  const publishedAt = extractDerBundPublishedAt(raw);

  const articleMatch = raw.match(/<article\b[^>]*>([\s\S]*?)<\/article>/i);
  const scope = articleMatch ? articleMatch[1] : raw;
  const paragraphs = [];
  const seen = new Set();
  let bodyParagraphCount = 0;
  const pMatches = scope.matchAll(/<p\b[^>]*class="([^"]*\b(?:lead|articleParagraph)\b[^"]*)"[^>]*>([\s\S]*?)<\/p>/gi);
  for (const m of pMatches) {
    const cls = m[1] || '';
    const text = decodeXmlEntities(m[2] || '')
      .replace(/\u00ad/g, '')
      .replace(/\s+/g, ' ')
      .trim();
    if (text.length >= 20 && !seen.has(text)) {
      seen.add(text);
      paragraphs.push(text);
      if (/\barticleParagraph\b/i.test(cls)) bodyParagraphCount += 1;
    }
  }
  if (bodyParagraphCount >= 1) {
    return { text: cleanText(paragraphs.join('\n\n')), paywalled: false, publishedAt };
  }

  const ldMatches = raw.matchAll(/<script[^>]+type=["']application\/ld\+json["'][^>]*>([\s\S]*?)<\/script>/gi);
  for (const m of ldMatches) {
    try {
      const parsed = JSON.parse(m[1]);
      const items = Array.isArray(parsed) ? parsed : [parsed];
      for (const item of items) {
        if (typeof item?.articleBody === 'string' && item.articleBody.trim().length >= 40) {
          return { text: cleanText(item.articleBody), paywalled, publishedAt };
        }
        if (typeof item?.description === 'string' && item.description.trim().length >= 30) {
          return { text: cleanText(item.description), paywalled, publishedAt };
        }
      }
    } catch {
      // ignore invalid JSON-LD block
    }
  }
  if (paragraphs.length > 0) {
    return { text: cleanText(paragraphs.join('\n\n')), paywalled, publishedAt };
  }
  return { text: '', paywalled, publishedAt };
}

function parseSetCookieHeaders(res) {
  const raw = typeof res?.headers?.getSetCookie === 'function'
    ? res.headers.getSetCookie()
    : (res?.headers?.get?.('set-cookie') ? [res.headers.get('set-cookie')] : []);
  const entries = [];
  for (const header of raw) {
    const parts = String(header || '').split(';');
    const first = parts[0].trim();
    const eq = first.indexOf('=');
    if (eq <= 0) continue;
    const name = first.slice(0, eq).trim();
    const value = first.slice(eq + 1).trim();
    let maxAge = null;
    for (let i = 1; i < parts.length; i++) {
      const attr = parts[i].trim();
      const attrEq = attr.indexOf('=');
      if (attrEq > 0 && attr.slice(0, attrEq).trim().toLowerCase() === 'max-age') {
        const parsed = Number(attr.slice(attrEq + 1).trim());
        if (Number.isFinite(parsed)) maxAge = parsed;
      }
    }
    entries.push({ name, value, maxAge });
  }
  return entries;
}

/**
 * Persists ingested newspaper PDFs (NZZ, Der Bund, etc.) and live free news feeds
 * (20 Minuten, Der Bund free), builds a compact digest for Gemini Live 4, tracks reading
 * bookmarks, and manages the quiet Simple-Face "paper ready" pinned pill.
 */
export class NewspaperStore {
  #stateDir;
  #papersDir;
  #readingStatePath;
  #digestPath;
  #displacedPillPath;
  #extractPdfFn;
  #fetchFn;
  #derbundRefreshToken;
  #derbundEntitlementToken = '';
  #onDerbundTokenRotated;
  #derbundLock = Promise.resolve();
  #papers = new Map();
  #readingState = null;

  constructor({
    stateDir = '',
    extractPdfFn = defaultExtractPdfText,
    fetchFn = fetch,
    derbundRefreshToken = '',
    onDerbundTokenRotated = null,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#papersDir = path.join(stateDir, 'papers');
    this.#readingStatePath = path.join(stateDir, 'reading-state.json');
    this.#digestPath = path.join(stateDir, 'reading-context.md');
    this.#displacedPillPath = path.join(stateDir, 'paper-displaced-pill.json');
    this.#extractPdfFn = extractPdfFn;
    this.#fetchFn = fetchFn;
    this.#derbundRefreshToken = String(derbundRefreshToken || '').trim();
    this.#onDerbundTokenRotated = typeof onDerbundTokenRotated === 'function' ? onDerbundTokenRotated : null;
  }

  #runDerbundSerialized(fn) {
    const run = this.#derbundLock.then(fn, fn);
    this.#derbundLock = run.then(() => undefined, () => undefined);
    return run;
  }

  #absorbDerbundCookies(res, jar) {
    for (const { name, value, maxAge } of parseSetCookieHeaders(res)) {
      if (!value || value.toLowerCase() === 'deleted') continue;
      if (maxAge !== null && maxAge <= 0) continue;
      jar.set(name, value);
      if (name === 'entitlementToken') {
        this.#derbundEntitlementToken = value;
      } else if (name === 'refreshToken' && this.#derbundRefreshToken && value !== this.#derbundRefreshToken) {
        this.#derbundRefreshToken = value;
        if (this.#onDerbundTokenRotated) {
          try {
            this.#onDerbundTokenRotated(value);
          } catch {
            console.error('[paila-newspaper] failed to persist rotated Der Bund session token');
          }
        }
      }
    }
  }

  get papersDir() {
    return this.#papersDir;
  }

  get digestPath() {
    return this.#digestPath;
  }

  #resolvePaperFilePath(id, ext) {
    const cleanId = String(id || '').trim().toLowerCase();
    if (!PAPER_ID_RE.test(cleanId)) return null;
    const baseDir = path.resolve(this.#papersDir);
    const candidate = path.resolve(baseDir, `${cleanId}${ext}`);
    if (!candidate.startsWith(baseDir + path.sep)) return null;
    return candidate;
  }

  load() {
    this.#papers.clear();
    if (fs.existsSync(this.#papersDir)) {
      for (const entry of fs.readdirSync(this.#papersDir)) {
        if (!entry.endsWith('.json')) continue;
        try {
          const parsed = JSON.parse(fs.readFileSync(path.join(this.#papersDir, entry), 'utf8'));
          const id = typeof parsed?.id === 'string' ? parsed.id.trim().toLowerCase() : '';
          if (parsed && isValidPaperId(id)) {
            this.#papers.set(id, { ...parsed, id });
          }
        } catch {
          // ignore corrupt paper metadata
        }
      }
    }
    if (fs.existsSync(this.#readingStatePath)) {
      try {
        const parsed = JSON.parse(fs.readFileSync(this.#readingStatePath, 'utf8'));
        if (parsed && isValidPaperId(parsed.paperId)) {
          this.#readingState = {
            ...parsed,
            paperId: String(parsed.paperId).trim().toLowerCase(),
          };
        } else {
          this.#readingState = null;
        }
      } catch {
        this.#readingState = null;
      }
    }
    return this;
  }

  listPapers() {
    return [...this.#papers.values()]
      .sort((a, b) => (b.ingestedAt || 0) - (a.ingestedAt || 0))
      .map((p) => ({
        id: p.id,
        kind: p.kind || 'pdf',
        label: p.label,
        pillLabel: p.pillLabel,
        date: p.date,
        ingestedAt: p.ingestedAt,
        articleCount: Array.isArray(p.articles) ? p.articles.length : 0,
        textPath: p.textPath || '',
        sourcePath: p.sourcePath || '',
      }));
  }

  getPaper(id) {
    const cleanId = String(id || '').trim().toLowerCase();
    if (!isValidPaperId(cleanId)) return null;
    return this.#papers.get(cleanId) || null;
  }

  /**
   * Returns a specific 1-based section/page from a stored PDF paper (never via shell/agy).
   */
  getSectionText(paperId, sectionIndex = 1) {
    const paper = this.getPaper(paperId);
    if (!paper || paper.kind !== 'pdf' || !paper.textPath) return null;
    const textPath = this.#resolvePaperFilePath(paper.id, '.txt');
    if (!textPath || !fs.existsSync(textPath)) return null;
    try {
      const raw = fs.readFileSync(textPath, 'utf8');
      const sections = extractSectionsFromPdfText(raw);
      const idx = Math.max(1, Math.floor(Number(sectionIndex) || 1));
      const found = sections.find((s) => s.index === idx) || sections[idx - 1] || null;
      return found ? { index: found.index, page: found.page, title: found.title, text: found.text } : null;
    } catch {
      return null;
    }
  }

  /**
   * Finds the most relevant sections of a stored PDF paper by keyword overlap,
   * bounded by `maxChars` so isolated LLM calls stay fast and compact.
   */
  findRelevantSections(paperId, query, { limit = 3, maxChars = 12_000 } = {}) {
    const paper = this.getPaper(paperId);
    if (!paper || paper.kind !== 'pdf' || !paper.textPath) return [];
    const textPath = this.#resolvePaperFilePath(paper.id, '.txt');
    if (!textPath || !fs.existsSync(textPath)) return [];
    try {
      const raw = fs.readFileSync(textPath, 'utf8');
      const sections = extractSectionsFromPdfText(raw);
      if (sections.length === 0) return [];

      const stop = new Set(['der', 'die', 'das', 'und', 'oder', 'aber', 'mit', 'von', 'für', 'aus', 'über', 'was', 'wie', 'wer', 'gibt', 'steht', 'heute', 'bitte', 'lies', 'mir', 'den', 'dem', 'ein', 'eine', 'einen', 'einer', 'nzz', 'zeitung', 'artikel', 'themen', 'kurz', 'überblick']);
      const tokens = String(query || '')
        .toLowerCase()
        .split(/[^\p{L}\p{N}]+/u)
        .filter((t) => t.length >= 3 && !stop.has(t));

      const scored = sections.map((s) => {
        const hay = `${s.title}\n${s.text}`.toLowerCase();
        let score = 0;
        for (const tok of tokens) {
          if (s.title.toLowerCase().includes(tok)) score += 4;
          else if (hay.includes(tok)) score += 1;
        }
        return { section: s, score };
      });

      const positive = scored.filter((x) => x.score > 0).sort((a, b) => b.score - a.score);
      if (positive.length === 0) return [];

      const out = [];
      let budget = maxChars;
      for (const { section } of positive.slice(0, Math.max(1, limit))) {
        if (budget <= 200) break;
        const snippet = section.text.slice(0, Math.min(4500, budget)).trim();
        out.push({ index: section.index, page: section.page, title: section.title, text: snippet });
        budget -= snippet.length;
      }
      return out;
    } catch {
      return [];
    }
  }

  /**
   * SSRF-safe fetcher for full free article text from 20 Minuten or Der Bund only.
   */
  async fetchArticleText(rawUrl, { maxBytes = 1_500_000 } = {}) {
    const allowedHosts = new Set(['www.20min.ch', '20min.ch', 'www.derbund.ch', 'derbund.ch']);
    const validateArticleUrl = (candidate) => {
      let parsed;
      try {
        parsed = new URL(String(candidate || '').trim());
      } catch {
        throw new TypeError('Invalid article URL');
      }
      if (parsed.protocol !== 'https:') {
        throw new TypeError('Article URL must use https:');
      }
      const host = parsed.hostname.toLowerCase();
      if (!allowedHosts.has(host)) {
        throw new TypeError(`Disallowed article host: ${host}`);
      }
      return parsed;
    };

    const initialUrl = validateArticleUrl(rawUrl);
    const runFetch = async () => {
      const maxRedirects = 5;
      let current = initialUrl;
      const derbundCookies = new Map();
      if (this.#derbundRefreshToken) {
        derbundCookies.set('refreshToken', this.#derbundRefreshToken);
      }
      if (this.#derbundEntitlementToken) {
        derbundCookies.set('entitlementToken', this.#derbundEntitlementToken);
      }

      let res = null;
      for (let hop = 0; hop <= maxRedirects; hop++) {
        const hopHost = current.hostname.toLowerCase();
        const headers = {
          Accept: 'text/html,application/xhtml+xml',
          'User-Agent': 'Mozilla/5.0 (compatible; PAILA-Reader/1.0)',
        };
        if (DERBUND_HOSTS.has(hopHost) && derbundCookies.size > 0) {
          headers.Cookie = [...derbundCookies.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
        }
        res = await this.#fetchFn(current.toString(), {
          redirect: 'manual',
          headers,
          signal: typeof AbortSignal?.timeout === 'function' ? AbortSignal.timeout(12_000) : undefined,
        });
        if (DERBUND_HOSTS.has(hopHost)) {
          this.#absorbDerbundCookies(res, derbundCookies);
        }
        if (res.status >= 300 && res.status < 400) {
          const location = res.headers?.get?.('location');
          if (!location) {
            throw new Error(`Article redirect (${res.status}) missing Location header`);
          }
          if (hop === maxRedirects) {
            throw new Error('Too many article redirects');
          }
          let nextUrl;
          try {
            nextUrl = new URL(location, current);
          } catch {
            throw new TypeError('Invalid article redirect URL');
          }
          current = validateArticleUrl(nextUrl.toString());
          continue;
        }
        break;
      }
      if (res?.url) {
        current = validateArticleUrl(res.url);
      }
      if (!res?.ok) {
        throw new Error(`Article HTTP ${res?.status}`);
      }
      const host = current.hostname.toLowerCase();
      const html = (await res.text()).slice(0, maxBytes);
      if (host.includes('20min.ch')) {
        return { text: extract20MinArticleText(html), paywalled: false };
      }
      return extractDerBundArticleText(html);
    };

    if (DERBUND_HOSTS.has(initialUrl.hostname.toLowerCase())) {
      return this.#runDerbundSerialized(runFetch);
    }
    return runFetch();
  }

  getPrimaryPdfPaper() {
    const pdfs = [...this.#papers.values()]
      .filter((p) => p.kind === 'pdf')
      .sort((a, b) => (b.ingestedAt || 0) - (a.ingestedAt || 0));
    return pdfs[0] || null;
  }

  getReadingState() {
    return this.#readingState ? { ...this.#readingState } : null;
  }

  setReadingState({ paperId, articleIndex = 1, chunkIndex = 0, overview = false } = {}) {
    const cleanId = String(paperId || '').trim().toLowerCase();
    if (!cleanId) throw new TypeError('paperId is required');
    if (!PAPER_ID_RE.test(cleanId)) throw new TypeError('Invalid paperId');
    this.#readingState = {
      paperId: cleanId,
      articleIndex: Math.max(1, Number(articleIndex) || 1),
      chunkIndex: Math.max(0, Number(chunkIndex) || 0),
      ...(overview === true ? { overview: true } : {}), // only headlines read so far
      updatedAt: Date.now(),
    };
    atomicWrite(this.#readingStatePath, JSON.stringify(this.#readingState, null, 2));
    this.#writeDigest();
    return this.getReadingState();
  }

  async ingestPdf({ filePath, filename = '', title = '' } = {}) {
    const rawPath = String(filePath || '').trim();
    if (!rawPath || !fs.existsSync(rawPath)) {
      throw new Error(`PDF file not found: ${rawPath || '(empty)'}`);
    }
    let resolvedPath;
    try {
      resolvedPath = fs.realpathSync(rawPath);
    } catch {
      throw new Error(`PDF file not accessible: ${rawPath}`);
    }
    if (PROTECTED_CREDENTIAL_FILES.has(path.basename(resolvedPath))) {
      throw new Error(`Refusing to ingest protected file: ${path.basename(resolvedPath)}`);
    }
    const stat = fs.statSync(resolvedPath);
    if (!stat.isFile()) {
      throw new Error(`Not a regular file: ${path.basename(resolvedPath)}`);
    }
    if (stat.size === 0) {
      throw new Error(`PDF file is empty: ${path.basename(resolvedPath)}`);
    }
    if (stat.size > MAX_PDF_FILE_BYTES) {
      throw new Error(`PDF exceeds ${Math.round(MAX_PDF_FILE_BYTES / (1024 * 1024))} MB size limit`);
    }
    if (!hasPdfMagicHeader(resolvedPath)) {
      throw new Error(`File is not a valid PDF (missing %PDF- header): ${path.basename(resolvedPath)}`);
    }

    const meta = detectPaperMeta(filename || resolvedPath, title);
    const paperId = FEED_IDS.has(meta.id) ? `${meta.id}-pdf` : meta.id;
    const textPath = this.#resolvePaperFilePath(paperId, '.txt');
    const metaPath = this.#resolvePaperFilePath(paperId, '.json');
    if (!textPath || !metaPath) {
      throw new Error(`Invalid paper id derived from filename: ${paperId}`);
    }

    const rawText = await this.#extractPdfFn(resolvedPath);
    const cleaned = cleanText(rawText);
    if (!cleaned) {
      throw new Error(`No readable text extracted from ${path.basename(resolvedPath)}`);
    }

    const sections = extractSectionsFromPdfText(rawText);
    fs.mkdirSync(this.#papersDir, { recursive: true, mode: 0o700 });
    atomicWrite(textPath, cleaned);

    const paper = {
      id: paperId,
      kind: 'pdf',
      label: meta.label,
      pillLabel: meta.pillLabel,
      date: meta.date,
      sourcePath: resolvedPath,
      textPath,
      ingestedAt: Date.now(),
      totalChars: cleaned.length,
      articles: sections.map((s) => ({
        index: s.index,
        page: s.page,
        title: s.title,
        summary: s.summary,
      })),
    };
    atomicWrite(metaPath, JSON.stringify(paper, null, 2));
    const previous = this.#papers.get(paper.id);
    this.#papers.set(paper.id, paper);
    // A bookmark into yesterday's issue must not point into today's.
    if (previous && previous.date !== paper.date && this.#readingState?.paperId === paper.id) {
      this.#clearReadingState();
    }
    this.#writeDigest();
    return paper;
  }

  async fetchFeedItems(source, { limit = 10 } = {}) {
    const cleanSource = String(source || '').trim().toLowerCase();
    const safeLimit = Math.max(1, Math.min(100, Math.floor(Number(limit) || 10)));

    if (cleanSource === '20min') {
      const res = await this.#fetchFn(DEFAULT_20MIN_RSS_URL, {
        headers: { Accept: 'application/rss+xml, application/xml, text/xml' },
        signal: typeof AbortSignal?.timeout === 'function' ? AbortSignal.timeout(12_000) : undefined,
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const xml = await res.text();
      return parseRssItems(xml, { source: '20min', limit: safeLimit });
    }

    if (cleanSource === 'derbund') {
      const res = await this.#fetchFn(DEFAULT_DERBUND_NEWS_XML_URL, {
        headers: { Accept: 'application/xml, text/xml' },
        signal: typeof AbortSignal?.timeout === 'function' ? AbortSignal.timeout(12_000) : undefined,
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const xml = await res.text();
      const items = parseNewsSitemapItems(xml, { source: 'derbund', limit: safeLimit });
      if (items.length < safeLimit) {
        await this.#runDerbundSerialized(async () => {
          try {
            const homeJar = new Map();
            if (this.#derbundRefreshToken) homeJar.set('refreshToken', this.#derbundRefreshToken);
            if (this.#derbundEntitlementToken) homeJar.set('entitlementToken', this.#derbundEntitlementToken);
            let homeUrl = DEFAULT_DERBUND_HOME_URL;
            let homeRes = null;
            for (let hop = 0; hop <= 3; hop++) {
              const headers = {
                Accept: 'text/html,application/xhtml+xml',
                'User-Agent': 'Mozilla/5.0 (compatible; PAILA-Reader/1.0)',
              };
              if (homeJar.size > 0) {
                headers.Cookie = [...homeJar.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
              }
              homeRes = await this.#fetchFn(homeUrl, {
                redirect: 'manual',
                headers,
                signal: typeof AbortSignal?.timeout === 'function' ? AbortSignal.timeout(12_000) : undefined,
              });
              this.#absorbDerbundCookies(homeRes, homeJar);
              if (homeRes.status >= 300 && homeRes.status < 400) {
                const loc = homeRes.headers?.get?.('location');
                if (!loc) break;
                const next = new URL(loc, homeUrl);
                if (next.protocol !== 'https:' || !DERBUND_HOSTS.has(next.hostname.toLowerCase())) break;
                homeUrl = next.toString();
                continue;
              }
              break;
            }
            if (homeRes?.ok) {
              const homeHtml = await homeRes.text();
              const seenUrls = new Set(items.map((a) => a.url));
              const extra = parseDerBundHomepageItems(homeHtml, { source: 'derbund', limit: safeLimit * 2 });
              for (const art of extra) {
                if (items.length >= safeLimit) break;
                if (seenUrls.has(art.url)) continue;
                seenUrls.add(art.url);
                items.push({ ...art, index: items.length + 1 });
              }
            }
          } catch {
            // Keep sitemap items if homepage fallback fails.
          }
        });
      }
      return items;
    }

    throw new TypeError(`Unknown news source: ${source}`);
  }

  async refreshNewsSources({ sources = ['20min', 'derbund'], limit = 10 } = {}) {
    const results = {};
    const wanted = new Set(sources.map((s) => String(s).toLowerCase()));
    const safeLimit = Math.max(1, Math.min(20, Math.floor(Number(limit) || 10)));

    if (wanted.has('20min')) {
      try {
        const items = await this.fetchFeedItems('20min', { limit: safeLimit });
        const paper = {
          id: '20min',
          kind: 'feed',
          label: '20 Minuten',
          pillLabel: '📰 20 Min bereit',
          date: new Date().toISOString().slice(0, 10),
          ingestedAt: Date.now(),
          articles: items,
        };
        atomicWrite(this.#resolvePaperFilePath('20min', '.json'), JSON.stringify(paper, null, 2));
        this.#papers.set('20min', paper);
        results['20min'] = { ok: true, count: items.length };
      } catch (err) {
        results['20min'] = { ok: false, error: err?.message || String(err) };
      }
    }

    if (wanted.has('derbund')) {
      try {
        const items = await this.fetchFeedItems('derbund', { limit: safeLimit });
        const paper = {
          id: 'derbund',
          kind: 'feed',
          label: 'Der Bund',
          pillLabel: '📰 Bund bereit',
          date: new Date().toISOString().slice(0, 10),
          ingestedAt: Date.now(),
          articles: items,
        };
        atomicWrite(this.#resolvePaperFilePath('derbund', '.json'), JSON.stringify(paper, null, 2));
        this.#papers.set('derbund', paper);
        results.derbund = { ok: true, count: items.length };
      } catch (err) {
        results.derbund = { ok: false, error: err?.message || String(err) };
      }
    }

    this.#writeDigest();
    return results;
  }

  clearPaper(id) {
    const cleanId = String(id || '').trim().toLowerCase();
    if (!PAPER_ID_RE.test(cleanId)) {
      return false;
    }
    const removed = this.#papers.delete(cleanId);
    if (!removed) {
      return false;
    }
    for (const ext of ['.json', '.txt']) {
      const p = this.#resolvePaperFilePath(cleanId, ext);
      if (!p) continue;
      try {
        if (fs.existsSync(p)) fs.unlinkSync(p);
      } catch {
        // ignore
      }
    }
    if (this.#readingState?.paperId === cleanId) {
      this.#clearReadingState();
    }
    this.#writeDigest();
    return true;
  }

  #clearReadingState() {
    this.#readingState = null;
    try {
      fs.rmSync(this.#readingStatePath, { force: true });
    } catch {
      // ignore
    }
  }

  /**
   * Builds a compact German digest for the Live 4 system instruction so Lucia gets
   * sub-second voice conversation on headlines and knows what papers are ready.
   */
  buildLiveDigest({ maxChars = MAX_LIVE_DIGEST_CHARS } = {}) {
    if (this.#papers.size === 0) return '';
    const lines = [];
    const ordered = [...this.#papers.values()].sort((a, b) => {
      if (a.kind !== b.kind) return a.kind === 'pdf' ? -1 : 1;
      return (b.ingestedAt || 0) - (a.ingestedAt || 0);
    });

    for (const paper of ordered) {
      const safeLabel = stripControlChars(paper.label);
      const safeDate = stripControlChars(paper.date);
      const header = paper.kind === 'pdf'
        ? `Bereitliegende Zeitung: ${safeLabel} vom ${safeDate}`
        : `Aktuelle Online-News: ${safeLabel} (${safeDate})`;
      lines.push(header);
      const maxItems = paper.kind === 'pdf' ? 12 : 6;
      for (const art of (paper.articles || []).slice(0, maxItems)) {
        const safeTitle = stripControlChars(art.title);
        const safeSummary = stripControlChars(art.summary).slice(0, 110);
        const snippet = safeSummary ? ` — ${safeSummary}` : '';
        lines.push(`- [${art.index}] ${safeTitle}${snippet}`);
      }
      lines.push('');
    }

    // Reserve room for the bookmark so a long headline list never truncates it away.
    const bookmark = this.#readingState?.paperId && isValidPaperId(this.#readingState.paperId)
      ? `\n\nLesezeichen: ${this.#readingState.paperId}, Artikel ${this.#readingState.articleIndex}, Abschnitt ${this.#readingState.chunkIndex + 1}.`
      : '';
    const body = lines.join('\n').trim().slice(0, Math.max(0, maxChars - bookmark.length)).trim();
    return `${body}${bookmark}`.slice(0, maxChars).trim();
  }

  #writeDigest() {
    const digest = this.buildLiveDigest();
    if (!digest) {
      try {
        if (fs.existsSync(this.#digestPath)) fs.unlinkSync(this.#digestPath);
      } catch {
        // ignore
      }
      return;
    }
    atomicWrite(this.#digestPath, `${digest}\n`);
  }

  /**
   * Quietly updates the Simple-Face pinned actions so a paper pill (e.g. "📰 NZZ bereit")
   * is shown ONLY when a PDF paper is ready, preserving existing caregiver pills. When all
   * slots are taken, the displaced caregiver pill is remembered and restored afterwards.
   */
  syncPaperPill(uiProfileStore, { nowMs = Date.now() } = {}) {
    if (!uiProfileStore?.getProfile || !uiProfileStore?.update) return null;
    const current = uiProfileStore.getProfile();
    const baseActions = (current.pinnedActions || []).filter((a) => !PAPER_PILL_RE.test(a.label));
    const primary = this.getPrimaryPdfPaper();
    const kept = baseActions.slice(0, MAX_PINNED_ACTIONS - 1);
    if (primary && baseActions.length > kept.length) {
      atomicWrite(this.#displacedPillPath, JSON.stringify({ kept, displaced: baseActions[kept.length] }, null, 2));
    }

    const nextActions = primary
      ? [
          ...kept,
          {
            label: primary.pillLabel,
            prompt: `Die ${primary.label} vom ${primary.date} liegt bereit. Gib mir einen kurzen, ruhigen Überblick über die wichtigsten Themen und frag mich, welchen Artikel ich hören möchte.`,
          },
        ]
      : this.#restoreDisplacedPill(baseActions);

    const updated = uiProfileStore.update({ pinnedActions: nextActions }, { nowMs });
    if (!primary) {
      try {
        fs.rmSync(this.#displacedPillPath, { force: true });
      } catch {
        // ignore
      }
    }
    return updated;
  }

  #restoreDisplacedPill(baseActions) {
    try {
      const saved = JSON.parse(fs.readFileSync(this.#displacedPillPath, 'utf8'));
      // Only restore while the caregiver has not changed the pills in the meantime.
      if (saved?.displaced && JSON.stringify(saved.kept) === JSON.stringify(baseActions)) {
        return [...baseActions, saved.displaced];
      }
    } catch {
      // nothing displaced
    }
    return baseActions;
  }
}
