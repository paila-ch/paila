import fs from 'node:fs';
import http from 'node:http';
import crypto from 'node:crypto';
import { pipeline } from 'node:stream/promises';
import { isPrivateIpv4 } from './lan-setup-server.mjs';
import { ARTICLE_ID_RE, EDITION_ID_RE } from './tolino-edition-builder.mjs';
import { AUDIO_KEY_PATTERN } from './tolino-audio.mjs';

const MAX_BODY_BYTES = 1024;
const MAX_AUTH_FAILURES_PER_MIN = 10;
const AUTH_FAILURE_WINDOW_MS = 60_000;
const MAX_TRACKED_IPS = 256;
const READ_ALOUD_COOLDOWN_MS = 3_000;
const ALLOWED_READ_ALOUD_KEYS = new Set(['editionId', 'articleId', 'paragraph']);

const AUDIO_ROUTE_RE = new RegExp(`^/audio/(${AUDIO_KEY_PATTERN})(\\?now=1)?$`);

function normalizeRemoteIp(rawAddr) {
  const addr = String(rawAddr || '').trim();
  if (addr.startsWith('::ffff:')) {
    return addr.slice(7);
  }
  return addr;
}

function isAllowedRemoteIp(rawAddr) {
  const ip = normalizeRemoteIp(rawAddr);
  if (!ip) return false;
  if (ip === '127.0.0.1' || ip === '::1') return true;
  if (ip.startsWith('127.')) return true;
  return isPrivateIpv4(ip);
}

function safeTokenMatch(actual, expected) {
  if (!actual || !expected) return false;
  const hA = crypto.createHash('sha256').update(String(actual), 'utf8').digest();
  const hB = crypto.createHash('sha256').update(String(expected), 'utf8').digest();
  return crypto.timingSafeEqual(hA, hB);
}

function extractBearerToken(authHeader) {
  const raw = String(authHeader || '');
  if (!raw.toLowerCase().startsWith('bearer ')) return '';
  return raw.slice(7).trim();
}

function sendJson(res, status, body, extraHeaders = {}) {
  if (res.writableEnded) return;
  const payload = JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'private, no-cache',
    ...extraHeaders,
  });
  res.end(payload);
}

async function readLimitedBody(req, maxBytes = MAX_BODY_BYTES) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      return { ok: false, reason: 'oversized' };
    }
    chunks.push(chunk);
  }
  return { ok: true, text: Buffer.concat(chunks).toString('utf8') };
}

function etagMatches(headerValue, editionId) {
  if (!headerValue || !editionId) return false;
  const target = String(editionId);
  return String(headerValue)
    .split(',')
    .map((part) => part.trim())
    .some((tag) => {
      if (tag === '*') return true;
      const unweak = tag.startsWith('W/') ? tag.slice(2).trim() : tag;
      return unweak === `"${target}"` || unweak === target;
    });
}

/**
 * Read-only LAN HTTP server for the Tolino Vision 6 reader.
 * Strictly isolated from CompanionApiServer: exposes exactly four routes,
 * all authenticated with the dedicated TOLINO_READER_TOKEN.
 */
export class TolinoEditionServer {
  #host;
  #port;
  #readerToken;
  #editionBuilder;
  #handoffStore;
  #onReadAloud;
  #audio;
  #now;
  #server = null;
  #authFailures = new Map();
  #lastReadAloudAcceptedAt = 0;
  #readAloudInFlight = false;

  constructor({
    host = '0.0.0.0',
    port = 8782,
    readerToken = '',
    editionBuilder = null,
    handoffStore = null,
    onReadAloud = null,
    audio = null,
    now = () => Date.now(),
  } = {}) {
    this.#host = String(host || '0.0.0.0').trim();
    this.#port = Number.isInteger(Number(port)) && Number(port) >= 0 ? Number(port) : 8782;
    this.#readerToken = String(readerToken || '').trim();
    this.#editionBuilder = editionBuilder;
    this.#handoffStore = handoffStore;
    this.#onReadAloud = typeof onReadAloud === 'function' ? onReadAloud : null;
    this.#audio = audio;
    this.#now = typeof now === 'function' ? now : () => Date.now();
  }

