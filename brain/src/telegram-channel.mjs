import fs from 'node:fs';
import https from 'node:https';
import path from 'node:path';
import crypto from 'node:crypto';
import { classifyForeign } from './telegram-foreign.mjs';

const POLL_REQUEST_TIMEOUT_MS = 35_000;
const DOCUMENT_DOWNLOAD_TIMEOUT_MS = 30_000;
const MAX_TELEGRAM_PDF_BYTES = 20 * 1024 * 1024;
const MAX_TELEGRAM_MEDIA_BYTES = 10 * 1024 * 1024;
const MAX_ORDER_QUEUE_SIZE = 10;
const DEFAULT_ALBUM_WAIT_MS = 1_500;
const MAX_ALBUM_PHOTOS = 5;
const FWD_ARM_TTL_MS = 5 * 60 * 1000;
const TRANSIENT_POLL_LOG_THRESHOLD = 3;
const SUPPORTED_AUDIO_MIMES = new Set([
  'audio/ogg',
  'audio/opus',
  'audio/mpeg',
  'audio/mp3',
  'audio/wav',
  'audio/x-wav',
  'audio/wave',
  'audio/aac',
  'audio/flac',
  'audio/mp4',
  'audio/m4a',
  'audio/x-m4a',
  'audio/aiff',
  'audio/webm',
]);
const TRANSIENT_POLL_CODES = new Set([
  'ECONNRESET',
  'ETIMEDOUT',
  'EPIPE',
  'EAI_AGAIN',
  'ECONNABORTED',
  'UND_ERR_SOCKET',
]);

function isTransientPollError(err) {
  const code = String(err?.code || err?.cause?.code || '');
  if (TRANSIENT_POLL_CODES.has(code)) return true;
  const msg = String(err?.message || '');
  return /\b(ECONNRESET|ETIMEDOUT|EPIPE|EAI_AGAIN|socket timeout|HTTP (502|503|504))\b/i.test(msg);
}

/**
 * IPv4-explicit HTTPS GET for Telegram long-polling without pooled keepalive
 * sockets (prevents stale mobile Wi-Fi NAT sockets and IPv6 stalls).
 */
function ipv4GetJson(url, { signal, timeoutMs = POLL_REQUEST_TIMEOUT_MS } = {}) {
  return new Promise((resolve, reject) => {
    const req = https.get(url, {
      family: 4,
      agent: false,
      headers: { Connection: 'close', Accept: 'application/json' },
      signal,
    }, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.on('end', () => {
        const body = Buffer.concat(chunks).toString('utf8');
        resolve({
          ok: (res.statusCode ?? 0) >= 200 && (res.statusCode ?? 0) < 300,
          status: res.statusCode ?? 0,
          json: async () => JSON.parse(body),
        });
      });
      res.on('error', reject);
    });
    req.setTimeout(timeoutMs, () => {
      req.destroy(Object.assign(new Error(`Telegram getUpdates socket timeout (${timeoutMs}ms)`), { code: 'ETIMEDOUT' }));
    });
    req.on('error', reject);
  });
}

function extractBotIdFromToken(token) {
  const m = String(token || '').trim().match(/^(\d+):/);
  return m ? m[1] : '';
}

function generatePairingCode() {
  return String(crypto.randomInt(100_000, 1_000_000));
}

