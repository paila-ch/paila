import http from 'node:http';
import os from 'node:os';
import crypto from 'node:crypto';

const MAX_BODY_BYTES = 16 * 1024;
const DEFAULT_TTL_MS = 10 * 60 * 1000;

export function isPrivateIpv4(addr) {
  if (typeof addr !== 'string') return false;
  if (addr.startsWith('192.168.') || addr.startsWith('10.')) return true;
  const m = addr.match(/^172\.(\d+)\./);
  if (m) {
    const second = Number(m[1]);
    return second >= 16 && second <= 31;
  }
  return false;
}

export function detectLanIpv4(interfaces) {
  if (interfaces === undefined) {
    try {
      // Throws on some Android/Termux builds (netlink blocked by SELinux).
      interfaces = os.networkInterfaces();
    } catch {
      return '';
    }
  }
  const candidates = [];
  for (const [name, list] of Object.entries(interfaces || {})) {
    if (!Array.isArray(list)) continue;
    for (const info of list) {
      if (!info || info.internal) continue;
      if (info.family !== 'IPv4' && info.family !== 4) continue;
      const addr = String(info.address || '').trim();
      if (!addr) continue;
      const score = (name.startsWith('wlan') || name.startsWith('en') ? 4 : 0) +
        (isPrivateIpv4(addr) ? 2 : 0);
      candidates.push({ addr, score });
    }
  }
  candidates.sort((a, b) => b.score - a.score);
  return candidates[0]?.addr || '';
}

function escapeHtml(raw) {
  return String(raw ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function safeTokenMatch(actual, expected) {
  if (!actual || !expected) return false;
  const hA = crypto.createHash('sha256').update(String(actual), 'utf8').digest();
  const hB = crypto.createHash('sha256').update(String(expected), 'utf8').digest();
  return crypto.timingSafeEqual(hA, hB);
}

async function readBodyText(req) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > MAX_BODY_BYTES) {
      throw new Error('Request body too large');
    }
    chunks.push(chunk);
  }
  return Buffer.concat(chunks).toString('utf8');
}

function parseFormOrJson(raw, contentType) {
  const ct = String(contentType || '').toLowerCase();
  if (ct.includes('application/json')) {
    const parsed = JSON.parse(raw || '{}');
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error('Invalid JSON object');
    }
    return parsed;
  }
  const params = new URLSearchParams(raw);
  const out = {};
  for (const [k, v] of params.entries()) {
    out[k] = v;
  }
  return out;
}

