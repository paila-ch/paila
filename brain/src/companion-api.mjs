import http from 'node:http';
import crypto from 'node:crypto';

const MAX_BODY_BYTES = 64 * 1024;
const LOOPBACK_HOSTS = new Set(['127.0.0.1', '::1', 'localhost']);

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

async function readJsonBody(req) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > MAX_BODY_BYTES) {
      throw new HttpError(413, 'Request body exceeds 64 KB limit');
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

function sendJson(res, status, payload) {
  if (res.writableEnded) return;
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(JSON.stringify(payload));
}

/**
 * Localhost-only HTTP Companion API for the PAILA Android app.
 */
export class CompanionApiServer {
  #host;
  #port;
  #bridgeToken;
  #orderStore;
  #agyRunner;
  #httpRunner;
  #runnerBackend;
  #telegramChannel;
  #lanSetupServer;
  #onExecuteOrder;
  #onReplyOrder;
  #server = null;

  constructor({
    host = '127.0.0.1',
    port = 8780,
    bridgeToken = '',
    orderStore = null,
    agyRunner = null,
    httpRunner = null,
    runnerBackend = 'auto',
    telegramChannel = null,
    lanSetupServer = null,
    onExecuteOrder = null,
    onReplyOrder = null,
  } = {}) {
    const cleanHost = String(host || '127.0.0.1').trim();
    if (!LOOPBACK_HOSTS.has(cleanHost)) {
      throw new TypeError(`CompanionApiServer must bind to a loopback host, got "${cleanHost}"`);
    }
    this.#host = cleanHost;
    this.#port = Number.isInteger(Number(port)) && Number(port) >= 0 ? Number(port) : 8780;
    this.#bridgeToken = String(bridgeToken || '');
    this.#orderStore = orderStore;
    this.#agyRunner = agyRunner;
    this.#httpRunner = httpRunner;
    this.#runnerBackend = String(runnerBackend || 'auto').trim().toLowerCase() || 'auto';
    this.#telegramChannel = telegramChannel;
    this.#lanSetupServer = lanSetupServer;
    this.#onExecuteOrder = onExecuteOrder;
    this.#onReplyOrder = onReplyOrder;
  }

  get host() {
    return this.#host;
  }

  get port() {
    const addr = this.#server?.address();
    return typeof addr === 'object' && addr ? addr.port : this.#port;
  }

  get url() {
    return `http://${this.#host}:${this.port}`;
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
    const server = this.#server;
    if (!server) return;
    this.#server = null;
    await new Promise((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }

  async #handleRequest(req, res) {
    const method = (req.method || 'GET').toUpperCase();
    const parsedUrl = new URL(req.url || '/', `http://${this.#host}`);
    const pathname = parsedUrl.pathname;

    if (method === 'GET' && pathname === '/health') {
      return sendJson(res, 200, { ok: true, service: 'paila-companion-api' });
    }

    if (this.#bridgeToken) {
      const authHeader = req.headers.authorization || '';
      if (!constantTimeTokenMatch(authHeader, this.#bridgeToken)) {
        return sendJson(res, 401, { ok: false, error: 'Unauthorized' });
      }
    }

    if (method === 'GET' && pathname === '/orders') {
      const rawLimit = parsedUrl.searchParams.get('limit');
      const limit = rawLimit != null ? Number(rawLimit) : 20;
      const orders = this.#orderStore ? this.#orderStore.listOrders({ limit }) : [];
      return sendJson(res, 200, { ok: true, orders });
    }

    if (method === 'POST' && pathname === '/orders') {
      const body = await readJsonBody(req);
      const prompt = typeof body.prompt === 'string' ? body.prompt.trim() : '';
      if (!prompt) {
        return sendJson(res, 400, { ok: false, error: 'prompt is required' });
      }
      const source = body.source !== undefined ? body.source : 'app';
      let order;
      try {
        order = this.#orderStore.createOrder({ prompt, source });
      } catch (err) {
        return sendJson(res, 400, { ok: false, error: err.message });
      }
      this.#dispatchAsync(() => this.#onExecuteOrder?.(order));
      return sendJson(res, 202, { ok: true, order });
    }

    const replyMatch = pathname.match(/^\/orders\/([^/]+)\/reply$/);
    if (method === 'POST' && replyMatch) {
      const id = this.#decodeParam(replyMatch[1]);
      const existing = this.#orderStore?.getOrder(id);
      if (!existing) {
        return sendJson(res, 404, { ok: false, error: 'Order not found' });
      }
      const body = await readJsonBody(req);
      const text = typeof body.text === 'string' ? body.text.trim() : '';
      if (!text) {
        return sendJson(res, 400, { ok: false, error: 'text is required' });
      }
      const updated = this.#orderStore.appendMessage(id, { role: 'user', text });
      this.#dispatchAsync(() => this.#onReplyOrder?.(updated, text));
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
        : { configured: false, paired: false, ownerChatId: '', pairingCode: '', botUsername: '', pairingUrl: '' };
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
      return sendJson(res, 200, {
        ok: true,
        agy,
        llm,
        runner: { backend: this.#runnerBackend, active, ready: active !== 'none' },
        telegram,
        lanSetup,
      });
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
    Promise.resolve()
      .then(() => fn?.())
      .catch((err) => {
        console.error(`[paila-companion-api] async order error: ${err?.message || err}`);
      });
  }
}
