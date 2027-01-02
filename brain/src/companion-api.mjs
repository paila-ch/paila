import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { conversationForLive } from './live-voice-proxy.mjs';
import crypto from 'node:crypto';
import { isValidPaperId } from './newspaper-store.mjs';
import { answerPaperQuestion } from './newspaper-reader.mjs';
import { resolveHandoffInDay } from './tolino-handoff.mjs';
import { ARTICLE_ID_RE } from './tolino-edition-builder.mjs';
import { countOrders, parseAppUsageUpload } from './app-usage.mjs';
import { loadCompat } from './compat.mjs';

const MAX_BODY_BYTES = 64 * 1024;
const MAX_AGENT_MCP_BODY_BYTES = 256 * 1024;
const MAX_UPLOAD_BODY_BYTES = 16 * 1024 * 1024;
const MAX_UPLOAD_FILE_BYTES = 10 * 1024 * 1024;
const LOOPBACK_HOSTS = new Set(['127.0.0.1', '::1', 'localhost']);

function extractBearerToken(headerValue) {
  if (typeof headerValue !== 'string' || !headerValue.startsWith('Bearer ')) {
    return '';
  }
  return headerValue.slice('Bearer '.length).trim();
}

function hasAttachments(rawAttachments) {
  return Array.isArray(rawAttachments)
    && rawAttachments.some((a) => a && typeof a.path === 'string' && a.path.trim());
}

class HttpError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

function constantTimeTokenMatch(headerValue, expectedToken) {
  if (typeof headerValue !== 'string' || !headerValue.startsWith('Bearer ')) {
    return false;
  }
  const actual = headerValue.slice('Bearer '.length);
  const hashA = crypto.createHash('sha256').update(actual, 'utf8').digest();
  const hashB = crypto.createHash('sha256').update(expectedToken, 'utf8').digest();
  return crypto.timingSafeEqual(hashA, hashB);
}

async function readJsonBody(req, maxBytes = MAX_BODY_BYTES) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      throw new HttpError(413, `Request body exceeds ${Math.round(maxBytes / 1024)} KB limit`);
    }
    chunks.push(chunk);
  }
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  if (!raw) return {};
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new HttpError(400, 'Invalid JSON body');
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new HttpError(400, 'JSON body must be an object');
  }
  return parsed;
}

export function formatPromptWithAttachments(rawText, rawAttachments, fallbackText) {
  const attachments = Array.isArray(rawAttachments)
    ? rawAttachments.filter((a) => a && typeof a.path === 'string' && a.path.trim()).slice(0, 5)
    : [];
  const baseText = typeof rawText === 'string' ? rawText.trim() : '';
  if (!baseText && attachments.length === 0) return '';
  const attachNote = attachments.length > 0
    ? `\n[Attached files: ${attachments.map((a) => {
        const p = a.path.replace(/[\r\n]+/g, ' ').trim();
        const name = String(a.filename || a.name || path.basename(p)).replace(/[\r\n]+/g, ' ').trim();
        const mime = String(a.mimeType || a.mime || 'file').replace(/[\r\n]+/g, ' ').trim();
        return `${p} (${name}, ${mime})`;
      }).join(', ')}]`
    : '';
  return `${baseText || fallbackText}${attachNote}`;
}

function sendJson(res, status, payload) {
  if (res.writableEnded) return;
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(payload));
}

function sendHtml(res, status, html) {
  if (res.writableEnded) return;
  res.writeHead(status, {
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-store',
    'Referrer-Policy': 'no-referrer',
    'X-Frame-Options': 'DENY',
    'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'",
  });
  res.end(html);
}

function normalizeHelperName(raw, { foldPhonetic = true } = {}) {
  let s = String(raw || '')
    .normalize('NFC')
    .trim()
    .toLowerCase()
    .replace(/ä/g, 'ae')
    .replace(/ö/g, 'oe')
    .replace(/ü/g, 'ue')
    .replace(/ß/g, 'ss')
    .normalize('NFD')
    .replace(/\p{M}/gu, '');
  if (foldPhonetic) {
    s = s.replace(/ph/g, 'f');
  }
  return s.replace(/[^\p{L}\p{N}]/gu, '');
}

export function resolveTelegramRecipient(status, rawRecipient) {
  const ownerChatId = String(status?.ownerChatId || '').trim();
  const query = String(rawRecipient || '').trim();
  if (!query || query.toLowerCase() === 'owner' || (ownerChatId && query === ownerChatId)) {
    if (!ownerChatId) {
      return { ok: false, status: 400, error: 'Telegram owner chatId is not configured' };
    }
    return { ok: true, chatId: ownerChatId, recipient: 'owner', isOwner: true };
  }
  const helpers = Array.isArray(status?.helpers) ? status.helpers : [];
  const byId = helpers.find((h) => String(h?.chatId || '').trim() === query);
  if (byId) {
    const chatId = String(byId.chatId).trim();
    return { ok: true, chatId, recipient: byId.name || chatId, isOwner: false };
  }
  const rawNormQuery = normalizeHelperName(query, { foldPhonetic: false });
  const normQuery = normalizeHelperName(query, { foldPhonetic: true });
  if (!normQuery) {
    return { ok: false, status: 400, error: 'Invalid recipient' };
  }
  const exactRaw = helpers.filter((h) => normalizeHelperName(h?.name, { foldPhonetic: false }) === rawNormQuery);
  if (exactRaw.length === 1) {
    const chatId = String(exactRaw[0].chatId).trim();
    return { ok: true, chatId, recipient: exactRaw[0].name || chatId, isOwner: false };
  }
  if (exactRaw.length > 1) {
    const matches = exactRaw.map((h) => h.name || h.chatId);
    return { ok: false, status: 409, error: `Ambiguous recipient "${query}": matches ${matches.join(', ')}` };
  }
  const exact = helpers.filter((h) => normalizeHelperName(h?.name, { foldPhonetic: true }) === normQuery);
  if (exact.length === 1) {
    const chatId = String(exact[0].chatId).trim();
    return { ok: true, chatId, recipient: exact[0].name || chatId, isOwner: false };
  }
  if (exact.length > 1) {
    const matches = exact.map((h) => h.name || h.chatId);
    return { ok: false, status: 409, error: `Ambiguous recipient "${query}": matches ${matches.join(', ')}` };
  }
  const partial = normQuery.length >= 3
    ? helpers.filter((h) => {
        const n = normalizeHelperName(h?.name, { foldPhonetic: true });
        return n && n.startsWith(normQuery);
      })
    : [];
  if (partial.length === 1) {
    const chatId = String(partial[0].chatId).trim();
    return { ok: true, chatId, recipient: partial[0].name || chatId, isOwner: false };
  }
  if (partial.length > 1) {
    const matches = partial.map((h) => h.name || h.chatId);
    return { ok: false, status: 409, error: `Ambiguous recipient "${query}": matches ${matches.join(', ')}` };
  }
  const available = helpers.map((h) => h.name || h.chatId).filter(Boolean);
  return {
    ok: false,
    status: 404,
    error: available.length > 0
      ? `No paired Telegram helper matches "${query}". Available helpers: ${available.join(', ')}`
      : 'No paired Telegram helpers configured',
  };
}

/**
 * Localhost-only HTTP Companion API for the PAILA Android app.
 */