function renderHtmlPage({ token, telegramStatus, message = '', isError = false }) {
  const safeTok = escapeHtml(token);
  const pairingUrl = telegramStatus?.pairingUrl || '';
  const pairingCode = telegramStatus?.pairingCode || '';
  const paired = Boolean(telegramStatus?.paired);

  const banner = message
    ? `<div class="banner ${isError ? 'err' : 'ok'}">${escapeHtml(message)}</div>`
    : '';

  const mainSection = paired
    ? `<div class="card">
         <h2>✓ Connected!</h2>
         <p>Your phone is now paired with PAILA. You can close this page.</p>
       </div>`
    : pairingUrl
      ? `<div class="card">
           <h2>Step 2: Tap Start in Telegram</h2>
           <p>Your PAILA bot is ready. Tap below to open it and press <strong>Start</strong>:</p>
           <a class="btn primary" href="${escapeHtml(pairingUrl)}">Open PAILA in Telegram →</a>
           <p class="muted">Pairing code: <code>${escapeHtml(pairingCode)}</code></p>
         </div>`
      : `<div class="card">
           <h2>1. Create PAILA's private bot</h2>
           <p>Open <strong>@BotFather</strong> in Telegram, send <code>/newbot</code>, and copy the bot token it gives you.</p>
           <a class="btn secondary" href="https://t.me/BotFather" target="_blank" rel="noopener">Open @BotFather in Telegram →</a>
         </div>
         <div class="card">
           <h2>2. Paste the bot token</h2>
           <form method="POST" action="/setup/telegram?t=${encodeURIComponent(token)}">
             <input type="hidden" name="t" value="${safeTok}" />
             <input class="input" type="text" name="botToken" autocomplete="off" autocapitalize="none" spellcheck="false" placeholder="123456789:AAH..." required />
             <button class="btn primary" type="submit">Connect PAILA</button>
           </form>
         </div>`;

  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>PAILA Quick Setup</title>
<style>
  body { font-family: system-ui, -apple-system, sans-serif; background: #0b1220; color: #f8fafc; margin: 0; padding: 20px; }
  .wrap { max-width: 440px; margin: 0 auto; }
  h1 { font-size: 24px; letter-spacing: 0.12em; margin: 0 0 6px; }
  .sub { color: #94a3b8; margin: 0 0 18px; font-size: 14px; }
  .card { background: #131e33; border: 1px solid #243554; border-radius: 16px; padding: 18px; margin-bottom: 14px; }
  h2 { font-size: 17px; margin: 0 0 8px; }
  p { font-size: 14px; line-height: 1.45; color: #cbd5e1; margin: 0 0 12px; }
  .muted { font-size: 13px; color: #94a3b8; margin-top: 10px; margin-bottom: 0; }
  .input { width: 100%; box-sizing: border-box; padding: 12px; border-radius: 12px; border: 1px solid #334155; background: #09101d; color: #f8fafc; font-size: 15px; margin-bottom: 10px; }
  .btn { display: block; width: 100%; box-sizing: border-box; text-align: center; text-decoration: none; padding: 13px 16px; border-radius: 12px; font-weight: 700; font-size: 15px; border: 0; cursor: pointer; }
  .primary { background: #34d399; color: #06101c; }
  .secondary { background: #1e293b; color: #f8fafc; border: 1px solid #334155; }
  .banner { padding: 12px 14px; border-radius: 12px; margin-bottom: 14px; font-size: 14px; }
  .banner.ok { background: #064e3b; color: #ecfdf5; }
  .banner.err { background: #7f1d1d; color: #fef2f2; }
  code { background: #09101d; padding: 2px 6px; border-radius: 6px; }
</style>
</head>
<body>
<div class="wrap">
  <h1>PAILA</h1>
  <p class="sub">Connect your personal phone to PAILA over local Wi-Fi.</p>
  ${banner}
  ${mainSection}
</div>
</body>
</html>`;
}

/**
 * Ephemeral LAN-only HTTP server for zero-typing phone-to-PAILA Telegram/LLM setup.
 * Auto-expires after `ttlMs` (default 10 minutes) and requires a 192-bit session token.
 */
export class LanSetupServer {
  #port;
  #ttlMs;
  #telegramChannel;
  #httpRunner;
  #detectIpFn;
  #server = null;
  #token = '';
  #expiresAt = 0;
  #expiryTimer = null;
  #starting = null;

  constructor({
    port = 8781,
    ttlMs = DEFAULT_TTL_MS,
    telegramChannel = null,
    httpRunner = null,
    detectIpFn = detectLanIpv4,
  } = {}) {
    this.#port = Number.isInteger(Number(port)) && Number(port) >= 0 ? Number(port) : 8781;
    this.#ttlMs = Math.max(5_000, Number(ttlMs) || DEFAULT_TTL_MS);
    this.#telegramChannel = telegramChannel;
    this.#httpRunner = httpRunner;
    this.#detectIpFn = detectIpFn;
  }

  getStatus() {
    if (!this.#server || !this.#token || Date.now() >= this.#expiresAt) {
      return { active: false, url: '', expiresAt: 0 };
    }
    let lanIp = '';
    try {
      lanIp = String(this.#detectIpFn() || '').trim();
    } catch {
      lanIp = '';
    }
    if (!lanIp) {
      return { active: true, url: '', expiresAt: this.#expiresAt };
    }
    const addr = this.#server.address();
    const actualPort = typeof addr === 'object' && addr ? addr.port : this.#port;
    return {
      active: true,
      url: `http://${lanIp}:${actualPort}/setup?t=${this.#token}`,
      expiresAt: this.#expiresAt,
    };
  }

  async startSession() {
    // Serialize concurrent callers so two requests never race for the port/token.
    if (this.#starting) return this.#starting;
    this.#starting = this.#startSessionInner().finally(() => {
      this.#starting = null;
    });
    return this.#starting;
  }

  async #startSessionInner() {
    if (this.#server && this.#token && Date.now() < this.#expiresAt) {
      this.#armExpiryTimer();
      return this.getStatus();
    }
    await this.stop();
    this.#token = crypto.randomBytes(24).toString('base64url');
    this.#expiresAt = Date.now() + this.#ttlMs;

    const server = http.createServer((req, res) => {
      this.#handleRequest(req, res).catch((err) => {
        if (res.writableEnded) return;
        if (res.headersSent) {
          res.end();
          return;
        }
        res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end(err?.message || 'Internal error');
      });
    });

    try {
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
        server.listen(this.#port, '0.0.0.0');
      });
    } catch (err) {
      this.#token = '';
      this.#expiresAt = 0;
      throw err;
    }

    this.#server = server;
    this.#armExpiryTimer();
    return this.getStatus();
  }

  async stop() {
    if (this.#expiryTimer) {
      clearTimeout(this.#expiryTimer);
      this.#expiryTimer = null;
    }
    this.#token = '';
    this.#expiresAt = 0;
    const server = this.#server;
    if (!server) return;
    this.#server = null;
    await new Promise((resolve) => {
      server.close(() => resolve());
      server.closeAllConnections?.();
    });
  }

  #armExpiryTimer() {
    if (this.#expiryTimer) clearTimeout(this.#expiryTimer);
    this.#expiresAt = Date.now() + this.#ttlMs;
    this.#expiryTimer = setTimeout(() => {
      this.stop().catch(() => {});
    }, this.#ttlMs);
    this.#expiryTimer.unref?.();
  }

  #sendHtml(res, status, html) {
    if (res.writableEnded) return;
    res.writeHead(status, {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Frame-Options': 'DENY',
      'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'",
    });
    res.end(html);
  }

  async #handleRequest(req, res) {
    const method = (req.method || 'GET').toUpperCase();
    const parsedUrl = new URL(req.url || '/', 'http://127.0.0.1');
    const queryToken = parsedUrl.searchParams.get('t') || '';

    if (Date.now() >= this.#expiresAt || !safeTokenMatch(queryToken, this.#token)) {
      res.writeHead(403, { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end('Setup link expired or invalid. Scan the QR code on PAILA again.');
      return;
    }

    if (method === 'GET' && parsedUrl.pathname === '/setup') {
      const tg = this.#telegramChannel ? this.#telegramChannel.getStatus() : null;
      return this.#sendHtml(res, 200, renderHtmlPage({ token: this.#token, telegramStatus: tg }));
    }

    if (method === 'POST' && parsedUrl.pathname === '/setup/telegram') {
      const raw = await readBodyText(req);
      let body;
      try {
        body = parseFormOrJson(raw, req.headers['content-type']);
      } catch {
        const tg = this.#telegramChannel ? this.#telegramChannel.getStatus() : null;
        return this.#sendHtml(res, 400, renderHtmlPage({
          token: this.#token,
          telegramStatus: tg,
          message: 'Invalid request body.',
          isError: true,
        }));
      }
      // Once paired, the LAN link must not be able to swap the bot behind the owner's back.
      if (this.#telegramChannel?.getStatus().paired) {
        return this.#sendHtml(res, 409, renderHtmlPage({
          token: this.#token,
          telegramStatus: this.#telegramChannel.getStatus(),
          message: 'PAILA is already connected. Re-pair from PAILA Settings first.',
          isError: true,
        }));
      }
      const botToken = typeof body.botToken === 'string' ? body.botToken.trim() : '';
      if (!botToken || !this.#telegramChannel) {
        const tg = this.#telegramChannel ? this.#telegramChannel.getStatus() : null;
        return this.#sendHtml(res, 400, renderHtmlPage({
          token: this.#token,
          telegramStatus: tg,
          message: 'Please paste a valid @BotFather token.',
          isError: true,
        }));
      }
      await this.#telegramChannel.stop();
      let status = this.#telegramChannel.configure({ botToken });
      if (status.configured) {
        if (!status.botUsername) {
          await this.#telegramChannel.resolveBotUsername().catch(() => '');
          status = this.#telegramChannel.getStatus();
        }
        this.#telegramChannel.start();
      }
      return this.#sendHtml(res, 200, renderHtmlPage({
        token: this.#token,
        telegramStatus: status,
        message: status.pairingUrl
          ? 'Bot saved! Now tap below to open PAILA in Telegram.'
          : 'Bot token saved. Open your bot in Telegram and send the pairing code shown on PAILA.',
      }));
    }

    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('Not found');
  }
}
