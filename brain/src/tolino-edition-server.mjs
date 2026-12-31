import fs from 'node:fs';
import http from 'node:http';
import dgram from 'node:dgram';
import crypto from 'node:crypto';
import zlib from 'node:zlib';
import { promisify } from 'node:util';
import { pipeline } from 'node:stream/promises';
import { isPrivateIpv4 } from './lan-setup-server.mjs';
import { ARTICLE_ID_RE, EDITION_ID_RE, EDITION_SLOTS, PAPER_DEFS } from './tolino-edition-builder.mjs';
import { AUDIO_KEY_PATTERN } from './tolino-audio.mjs';
import { parseUsageUpload } from './tolino-usage.mjs';

const MAX_BODY_BYTES = 1024;
const MAX_USAGE_BYTES = 8 * 1024;
const MAX_AUTH_FAILURES_PER_MIN = 10;
const AUTH_FAILURE_WINDOW_MS = 60_000;
const MAX_TRACKED_IPS = 256;
const READ_ALOUD_COOLDOWN_MS = 3_000;
const ALLOWED_READ_ALOUD_KEYS = new Set(['editionId', 'articleId', 'paragraph']);

export const TOLINO_DISCOVERY_PORT = 8782;
const DISCOVERY_PROBE_RE = /^PAILA_TOLINO_DISCOVER:([0-9a-f]{16,64})$/i;
const MAX_DISCOVERY_PROBES_PER_MIN = 30;
const MAX_DISCOVERY_PACKET_BYTES = 128;

export function computeDiscoveryProof(readerToken, nonce) {
  return crypto
    .createHmac('sha256', String(readerToken || ''))
    .update(`paila-tolino-discover:${String(nonce || '')}`, 'utf8')
    .digest('hex');
}

const gzip = promisify(zlib.gzip);
const EDITION_ROUTE_RE = new RegExp(`^/edition/(latest|${EDITION_SLOTS.join('|')})$`);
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