export class CompanionApiServer {
  #host;
  #port;
  #bridgeToken;
  #orderStore;
  #proposalStore;
  #agyRunner;
  #httpRunner;
  #runnerBackend;
  #telegramChannel;
  #lanSetupServer;
  #googleAccount;
  #devopsService;
  #skillManager;
  #voiceAdvisor;
  #liveVoiceProxy;
  #uiProfileStore;
  #newspaperStore;
  #tolinoConfig;
  #tolinoEditionBuilder;
  #tolinoHandoffStore;
  #tolinoEditionServer;
  #tolinoUsageStore;
  #appUsageStore;
  #agentSessionStore;
  #agentGateway;
  #facts;
  #onFactProposal;
  #briefingScheduler;
  #compat;
  #timezone;
  #isOrderBusy;
  #onExecuteOrder;
  #onReplyOrder;
  #onEditLastOrder;
  #onRetryOrder;
  #onCancelOrder;
  #onDecideProposal;
  #onExpireProposals;
  #onAppActive;
  #server = null;

  constructor({
    host = '127.0.0.1',
    port = 8780,
    bridgeToken = '',
    orderStore = null,
    proposalStore = null,
    agyRunner = null,
    httpRunner = null,
    runnerBackend = 'auto',
    telegramChannel = null,
    lanSetupServer = null,
    googleAccount = null,
    devopsService = null,
    skillManager = null,
    voiceAdvisor = null,
    liveVoiceProxy = null,
    uiProfileStore = null,
    newspaperStore = null,
    tolinoConfig = null,
    tolinoEditionBuilder = null,
    tolinoHandoffStore = null,
    tolinoEditionServer = null,
    tolinoUsageStore = null,
    appUsageStore = null,
    agentSessionStore = null,
    agentGateway = null,
    facts = null,
    onFactProposal = null,
    briefingScheduler = null,
    compat = null,
    timezone = 'Europe/Zurich',
    isOrderBusy = null,
    onExecuteOrder = null,
    onReplyOrder = null,
    onEditLastOrder = null,
    onRetryOrder = null,
    onCancelOrder = null,
    onDecideProposal = null,
    onExpireProposals = null,
    onAppActive = null,
  } = {}) {
    const cleanHost = String(host || '127.0.0.1').trim();
    if (!LOOPBACK_HOSTS.has(cleanHost)) {
      throw new TypeError(`CompanionApiServer must bind to a loopback host, got "${cleanHost}"`);
    }
    this.#host = cleanHost;
    this.#port = Number.isInteger(Number(port)) && Number(port) >= 0 ? Number(port) : 8780;
    this.#bridgeToken = String(bridgeToken || '');
    this.#orderStore = orderStore;
    this.#proposalStore = proposalStore;
    this.#agyRunner = agyRunner;
    this.#httpRunner = httpRunner;
    this.#runnerBackend = String(runnerBackend || 'auto').trim().toLowerCase() || 'auto';
    this.#telegramChannel = telegramChannel;
    this.#lanSetupServer = lanSetupServer;
    this.#googleAccount = googleAccount;
    this.#devopsService = devopsService;
    this.#skillManager = skillManager;
    this.#voiceAdvisor = voiceAdvisor;
    this.#liveVoiceProxy = liveVoiceProxy;
    this.#uiProfileStore = uiProfileStore;
    this.#newspaperStore = newspaperStore;
    this.#tolinoConfig = tolinoConfig;
    this.#tolinoEditionBuilder = tolinoEditionBuilder;
    this.#tolinoHandoffStore = tolinoHandoffStore;
    this.#tolinoEditionServer = tolinoEditionServer;
    this.#tolinoUsageStore = tolinoUsageStore;
    this.#appUsageStore = appUsageStore;
    this.#agentSessionStore = agentSessionStore;
    this.#agentGateway = agentGateway;
    this.#facts = facts;
    this.#onFactProposal = onFactProposal;
    this.#briefingScheduler = briefingScheduler;
    const rawCompat = compat || loadCompat();
    this.#compat = {
      brainApi: Number.isInteger(rawCompat?.brainApi) && rawCompat.brainApi >= 0 ? rawCompat.brainApi : 0,
      minBridgeApi: Number.isInteger(rawCompat?.minBridgeApi) && rawCompat.minBridgeApi >= 0 ? rawCompat.minBridgeApi : 0,
    };
    this.#timezone = timezone;
    this.#isOrderBusy = isOrderBusy;
    this.#onExecuteOrder = onExecuteOrder;
    this.#onReplyOrder = onReplyOrder;
    this.#onEditLastOrder = onEditLastOrder;
    this.#onRetryOrder = onRetryOrder;
    this.#onCancelOrder = onCancelOrder;
    this.#onDecideProposal = onDecideProposal;
    this.#onExpireProposals = onExpireProposals;
    this.#onAppActive = onAppActive;
  }

  get host() {
    return this.#host;
  }

  get port() {
    const addr = this.#server?.address();
    return typeof addr === 'object' && addr ? addr.port : this.#port;
  }

  get url() {
    const hostForUrl = this.#host.includes(':') ? `[${this.#host}]` : this.#host;
    return `http://${hostForUrl}:${this.port}`;
  }

  async start() {
    if (this.#server) {
      return { host: this.#host, port: this.port, url: this.url };
    }
    const server = http.createServer((req, res) => {
      this.#handleRequest(req, res).catch((err) => {
        const status = err instanceof HttpError ? err.status : 500;
        sendJson(res, status, { ok: false, error: err?.message || 'Internal server error' });
      });
    });

    server.on('upgrade', (req, socket, head) => {
      this.#handleUpgrade(req, socket, head);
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
    return { host: this.#host, port: this.port, url: this.url };
  }

  async stop() {
    this.#liveVoiceProxy?.closeAll?.();
    const server = this.#server;
    if (!server) return;
    this.#server = null;
    await new Promise((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }

  #writeUpgradeError(socket, statusCode, reasonPhrase, payload) {
    if (!socket || socket.destroyed) return;
    const body = JSON.stringify(payload);
    const response = [
      `HTTP/1.1 ${statusCode} ${reasonPhrase}`,
      'Content-Type: application/json; charset=utf-8',
      `Content-Length: ${Buffer.byteLength(body, 'utf8')}`,
      'Connection: close',
      '',
      body,
    ].join('\r\n');
    try {
      socket.once('finish', () => socket.destroy());
      socket.end(response);
    } catch {
      socket.destroy();
    }
  }

  #handleUpgrade(req, socket, head) {
    // Node detaches its own handler on upgrade; an unhandled reset would crash the Brain.
    socket.on('error', () => socket.destroy());

    let pathname = '';
    try {
      pathname = new URL(req.url || '/', `http://${this.#host}`).pathname;
    } catch {
      return this.#writeUpgradeError(socket, 400, 'Bad Request', { ok: false, error: 'Invalid request URL' });
    }

    if (pathname !== '/voice/live') {
      return this.#writeUpgradeError(socket, 404, 'Not Found', { ok: false, error: 'Not found' });
    }

    const authHeader = req.headers.authorization || '';
    const bearer = extractBearerToken(authHeader);
    if (bearer && (bearer.startsWith('pas_') || this.#agentSessionStore?.resolve?.(bearer))) {
      return this.#writeUpgradeError(socket, 401, 'Unauthorized', { ok: false, error: 'Unauthorized' });
    }
    if (this.#bridgeToken) {
      if (!constantTimeTokenMatch(authHeader, this.#bridgeToken)) {
        return this.#writeUpgradeError(socket, 401, 'Unauthorized', { ok: false, error: 'Unauthorized' });
      }
    }

    if (!this.#liveVoiceProxy || typeof this.#liveVoiceProxy.handleUpgrade !== 'function') {
      return this.#writeUpgradeError(socket, 503, 'Service Unavailable', {
        ok: false,
        error: 'Live voice proxy is not available',
        fallback: 'rest',
      });
    }

    try {
      this.#liveVoiceProxy.handleUpgrade(req, socket, head);
    } catch (err) {
      this.#writeUpgradeError(socket, 500, 'Internal Server Error', {
        ok: false,
        error: err?.message || 'Live voice upgrade failed',
        fallback: 'rest',
      });
    }
  }

  async #handleRequest(req, res) {
    const method = (req.method || 'GET').toUpperCase();
    const parsedUrl = new URL(req.url || '/', `http://${this.#host}`);
    const pathname = parsedUrl.pathname;

    if (method === 'GET' && pathname === '/health') {
      return sendJson(res, 200, { ok: true, service: 'paila-companion-api', compat: { ...this.#compat } });
    }

    // RFC 8252 loopback OAuth callback from Chrome: authenticated by single-use 192-bit state token.
    if (method === 'GET' && pathname === '/setup/google/callback') {
      if (!this.#googleAccount) {
        return sendHtml(res, 500, '<h1>Google account setup not available</h1>');
      }
      try {
        const result = await this.#googleAccount.handleCallback({
          code: parsedUrl.searchParams.get('code') || '',
          state: parsedUrl.searchParams.get('state') || '',
          error: parsedUrl.searchParams.get('error') || '',
        });
        return sendHtml(res, result.status || (result.ok ? 200 : 400), this.#googleAccount.renderCallbackHtml(result));
      } catch (err) {
        return sendHtml(
          res,
          500,
          this.#googleAccount.renderCallbackHtml({ ok: false, error: err?.message || 'Google setup failed unexpectedly.' })
        );
      }
    }

    // Per-order agent MCP endpoint: strictly accepts only active order tokens (never bridgeToken or unauthenticated).
    if (method === 'POST' && pathname === '/agent/mcp') {
      const bearer = extractBearerToken(req.headers.authorization || '');
      const session = bearer ? this.#agentSessionStore?.resolve?.(bearer) : null;
      if (!session) {
        return sendJson(res, 401, { ok: false, error: 'Unauthorized' });
      }
      if (!this.#agentGateway) {
        return sendJson(res, 500, { ok: false, error: 'Agent gateway unavailable' });
      }
      const body = await readJsonBody(req, MAX_AGENT_MCP_BODY_BYTES);
      const reply = await this.#agentGateway.handleRpc({ orderId: session.orderId, message: body });
      if (reply === null) {
        res.writeHead(202);
        res.end();
        return;
      }
      return sendJson(res, 200, reply);
    }

    const authHeader = req.headers.authorization || '';
    const bearer = extractBearerToken(authHeader);
    if (bearer && (bearer.startsWith('pas_') || this.#agentSessionStore?.resolve?.(bearer))) {
      return sendJson(res, 401, { ok: false, error: 'Unauthorized' });
    }
    if (this.#bridgeToken) {
      if (!constantTimeTokenMatch(authHeader, this.#bridgeToken)) {
        return sendJson(res, 401, { ok: false, error: 'Unauthorized' });
      }
    }

    if (method === 'GET' && pathname === '/orders') {
      const rawLimit = parsedUrl.searchParams.get('limit');
      const limit = rawLimit != null ? Number(rawLimit) : 20;
      const orders = this.#orderStore ? this.#orderStore.listOrders({ limit }) : [];
      this.#onAppActive?.();
      return sendJson(res, 200, { ok: true, orders });
    }

    if (method === 'POST' && pathname === '/orders/live-transcript') {
      if (!this.#orderStore) {
        return sendJson(res, 500, { ok: false, error: 'Order store unavailable' });
      }
      const body = await readJsonBody(req);
      const messages = Array.isArray(body?.messages) ? body.messages : [];
      if (messages.length === 0) {
        return sendJson(res, 400, { ok: false, error: 'messages array must be non-empty' });
      }
      try {
        const order = this.#orderStore.saveLiveTranscript({
          messages,
          title: typeof body?.title === 'string' ? body.title : '',
          summary: typeof body?.summary === 'string' ? body.summary : '',
        });
        return sendJson(res, 201, { ok: true, order });
      } catch (err) {
        if (!(err instanceof TypeError)) {
          return sendJson(res, 500, { ok: false, error: 'Could not save live transcript' });
        }
        return sendJson(res, 400, { ok: false, error: err.message || 'Invalid live transcript' });
      }
    }

    const orderCancelMatch = pathname.match(/^\/orders\/([^/]+)\/cancel$/);
    if (method === 'POST' && orderCancelMatch) {
      if (!this.#orderStore) {
        return sendJson(res, 500, { ok: false, error: 'Order store unavailable' });
      }
      const orderId = this.#decodeParam(orderCancelMatch[1]);
      let order = this.#orderStore.getOrder(orderId); // null when unknown
      if (!order) {
        return sendJson(res, 404, { ok: false, error: 'Order not found' });
      }
      if (this.#onCancelOrder) {
        let handled = null;
        try {
          handled = this.#onCancelOrder(orderId);
        } catch {
          // Never let a runner abort error prevent marking the order cancelled.
        }
        if (handled && typeof handled === 'object' && handled.order) {
          return sendJson(res, 200, { ok: true, order: handled.order });
        }
      }
      if (order.status === 'running' || order.status === 'waiting_approval' || order.status === 'pending') {
        this.#orderStore.finalizeDraftMessage(orderId, '');
        this.#orderStore.addStep(orderId, { label: 'Cancelled by user', ok: false });
        order = this.#orderStore.updateOrder(orderId, {
          status: 'cancelled',
          summary: order.summary || 'Cancelled by user.',
        });
      }
      return sendJson(res, 200, { ok: true, order });
    }

    if (method === 'GET' && pathname === '/proposals') {
      const status = (parsedUrl.searchParams.get('status') || '').trim().toLowerCase();
      const rawLimit = parsedUrl.searchParams.get('limit');
      const limit = rawLimit != null ? Number(rawLimit) : 20;
      if (this.#proposalStore) {
        // Route expiry through the runtime hook so helpers still get the "expired" notice;
        // a bare expireStale() here would silently swallow it on every app poll.
        if (this.#onExpireProposals) {
          await this.#onExpireProposals();
        } else {
          this.#proposalStore.expireStale();
        }
      }
      const safeLimit = Number.isFinite(limit) && limit > 0 ? Math.min(100, Math.floor(limit)) : 20;
      const proposals = this.#proposalStore
        ? (status === 'pending'
          ? this.#proposalStore.listPending().slice(0, safeLimit)
          : this.#proposalStore.listProposals({ status, limit: safeLimit }))
        : [];
      return sendJson(res, 200, { ok: true, proposals });
    }

    const proposalDecideMatch = pathname.match(/^\/proposals\/([^/]+)\/decide$/);
    if (method === 'POST' && proposalDecideMatch) {
      if (!this.#onDecideProposal) {
        return sendJson(res, 500, { ok: false, error: 'Proposals are not enabled' });
      }
      const proposalId = this.#decodeParam(proposalDecideMatch[1]);
      const body = await readJsonBody(req);
      if (typeof body.approve !== 'boolean') {
        return sendJson(res, 400, { ok: false, error: 'approve boolean is required' });
      }
      const result = await this.#onDecideProposal({
        proposalId,
        approve: body.approve,
        decidedBy: 'app',
        asyncExecution: true,
      });
      if (!result?.ok) {
        return sendJson(res, result?.status || 409, {
          ok: false,
          error: result?.error || 'Could not decide proposal',
          ...(result?.proposal ? { proposal: result.proposal } : {}),
        });
      }
      return sendJson(res, body.approve ? 202 : 200, result);
    }

    if (method === 'GET' && pathname === '/memory/facts') {
      if (!this.#facts) {
        return sendJson(res, 501, { ok: false, error: 'Durable facts are not enabled' });
      }
      const statusParam = (parsedUrl.searchParams.get('status') || '').trim().toLowerCase();
      if (statusParam && statusParam !== 'pending' && statusParam !== 'approved') {
        return sendJson(res, 400, { ok: false, error: 'Invalid status filter' });
      }
      const list = this.#facts.list({ status: statusParam || null }).map((f) => ({
        id: f.id,
        text: f.text,
        status: f.status,
        createdAt: f.createdAt,
        approvedAt: f.approvedAt ?? null,
      }));
      return sendJson(res, 200, {
        ok: true,
        facts: list,
        remainingToday: this.#facts.remainingToday(),
      });
    }

    if (method === 'POST' && pathname === '/memory/facts') {
      if (!this.#facts) {
        return sendJson(res, 501, { ok: false, error: 'Durable facts are not enabled' });
      }
      const body = await readJsonBody(req);
      const text = typeof body.text === 'string' ? body.text : '';
      const result = this.#onFactProposal
        ? await this.#onFactProposal({ text })
        : this.#facts.propose({ text, origin: 'agy' });
      if (result?.ok) {
        return sendJson(res, result.duplicate ? 200 : 201, {
          ok: true,
          fact: result.fact,
          ...(result.duplicate ? { duplicate: true } : {}),
        });
      }
      const status = result?.code === 'NOT_ALLOWED'
        ? 403
        : result?.code === 'DAILY_LIMIT'
          ? 429
          : 400;
      return sendJson(res, status, {
        ok: false,
        code: result?.code || 'INVALID',
        error: result?.error || 'Could not propose fact',
      });
    }

    const factDecideMatch = pathname.match(/^\/memory\/facts\/([^/]+)\/decide$/);
    if (method === 'POST' && factDecideMatch) {
      if (!this.#facts) {
        return sendJson(res, 501, { ok: false, error: 'Durable facts are not enabled' });
      }
      const factId = this.#decodeParam(factDecideMatch[1]);
      const body = await readJsonBody(req);
      if (typeof body.approve !== 'boolean') {
        return sendJson(res, 400, { ok: false, error: 'approve boolean is required' });
      }
      const result = this.#facts.decide(factId, { approve: body.approve, decidedBy: 'app' });
      if (!result?.ok) {
        const status = result?.code === 'NOT_FOUND' ? 404 : result?.code === 'ALREADY_DECIDED' ? 409 : 400;
        return sendJson(res, status, {
          ok: false,
          code: result?.code || 'NOT_FOUND',
          error: result?.error || 'Fact not found',
        });
      }
      return sendJson(res, 200, result);
    }

    const factDeleteMatch = pathname.match(/^\/memory\/facts\/([^/]+)$/);
    if (method === 'DELETE' && factDeleteMatch) {
      if (!this.#facts) {
        return sendJson(res, 501, { ok: false, error: 'Durable facts are not enabled' });
      }
      const factId = this.#decodeParam(factDeleteMatch[1]);
      const removed = this.#facts.remove(factId);
      if (!removed) {
        return sendJson(res, 404, { ok: false, error: 'Fact not found' });
      }
      return sendJson(res, 200, { ok: true, deleted: true, id: factId });
    }

    if (method === 'GET' && pathname === '/papers') {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      return sendJson(res, 200, {
        ok: true,
        papers: this.#newspaperStore.listPapers(),
        readingState: this.#newspaperStore.getReadingState(),
        digest: this.#newspaperStore.buildLiveDigest(),
      });
    }

    if (method === 'POST' && pathname === '/papers/ingest') {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      const body = await readJsonBody(req);
      const filePath = String(body.path || body.filePath || '').trim();
      if (!filePath) {
        return sendJson(res, 400, { ok: false, error: 'path is required' });
      }
      try {
        const paper = await this.#newspaperStore.ingestPdf({
          filePath,
          filename: String(body.filename || '').trim(),
          title: String(body.title || '').trim(),
        });
        const uiProfile = this.#uiProfileStore
          ? this.#newspaperStore.syncPaperPill(this.#uiProfileStore)
          : null;
        return sendJson(res, 200, {
          ok: true,
          paper: {
            id: paper.id,
            label: paper.label,
            pillLabel: paper.pillLabel,
            date: paper.date,
            articleCount: paper.articles.length,
            textPath: paper.textPath,
          },
          uiProfile,
        });
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err?.message || 'PDF ingest failed' });
      }
    }

    if (method === 'POST' && pathname === '/papers/refresh-news') {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      const body = await readJsonBody(req);
      const sources = Array.isArray(body?.sources) ? body.sources : ['20min', 'derbund'];
      const limit = Math.max(1, Math.min(20, Math.floor(Number(body?.limit) || 10)));
      const results = await this.#newspaperStore.refreshNewsSources({ sources, limit });
      return sendJson(res, 200, {
        ok: true,
        results,
        papers: this.#newspaperStore.listPapers(),
      });
    }

    if (method === 'POST' && pathname === '/papers/ask') {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      const body = await readJsonBody(req);
      const prompt = String(body.prompt || body.question || '').trim();
      if (!prompt) {
        return sendJson(res, 400, { ok: false, error: 'prompt is required' });
      }
      const uiProfile = this.#uiProfileStore?.getProfile?.()?.profile || 'simple';
      const language = String(body.language || 'de').trim() || 'de';
      const answer = await answerPaperQuestion({
        prompt,
        newspaperStore: this.#newspaperStore,
        httpRunner: this.#httpRunner,
        uiProfile,
        language,
      });
      return sendJson(res, answer.ok ? 200 : 502, answer);
    }

    const sectionPaperMatch = pathname.match(/^\/papers\/([^/]+)\/section\/(\d+)$/);
    if (method === 'GET' && sectionPaperMatch) {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      let id;
      try {
        id = decodeURIComponent(sectionPaperMatch[1]).trim().toLowerCase();
      } catch {
        return sendJson(res, 400, { ok: false, error: 'Invalid paper id' });
      }
      if (!isValidPaperId(id)) {
        return sendJson(res, 400, { ok: false, error: 'Invalid paper id' });
      }
      const section = this.#newspaperStore.getSectionText(id, Number(sectionPaperMatch[2]));
      if (!section) {
        return sendJson(res, 404, { ok: false, error: 'Section not found' });
      }
      return sendJson(res, 200, { ok: true, section });
    }

    if (method === 'POST' && pathname === '/papers/reading-state') {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      const body = await readJsonBody(req);
      try {
        const readingState = this.#newspaperStore.setReadingState({
          paperId: body.paperId,
          articleIndex: body.articleIndex,
          chunkIndex: body.chunkIndex,
        });
        return sendJson(res, 200, { ok: true, readingState });
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err?.message || 'Invalid reading state' });
      }
    }

    const deletePaperMatch = pathname.match(/^\/papers\/([^/]+)$/);
    if (method === 'DELETE' && deletePaperMatch) {
      if (!this.#newspaperStore) {
        return sendJson(res, 501, { ok: false, error: 'Newspaper store is not enabled' });
      }
      const id = this.#decodeParam(deletePaperMatch[1]);
      if (!isValidPaperId(id)) {
        return sendJson(res, 400, { ok: false, error: 'Invalid paper id' });
      }
      const removed = this.#newspaperStore.clearPaper(id);
      const uiProfile = this.#uiProfileStore
        ? this.#newspaperStore.syncPaperPill(this.#uiProfileStore)
        : null;
      return sendJson(res, 200, { ok: true, removed, uiProfile });
    }

    if (method === 'POST' && pathname === '/uploads') {
      const body = await readJsonBody(req, MAX_UPLOAD_BODY_BYTES);
      const rawB64 = typeof body.dataBase64 === 'string' ? body.dataBase64.trim() : '';
      if (!rawB64) {
        return sendJson(res, 400, { ok: false, error: 'dataBase64 is required' });
      }
      const buf = Buffer.from(rawB64, 'base64');
      if (buf.length === 0) {
        return sendJson(res, 400, { ok: false, error: 'Empty upload payload' });
      }
      if (buf.length > MAX_UPLOAD_FILE_BYTES) {
        return sendJson(res, 413, { ok: false, error: 'Decoded file exceeds 10 MB limit' });
      }
      const rawName = String(body.filename || 'attachment.bin').trim();
      const safeName = path.basename(rawName).replace(/[^a-zA-Z0-9._-]/g, '_').slice(0, 80) || 'attachment.bin';
      const mimeType = String(body.mimeType || 'application/octet-stream').trim().slice(0, 120);
      const pailaHome = process.env.PAILA_HOME || path.join(os.homedir(), '.paila');
      const uploadsDir = path.join(pailaHome, 'uploads');
      fs.mkdirSync(uploadsDir, { recursive: true, mode: 0o700 });
      const outPath = path.join(uploadsDir, `${Date.now()}-${crypto.randomBytes(3).toString('hex')}-${safeName}`);
      fs.writeFileSync(outPath, buf, { mode: 0o600 });
      return sendJson(res, 200, {
        ok: true,
        path: outPath,
        filename: safeName,
        mimeType,
        bytes: buf.length,
      });
    }

    if (method === 'POST' && pathname === '/orders') {
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const body = await readJsonBody(req);
      // Re-check after the body await: a concurrent request may have started a turn meanwhile.
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const prompt = formatPromptWithAttachments(body.prompt, body.attachments, 'Please inspect the attached file(s).');
      if (!prompt) {
        return sendJson(res, 400, { ok: false, error: 'prompt is required' });
      }
      const source = body.source !== undefined ? body.source : 'app';
      const attached = hasAttachments(body.attachments);
      let order;
      try {
        order = this.#orderStore.createOrder({
          prompt,
          source,
          tainted: attached,
          taintReasons: attached ? ['attachment'] : [],
        });
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err.message });
      }
      this.#dispatchAsync(() => this.#onExecuteOrder?.(order));
      return sendJson(res, 202, { ok: true, order });
    }

    const retryMatch = pathname.match(/^\/orders\/([^/]+)\/retry$/);
    if (method === 'POST' && retryMatch) {
      const id = this.#decodeParam(retryMatch[1]);
      if (!this.#onRetryOrder) {
        const existing = this.#orderStore?.getOrder(id);
        if (!existing) return sendJson(res, 404, { ok: false, error: 'Order not found' });
        return sendJson(res, 409, { ok: false, error: 'Order retry is not enabled' });
      }
      const result = await Promise.resolve(this.#onRetryOrder(id));
      if (!result?.ok) {
        return sendJson(res, result?.status || 409, {
          ok: false,
          error: result?.error || 'Cannot retry order',
        });
      }
      return sendJson(res, 202, { ok: true, order: result.order });
    }

    const replyMatch = pathname.match(/^\/orders\/([^/]+)\/reply$/);
    if (method === 'POST' && replyMatch) {
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const id = this.#decodeParam(replyMatch[1]);
      const existing = this.#orderStore?.getOrder(id);
      if (!existing) {
        return sendJson(res, 404, { ok: false, error: 'Order not found' });
      }
      const body = await readJsonBody(req);
      // Re-check after the body await: a concurrent request may have started a turn meanwhile.
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const text = formatPromptWithAttachments(body.text, body.attachments, 'Please inspect the attached file(s).');
      if (!text) {
        return sendJson(res, 400, { ok: false, error: 'text is required' });
      }
      if (existing.status === 'interrupted' && this.#onRetryOrder) {
        const lastUser = [...(existing.messages || [])].reverse().find((m) => m && m.role === 'user');
        if (lastUser && String(lastUser.text || '').trim() === text) {
          const result = await Promise.resolve(this.#onRetryOrder(id));
          if (!result?.ok) {
            return sendJson(res, result?.status || 409, {
              ok: false,
              error: result?.error || 'Cannot retry order',
            });
          }
          return sendJson(res, 202, { ok: true, order: result.order });
        }
      }
      this.#orderStore.appendMessage(id, { role: 'user', text });
      const updated = this.#orderStore.updateOrder(id, {
        status: 'running',
        ...(hasAttachments(body.attachments) ? { taintReasons: ['attachment'] } : {}),
      });
      this.#dispatchAsync(() => this.#onReplyOrder?.(updated, text));
      return sendJson(res, 202, { ok: true, order: updated });
    }

    const editMatch = pathname.match(/^\/orders\/([^/]+)\/edit-last$/);
    if (method === 'POST' && editMatch) {
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const id = this.#decodeParam(editMatch[1]);
      const existing = this.#orderStore?.getOrder(id);
      if (!existing) {
        return sendJson(res, 404, { ok: false, error: 'Order not found' });
      }
      const body = await readJsonBody(req);
      // Re-check after the body await: a concurrent request may have started a turn meanwhile.
      if (this.#isOrderBusy?.()) {
        return sendJson(res, 409, { ok: false, error: 'PAILA is still processing the current request. Please wait.' });
      }
      const text = formatPromptWithAttachments(body.text, body.attachments, 'Please inspect the attached file(s).');
      if (!text) {
        return sendJson(res, 400, { ok: false, error: 'text is required' });
      }
      let updated;
      try {
        updated = this.#orderStore.editLastUserMessage(id, text);
      } catch (err) {
        return sendJson(res, err?.status === 409 ? 409 : 400, {
          ok: false,
          error: err?.message || 'Cannot edit message',
        });
      }
      if (hasAttachments(body.attachments)) {
        updated = this.#orderStore.taintOrder(id, 'attachment');
      }
      this.#dispatchAsync(() => (this.#onEditLastOrder || this.#onReplyOrder)?.(updated, text));
      return sendJson(res, 202, { ok: true, order: updated });
    }

    const orderMatch = pathname.match(/^\/orders\/([^/]+)$/);
    if (method === 'GET' && orderMatch) {
      const id = this.#decodeParam(orderMatch[1]);
      const order = this.#orderStore?.getOrder(id) || null;
      if (!order) {
        return sendJson(res, 404, { ok: false, error: 'Order not found' });
      }
      return sendJson(res, 200, { ok: true, order });
    }

    if (method === 'GET' && pathname === '/setup/status') {
      const agy = this.#agyRunner ? await this.#agyRunner.checkAvailable() : { installed: false, loggedIn: false };
      const llm = this.#httpRunner
        ? this.#httpRunner.getStatus()
        : { configured: false, provider: 'gemini', model: '', endpoint: '' };
      if (this.#telegramChannel) {
        const preStatus = this.#telegramChannel.getStatus();
        if (preStatus.configured && !preStatus.botUsername) {
          await this.#telegramChannel.resolveBotUsername().catch(() => '');
        }
      }
      const telegram = this.#telegramChannel
        ? this.#telegramChannel.getStatus()
        : { configured: false, paired: false, ownerChatId: '', helpers: [], pairingCode: '', botUsername: '', pairingUrl: '' };
      const agyReady = Boolean(agy.installed && agy.loggedIn);
      const httpReady = Boolean(llm.configured);
      const active = this.#runnerBackend === 'http'
        ? (httpReady ? 'http' : 'none')
        : this.#runnerBackend === 'agy'
          ? (agyReady ? 'agy' : 'none')
          : (agyReady ? 'agy' : (httpReady ? 'http' : 'none'));
      const lanSetup = this.#lanSetupServer
        ? this.#lanSetupServer.getStatus()
        : { active: false, url: '', expiresAt: 0 };
      const googleAccount = this.#googleAccount
        ? this.#googleAccount.getStatus()
        : { connected: false, email: '', name: '', scopes: [], rawScopes: [], connectedAt: '', oauthConfigured: false };
      return sendJson(res, 200, {
        ok: true,
        agy,
        llm,
        runner: { backend: this.#runnerBackend, active, ready: active !== 'none' },
        telegram,
        lanSetup,
        googleAccount,
        compat: { ...this.#compat },
      });
    }

    if (method === 'POST' && pathname === '/setup/google/start') {
      if (!this.#googleAccount) {
        return sendJson(res, 500, { ok: false, error: 'Google account manager not available' });
      }
      const redirectUri = `${this.url}/setup/google/callback`;
      const googleAuth = this.#googleAccount.startAuth({ redirectUri });
      return sendJson(res, 200, { ok: true, googleAuth });
    }

    if (method === 'POST' && pathname === '/setup/google/client') {
      if (!this.#googleAccount) {
        return sendJson(res, 500, { ok: false, error: 'Google account manager not available' });
      }
      const body = await readJsonBody(req);
      if (typeof body.clientId !== 'string' || !body.clientId.trim()) {
        return sendJson(res, 400, { ok: false, error: 'clientId is required' });
      }
      if (body.clientSecret !== undefined && typeof body.clientSecret !== 'string') {
        return sendJson(res, 400, { ok: false, error: 'clientSecret must be a string' });
      }
      const googleAccount = this.#googleAccount.configureClient({
        clientId: body.clientId,
        clientSecret: body.clientSecret ?? '',
      });
      return sendJson(res, 200, { ok: true, googleAccount });
    }

    if (method === 'POST' && pathname === '/setup/google/disconnect') {
      if (!this.#googleAccount) {
        return sendJson(res, 500, { ok: false, error: 'Google account manager not available' });
      }
      const googleAccount = await this.#googleAccount.disconnect();
      return sendJson(res, 200, { ok: true, googleAccount });
    }

    if (method === 'POST' && pathname === '/setup/lan-session') {
      if (!this.#lanSetupServer) {
        return sendJson(res, 500, { ok: false, error: 'LAN setup server not available' });
      }
      const lanSetup = await this.#lanSetupServer.startSession();
      return sendJson(res, 200, { ok: true, lanSetup });
    }

    if (method === 'POST' && pathname === '/setup/telegram') {
      const body = await readJsonBody(req);
      if (typeof body.botToken !== 'string') {
        return sendJson(res, 400, { ok: false, error: 'botToken must be a string' });
      }
      if (body.helpers !== undefined && !Array.isArray(body.helpers)) {
        return sendJson(res, 400, { ok: false, error: 'helpers must be an array' });
      }
      if (!this.#telegramChannel) {
        return sendJson(res, 500, { ok: false, error: 'Telegram channel not available' });
      }
      await this.#telegramChannel.stop();
      const patch = { botToken: body.botToken };
      if (body.ownerChatId !== undefined) {
        patch.ownerChatId = body.ownerChatId;
      }
      if (body.botUsername !== undefined) {
        patch.botUsername = body.botUsername;
      }
      if (body.helpers !== undefined) {
        patch.helpers = body.helpers;
      }
      let status = this.#telegramChannel.configure(patch);
      if (status.configured) {
        if (!status.botUsername) {
          await this.#telegramChannel.resolveBotUsername().catch(() => '');
          status = this.#telegramChannel.getStatus();
        }
        this.#telegramChannel.start();
      }
      return sendJson(res, 200, { ok: true, telegram: status });
    }

    if (method === 'POST' && pathname === '/setup/llm') {
      const body = await readJsonBody(req);
      if (!this.#httpRunner) {
        return sendJson(res, 500, { ok: false, error: 'HTTP LLM runner not available' });
      }
      const patch = {};
      if (body.provider !== undefined) patch.provider = body.provider;
      if (body.apiKey !== undefined) {
        if (typeof body.apiKey !== 'string') {
          return sendJson(res, 400, { ok: false, error: 'apiKey must be a string' });
        }
        patch.apiKey = body.apiKey;
      }
      if (body.model !== undefined) patch.model = body.model;
      if (body.endpoint !== undefined) patch.endpoint = body.endpoint;
      if (Object.keys(patch).length === 0) {
        return sendJson(res, 400, { ok: false, error: 'At least one of apiKey, provider, model, endpoint is required' });
      }
      try {
        const llm = this.#httpRunner.configure(patch);
        return sendJson(res, 200, { ok: true, llm });
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err?.message || 'Invalid LLM configuration' });
      }
    }

    if (method === 'GET' && pathname === '/devops/status') {
      if (!this.#devopsService) {
        return sendJson(res, 500, { ok: false, error: 'DevOps service not available' });
      }
      const status = this.#devopsService.getStatus();
      if (this.#briefingScheduler) {
        status.briefing = this.#briefingScheduler.getStatus();
      }
      return sendJson(res, 200, status);
    }

    if (method === 'POST' && pathname === '/devops/run') {
      if (!this.#devopsService) {
        return sendJson(res, 500, { ok: false, error: 'DevOps service not available' });
      }
      const body = await readJsonBody(req);
      const report = await this.#devopsService.runCheck({
        applyUpdates: Boolean(body.applyUpdates),
        forceUpgrade: Boolean(body.forceUpgrade),
        pruneArtifacts: body.pruneArtifacts !== false,
      });
      return sendJson(res, 200, report);
    }

    if (method === 'POST' && pathname === '/devops/upgrade') {
      if (!this.#devopsService) {
        return sendJson(res, 500, { ok: false, error: 'DevOps service not available' });
      }
      const body = await readJsonBody(req);
      const report = await this.#devopsService.runCheck({
        applyUpdates: true,
        forceUpgrade: (body.force ?? body.forceUpgrade) !== false,
        pruneArtifacts: false,
      });
      return sendJson(res, 200, report);
    }

    if (method === 'GET' && pathname === '/skills') {
      if (!this.#skillManager) {
        return sendJson(res, 500, { ok: false, error: 'Skill manager not available' });
      }
      return sendJson(res, 200, { ok: true, skills: this.#skillManager.listSkills() });
    }

    if (method === 'POST' && pathname === '/skills/variant') {
      if (!this.#skillManager) {
        return sendJson(res, 500, { ok: false, error: 'Skill manager not available' });
      }
      const body = await readJsonBody(req);
      if (typeof body.enabled !== 'boolean') {
        return sendJson(res, 400, { ok: false, error: 'enabled boolean is required' });
      }
      const result = this.#skillManager.setVariantEnabled(body.variant, body.enabled);
      return sendJson(res, result.ok ? 200 : 400, result);
    }

    const skillToggleMatch = pathname.match(/^\/skills\/([^/]+)\/toggle$/);
    if (method === 'POST' && skillToggleMatch) {
      if (!this.#skillManager) {
        return sendJson(res, 500, { ok: false, error: 'Skill manager not available' });
      }
      const skillId = this.#decodeParam(skillToggleMatch[1]);
      const body = await readJsonBody(req);
      if (typeof body.enabled !== 'boolean') {
        return sendJson(res, 400, { ok: false, error: 'enabled boolean is required' });
      }
      const result = this.#skillManager.setSkillEnabled(skillId, body.enabled);
      return sendJson(res, result.ok ? 200 : 400, result);
    }

    if (method === 'GET' && pathname === '/voices/suggest') {
      if (!this.#voiceAdvisor) {
        return sendJson(res, 500, { ok: false, error: 'Voice advisor not available' });
      }
      const result = await this.#voiceAdvisor.suggest({
        lang: parsedUrl.searchParams.get('lang') || 'deu',
        abi: parsedUrl.searchParams.get('abi') || 'arm64-v8a',
        totalMemMb: Number(parsedUrl.searchParams.get('ramMb') || 0),
        cpuCores: Number(parsedUrl.searchParams.get('cores') || 0),
        model: parsedUrl.searchParams.get('model') || '',
        useLlm: parsedUrl.searchParams.get('llm') === '1' || parsedUrl.searchParams.get('llm') === 'true',
        forceRefresh: parsedUrl.searchParams.get('refresh') === '1' || parsedUrl.searchParams.get('refresh') === 'true',
      });
      return sendJson(res, result.ok ? 200 : 404, result);
    }

    if (method === 'POST' && pathname === '/voices/next') {
      if (!this.#voiceAdvisor) {
        return sendJson(res, 500, { ok: false, error: 'Voice advisor not available' });
      }
      const body = await readJsonBody(req);
      const result = await this.#voiceAdvisor.next({
        lang: body.lang || 'deu',
        abi: body.abi || 'arm64-v8a',
        totalMemMb: Number(body.ramMb ?? body.totalMemMb ?? 0),
        cpuCores: Number(body.cores ?? body.cpuCores ?? 0),
        model: body.model || '',
        slot: body.slot || 'all',
        current: body.current && typeof body.current === 'object' ? body.current : {},
        rejectedIds: Array.isArray(body.rejectedIds) ? body.rejectedIds : null,
        useLlm: body.useLlm !== false,
      });
      return sendJson(res, result.ok ? 200 : 400, result);
    }

    if (method === 'GET' && pathname === '/upcoming-events') {
      if (!this.#googleAccount) {
        return sendJson(res, 200, { ok: true, events: [] });
      }
      const limit = Math.max(1, Math.min(10, Number(parsedUrl.searchParams.get('limit')) || 3));
      const force = parsedUrl.searchParams.get('force') === '1';
      try {
        const events = await this.#googleAccount.listUpcomingEvents({ maxResults: limit, force });
        return sendJson(res, 200, { ok: true, events });
      } catch (err) {
        return sendJson(res, 502, { ok: false, error: err?.message || 'Could not load calendar events', events: [] });
      }
    }

    if (method === 'POST' && pathname === '/voice/transcribe') {
      if (!this.#httpRunner || typeof this.#httpRunner.transcribeAudio !== 'function') {
        return sendJson(res, 503, { ok: false, error: 'Voice transcription runner is not available' });
      }
      const body = await readJsonBody(req, MAX_UPLOAD_BODY_BYTES);
      if (typeof body.dataBase64 !== 'string' || !body.dataBase64.trim()) {
        return sendJson(res, 400, { ok: false, error: 'dataBase64 is required' });
      }
      if (body.mimeType !== undefined && typeof body.mimeType !== 'string') {
        return sendJson(res, 400, { ok: false, error: 'mimeType must be a string' });
      }
      if (body.language !== undefined && typeof body.language !== 'string') {
        return sendJson(res, 400, { ok: false, error: 'language must be a string' });
      }
      if (body.model !== undefined && typeof body.model !== 'string') {
        return sendJson(res, 400, { ok: false, error: 'model must be a string' });
      }
      const result = await this.#httpRunner.transcribeAudio({
        dataBase64: body.dataBase64,
        mimeType: body.mimeType || 'audio/wav',
        language: body.language || 'de',
        model: body.model || '',
      });
      if (!result?.ok) {
        const status = Number.isInteger(result?.status)
          ? result.status
          : (result?.code === 'NOT_CONFIGURED' ? 503 : result?.code === 'INVALID_INPUT' ? 400 : 502);
        return sendJson(res, status, {
          ok: false,
          error: result?.error || 'Voice transcription failed',
          ...(result?.code ? { code: result.code } : {}),
          ...(result?.model ? { model: result.model } : {}),
        });
      }
      return sendJson(res, 200, {
        ok: true,
        transcript: result.transcript,
        model: result.model,
      });
    }

    if (method === 'GET' && pathname === '/voice/live/status') {
      if (!this.#liveVoiceProxy || typeof this.#liveVoiceProxy.getStatus !== 'function') {
        return sendJson(res, 200, {
          ok: true,
          liveVoice: { configured: false, path: '/voice/live', activeSessions: 0 },
        });
      }
      return sendJson(res, 200, { ok: true, liveVoice: this.#liveVoiceProxy.getStatus() });
    }

    if (method === 'POST' && pathname === '/voice/live/token') {
      if (!this.#liveVoiceProxy || typeof this.#liveVoiceProxy.mintLiveToken !== 'function') {
        return sendJson(res, 503, {
          ok: false,
          error: 'Live voice token service is not available',
          fallback: 'proxy',
        });
      }
      const body = await readJsonBody(req);
      for (const field of ['profile', 'language', 'sherpaVoice', 'localVoice', 'model', 'orderId']) {
        if (body[field] !== undefined && typeof body[field] !== 'string') {
          return sendJson(res, 400, {
            ok: false,
            error: `${field} must be a string`,
            fallback: 'proxy',
          });
        }
      }
      if (body.includeTaskControls !== undefined && typeof body.includeTaskControls !== 'boolean') {
        return sendJson(res, 400, {
          ok: false,
          error: 'includeTaskControls must be a boolean',
          fallback: 'proxy',
        });
      }
      const result = await this.#liveVoiceProxy.mintLiveToken({
        profile: body.profile || '',
        language: body.language || 'de',
        sherpaVoice: body.sherpaVoice || body.localVoice || '',
        model: body.model || '',
        includeTaskControls: Boolean(body.includeTaskControls),
        // An unknown or deleted chat only means that Live starts without a topic.
        conversation: conversationForLive(body.orderId ? this.#orderStore?.getOrder(body.orderId) : null),
      });
      if (!result?.ok) {
        const status = Number.isInteger(result?.status) ? result.status : 502;
        return sendJson(res, status, {
          ok: false,
          error: result?.error || 'Could not mint live voice token',
          fallback: result?.fallback || 'proxy',
          ...(result?.code ? { code: result.code } : {}),
        });
      }
      return sendJson(res, 200, result);
    }

    if (method === 'GET' && pathname === '/ui-profile') {
      if (!this.#uiProfileStore) {
        return sendJson(res, 500, { ok: false, error: 'UI profile store not available' });
      }
      return sendJson(res, 200, { ok: true, uiProfile: this.#uiProfileStore.getProfile() });
    }

    if (method === 'POST' && pathname === '/ui-profile') {
      if (!this.#uiProfileStore) {
        return sendJson(res, 500, { ok: false, error: 'UI profile store not available' });
      }
      const body = await readJsonBody(req);
      try {
        const uiProfile = this.#uiProfileStore.update({
          ...(body.profile !== undefined ? { profile: body.profile } : {}),
          ...(body.theme !== undefined ? { theme: body.theme } : {}),
          ...(body.pinnedActions !== undefined ? { pinnedActions: body.pinnedActions } : {}),
        });
        return sendJson(res, 200, { ok: true, uiProfile });
      } catch (err) {
        if (!(err instanceof TypeError)) {
          return sendJson(res, 500, { ok: false, error: 'Could not save UI profile' });
        }
        return sendJson(res, 400, { ok: false, error: err.message });
      }
    }

    if (method === 'GET' && pathname === '/usage') {
      if (!this.#appUsageStore) return sendJson(res, 501, { ok: false, error: 'Usage store not available' });
      const orders = this.#orderStore ? this.#orderStore.listOrders({ limit: 100 }) : [];
      return sendJson(res, 200, {
        ok: true,
        app: this.#appUsageStore.getRecent(),
        orders: countOrders(orders, { timezone: this.#timezone }),
      });
    }

    if (method === 'POST' && pathname === '/usage') {
      if (!this.#appUsageStore) return sendJson(res, 501, { ok: false, error: 'Usage store not available' });
      const days = parseAppUsageUpload(await readJsonBody(req));
      if (!days) return sendJson(res, 400, { ok: false, error: 'Invalid usage counts' });
      this.#appUsageStore.record(days);
      return sendJson(res, 200, { ok: true });
    }

    if (method === 'GET' && pathname === '/tolino/status') {
      if (!this.#tolinoConfig?.enabled || !this.#tolinoEditionBuilder) {
        return sendJson(res, 501, {
          ok: false,
          code: 'TOLINO_DISABLED',
          configError: this.#tolinoConfig?.configError || '',
        });
      }
      const status = this.#tolinoEditionBuilder.getStatus();
      return sendJson(res, 200, {
        ok: true,
        ...status,
        serverRunning: Boolean(this.#tolinoEditionServer?.isRunning?.()),
        port: this.#tolinoEditionServer?.getPort?.() ?? this.#tolinoConfig.port ?? null,
        configError: this.#tolinoConfig.configError || '',
        handoffPending: Boolean(this.#tolinoHandoffStore?.getPending?.()),
        usage: this.#tolinoUsageStore?.getRecent() ?? null,
      });
    }

    if (method === 'POST' && pathname === '/tolino/refresh') {
      if (!this.#tolinoConfig?.enabled || !this.#tolinoEditionBuilder) {
        return sendJson(res, 501, { ok: false, code: 'TOLINO_DISABLED' });
      }
      const alreadyBuilding = Boolean(this.#tolinoEditionBuilder.getStatus().building);
      if (alreadyBuilding) {
        return sendJson(res, 202, { ok: true, started: false });
      }
      // Replacing an edition someone may be reading takes an explicit `force`.
      const { force } = await readJsonBody(req);
      if (force !== true && this.#tolinoEditionBuilder.isLocked()) {
        return sendJson(res, 202, { ok: true, started: false, locked: true });
      }
      this.#tolinoEditionBuilder.build({ reason: 'manual', force: force === true }).catch((err) => {
        console.error(`[paila-tolino] manual refresh failed: ${err?.message || err}`);
      });
      return sendJson(res, 202, { ok: true, started: true });
    }

    if (method === 'POST' && pathname === '/tolino/handoff') {
      if (!this.#tolinoConfig?.enabled || !this.#tolinoEditionBuilder || !this.#tolinoHandoffStore) {
        return sendJson(res, 501, { ok: false, code: 'TOLINO_DISABLED' });
      }
      const body = await readJsonBody(req);
      if (body.articleId !== undefined && typeof body.articleId !== 'string') {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      if (body.prompt !== undefined && typeof body.prompt !== 'string') {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      if (body.paragraph !== undefined && (typeof body.paragraph !== 'number' || !Number.isInteger(body.paragraph) || body.paragraph < 0)) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      const articleId = typeof body.articleId === 'string' ? body.articleId.trim() : '';
      if (articleId && !ARTICLE_ID_RE.test(articleId)) {
        return sendJson(res, 400, { ok: false, code: 'INVALID_REQUEST' });
      }
      const target = resolveHandoffInDay(this.#tolinoEditionBuilder, {
        prompt: typeof body.prompt === 'string' ? body.prompt : '',
        articleId,
        paragraph: body.paragraph,
        newspaperStore: this.#newspaperStore,
      });
      if (!target) {
        return sendJson(res, 404, { ok: false, code: 'NOT_IN_EDITION' });
      }
      const handoff = this.#tolinoHandoffStore.set({
        editionId: target.editionId,
        articleId: target.articleId,
        paragraph: target.paragraph,
      });
      // Return IDs only — never titles or article text.
      return sendJson(res, 200, { ok: true, handoff });
    }

    return sendJson(res, 404, { ok: false, error: 'Not found' });
  }

  #decodeParam(raw) {
    try {
      return decodeURIComponent(raw);
    } catch {
      throw new HttpError(400, 'Invalid URL parameter');
    }
  }

  #dispatchAsync(fn) {
    (async () => {
      await fn?.();
    })().catch((err) => {
      console.error(`[paila-companion-api] async order error: ${err?.message || err}`);
    });
  }
}