function safeEqual(a, b) {
  const bufA = Buffer.from(String(a || ''), 'utf8');
  const bufB = Buffer.from(String(b || ''), 'utf8');
  if (bufA.length === 0 || bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

function extractPairingCandidate(text) {
  const trimmed = String(text || '').trim();
  if (!trimmed) return '';
  const startMatch = trimmed.match(/^\/start(?:@\S+)?\s+(\S+)$/i);
  if (startMatch) return startMatch[1];
  if (/^\d{6}$/.test(trimmed)) return trimmed;
  return '';
}

function normalizeHelpers(raw) {
  if (!Array.isArray(raw)) return [];
  const out = [];
  const seen = new Set();
  for (const item of raw) {
    if (!item || typeof item !== 'object') continue;
    const chatId = String(item.chatId ?? item.id ?? '').trim();
    if (!/^-?\d{4,20}$/.test(chatId) || seen.has(chatId)) continue;
    const name = String(item.name ?? '')
      .replace(/[\r\n\t\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, ' ')
      .trim()
      .slice(0, 40) || `Helper ${chatId.slice(-4)}`;
    seen.add(chatId);
    out.push({ chatId, name });
  }
  return out;
}

function scrubToken(message, token) {
  const text = String(message ?? '');
  if (!token) return text;
  return text.split(token).join('[REDACTED]');
}

function isJpegMagic(buf) {
  return buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff;
}

function isPngMagic(buf) {
  return (
    buf.length >= 8 &&
    buf[0] === 0x89 &&
    buf[1] === 0x50 &&
    buf[2] === 0x4e &&
    buf[3] === 0x47 &&
    buf[4] === 0x0d &&
    buf[5] === 0x0a &&
    buf[6] === 0x1a &&
    buf[7] === 0x0a
  );
}

function hasAnyMedia(msg) {
  if (!msg || typeof msg !== 'object') return false;
  return Boolean(
    msg.voice ||
    msg.audio ||
    (Array.isArray(msg.photo) && msg.photo.length > 0) ||
    msg.document ||
    msg.video ||
    msg.video_note ||
    msg.sticker ||
    msg.location ||
    msg.contact ||
    msg.animation ||
    msg.venue ||
    msg.poll
  );
}

function isUnsupportedMedia(msg) {
  if (!msg || typeof msg !== 'object') return false;
  return Boolean(
    msg.video ||
    msg.video_note ||
    msg.sticker ||
    msg.location ||
    msg.contact ||
    msg.animation ||
    msg.venue ||
    msg.poll
  );
}

async function readResponseBytesWithLimit(res, maxBytes, label = 'PDF') {
  const declaredLen = Number(res.headers?.get?.('content-length') ?? 0);
  if (Number.isFinite(declaredLen) && declaredLen > maxBytes) {
    try { await res.body?.cancel?.(); } catch { /* ignore */ }
    throw new Error(`${label} exceeds the ${Math.round(maxBytes / (1024 * 1024))} MB Telegram download limit.`);
  }
  if (res.body && typeof res.body.getReader === 'function') {
    const reader = res.body.getReader();
    const chunks = [];
    let total = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        const chunk = Buffer.from(value);
        total += chunk.length;
        if (total > maxBytes) {
          await reader.cancel().catch(() => {});
          throw new Error(`${label} exceeds the ${Math.round(maxBytes / (1024 * 1024))} MB Telegram download limit.`);
        }
        chunks.push(chunk);
      }
    } finally {
      reader.releaseLock?.();
    }
    return Buffer.concat(chunks, total);
  }
  const buf = Buffer.from(await res.arrayBuffer());
  if (buf.length > maxBytes) {
    throw new Error(`${label} exceeds the ${Math.round(maxBytes / (1024 * 1024))} MB Telegram download limit.`);
  }
  return buf;
}

/**
 * Zero-dependency Telegram Bot long-polling channel with 6-digit pairing lock
 * and optional named helpers who can submit proposals for owner approval.
 * Persists state to `<stateDir>/telegram.json` (mode 0600).
 */
export class TelegramChannel {
  #filePath = '';
  #updatesFilePath = '';
  #updatesState = { v: 1, botId: '', ignoreBeforeMs: 0, updates: [] };
  #botToken = '';
  #botUsername = '';
  #botId = '';
  #ownerChatId = '';
  #helpers = [];
  #pairingCode = '';
  #onOrder;
  #onOrderRetry;
  #onDocument;
  #onSupport;
  #onHelperProposal;
  #onProposalDecision;
  #onUiProfile;
  #onFactDecision;
  #onFactRemember;
  #onFactList;
  #onFactDelete;
  #onStatus;
  #onCancel;
  #language = 'en';
  #albumWaitMs = DEFAULT_ALBUM_WAIT_MS;
  #awaitingSupportNote = false;
  #fwdArmedUntil = 0;
  #nowFn = Date.now;
  #fetchFn;
  #running = false;
  #stopped = false;
  #offset = 0;
  #abortController = null;
  #backoffTimer = null;
  #backoffResolve = null;
  #loopPromise = null;
  #orderActive = false;
  #orderWaiting = [];
  #ioInFlight = new Set();
  #albumGroups = new Map();
  #idleWaiters = [];

  constructor({
    botToken = '',
    ownerChatId = '',
    helpers = [],
    stateDir = '',
    onOrder = null,
    onOrderRetry = null,
    onDocument = null,
    onSupport = null,
    onHelperProposal = null,
    onProposalDecision = null,
    onUiProfile = null,
    onFactDecision = null,
    onFactRemember = null,
    onFactList = null,
    onFactDelete = null,
    onStatus = null,
    onCancel = null,
    language = 'en',
    albumWaitMs = DEFAULT_ALBUM_WAIT_MS,
    fetchFn = fetch,
    nowFn = Date.now,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, 'telegram.json');
    this.#updatesFilePath = path.join(stateDir, 'telegram-updates.json');
    this.#onOrder = onOrder;
    this.#onOrderRetry = onOrderRetry;
    this.#onDocument = onDocument;
    this.#onSupport = onSupport;
    this.#onHelperProposal = onHelperProposal;
    this.#onProposalDecision = onProposalDecision;
    this.#onUiProfile = onUiProfile;
    this.#onFactDecision = onFactDecision;
    this.#onFactRemember = onFactRemember;
    this.#onFactList = onFactList;
    this.#onFactDelete = onFactDelete;
    this.#onStatus = onStatus;
    this.#onCancel = onCancel;
    this.#language = language === 'de' ? 'de' : 'en';
    this.#albumWaitMs = Math.max(10, Number(albumWaitMs) || DEFAULT_ALBUM_WAIT_MS);
    this.#fetchFn = fetchFn;
    this.#nowFn = typeof nowFn === 'function' ? nowFn : Date.now;

    this.#load();

    let dirty = false;
    const initToken = String(botToken || '').trim();
    const initChatId = String(ownerChatId || '').trim();
    if (initToken && initToken !== this.#botToken) {
      this.#botToken = initToken;
      this.#botId = extractBotIdFromToken(initToken);
      dirty = true;
    } else if (!this.#botId && this.#botToken) {
      this.#botId = extractBotIdFromToken(this.#botToken);
    }
    if (initChatId && initChatId !== this.#ownerChatId) {
      this.#ownerChatId = initChatId;
      this.#pairingCode = '';
      this.#helpers = this.#helpers.filter((h) => h.chatId !== this.#ownerChatId);
      dirty = true;
    }
    const initHelpers = normalizeHelpers(helpers);
    if (initHelpers.length > 0 && this.#helpers.length === 0) {
      this.#helpers = initHelpers.filter((h) => h.chatId !== this.#ownerChatId);
      dirty = true;
    }
    if (!this.#ownerChatId && !this.#pairingCode) {
      this.#pairingCode = generatePairingCode();
      dirty = true;
    }
    if (dirty || !fs.existsSync(this.#filePath)) {
      this.#save();
    }
    this.#loadUpdatesState();
  }

  getStatus() {
    const paired = Boolean(this.#ownerChatId);
    const pairingUrl = !paired && this.#botUsername && this.#pairingCode
      ? `https://t.me/${this.#botUsername}?start=${this.#pairingCode}`
      : '';
    return {
      configured: Boolean(this.#botToken),
      paired,
      ownerChatId: this.#ownerChatId,
      helpers: this.#helpers.map((h) => ({ ...h })),
      pairingCode: this.#pairingCode,
      botUsername: this.#botUsername,
      pairingUrl,
    };
  }

  configure({ botToken, ownerChatId, botUsername, helpers } = {}) {
    this.#stopped = false;
    const prevBotId = this.#botId || extractBotIdFromToken(this.#botToken);
    if (botToken !== undefined) {
      const nextToken = String(botToken || '').trim();
      if (nextToken !== this.#botToken && botUsername === undefined) {
        this.#botUsername = '';
        this.#botId = '';
      }
      this.#botToken = nextToken;
      if (!this.#botId && this.#botToken) {
        this.#botId = extractBotIdFromToken(this.#botToken);
      }
    }
    const nextBotId = this.#botId || extractBotIdFromToken(this.#botToken);
    if (nextBotId && prevBotId && nextBotId !== prevBotId) {
      this.#updatesState = { v: 1, botId: nextBotId, ignoreBeforeMs: 0, updates: [] };
      if (fs.existsSync(this.#updatesFilePath)) {
        try { this.#saveUpdatesState(); } catch { /* best effort */ }
      }
    }
    if (botUsername !== undefined) {
      const cleanUser = String(botUsername || '').trim().replace(/^@+/, '');
      this.#botUsername = /^[A-Za-z0-9_]{3,64}$/.test(cleanUser) ? cleanUser : '';
    }
    if (ownerChatId !== undefined) {
      this.#ownerChatId = String(ownerChatId || '').trim();
      if (this.#ownerChatId) {
        this.#pairingCode = '';
        this.#helpers = this.#helpers.filter((h) => h.chatId !== this.#ownerChatId);
      }
    }
    if (helpers !== undefined) {
      this.#helpers = normalizeHelpers(helpers).filter((h) => h.chatId !== this.#ownerChatId);
    }
    if (!this.#ownerChatId && !this.#pairingCode) {
      this.#pairingCode = generatePairingCode();
    }
    this.#save();
    return this.getStatus();
  }

  async resolveBotUsername() {
    if (!this.#botToken) return '';
    if (this.#botUsername) return this.#botUsername;
    const token = this.#botToken;
    const url = `https://api.telegram.org/bot${token}/getMe`;
    // Bounded: this runs inline in /setup/status polling and must never hang the request.
    const res = await this.#fetchFn(url, { method: 'GET', signal: AbortSignal.timeout(5_000) });
    if (!res.ok) return '';
    const data = await res.json().catch(() => null);
    const rawUsername = typeof data?.result?.username === 'string'
      ? data.result.username.trim().replace(/^@+/, '')
      : '';
    const rawBotId = data?.result?.id != null ? String(data.result.id).trim() : '';
    if (!/^[A-Za-z0-9_]{3,64}$/.test(rawUsername)) return '';
    // Token was reconfigured while getMe was in flight: don't attach the old bot's username.
    if (token !== this.#botToken) return '';
    this.#botUsername = rawUsername;
    if (/^\d+$/.test(rawBotId)) {
      this.#botId = rawBotId;
    }
    this.#save();
    return this.#botUsername;
  }

  start({ onError = null, onInfo = null } = {}) {
    if (!this.#botToken) return false;
    this.#stopped = false;
    if (this.#running) return true;
    this.#running = true;
    this.#loopPromise = this.#pollLoop(onError, onInfo);
    return true;
  }

  async stop() {
    this.#stopped = true;
    this.#running = false;
    for (const group of this.#albumGroups.values()) {
      if (group.timer) clearTimeout(group.timer);
    }
    this.#albumGroups.clear();
    const dropped = this.#orderWaiting.splice(0);
    for (const item of dropped) {
      item.resolve?.({ accepted: false, reason: 'stopped' });
    }
    if (this.#abortController) {
      try {
        this.#abortController.abort();
      } catch {
        // ignore
      }
      this.#abortController = null;
    }
    if (this.#backoffTimer) {
      clearTimeout(this.#backoffTimer);
      this.#backoffTimer = null;
    }
    if (this.#backoffResolve) {
      this.#backoffResolve();
      this.#backoffResolve = null;
    }
    if (this.#loopPromise) {
      await this.#loopPromise.catch(() => {});
      this.#loopPromise = null;
    }
    this.#resolveIdleIfDone();
  }

  async whenIdle() {
    if (this.#isIdle()) return;
    await new Promise((resolve) => {
      this.#idleWaiters.push(resolve);
    });
  }

  #isIdle() {
    return !this.#orderActive
      && this.#orderWaiting.length === 0
      && this.#ioInFlight.size === 0
      && this.#albumGroups.size === 0;
  }

  #resolveIdleIfDone() {
    if (!this.#isIdle() || this.#idleWaiters.length === 0) return;
    const waiters = this.#idleWaiters.splice(0);
    for (const resolve of waiters) {
      resolve();
    }
  }

  async #runLong(lane, label, work, { background = false, chatId = '', onSettled = null } = {}) {
    if (lane === 'io') {
      if (!background) {
        try {
          return await work();
        } finally {
          onSettled?.(true);
          this.#resolveIdleIfDone();
        }
      }
      const p = (async () => {
        try {
          await work();
        } catch (err) {
          const errMsg = scrubToken(err?.message || String(err), this.#botToken);
          if (chatId && !this.#stopped) {
            await this.sendMessage(chatId, `Could not finish ${label}: ${errMsg}`).catch(() => {});
          }
        } finally {
          this.#ioInFlight.delete(p);
          onSettled?.(true);
          this.#resolveIdleIfDone();
        }
      })();
      this.#ioInFlight.add(p);
      return { accepted: true, queued: true, lane: 'io' };
    }

    // Order lane: strict FIFO queue
    const externalBusy = Boolean(this.#onStatus?.()?.busy);
    const busy = this.#orderActive || this.#orderWaiting.length > 0 || externalBusy;
    if (this.#orderWaiting.length >= MAX_ORDER_QUEUE_SIZE) {
      if (chatId && !this.#stopped) {
        const msg = this.#language === 'de'
          ? 'Die Warteschlange ist voll (max. 10). Bitte warte kurz oder sende /cancel all.'
          : 'The queue is full (max 10 waiting). Please wait a moment or send /cancel all.';
        await this.sendMessage(chatId, msg).catch(() => {});
      }
      onSettled?.(true);
      return { accepted: false, reason: 'queue_full' };
    }

    if (background && busy && chatId && !this.#stopped) {
      const pos = this.#orderWaiting.length + 1;
      const busyText = this.#language === 'de'
        ? `Ich bin noch beschäftigt. Deine Nachricht ist Nr. ${pos} in der Reihe.`
        : `I'm still busy. Your message is number ${pos} in line.`;
      await this.sendMessage(chatId, busyText).catch(() => {});
    }

    let resolveItem;
    let rejectItem;
    const itemPromise = new Promise((resolve, reject) => {
      resolveItem = resolve;
      rejectItem = reject;
    });

    this.#orderWaiting.push({
      label,
      work,
      chatId,
      background,
      onSettled,
      resolve: resolveItem,
      reject: rejectItem,
    });
    this.#drainOrderQueue();

    if (background) {
      return { accepted: true, queued: true, lane: 'order' };
    }
    return itemPromise;
  }

  #drainOrderQueue() {
    if (this.#orderActive) return;
    if (this.#orderWaiting.length === 0) {
      this.#resolveIdleIfDone();
      return;
    }
    this.#orderActive = true;
    (async () => {
      try {
        while (this.#orderWaiting.length > 0 && !this.#stopped) {
          const item = this.#orderWaiting.shift();
          try {
            const res = await item.work();
            item.onSettled?.(true);
            item.resolve(res);
          } catch (err) {
            item.onSettled?.(true);
            if (!item.background) {
              item.reject(err);
            } else {
              const errMsg = scrubToken(err?.message || String(err), this.#botToken);
              if (item.chatId && !this.#stopped) {
                const failText = this.#language === 'de'
                  ? `Konnte nicht verarbeitet werden: ${errMsg}`
                  : `Could not process message: ${errMsg}`;
                await this.sendMessage(item.chatId, failText).catch(() => {});
              }
              item.resolve({ accepted: false, reason: 'order_error', error: errMsg });
            }
          }
        }
      } finally {
        this.#orderActive = false;
        this.#resolveIdleIfDone();
      }
    })();
  }

  async #handleDocumentMessage(chatId, msg, { background = false, onSettled = null } = {}) {
    if (!this.#ownerChatId || chatId !== this.#ownerChatId) {
      await this.sendMessage(chatId, 'Unauthorized.');
      return { accepted: false, reason: 'unauthorized_document' };
    }
    if (!this.#onDocument) {
      await this.sendMessage(chatId, 'Document ingestion is not enabled.');
      return { accepted: false, reason: 'no_document_handler' };
    }
    const doc = msg.document;
    const rawName = String(doc.file_name || 'document.pdf').trim();
    const mimeType = String(doc.mime_type || '').trim().toLowerCase();
    const isPdf = mimeType === 'application/pdf' || /\.pdf$/i.test(rawName);
    if (!isPdf) {
      await this.sendMessage(chatId, 'Currently only PDF documents are supported for reading.');
      return { accepted: false, reason: 'unsupported_document_type' };
    }
    if (Number(doc.file_size || 0) > MAX_TELEGRAM_PDF_BYTES) {
      await this.sendMessage(chatId, 'PDF exceeds the 20 MB Telegram download limit.');
      return { accepted: false, reason: 'document_too_large' };
    }
    return this.#runLong('io', 'document', async () => {
      let downloadedPath = '';
      let res;
      try {
        downloadedPath = await this.#downloadTelegramFile(doc.file_id, {
          rawName,
          maxBytes: MAX_TELEGRAM_PDF_BYTES,
          label: 'PDF',
          validate: (buf) => {
            if (buf.length < 5 || buf.subarray(0, 5).toString('ascii') !== '%PDF-') {
              throw new Error('Downloaded file is not a valid PDF (missing %PDF- header)');
            }
          },
        });
        res = await this.#onDocument({
          filePath: downloadedPath,
          filename: rawName,
          mimeType: mimeType || 'application/pdf',
          caption: String(msg.caption || '').trim(),
          chatId,
        });
        if (res?.ok === false) {
          try { fs.unlinkSync(downloadedPath); } catch { /* ignore */ }
        }
      } catch (err) {
        if (downloadedPath) {
          try { fs.unlinkSync(downloadedPath); } catch { /* ignore */ }
        }
        const errMsg = scrubToken(err?.message || String(err), this.#botToken);
        await this.sendMessage(chatId, `Could not process PDF: ${errMsg}`);
        return { accepted: false, reason: 'document_error', error: errMsg };
      }
      // Outside the try: a failed reply must not delete an already ingested PDF.
      const reply = String(res?.reply || (res?.ok === false ? (res?.error || 'Could not process PDF.') : 'PDF ready.')).trim();
      await this.sendMessage(chatId, reply);
      return { accepted: Boolean(res?.ok !== false), paperId: res?.paper?.id || null, filePath: downloadedPath };
    }, { background, chatId, onSettled });
  }

  async #downloadTelegramFile(fileId, { rawName = 'file.bin', maxBytes = MAX_TELEGRAM_MEDIA_BYTES, validate = null, label = 'File' } = {}) {
    if (!this.#botToken) throw new Error('Telegram bot token not configured');
    const timeoutSignal = AbortSignal.timeout(DOCUMENT_DOWNLOAD_TIMEOUT_MS);
    const getFileUrl = `https://api.telegram.org/bot${this.#botToken}/getFile?file_id=${encodeURIComponent(fileId)}`;
    const metaRes = this.#fetchFn === fetch
      ? await ipv4GetJson(getFileUrl, { signal: timeoutSignal, timeoutMs: DOCUMENT_DOWNLOAD_TIMEOUT_MS })
      : await this.#fetchFn(getFileUrl, { method: 'GET', signal: timeoutSignal });
    if (!metaRes.ok) {
      throw new Error(`Telegram getFile HTTP ${metaRes.status}`);
    }
    const meta = await metaRes.json();
    const remotePath = String(meta?.result?.file_path || '').trim();
    if (!meta?.ok || !remotePath) {
      throw new Error(`Telegram getFile failed: ${meta?.description || 'missing file_path'}`);
    }
    if (
      remotePath.startsWith('/') ||
      remotePath.includes('..') ||
      /[?#\\\s]/.test(remotePath)
    ) {
      throw new Error('Telegram getFile returned an invalid file_path');
    }
    const fileUrl = `https://api.telegram.org/file/bot${this.#botToken}/${remotePath}`;
    const fileRes = await this.#fetchFn(fileUrl, {
      method: 'GET',
      signal: AbortSignal.timeout(DOCUMENT_DOWNLOAD_TIMEOUT_MS),
    });
    if (!fileRes.ok) {
      throw new Error(`Telegram file download HTTP ${fileRes.status}`);
    }
    const buf = await readResponseBytesWithLimit(fileRes, maxBytes, label);
    if (buf.length === 0) {
      throw new Error(`Downloaded ${label} is empty`);
    }
    if (typeof validate === 'function') {
      validate(buf);
    }
    const safeName = path.basename(String(rawName || 'file.bin')).replace(/[^a-zA-Z0-9._-]/g, '_').slice(0, 80) || 'file.bin';
    const baseDir = path.resolve(path.dirname(path.dirname(this.#filePath)));
    const uploadsDir = path.resolve(baseDir, 'uploads');
    if (!uploadsDir.startsWith(baseDir + path.sep)) {
      throw new Error('Invalid uploads directory');
    }
    if (fs.existsSync(uploadsDir)) {
      const dirStat = fs.lstatSync(uploadsDir);
      if (!dirStat.isDirectory()) {
        throw new Error('Uploads path is not a regular directory');
      }
    } else {
      fs.mkdirSync(uploadsDir, { recursive: true, mode: 0o700 });
    }
    const fileName = `${Date.now()}-${crypto.randomBytes(6).toString('hex')}-${safeName}`;
    const outPath = path.resolve(uploadsDir, fileName);
    if (!outPath.startsWith(uploadsDir + path.sep)) {
      throw new Error('Resolved upload path escaped uploads directory');
    }
    const tmpPath = `${outPath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    try {
      fs.writeFileSync(tmpPath, buf, { mode: 0o600, flag: 'wx' });
      fs.renameSync(tmpPath, outPath);
    } catch (err) {
      try { fs.unlinkSync(tmpPath); } catch { /* ignore */ }
      throw err;
    }
    return outPath;
  }

  async sendMessage(chatId, text, { replyMarkup = null } = {}) {
    if (this.#stopped) {
      return { ok: false, stopped: true };
    }
    if (!this.#botToken) {
      throw new Error('Telegram botToken is not configured');
    }
    const target = String(chatId ?? '').trim();
    if (!target) {
      throw new TypeError('chatId is required');
    }
    const cleanText = String(text ?? '').trim() || 'Done.';
    const chunks = [];
    for (let i = 0; i < cleanText.length; i += 4000) {
      chunks.push(cleanText.slice(i, i + 4000));
    }

    let lastRes = null;
    for (let i = 0; i < chunks.length; i += 1) {
      const chunk = chunks[i];
      const payload = { chat_id: target, text: chunk };
      if (replyMarkup && i === chunks.length - 1) {
        payload.reply_markup = replyMarkup;
      }
      const url = `https://api.telegram.org/bot${this.#botToken}/sendMessage`;
      const res = await this.#fetchFn(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json().catch(() => null);
      if (!res.ok || (data && data.ok === false)) {
        throw new Error(`Telegram sendMessage failed (${res.status}): ${data?.description || 'unknown error'}`);
      }
      lastRes = data;
    }
    return lastRes;
  }

  async answerCallbackQuery(callbackQueryId, text = '') {
    if (this.#stopped || !this.#botToken || !callbackQueryId) return null;
    const url = `https://api.telegram.org/bot${this.#botToken}/answerCallbackQuery`;
    return this.#fetchFn(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        callback_query_id: String(callbackQueryId),
        ...(text ? { text: String(text).slice(0, 180) } : {}),
      }),
    }).catch(() => null);
  }

  async clearReplyMarkup(chatId, messageId) {
    if (this.#stopped || !this.#botToken || !chatId || !messageId) return null;
    const url = `https://api.telegram.org/bot${this.#botToken}/editMessageReplyMarkup`;
    return this.#fetchFn(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        chat_id: String(chatId),
        message_id: Number(messageId),
        reply_markup: { inline_keyboard: [] },
      }),
    }).catch(() => null);
  }

  async #handleCallbackQuery(cb) {
    const chatId = String(cb.message?.chat?.id ?? cb.from?.id ?? '').trim();
    const fromId = cb.from?.id != null ? String(cb.from.id).trim() : '';
    const data = String(cb.data || '').trim();
    const isPrivateOwnerChat = Boolean(this.#ownerChatId && !this.#ownerChatId.startsWith('-'));
    if (
      !this.#ownerChatId ||
      chatId !== this.#ownerChatId ||
      (isPrivateOwnerChat && fromId && fromId !== this.#ownerChatId)
    ) {
      await this.answerCallbackQuery(cb.id, 'Unauthorized.');
      return { accepted: false, reason: 'unauthorized_callback' };
    }
    const retryMatch = data.match(/^ord:retry:(ord_[a-f0-9]+)$/i);
    if (retryMatch) {
      const orderId = retryMatch[1].toLowerCase();
      if (!this.#onOrderRetry) {
        await this.answerCallbackQuery(cb.id, 'Retry is not enabled.');
        return { accepted: false, reason: 'no_retry_handler', orderId };
      }
      let result;
      try {
        result = await Promise.resolve(this.#onOrderRetry({ orderId }));
      } catch (err) {
        result = { ok: false, error: err?.message || 'Retry failed' };
      }
      if (result?.ok) {
        if (cb.message?.message_id) {
          await this.clearReplyMarkup(chatId, cb.message.message_id);
        }
        await this.answerCallbackQuery(cb.id, 'Retrying…');
        return { accepted: true, command: 'order_retry', orderId };
      }
      const errMsg = result?.error || 'Could not retry order.';
      await this.answerCallbackQuery(cb.id, errMsg);
      return { accepted: false, reason: 'order_retry_failed', orderId, error: errMsg };
    }
    const factMatch = data.match(/^fact:(yes|no|del):(mem_[a-f0-9]{12})$/);
    if (factMatch) {
      const action = factMatch[1];
      const factId = factMatch[2];
      if (action === 'del') {
        if (!this.#onFactDelete) {
          await this.answerCallbackQuery(cb.id, 'Memory is not enabled.');
          return { accepted: false, reason: 'no_fact_handler', factId };
        }
        const delResult = await Promise.resolve(this.#onFactDelete({ id: factId }));
        const removed = typeof delResult === 'boolean' ? delResult : Boolean(delResult?.ok);
        if (cb.message?.message_id) {
          await this.clearReplyMarkup(chatId, cb.message.message_id);
        }
        if (!removed) {
          await this.answerCallbackQuery(cb.id, 'Fact not found.');
          return { accepted: false, reason: 'fact_not_found', factId };
        }
        await this.answerCallbackQuery(cb.id, 'Deleted.');
        return { accepted: true, command: 'fact_delete', factId };
      }
      if (!this.#onFactDecision) {
        await this.answerCallbackQuery(cb.id, 'Memory is not enabled.');
        return { accepted: false, reason: 'no_fact_handler', factId };
      }
      const approve = action === 'yes';
      const result = await Promise.resolve(this.#onFactDecision({ id: factId, approve }));
      if (cb.message?.message_id) {
        await this.clearReplyMarkup(chatId, cb.message.message_id);
      }
      if (!result?.ok) {
        const errMsg = result?.error || 'Could not update fact.';
        await this.answerCallbackQuery(cb.id, errMsg);
        await this.sendMessage(chatId, errMsg);
        return { accepted: false, reason: 'fact_decision_failed', factId };
      }
      await this.answerCallbackQuery(cb.id, approve ? 'Saved.' : 'Declined.');
      return { accepted: true, command: 'fact_decision', factId, approve };
    }
    const match = data.match(/^prop:(yes|no):(prop_[a-f0-9]+)$/i);
    if (!match) {
      await this.answerCallbackQuery(cb.id);
      return { accepted: false, reason: 'unknown_callback' };
    }
    const approve = match[1].toLowerCase() === 'yes';
    const proposalId = match[2].toLowerCase();
    if (!this.#onProposalDecision) {
      await this.answerCallbackQuery(cb.id, 'Proposals are not enabled.');
      return { accepted: false, reason: 'no_proposal_handler' };
    }
    const result = await this.#onProposalDecision({
      proposalId,
      approve,
      decidedBy: 'telegram',
    });
    if (cb.message?.message_id) {
      await this.clearReplyMarkup(chatId, cb.message.message_id);
    }
    if (!result?.ok) {
      const errMsg = result?.error || 'This proposal is no longer pending.';
      await this.answerCallbackQuery(cb.id, errMsg);
      await this.sendMessage(chatId, errMsg);
      return { accepted: false, reason: 'proposal_not_pending', proposalId };
    }
    await this.answerCallbackQuery(cb.id, approve ? 'Approved — starting…' : 'Declined.');
    return { accepted: true, command: 'proposal_decision', proposalId, approve };
  }

  async #handleHelperCommand(chatId, text) {
    const parts = text.match(/^\/helper(?:@\S+)?(?:\s+(\S+)(?:\s+([\s\S]+))?)?$/i);
    if (!parts) return null;
    const sub = String(parts[1] || 'list').toLowerCase();
    const rest = String(parts[2] || '').trim();

    if (sub === 'list') {
      if (this.#helpers.length === 0) {
        await this.sendMessage(chatId, 'No helpers configured. Add one with:\n/helper add <chatId> <Name>');
      } else {
        const lines = this.#helpers.map((h) => `- ${h.name} (${h.chatId})`);
        await this.sendMessage(chatId, `Configured helpers:\n${lines.join('\n')}`);
      }
      return { accepted: true, command: 'helper_list' };
    }

    if (sub === 'add') {
      const m = rest.match(/^(-?\d{4,20})\s+([\s\S]+)$/);
      if (!m) {
        await this.sendMessage(chatId, 'Usage: /helper add <chatId> <Name>');
        return { accepted: false, reason: 'invalid_helper_args' };
      }
      const helperId = m[1];
      const helperName = m[2].replace(/[\r\n\t\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, ' ').trim().slice(0, 40)
        || `Helper ${helperId.slice(-4)}`;
      if (helperId === this.#ownerChatId) {
        await this.sendMessage(chatId, 'That chat ID is already the owner.');
        return { accepted: false, reason: 'helper_is_owner' };
      }
      const next = this.#helpers.filter((h) => h.chatId !== helperId);
      next.push({ chatId: helperId, name: helperName });
      this.#helpers = next;
      this.#save();
      await this.sendMessage(chatId, `Added helper: ${helperName} (${helperId}). They can now send proposals for your approval.`);
      return { accepted: true, command: 'helper_add', helperChatId: helperId };
    }

    if (sub === 'remove' || sub === 'rm' || sub === 'del') {
      const helperId = rest.split(/\s+/)[0] || '';
      const before = this.#helpers.length;
      this.#helpers = this.#helpers.filter((h) => h.chatId !== helperId);
      if (this.#helpers.length === before) {
        await this.sendMessage(chatId, `Helper not found: ${helperId || '(empty)'}`);
        return { accepted: false, reason: 'helper_not_found' };
      }
      this.#save();
      await this.sendMessage(chatId, `Removed helper ${helperId}.`);
      return { accepted: true, command: 'helper_remove', helperChatId: helperId };
    }

    await this.sendMessage(chatId, 'Usage: /helper list | /helper add <chatId> <Name> | /helper remove <chatId>');
    return { accepted: false, reason: 'unknown_helper_cmd' };
  }

  async #handleUiProfileCommand(chatId, text) {
    const modeMatch = text.match(/^\/mode(?:@\S+)?(?:\s+([\s\S]+))?$/i);
    if (modeMatch) {
      if (!this.#onUiProfile) {
        await this.sendMessage(chatId, 'UI mode control is not enabled.');
        return { accepted: false, reason: 'no_ui_profile_handler' };
      }
      const rawArg = String(modeMatch[1] || '').trim().toLowerCase();
      if (!rawArg) {
        const res = await this.#onUiProfile({ action: 'get' });
        const cur = res?.uiProfile?.profile || 'standard';
        await this.sendMessage(chatId, `Current UI mode: ${cur}\nUsage: /mode standard | simple`);
        return { accepted: true, command: 'mode_get', profile: cur };
      }
      if (rawArg !== 'standard' && rawArg !== 'simple') {
        await this.sendMessage(chatId, 'Usage: /mode standard | simple');
        return { accepted: false, reason: 'invalid_mode_arg' };
      }
      const res = await this.#onUiProfile({ action: 'set', profile: rawArg });
      if (!res?.ok) {
        await this.sendMessage(chatId, res?.error || 'Could not update UI mode.');
        return { accepted: false, reason: 'mode_update_failed' };
      }
      await this.sendMessage(chatId, `UI mode set to ${res.uiProfile.profile}.`);
      return { accepted: true, command: 'mode_set', profile: res.uiProfile.profile };
    }

    const themeMatch = text.match(/^\/theme(?:@\S+)?(?:\s+([\s\S]+))?$/i);
    if (themeMatch) {
      if (!this.#onUiProfile) {
        await this.sendMessage(chatId, 'Theme control is not enabled.');
        return { accepted: false, reason: 'no_ui_profile_handler' };
      }
      const rawArg = String(themeMatch[1] || '').trim().toLowerCase();
      if (!rawArg) {
        const res = await this.#onUiProfile({ action: 'get' });
        const cur = res?.uiProfile?.theme || 'auto';
        await this.sendMessage(chatId, `Current theme: ${cur}\nUsage: /theme auto | paper | night | warm_day | amber_night`);
        return { accepted: true, command: 'theme_get', theme: cur };
      }
      const allowed = new Set(['auto', 'paper', 'night', 'warm_day', 'amber_night']);
      if (!allowed.has(rawArg)) {
        await this.sendMessage(chatId, 'Usage: /theme auto | paper | night | warm_day | amber_night');
        return { accepted: false, reason: 'invalid_theme_arg' };
      }
      const res = await this.#onUiProfile({ action: 'set', theme: rawArg });
      if (!res?.ok) {
        await this.sendMessage(chatId, res?.error || 'Could not update theme.');
        return { accepted: false, reason: 'theme_update_failed' };
      }
      await this.sendMessage(chatId, `Theme set to ${res.uiProfile.theme}.`);
      return { accepted: true, command: 'theme_set', theme: res.uiProfile.theme };
    }

    return null;
  }

  async #handleFactCommand(chatId, text) {
    const rememberMatch = text.match(/^\/remember(?:@\S+)?(?:\s+([\s\S]+))?$/i);
    if (rememberMatch) {
      const factText = String(rememberMatch[1] || '').trim();
      if (!factText) {
        await this.sendMessage(chatId, 'Usage: /remember <fact>');
        return { accepted: false, reason: 'invalid_remember_args' };
      }
      if (!this.#onFactRemember) {
        await this.sendMessage(chatId, 'Memory is not enabled.');
        return { accepted: false, reason: 'no_fact_handler' };
      }
      const res = await Promise.resolve(this.#onFactRemember({ text: factText }));
      if (!res?.ok) {
        await this.sendMessage(chatId, res?.error || 'Could not remember that.');
        return { accepted: false, reason: 'fact_remember_failed', error: res?.error || '' };
      }
      const msg = res.duplicate
        ? `Already remembered: ${res.fact?.text || factText}`
        : `Remembered: ${res.fact?.text || factText}`;
      await this.sendMessage(chatId, msg);
      return { accepted: true, command: 'fact_remember', factId: res.fact?.id || null };
    }

    if (/^\/memory(?:@\S+)?(?:\s+.*)?$/i.test(text)) {
      if (!this.#onFactList) {
        await this.sendMessage(chatId, 'Memory is not enabled.');
        return { accepted: false, reason: 'no_fact_handler' };
      }
      const raw = await Promise.resolve(this.#onFactList());
      const facts = Array.isArray(raw) ? raw : (Array.isArray(raw?.facts) ? raw.facts : []);
      const pending = facts.filter((f) => f && f.status === 'pending');
      const approved = facts.filter((f) => f && f.status !== 'pending');
      const ordered = [...pending, ...approved];
      if (ordered.length === 0) {
        await this.sendMessage(chatId, 'No saved facts yet. Use /remember <text> to add one.');
        return { accepted: true, command: 'fact_list', count: 0 };
      }
      const shown = ordered.slice(0, 20);
      for (const fact of shown) {
        if (fact.status === 'pending') {
          await this.sendMessage(chatId, `Pending: ${fact.text}`, {
            replyMarkup: {
              inline_keyboard: [[
                { text: 'Yes', callback_data: `fact:yes:${fact.id}` },
                { text: 'No', callback_data: `fact:no:${fact.id}` },
              ]],
            },
          });
        } else {
          await this.sendMessage(chatId, fact.text, {
            replyMarkup: {
              inline_keyboard: [[
                { text: 'Delete', callback_data: `fact:del:${fact.id}` },
              ]],
            },
          });
        }
      }
      const remaining = ordered.length - shown.length;
      if (remaining > 0) {
        await this.sendMessage(chatId, `…and ${remaining} more in the PAILA app.`);
      }
      return { accepted: true, command: 'fact_list', count: ordered.length, shown: shown.length };
    }

    return null;
  }

  async #handleOpsCommand(chatId, text) {
    if (/^\/status(?:@\S+)?(?:\s+.*)?$/i.test(text)) {
      const status = await Promise.resolve(this.#onStatus?.()).catch(() => null);
      const busy = Boolean(status?.busy || this.#orderActive);
      const title = String(status?.title || '').trim();
      const waiting = this.#orderWaiting.length;
      let msg;
      if (this.#language === 'de') {
        msg = busy
          ? `Status: Beschäftigt${title ? ` mit „${title}“` : ''} (${waiting} in der Warteschlange).`
          : `Status: Bereit (${waiting} in der Warteschlange).`;
      } else {
        msg = busy
          ? `Status: Busy${title ? ` with "${title}"` : ''} (${waiting} waiting in line).`
          : `Status: Idle (${waiting} waiting in line).`;
      }
      await this.sendMessage(chatId, msg);
      return { accepted: true, command: 'status', busy, waiting, title };
    }

    const cancelMatch = text.match(/^\/cancel(?:@\S+)?(?:\s+(all))?(?:\s+.*)?$/i);
    if (cancelMatch) {
      const isAll = Boolean(cancelMatch[1]);
      let cleared = 0;
      if (isAll) {
        for (const group of this.#albumGroups.values()) {
          if (group.timer) clearTimeout(group.timer);
          cleared += 1;
          for (const id of group.updateIds) {
            this.#recordUpdate(id, true);
          }
        }
        this.#albumGroups.clear();
        const dropped = this.#orderWaiting.splice(0);
        cleared += dropped.length;
        for (const item of dropped) {
          item.onSettled?.(true);
          item.resolve?.({ accepted: false, reason: 'cancelled_queue' });
        }
        if (dropped.length > 0) {
          try { this.#saveUpdatesState(); } catch { /* best effort */ }
        }
        this.#resolveIdleIfDone();
      }
      const res = await Promise.resolve(this.#onCancel?.()).catch(() => ({ ok: false }));
      const cancelled = Boolean(res?.ok);
      const title = String(res?.title || '').trim();
      const waiting = this.#orderWaiting.length;
      let msg;
      if (this.#language === 'de') {
        if (isAll) {
          msg = cancelled || cleared > 0
            ? `Abgebrochen${title ? `: „${title}“` : ''}. ${cleared} wartende Nachricht(en) entfernt.`
            : 'Keine laufende Anfrage und Warteschlange ist leer.';
        } else {
          msg = cancelled
            ? `Abgebrochen${title ? `: „${title}“` : ''}.${waiting > 0 ? ` ${waiting} wartende Nachricht(en) laufen weiter.` : ''}`
            : 'Es läuft gerade keine Anfrage.';
        }
      } else {
        if (isAll) {
          msg = cancelled || cleared > 0
            ? `Cancelled${title ? `: "${title}"` : ''}. Cleared ${cleared} queued message(s).`
            : 'No running order and queue is already empty.';
        } else {
          msg = cancelled
            ? `Cancelled${title ? `: "${title}"` : ''}.${waiting > 0 ? ` ${waiting} waiting message(s) will continue.` : ''}`
            : 'No order is currently running.';
        }
      }
      await this.sendMessage(chatId, msg);
      return {
        accepted: true,
        command: isAll ? 'cancel_all' : 'cancel',
        cancelled,
        cleared,
        title,
      };
    }

    if (/^\/help(?:@\S+)?(?:\s+.*)?$/i.test(text)) {
      const msg = this.#language === 'de'
        ? [
            'Befehle:',
            '/status — laufende Anfrage und Warteschlange anzeigen',
            '/cancel — laufende Anfrage abbrechen (Warteschlange läuft weiter)',
            '/cancel all — laufende Anfrage abbrechen und Warteschlange leeren',
            '/remember <Fakt> — etwas dauerhaft merken',
            '/memory — gemerkte Fakten anzeigen',
            '/mode standard | simple — App-Modus setzen',
            '/theme auto | paper | night | warm_day | amber_night — Design setzen',
            '/helper list | add | remove — Helfer verwalten',
            '/fwd — nächsten Text isoliert lesen',
            '/support [Notiz] — Support-Check ausführen',
            '/help — diese Hilfe anzeigen',
          ].join('\n')
        : [
            'Commands:',
            '/status — show running order and queue length',
            '/cancel — cancel running order (queued messages continue)',
            '/cancel all — cancel running order and clear queue',
            '/remember <fact> — save a durable fact',
            '/memory — list saved facts',
            '/mode standard | simple — set UI mode',
            '/theme auto | paper | night | warm_day | amber_night — set theme',
            '/helper list | add | remove — manage helpers',
            '/fwd — read next message in isolation',
            '/support [note] — run Support Hub check',
            '/help — show this help',
          ].join('\n');
      await this.sendMessage(chatId, msg);
      return { accepted: true, command: 'help' };
    }

    return null;
  }

  async #executeOrderAndReply(chatId, orderPayload) {
    if (!this.#onOrder) {
      return { accepted: false, reason: 'no_order_handler' };
    }
    const orderResult = await this.#onOrder(orderPayload);
    if (orderResult?.status === 'cancelled' || orderResult?.status === 'interrupted') {
      return {
        accepted: true,
        orderId: orderResult?.id || null,
        cancelled: orderResult?.status === 'cancelled',
      };
    }
    if (!this.#stopped) {
      const reply = String(orderResult?.summary || orderResult?.text || orderResult?.error || 'Done.').trim();
      await this.sendMessage(chatId, reply);
    }
    return {
      accepted: orderResult?.ok !== false,
      orderId: orderResult?.id || null,
      ...(orderPayload.foreign ? { foreignKind: orderPayload.foreign.kind } : {}),
    };
  }

  async #handlePhotoItems(chatId, items, caption, mediaGroupId, { background = false, updateId = null, onSettled = null } = {}) {
    const runPhotos = async (photoItems, finalCaption) => {
      const attachments = [];
      for (const item of photoItems) {
        let detectedMime = 'image/jpeg';
        const downloadedPath = await this.#downloadTelegramFile(item.fileId, {
          rawName: item.rawName || 'photo.jpg',
          maxBytes: MAX_TELEGRAM_MEDIA_BYTES,
          label: 'Photo',
          validate: (buf) => {
            if (isPngMagic(buf)) {
              detectedMime = 'image/png';
              return;
            }
            if (isJpegMagic(buf)) {
              detectedMime = 'image/jpeg';
              return;
            }
            throw new Error('Downloaded photo is not a valid JPEG or PNG image');
          },
        });
        attachments.push({
          path: downloadedPath,
          name: path.basename(downloadedPath),
          mime: detectedMime,
          kind: 'photo',
        });
      }
      return this.#executeOrderAndReply(chatId, {
        prompt: finalCaption,
        source: 'telegram',
        replyChatId: chatId,
        attachments,
      });
    };

    if (mediaGroupId && background) {
      const groupKey = `${chatId}:${String(mediaGroupId)}`;
      let entry = this.#albumGroups.get(groupKey);
      if (!entry) {
        entry = {
          chatId,
          items: [],
          caption: '',
          updateIds: [],
          timer: null,
        };
        this.#albumGroups.set(groupKey, entry);
        entry.timer = setTimeout(() => {
          this.#flushAlbum(groupKey).catch(() => {});
        }, this.#albumWaitMs);
      }
      for (const item of items) {
        if (entry.items.length < MAX_ALBUM_PHOTOS) {
          entry.items.push(item);
        }
      }
      if (!entry.caption && caption) {
        entry.caption = caption;
      }
      if (Number.isInteger(updateId)) {
        entry.updateIds.push(updateId);
      }
      return { accepted: true, queued: true, album: true, mediaGroupId: String(mediaGroupId) };
    }

    return this.#runLong('order', 'photo', () => runPhotos(items, caption), {
      background,
      chatId,
      onSettled,
    });
  }

  async #flushAlbum(groupKey) {
    const entry = this.#albumGroups.get(groupKey);
    if (!entry) return;
    this.#albumGroups.delete(groupKey);
    if (entry.timer) clearTimeout(entry.timer);
    if (this.#stopped || entry.items.length === 0) {
      this.#resolveIdleIfDone();
      return;
    }

    const markAlbumDone = () => {
      if (entry.updateIds.length === 0) return;
      for (const id of entry.updateIds) {
        this.#recordUpdate(id, true);
      }
      try {
        this.#saveUpdatesState();
      } catch (err) {
        console.error(`[paila-telegram] failed to finalize telegram-updates.json: ${err?.message || err}`);
      }
    };

    const res = await this.#runLong('order', 'photo-album', async () => {
      const attachments = [];
      for (const item of entry.items) {
        let detectedMime = 'image/jpeg';
        const downloadedPath = await this.#downloadTelegramFile(item.fileId, {
          rawName: item.rawName || 'photo.jpg',
          maxBytes: MAX_TELEGRAM_MEDIA_BYTES,
          label: 'Photo',
          validate: (buf) => {
            if (isPngMagic(buf)) {
              detectedMime = 'image/png';
              return;
            }
            if (isJpegMagic(buf)) {
              detectedMime = 'image/jpeg';
              return;
            }
            throw new Error('Downloaded photo is not a valid JPEG or PNG image');
          },
        });
        attachments.push({
          path: downloadedPath,
          name: path.basename(downloadedPath),
          mime: detectedMime,
          kind: 'photo',
        });
      }
      return this.#executeOrderAndReply(entry.chatId, {
        prompt: entry.caption,
        source: 'telegram',
        replyChatId: entry.chatId,
        attachments,
      });
    }, {
      background: true,
      chatId: entry.chatId,
      onSettled: markAlbumDone,
    });
    if (!res?.queued) {
      markAlbumDone();
      this.#resolveIdleIfDone();
    }
  }

  async handleUpdate(update, { background = false } = {}) {
    if (!update || typeof update !== 'object') return { accepted: false, reason: 'invalid_update' };
    const hasUpdateId = Number.isInteger(update.update_id);
    if (hasUpdateId && update.update_id >= this.#offset) {
      this.#offset = update.update_id + 1;
    }

    if (hasUpdateId) {
      const updateId = update.update_id;
      const existing = this.#updatesState.updates.find((u) => u.id === updateId);
      if (existing) {
        if (existing.done) {
          return { accepted: false, reason: 'duplicate_update' };
        }
        existing.done = true;
        try {
          this.#saveUpdatesState();
        } catch (err) {
          console.error(`[paila-telegram] failed to persist telegram-updates.json: ${err?.message || err}`);
          return { accepted: false, reason: 'updates_persist_failed' };
        }
        if (this.#ownerChatId) {
          await this.sendMessage(
            this.#ownerChatId,
            'That Telegram message was not finished before the restart and was not repeated automatically. You can retry it in the PAILA app or send it again.'
          ).catch(() => {});
        }
        return { accepted: false, reason: 'interrupted_update' };
      }

      const msgDateSec = Number(update.message?.date);
      if (this.#updatesState.ignoreBeforeMs > 0 && Number.isFinite(msgDateSec) && msgDateSec * 1000 < this.#updatesState.ignoreBeforeMs) {
        this.#recordUpdate(updateId, true);
        try {
          this.#saveUpdatesState();
        } catch (err) {
          console.error(`[paila-telegram] failed to persist telegram-updates.json: ${err?.message || err}`);
          return { accepted: false, reason: 'updates_persist_failed' };
        }
        if (this.#ownerChatId) {
          await this.sendMessage(
            this.#ownerChatId,
            'That Telegram message was not finished before the restart and was not repeated automatically. You can retry it in the PAILA app or send it again.'
          ).catch(() => {});
        }
        return { accepted: false, reason: 'before_ignore_ms' };
      }

      this.#recordUpdate(updateId, false);
      try {
        this.#saveUpdatesState();
      } catch (err) {
        // Remove the uncommitted entry from memory so we do not diverge from disk.
        this.#updatesState.updates = this.#updatesState.updates.filter((u) => u.id !== updateId);
        console.error(`[paila-telegram] failed to persist telegram-updates.json: ${err?.message || err}`);
        return { accepted: false, reason: 'updates_persist_failed' };
      }

      let finalized = false;
      const finalizeUpdate = () => {
        if (finalized) return;
        finalized = true;
        this.#recordUpdate(updateId, true);
        try {
          this.#saveUpdatesState();
        } catch (err) {
          console.error(`[paila-telegram] failed to finalize telegram-updates.json: ${err?.message || err}`);
        }
      };

      let queuedInBackground = false;
      try {
        const res = await this.#dispatchUpdate(update, { background, onSettled: finalizeUpdate });
        queuedInBackground = Boolean(background && res?.queued);
        return res;
      } finally {
        if (!queuedInBackground) {
          finalizeUpdate();
        }
      }
    }

    return this.#dispatchUpdate(update, { background });
  }

  async #dispatchUpdate(update, { background = false, onSettled = null } = {}) {
    if (update.callback_query) {
      return this.#handleCallbackQuery(update.callback_query);
    }

    const msg = update.message;
    if (!msg || msg.chat?.id == null) {
      return { accepted: false, reason: 'ignored' };
    }

    const chatId = String(msg.chat.id);
    const foreign = classifyForeign(msg, {
      ownerChatId: this.#ownerChatId,
      botId: this.#botId || extractBotIdFromToken(this.#botToken),
    });

    if (!this.#ownerChatId) {
      if (foreign || hasAnyMedia(msg)) {
        await this.sendMessage(chatId, 'Unauthorized. Send /start <pairingCode> to pair this chat.');
        return { accepted: false, reason: 'unpaired' };
      }
      if (typeof msg.text !== 'string') {
        return { accepted: false, reason: 'ignored' };
      }
      const text = msg.text.trim();
      if (!text) {
        return { accepted: false, reason: 'empty' };
      }
      const candidate = extractPairingCandidate(text);
      if (candidate && safeEqual(candidate, this.#pairingCode)) {
        this.#ownerChatId = chatId;
        this.#pairingCode = '';
        this.#helpers = this.#helpers.filter((h) => h.chatId !== this.#ownerChatId);
        this.#save();
        await this.sendMessage(chatId, 'PAILA paired successfully. You can now send orders directly.');
        return { accepted: true, paired: true, ownerChatId: chatId };
      }
      await this.sendMessage(chatId, 'Unauthorized. Send /start <pairingCode> to pair this chat.');
      return { accepted: false, reason: 'unpaired' };
    }

    if (chatId !== this.#ownerChatId) {
      const helper = this.#helpers.find((h) => h.chatId === chatId);
      if (!helper) {
        if ((typeof msg.text === 'string' && msg.text.trim()) || foreign || hasAnyMedia(msg)) {
          await this.sendMessage(chatId, 'Unauthorized.');
          return { accepted: false, reason: msg.document ? 'unauthorized_document' : 'unauthorized_chat' };
        }
        return { accepted: false, reason: 'ignored' };
      }
      if (hasAnyMedia(msg)) {
        const msgText = this.#language === 'de' ? 'Bitte sende Text.' : 'Please send text.';
        await this.sendMessage(chatId, msgText);
        return { accepted: false, reason: 'helper_media_unsupported' };
      }
      if (typeof msg.text !== 'string') {
        return { accepted: false, reason: 'ignored' };
      }
      const text = msg.text.trim();
      if (!text) {
        return { accepted: false, reason: 'empty' };
      }
      if (/^\/start(?:@\S+)?(?:\s+\S+)?$/i.test(text)) {
        await this.sendMessage(
          chatId,
          `Hi ${helper.name}! Send a message describing what you would like to suggest. Nothing runs until the owner approves it.`
        );
        return { accepted: true, role: 'helper', command: 'start' };
      }
      if (!this.#onHelperProposal) {
        await this.sendMessage(chatId, 'Proposals are not enabled right now.');
        return { accepted: false, reason: 'no_helper_handler' };
      }
      const res = await this.#onHelperProposal({
        helperChatId: helper.chatId,
        helperName: helper.name,
        text,
      });
      if (res?.reply) {
        await this.sendMessage(chatId, res.reply);
      }
      return {
        accepted: Boolean(res?.ok !== false),
        role: 'helper',
        proposalId: res?.proposal?.id || null,
        reason: res?.reason || '',
      };
    }

    // Quoted or `/fwd` spans in a caption are third-party text and must not reach the agent prompt.
    const ownerCaption = foreign ? foreign.ownerText : String(msg.caption || '').trim();

    // Owner chat: document handling (PDF via io lane, image document via photo order lane)
    if (msg.document && typeof msg.document === 'object' && msg.document.file_id) {
      this.#fwdArmedUntil = 0;
      const doc = msg.document;
      const rawName = String(doc.file_name || 'document').trim();
      const mimeType = String(doc.mime_type || '').trim().toLowerCase();
      const isPdf = mimeType === 'application/pdf' || /\.pdf$/i.test(rawName);
      const isImageDoc = mimeType === 'image/jpeg' || mimeType === 'image/jpg' || mimeType === 'image/png';
      if (isPdf) {
        const docMsg = foreign ? { ...msg, caption: '' } : msg;
        return this.#handleDocumentMessage(chatId, docMsg, { background, onSettled });
      }
      if (foreign?.kind === 'forward') {
        const fwdMsg = this.#language === 'de'
          ? 'Weitergeleitete Nachrichten werden nicht als Aufträge ausgeführt. Es können nur weitergeleiteter Text und PDF-Dokumente gelesen werden.'
          : 'Forwarded messages are not treated as orders. Only forwarded text and PDF documents can be read.';
        await this.sendMessage(chatId, fwdMsg);
        return { accepted: false, reason: 'unsupported_forwarded_media' };
      }
      if (isImageDoc) {
        this.#awaitingSupportNote = false;
        if (Number(doc.file_size || 0) > MAX_TELEGRAM_MEDIA_BYTES) {
          await this.sendMessage(chatId, 'Photo exceeds the 10 MB Telegram download limit.');
          return { accepted: false, reason: 'media_too_large' };
        }
        return this.#handlePhotoItems(
          chatId,
          [{ fileId: doc.file_id, rawName: rawName || 'photo.jpg', fileSize: Number(doc.file_size || 0) }],
          ownerCaption,
          msg.media_group_id,
          { background, updateId: update.update_id, onSettled }
        );
      }
      if (!foreign || !foreign.foreignText) {
        return this.#handleDocumentMessage(chatId, msg, { background, onSettled });
      }
    }

    // Owner chat: forwarded media (voice, audio, photo, video, etc.) is never executed or downloaded
    if (foreign?.kind === 'forward' && hasAnyMedia(msg)) {
      this.#fwdArmedUntil = 0;
      const fwdMsg = this.#language === 'de'
        ? 'Weitergeleitete Nachrichten werden nicht als Aufträge ausgeführt. Es können nur weitergeleiteter Text und PDF-Dokumente gelesen werden.'
        : 'Forwarded messages are not treated as orders. Only forwarded text and PDF documents can be read.';
      await this.sendMessage(chatId, fwdMsg);
      return { accepted: false, reason: 'unsupported_forwarded_media' };
    }

    // Owner chat: voice or audio
    if (msg.voice && typeof msg.voice === 'object' && msg.voice.file_id) {
      this.#fwdArmedUntil = 0;
      this.#awaitingSupportNote = false;
      const voice = msg.voice;
      if (Number(voice.file_size || 0) > MAX_TELEGRAM_MEDIA_BYTES) {
        await this.sendMessage(chatId, 'Voice exceeds the 10 MB Telegram download limit.');
        return { accepted: false, reason: 'media_too_large' };
      }
      return this.#runLong('order', 'voice', async () => {
        const downloadedPath = await this.#downloadTelegramFile(voice.file_id, {
          rawName: 'voice.ogg',
          maxBytes: MAX_TELEGRAM_MEDIA_BYTES,
          label: 'Voice',
          validate: (buf) => {
            if (buf.length < 4 || buf.subarray(0, 4).toString('ascii') !== 'OggS') {
              throw new Error('Downloaded voice note is not a valid Ogg file (missing OggS header)');
            }
          },
        });
        return this.#executeOrderAndReply(chatId, {
          prompt: ownerCaption,
          source: 'telegram',
          replyChatId: chatId,
          attachments: [{ path: downloadedPath, name: 'voice.ogg', mime: 'audio/ogg', kind: 'voice' }],
        });
      }, { background, chatId, onSettled });
    }

    if (msg.audio && typeof msg.audio === 'object' && msg.audio.file_id) {
      this.#fwdArmedUntil = 0;
      this.#awaitingSupportNote = false;
      const audio = msg.audio;
      const rawMime = String(audio.mime_type || '').trim().toLowerCase();
      const baseMime = rawMime.split(';')[0].trim();
      if (!baseMime || !SUPPORTED_AUDIO_MIMES.has(baseMime)) {
        const errText = this.#language === 'de'
          ? 'Dieses Audioformat wird nicht unterstützt.'
          : 'This audio format is not supported.';
        await this.sendMessage(chatId, errText);
        return { accepted: false, reason: 'unsupported_audio_mime' };
      }
      if (Number(audio.file_size || 0) > MAX_TELEGRAM_MEDIA_BYTES) {
        await this.sendMessage(chatId, 'Audio exceeds the 10 MB Telegram download limit.');
        return { accepted: false, reason: 'media_too_large' };
      }
      const rawName = String(audio.file_name || 'audio.bin').trim();
      return this.#runLong('order', 'audio', async () => {
        const downloadedPath = await this.#downloadTelegramFile(audio.file_id, {
          rawName,
          maxBytes: MAX_TELEGRAM_MEDIA_BYTES,
          label: 'Audio',
        });
        return this.#executeOrderAndReply(chatId, {
          prompt: ownerCaption,
          source: 'telegram',
          replyChatId: chatId,
          attachments: [{
            path: downloadedPath,
            name: path.basename(downloadedPath),
            mime: rawMime || baseMime,
            kind: 'voice',
          }],
        });
      }, { background, chatId, onSettled });
    }

    // Owner chat: photo[]
    if (Array.isArray(msg.photo) && msg.photo.length > 0) {
      this.#fwdArmedUntil = 0;
      this.#awaitingSupportNote = false;
      const largest = [...msg.photo].sort((a, b) => {
        const sa = Number(a?.file_size || 0);
        const sb = Number(b?.file_size || 0);
        if (sa !== sb) return sb - sa;
        return (Number(b?.width || 0) * Number(b?.height || 0)) - (Number(a?.width || 0) * Number(a?.height || 0));
      })[0];
      if (!largest?.file_id) {
        return { accepted: false, reason: 'ignored' };
      }
      if (Number(largest.file_size || 0) > MAX_TELEGRAM_MEDIA_BYTES) {
        await this.sendMessage(chatId, 'Photo exceeds the 10 MB Telegram download limit.');
        return { accepted: false, reason: 'media_too_large' };
      }
      return this.#handlePhotoItems(
        chatId,
        [{ fileId: largest.file_id, rawName: 'photo.jpg', fileSize: Number(largest.file_size || 0) }],
        ownerCaption,
        msg.media_group_id,
        { background, updateId: update.update_id, onSettled }
      );
    }

    // Owner chat: unsupported media (video, video_note, sticker, location, contact, etc.)
    if (isUnsupportedMedia(msg)) {
      this.#fwdArmedUntil = 0;
      this.#awaitingSupportNote = false;
      const unsupportedMsg = this.#language === 'de'
        ? 'Das kann ich noch nicht verwenden.'
        : "I can't use this yet.";
      await this.sendMessage(chatId, unsupportedMsg);
      return { accepted: false, reason: 'unsupported_media' };
    }

    if (foreign) {
      this.#fwdArmedUntil = 0;
      if (foreign.kind === 'forward' && !foreign.foreignText && !foreign.ownerText) {
        await this.sendMessage(chatId, 'Forwarded messages are not treated as orders. Only forwarded text and PDF documents can be read.');
        return { accepted: false, reason: 'unsupported_forwarded_media' };
      }
      return this.#runLong('order', 'foreign_order', () => this.#executeOrderAndReply(chatId, {
        prompt: foreign.ownerText,
        source: 'telegram',
        replyChatId: chatId,
        foreign: { kind: foreign.kind, text: foreign.foreignText },
      }), { background, chatId, onSettled });
    }

    if (typeof msg.text !== 'string') {
      return { accepted: false, reason: 'ignored' };
    }

    const text = msg.text.trim();
    if (!text) {
      return { accepted: false, reason: 'empty' };
    }

    if (/^\/fwd(?:@\S+)?$/i.test(text)) {
      this.#fwdArmedUntil = this.#nowFn() + FWD_ARM_TTL_MS;
      this.#awaitingSupportNote = false;
      await this.sendMessage(
        chatId,
        'Send or paste the untrusted text in your next message (within 5 minutes) and PAILA will summarize it in isolation.'
      );
      return { accepted: true, command: 'fwd_arm' };
    }

    const opsCmdRes = await this.#handleOpsCommand(chatId, text);
    if (opsCmdRes) {
      this.#fwdArmedUntil = 0;
      return opsCmdRes;
    }

    const helperCmdRes = await this.#handleHelperCommand(chatId, text);
    if (helperCmdRes) {
      this.#fwdArmedUntil = 0;
      return helperCmdRes;
    }

    const uiProfileCmdRes = await this.#handleUiProfileCommand(chatId, text);
    if (uiProfileCmdRes) {
      this.#fwdArmedUntil = 0;
      return uiProfileCmdRes;
    }

    const factCmdRes = await this.#handleFactCommand(chatId, text);
    if (factCmdRes) {
      this.#fwdArmedUntil = 0;
      return factCmdRes;
    }

    if (/^\/start(?:@\S+)?(?:\s+\S+)?$/i.test(text)) {
      this.#fwdArmedUntil = 0;
      await this.sendMessage(
        chatId,
        'PAILA is already paired with this chat.\n\nTip: Forwarded or quoted messages are handled safely in isolation. Plain pasted text without a forward or quote marker cannot be detected automatically — prefix it with /fwd (or send /fwd before the next message) so PAILA treats it as untrusted text.'
      );
      return { accepted: true, command: 'start' };
    }

    const supportMatch = text.match(/^\/support(?:@\S+)?(?:\s+([\s\S]+))?$/i);
    if (supportMatch) {
      this.#fwdArmedUntil = 0;
      const inlineNote = (supportMatch[1] || '').trim();
      if (!inlineNote) {
        this.#awaitingSupportNote = true;
        await this.sendMessage(
          chatId,
          'What do you need help with? Reply with a short note (or send "check" for an automatic Hub checkup).'
        );
        return { accepted: true, command: 'support_prompt' };
      }
      this.#awaitingSupportNote = false;
      return this.#runLong('io', 'support', async () => {
        const summary = this.#onSupport
          ? await this.#onSupport({ note: inlineNote, channel: 'telegram' })
          : 'Support Hub is not configured yet.';
        await this.sendMessage(chatId, String(summary || 'Support check finished.'));
        return { accepted: true, command: 'support' };
      }, { background, chatId, onSettled });
    }

    if (this.#fwdArmedUntil > 0) {
      const isArmed = this.#nowFn() < this.#fwdArmedUntil;
      this.#fwdArmedUntil = 0;
      if (isArmed) {
        return this.#runLong('order', 'fwd_order', () => this.#executeOrderAndReply(chatId, {
          prompt: '',
          source: 'telegram',
          replyChatId: chatId,
          foreign: { kind: 'fwd_command', text },
        }), { background, chatId, onSettled });
      }
    }

    if (this.#awaitingSupportNote) {
      this.#awaitingSupportNote = false;
      const note = /^check$/i.test(text) ? '' : text;
      return this.#runLong('io', 'support', async () => {
        const summary = this.#onSupport
          ? await this.#onSupport({ note, channel: 'telegram' })
          : 'Support Hub is not configured yet.';
        await this.sendMessage(chatId, String(summary || 'Support check finished.'));
        return { accepted: true, command: 'support' };
      }, { background, chatId, onSettled });
    }

    return this.#runLong('order', 'order', () => this.#executeOrderAndReply(chatId, {
      prompt: text,
      source: 'telegram',
      replyChatId: chatId,
    }), { background, chatId, onSettled });
  }

  async pollOnce() {
    if (!this.#botToken) return [];
    const controller = new AbortController();
    this.#abortController = controller;
    try {
      const url = `https://api.telegram.org/bot${this.#botToken}/getUpdates?timeout=20&offset=${this.#offset}`;
      const res = this.#fetchFn === fetch
        ? await ipv4GetJson(url, { signal: controller.signal })
        : await this.#fetchFn(url, { method: 'GET', signal: controller.signal });
      if (!res.ok) {
        throw new Error(`Telegram getUpdates HTTP ${res.status}`);
      }
      const data = await res.json();
      if (!data?.ok || !Array.isArray(data.result)) {
        throw new Error(`Telegram getUpdates invalid response: ${data?.description || 'unknown'}`);
      }
      for (const update of data.result) {
        try {
          await this.handleUpdate(update, { background: true });
        } catch (err) {
          const msg = scrubToken(err?.message || String(err), this.#botToken);
          console.error(`[paila-telegram] failed to handle update ${update?.update_id ?? '?'}: ${msg}`);
        }
      }
      return data.result;
    } finally {
      if (this.#abortController === controller) {
        this.#abortController = null;
      }
    }
  }

  async #pollLoop(onError, onInfo) {
    let backoffMs = 2_000;
    const maxBackoffMs = 60_000;
    const errorLogThrottleMs = 5 * 60_000;
    let lastErrorKey = '';
    let lastErrorLoggedAt = 0;
    let suppressedCount = 0;
    let consecutiveTransient = 0;

    while (this.#running) {
      try {
        await this.pollOnce();
        backoffMs = 2_000;
        if (suppressedCount > 0 && lastErrorKey && typeof onInfo === 'function') {
          try {
            onInfo(`recovered after ${suppressedCount} suppressed "${lastErrorKey}" error(s)`);
          } catch {
            // ignore
          }
        }
        lastErrorKey = '';
        lastErrorLoggedAt = 0;
        suppressedCount = 0;
        consecutiveTransient = 0;
        if (this.#running) {
          await new Promise((resolve) => setImmediate(resolve));
        }
      } catch (err) {
        if (!this.#running || err?.name === 'AbortError') break;
        const msg = err?.message || String(err);
        const code = err?.code || err?.cause?.code || '';
        const errKey = `${err?.name || 'Error'}${code ? `[${code}]` : ''}: ${msg}`;
        const now = Date.now();
        if (isTransientPollError(err)) {
          consecutiveTransient += 1;
        } else {
          consecutiveTransient = 0;
        }
        if (consecutiveTransient > 0 && consecutiveTransient < TRANSIENT_POLL_LOG_THRESHOLD && !lastErrorKey) {
          // Absorb brief transient network blips (e.g. Wi-Fi NAT ECONNRESET) without spamming brain.log.
        } else if (errKey === lastErrorKey && (now - lastErrorLoggedAt) < errorLogThrottleMs) {
          suppressedCount += 1;
        } else {
          const prevKey = lastErrorKey;
          const prevSuppressed = suppressedCount;
          const sameKey = errKey === prevKey;
          lastErrorKey = errKey;
          lastErrorLoggedAt = now;
          suppressedCount = 0;
          if (typeof onError === 'function') {
            try {
              if (prevSuppressed > 0 && sameKey) {
                onError(new Error(`${msg} (+${prevSuppressed} suppressed)`, { cause: err }));
              } else {
                if (prevSuppressed > 0) {
                  try {
                    onError(new Error(`suppressed ${prevSuppressed} repeated "${prevKey}" error(s)`));
                  } catch {
                    // ignore
                  }
                }
                onError(err);
              }
            } catch {
              // ignore
            }
          }
        }
        const waitMs = backoffMs;
        backoffMs = Math.min(backoffMs * 2, maxBackoffMs);
        await new Promise((resolve) => {
          this.#backoffResolve = resolve;
          this.#backoffTimer = setTimeout(() => {
            this.#backoffTimer = null;
            this.#backoffResolve = null;
            resolve();
          }, waitMs);
          this.#backoffTimer.unref?.();
        });
      }
    }
  }

  async sendMedia({ photoPath = '', documentPath = '', caption = '' } = {}) {
    if (!this.#botToken || !this.#ownerChatId) {
      return { ok: false, error: 'Telegram is not configured or paired' };
    }
    const isPhoto = Boolean(String(photoPath || '').trim());
    const filePath = String(isPhoto ? photoPath : documentPath || '').trim();
    if (!filePath) {
      return { ok: false, error: 'File not found: (empty)' };
    }
    let resolved = path.resolve(filePath);
    // Resolve symlinks so a link with an innocent name cannot smuggle out credentials.
    try { resolved = fs.realpathSync(resolved); } catch { /* missing file is reported below */ }
    const protectedFiles = new Set([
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
      'telegram-updates.json',
      'backup-state.json',
      'alive-state.json',
      'memory.jsonl',
      'memory-facts-state.json',
      'briefing-state.json',
    ]);
    if (protectedFiles.has(path.basename(resolved))) {
      return { ok: false, error: `Refusing to send protected credential file: ${path.basename(resolved)}` };
    }
    const method = isPhoto ? 'sendPhoto' : 'sendDocument';
    const fieldName = isPhoto ? 'photo' : 'document';
    const maxBytes = isPhoto ? 10 * 1024 * 1024 : 50 * 1024 * 1024;
    const url = `https://api.telegram.org/bot${this.#botToken}/${method}`;
    try {
      if (!fs.existsSync(resolved)) {
        return { ok: false, error: `File not found: ${filePath}` };
      }
      const stat = fs.statSync(resolved);
      if (!stat.isFile()) {
        return { ok: false, error: `Not a regular file: ${filePath}` };
      }
      if (stat.size > maxBytes) {
        return { ok: false, error: `File exceeds ${Math.round(maxBytes / (1024 * 1024))} MB Telegram limit` };
      }
      const form = new FormData();
      form.append('chat_id', this.#ownerChatId);
      if (caption) {
        form.append('caption', String(caption).slice(0, 1024));
      }
      const buf = fs.readFileSync(resolved);
      form.append(fieldName, new Blob([buf]), path.basename(resolved));
      const res = await this.#fetchFn(url, {
        method: 'POST',
        body: form,
        signal: AbortSignal.timeout(25_000),
      });
      const json = await res.json().catch(() => ({}));
      if (!res.ok || !json?.ok) {
        return { ok: false, error: json?.description || `Telegram HTTP ${res.status}` };
      }
      return { ok: true, method, chatId: this.#ownerChatId, messageId: json.result?.message_id || null };
    } catch (err) {
      return { ok: false, error: err?.message || 'Telegram upload failed' };
    }
  }

  #recordUpdate(id, done) {
    const existing = this.#updatesState.updates.find((u) => u.id === id);
    if (existing) {
      existing.done = Boolean(done);
    } else {
      this.#updatesState.updates.push({ id, done: Boolean(done) });
    }
    if (this.#updatesState.updates.length > 200) {
      this.#updatesState.updates = this.#updatesState.updates.slice(-200);
    }
  }

  #currentBotId() {
    return this.#botId || extractBotIdFromToken(this.#botToken);
  }

  #loadUpdatesState() {
    const currentBotId = this.#currentBotId();
    this.#updatesState = { v: 1, botId: currentBotId, ignoreBeforeMs: 0, updates: [] };
    if (!fs.existsSync(this.#updatesFilePath)) return;
    try {
      const raw = fs.readFileSync(this.#updatesFilePath, 'utf8').trim();
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return;
      const fileBotId = parsed.botId != null ? String(parsed.botId).trim() : '';
      const ignoreBeforeMs = Number.isFinite(parsed.ignoreBeforeMs) && parsed.ignoreBeforeMs > 0
        ? parsed.ignoreBeforeMs
        : 0;
      if (currentBotId && fileBotId && currentBotId !== fileBotId) {
        this.#updatesState = { v: 1, botId: currentBotId, ignoreBeforeMs, updates: [] };
        return;
      }
      const rawUpdates = Array.isArray(parsed.updates) ? parsed.updates : [];
      const seen = new Set();
      const normalized = [];
      for (const item of rawUpdates) {
        if (!item || typeof item !== 'object' || !Number.isInteger(item.id) || seen.has(item.id)) continue;
        seen.add(item.id);
        normalized.push({ id: item.id, done: Boolean(item.done) });
      }
      this.#updatesState = {
        v: 1,
        botId: currentBotId || fileBotId,
        ignoreBeforeMs,
        updates: normalized.slice(-200),
      };
    } catch {
      // Ignore corrupt updates state and start fresh
    }
  }

  #saveUpdatesState() {
    const dir = path.dirname(this.#updatesFilePath);
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    const tmp = `${this.#updatesFilePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    const payload = {
      v: 1,
      botId: this.#currentBotId(),
      ignoreBeforeMs: this.#updatesState.ignoreBeforeMs || 0,
      updates: this.#updatesState.updates.slice(-200),
    };
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#updatesFilePath);
  }

  #load() {
    if (!fs.existsSync(this.#filePath)) return;
    try {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        this.#botToken = typeof parsed.botToken === 'string' ? parsed.botToken.trim() : '';
        const loadedUser = typeof parsed.botUsername === 'string' ? parsed.botUsername.trim().replace(/^@+/, '') : '';
        this.#botUsername = /^[A-Za-z0-9_]{3,64}$/.test(loadedUser) ? loadedUser : '';
        const loadedBotId = parsed.botId != null ? String(parsed.botId).trim() : '';
        this.#botId = /^\d+$/.test(loadedBotId) ? loadedBotId : extractBotIdFromToken(this.#botToken);
        this.#ownerChatId = parsed.ownerChatId != null ? String(parsed.ownerChatId).trim() : '';
        this.#helpers = normalizeHelpers(parsed.helpers).filter((h) => h.chatId !== this.#ownerChatId);
        this.#pairingCode = typeof parsed.pairingCode === 'string' ? parsed.pairingCode.trim() : '';
      }
    } catch {
      // Ignore corrupt state file and regenerate
    }
  }

  #save() {
    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    const payload = {
      botToken: this.#botToken,
      botUsername: this.#botUsername,
      ...(this.#botId ? { botId: this.#botId } : {}),
      ownerChatId: this.#ownerChatId,
      helpers: this.#helpers,
      pairingCode: this.#pairingCode,
    };
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#filePath);
  }
}