  isRunning() {
    return Boolean(this.#server && this.#server.listening);
  }

  getPort() {
    const addr = this.#server?.address?.();
    if (addr && typeof addr === 'object') return addr.port;
    return this.#port;
  }

  async start() {
    if (this.#server) return { port: this.getPort() };
    const server = http.createServer((req, res) => {
      this.#handleRequest(req, res).catch(() => {
        if (!res.writableEnded && !res.headersSent) {
          sendJson(res, 500, { ok: false, code: 'INTERNAL_ERROR' });
        } else if (!res.writableEnded) {
          res.end();
        }
      });
    });

    server.headersTimeout = 5_000;
    server.requestTimeout = 10_000;
    server.maxConnections = 8;
    server.on('upgrade', (_req, socket) => {
      socket.destroy();
    });

    await new Promise((resolve, reject) => {
      const onError = (err) => {
        server.off('listening', onListening);
        reject(err);
      };
      const onListening = () => {
        server.off('error', onError);
        resolve();
      };
      server.once('error', onError);
      server.once('listening', onListening);
      server.listen(this.#port, this.#host);
    });

    this.#server = server;
    return { port: this.getPort() };
  }

  async stop() {
    const server = this.#server;
    if (!server) return;
    this.#server = null;
    await new Promise((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }

  #isRateLimited(ip, nowMs) {
    const entry = this.#authFailures.get(ip);
    if (!entry) return false;
    if (nowMs - entry.windowStart >= AUTH_FAILURE_WINDOW_MS) {
      this.#authFailures.delete(ip);
      return false;
    }
    return entry.count > MAX_AUTH_FAILURES_PER_MIN;
  }

  #recordAuthFailure(ip, nowMs) {
    let entry = this.#authFailures.get(ip);
    if (!entry || nowMs - entry.windowStart >= AUTH_FAILURE_WINDOW_MS) {
      if (!entry && this.#authFailures.size >= MAX_TRACKED_IPS) {
        const oldestKey = this.#authFailures.keys().next().value;
        if (oldestKey !== undefined) this.#authFailures.delete(oldestKey);
      }
      entry = { windowStart: nowMs, count: 0 };
      this.#authFailures.set(ip, entry);
    }
    entry.count += 1;
  }

  async #handleRequest(req, res) {
    // 1. Private IP / loopback check
    const remoteAddr = req.socket?.remoteAddress || '';
    if (!isAllowedRemoteIp(remoteAddr)) {
      req.socket?.destroy();
      return;
    }
    const ip = normalizeRemoteIp(remoteAddr);
    const nowMs = this.#now();

    // 2. Auth failure rate limit (> 10 / min per IP -> 429)
    if (this.#isRateLimited(ip, nowMs)) {
      return sendJson(res, 429, { ok: false, code: 'TOO_MANY_ATTEMPTS' });
    }

    // 3. Constant-time Bearer token check on EVERY path
    const token = extractBearerToken(req.headers.authorization);
    if (!safeTokenMatch(token, this.#readerToken)) {
      this.#recordAuthFailure(ip, nowMs);
      return sendJson(res, 401, { ok: false, code: 'UNAUTHORIZED' });
    }

    // 4. Exact method and path match
    const method = (req.method || 'GET').toUpperCase();
    const rawUrl = String(req.url || '/');

    if (method === 'GET' && rawUrl === '/edition/latest') {
      const edition = this.#editionBuilder?.getEdition?.() || null;
      if (!edition) {
        return sendJson(res, 404, { ok: false, code: 'NO_EDITION' });
      }
      const etag = `"${edition.editionId}"`;
      if (etagMatches(req.headers['if-none-match'], edition.editionId)) {
        res.writeHead(304, {
          ETag: etag,
          'Cache-Control': 'private, no-cache',
        });
        res.end();
        return;
      }
      return sendJson(res, 200, edition, { ETag: etag });
    }

    if (method === 'GET' && rawUrl === '/handoff/pending') {
      const handoff = this.#handoffStore?.getPending?.() || null;
      return sendJson(res, 200, { ok: true, handoff });
    }

    const audioMatch = method === 'GET' ? AUDIO_ROUTE_RE.exec(rawUrl) : null;
    if (audioMatch) {
      const found = this.#audio?.request?.(audioMatch[1], { urgent: Boolean(audioMatch[2]) })
        || { status: 'missing' };
      if (found.status === 'pending') return sendJson(res, 202, { ok: true, status: 'pending' });
      if (found.status !== 'ready') return sendJson(res, 404, { ok: false, code: 'NO_AUDIO' });
      const file = await fs.promises.open(found.path, 'r');
      try {
        const { size } = await file.stat();
        res.writeHead(200, {
          'Content-Type': 'audio/aac',
          'Content-Length': size,
          'Cache-Control': 'private, no-cache',
          'X-Paila-Offsets': found.offsets.join(','),
        });
        await pipeline(file.createReadStream({ autoClose: false }), res);
      } finally {
        await file.close();
      }
      return;
    }

    // Kept for reader versions that still ask PAILA to speak; current ones play saved audio themselves.
    if (method === 'POST' && rawUrl === '/handoff/read-aloud') {
      const ct = String(req.headers['content-type'] || '').toLowerCase();
      if (!ct.includes('application/json')) {
        return sendJson(res, 415, { ok: false, code: 'INVALID_REQUEST' });
      }
      const rawBody = await readLimitedBody(req, MAX_BODY_BYTES);
      if (!rawBody.ok) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      let body;
      try {
        body = JSON.parse(rawBody.text);
      } catch {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      if (!body || typeof body !== 'object' || Array.isArray(body)) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      const keys = Object.keys(body);
      if (keys.length !== 3 || !keys.every((k) => ALLOWED_READ_ALOUD_KEYS.has(k))) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      const { editionId, articleId, paragraph } = body;
      if (
        typeof editionId !== 'string' || !EDITION_ID_RE.test(editionId)
        || typeof articleId !== 'string' || !ARTICLE_ID_RE.test(articleId)
        || typeof paragraph !== 'number' || !Number.isInteger(paragraph) || paragraph < 0
      ) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }

      if (
        this.#readAloudInFlight
        || (this.#lastReadAloudAcceptedAt > 0 && nowMs - this.#lastReadAloudAcceptedAt < READ_ALOUD_COOLDOWN_MS)
      ) {
        return sendJson(res, 429, { ok: false, code: 'TOO_FAST' });
      }

      if (!this.#onReadAloud) {
        return sendJson(res, 503, { ok: false, code: 'SPEAK_UNAVAILABLE' });
      }

      this.#readAloudInFlight = true;
      let result;
      try {
        result = await this.#onReadAloud({ editionId, articleId, paragraph });
      } finally {
        this.#readAloudInFlight = false;
      }
      if (result?.ok) {
        this.#lastReadAloudAcceptedAt = this.#now();
        return sendJson(res, 200, { ok: true });
      }
      const status = Number.isInteger(result?.status) ? result.status : 503;
      const code = typeof result?.code === 'string' && result.code ? result.code : 'SPEAK_UNAVAILABLE';
      return sendJson(res, status, { ok: false, code });
    }

    return sendJson(res, 404, { ok: false, code: 'NOT_FOUND' });
  }
}