async function sendEdition(req, res, edition) {
  const headers = {
    ETag: `"${edition.editionId}"`,
    'Cache-Control': 'private, no-cache',
    Vary: 'Accept-Encoding',
  };
  if (etagMatches(req.headers['if-none-match'], edition.editionId)) {
    res.writeHead(304, headers);
    res.end();
    return;
  }
  let payload = Buffer.from(JSON.stringify(edition), 'utf8');
  if (/\bgzip\b/i.test(String(req.headers['accept-encoding'] || ''))) {
    payload = await gzip(payload);
    headers['Content-Encoding'] = 'gzip';
  }
  res.writeHead(200, {
    ...headers,
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': payload.length,
  });
  res.end(payload);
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
 * LAN HTTP server for the Tolino Vision 6 reader.
 * Strictly isolated from CompanionApiServer: exposes only the edition, handoff, audio and usage routes,
 * all authenticated with the dedicated TOLINO_READER_TOKEN.
 */
export class TolinoEditionServer {
  #host;
  #port;
  #discoveryPort;
  #readerToken;
  #editionBuilder;
  #handoffStore;
  #onReadAloud;
  #audio;
  #usageStore;
  #now;
  #server = null;
  #discoverySocket = null;
  #authFailures = new Map();
  #discoveryProbes = new Map();
  #lastReadAloudAcceptedAt = 0;
  #readAloudInFlight = false;

  constructor({
    host = '0.0.0.0',
    port = 8782,
    discoveryPort = undefined,
    readerToken = '',
    editionBuilder = null,
    handoffStore = null,
    onReadAloud = null,
    audio = null,
    usageStore = null,
    now = () => Date.now(),
  } = {}) {
    this.#host = String(host || '0.0.0.0').trim();
    this.#port = Number.isInteger(Number(port)) && Number(port) >= 0 ? Number(port) : 8782;
    if (discoveryPort === false || discoveryPort === null) {
      this.#discoveryPort = null;
    } else if (discoveryPort !== undefined && Number.isInteger(Number(discoveryPort)) && Number(discoveryPort) >= 0) {
      this.#discoveryPort = Number(discoveryPort);
    } else {
      this.#discoveryPort = this.#port === 0 ? 0 : TOLINO_DISCOVERY_PORT;
    }
    this.#readerToken = String(readerToken || '').trim();
    this.#editionBuilder = editionBuilder;
    this.#handoffStore = handoffStore;
    this.#onReadAloud = typeof onReadAloud === 'function' ? onReadAloud : null;
    this.#audio = audio;
    this.#usageStore = usageStore;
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

  getDiscoveryPort() {
    try {
      const addr = this.#discoverySocket?.address?.();
      if (addr && typeof addr === 'object') return addr.port;
    } catch {
      // socket not bound
    }
    return this.#discoveryPort;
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
    await this.#startDiscovery();
    return { port: this.getPort(), discoveryPort: this.getDiscoveryPort() };
  }

  async #startDiscovery() {
    if (this.#discoveryPort === null || !this.#readerToken || this.#discoverySocket) return;
    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    sock.on('message', (msg, rinfo) => {
      this.#handleDiscoveryMessage(sock, msg, rinfo);
    });
    sock.on('error', () => {
      // Ignore transient UDP errors so discovery never crashes the HTTP server.
    });
    try {
      await new Promise((resolve, reject) => {
        const onError = (err) => {
          sock.off('listening', onListening);
          reject(err);
        };
        const onListening = () => {
          sock.off('error', onError);
          resolve();
        };
        sock.once('error', onError);
        sock.once('listening', onListening);
        sock.bind(this.#discoveryPort, this.#host);
      });
      this.#discoverySocket = sock;
    } catch {
      try { sock.close(); } catch { /* ignore */ }
    }
  }

  #isDiscoveryRateLimited(ip, nowMs) {
    let entry = this.#discoveryProbes.get(ip);
    if (!entry || nowMs - entry.windowStart >= AUTH_FAILURE_WINDOW_MS) {
      if (!entry && this.#discoveryProbes.size >= MAX_TRACKED_IPS) {
        const oldestKey = this.#discoveryProbes.keys().next().value;
        if (oldestKey !== undefined) this.#discoveryProbes.delete(oldestKey);
      }
      entry = { windowStart: nowMs, count: 0 };
      this.#discoveryProbes.set(ip, entry);
    }
    entry.count += 1;
    return entry.count > MAX_DISCOVERY_PROBES_PER_MIN;
  }

  #handleDiscoveryMessage(sock, msg, rinfo) {
    if (!msg || msg.length === 0 || msg.length > MAX_DISCOVERY_PACKET_BYTES) return;
    if (!isAllowedRemoteIp(rinfo?.address)) return;
    const ip = normalizeRemoteIp(rinfo.address);
    if (this.#isDiscoveryRateLimited(ip, this.#now())) return;
    const text = msg.toString('utf8').trim();
    const match = DISCOVERY_PROBE_RE.exec(text);
    if (!match) return;
    const nonce = match[1];
    const reply = Buffer.from(JSON.stringify({
      v: 1,
      port: this.getPort(),
      nonce,
      proof: computeDiscoveryProof(this.#readerToken, nonce),
    }), 'utf8');
    sock.send(reply, rinfo.port, rinfo.address, () => {});
  }

  async stop() {
    const sock = this.#discoverySocket;
    this.#discoverySocket = null;
    if (sock) {
      await new Promise((resolve) => {
        try {
          sock.close(() => resolve());
        } catch {
          resolve();
        }
      });
    }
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

    // 2. Constant-time Bearer token check on EVERY path
    const token = extractBearerToken(req.headers.authorization);
    if (!safeTokenMatch(token, this.#readerToken)) {
      // 3. Failed logins are limited (> 10 / min per IP -> 429). Everyone behind the relay shares
      // one IP, so a valid token is never blocked by other people's failures.
      if (this.#isRateLimited(ip, nowMs)) {
        return sendJson(res, 429, { ok: false, code: 'TOO_MANY_ATTEMPTS' });
      }
      this.#recordAuthFailure(ip, nowMs);
      return sendJson(res, 401, { ok: false, code: 'UNAUTHORIZED' });
    }

    // 4. Exact method and path match
    const method = (req.method || 'GET').toUpperCase();
    const rawUrl = String(req.url || '/');

    if (method === 'GET' && rawUrl === '/editions') {
      const editions = (this.#editionBuilder?.getEditions?.() || [])
        .map(({ slot, edition }) => ({ slot, editionId: edition.editionId }));
      return sendJson(res, 200, { ok: true, editions });
    }

    const editionMatch = method === 'GET' ? EDITION_ROUTE_RE.exec(rawUrl) : null;
    if (editionMatch) {
      const editions = this.#editionBuilder?.getEditions?.() || [];
      // Readers without slot buttons use `latest`: the day's first edition, so theirs never changes either.
      const found = editionMatch[1] === 'latest'
        ? editions[0]
        : editions.find(({ slot }) => slot === editionMatch[1]);
      if (!found) return sendJson(res, 404, { ok: false, code: 'NO_EDITION' });
      const { edition } = found;
      if (editionMatch[1] === 'latest') {
        // Those readers reject an edition with a paper they do not know.
        edition.papers = edition.papers.filter((p) => PAPER_DEFS.some((def) => def.id === p.id));
      }
      return sendEdition(req, res, edition);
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

    if (method === 'POST' && rawUrl === '/usage' && this.#usageStore) {
      const ct = String(req.headers['content-type'] || '').toLowerCase();
      if (!ct.includes('application/json')) return sendJson(res, 415, { ok: false, code: 'INVALID_REQUEST' });
      const rawBody = await readLimitedBody(req, MAX_USAGE_BYTES);
      let days = null;
      try {
        days = rawBody.ok ? parseUsageUpload(JSON.parse(rawBody.text)) : null;
      } catch { /* not JSON */ }
      if (!days) return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      this.#usageStore.record(days);
      return sendJson(res, 200, { ok: true });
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
