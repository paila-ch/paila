import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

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

/**
 * Zero-dependency Telegram Bot long-polling channel with 6-digit pairing lock.
 * Persists state to `<stateDir>/telegram.json` (mode 0600).
 */
export class TelegramChannel {
  #filePath = '';
  #botToken = '';
  #ownerChatId = '';
  #pairingCode = '';
  #onOrder;
  #fetchFn;
  #running = false;
  #offset = 0;
  #abortController = null;
  #backoffTimer = null;
  #backoffResolve = null;
  #loopPromise = null;

  constructor({
    botToken = '',
    ownerChatId = '',
    stateDir = '',
    onOrder = null,
    fetchFn = fetch,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, 'telegram.json');
    this.#onOrder = onOrder;
    this.#fetchFn = fetchFn;

    this.#load();

    let dirty = false;
    const initToken = String(botToken || '').trim();
    const initChatId = String(ownerChatId || '').trim();
    if (initToken && initToken !== this.#botToken) {
      this.#botToken = initToken;
      dirty = true;
    }
    if (initChatId && initChatId !== this.#ownerChatId) {
      this.#ownerChatId = initChatId;
      this.#pairingCode = '';
      dirty = true;
    }
    if (!this.#ownerChatId && !this.#pairingCode) {
      this.#pairingCode = generatePairingCode();
      dirty = true;
    }
    if (dirty || !fs.existsSync(this.#filePath)) {
      this.#save();
    }
  }

  getStatus() {
    return {
      configured: Boolean(this.#botToken),
      paired: Boolean(this.#ownerChatId),
      ownerChatId: this.#ownerChatId,
      pairingCode: this.#pairingCode,
    };
  }

  configure({ botToken, ownerChatId } = {}) {
    if (botToken !== undefined) {
      this.#botToken = String(botToken || '').trim();
    }
    if (ownerChatId !== undefined) {
      this.#ownerChatId = String(ownerChatId || '').trim();
      if (this.#ownerChatId) {
        this.#pairingCode = '';
      }
    }
    if (!this.#ownerChatId && !this.#pairingCode) {
      this.#pairingCode = generatePairingCode();
    }
    this.#save();
    return this.getStatus();
  }

  start({ onError = null } = {}) {
    if (!this.#botToken) return false;
    if (this.#running) return true;
    this.#running = true;
    this.#loopPromise = this.#pollLoop(onError);
    return true;
  }

  async stop() {
    this.#running = false;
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
  }

  async sendMessage(chatId, text) {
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
    for (const chunk of chunks) {
      const url = `https://api.telegram.org/bot${this.#botToken}/sendMessage`;
      const res = await this.#fetchFn(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ chat_id: target, text: chunk }),
      });
      const data = await res.json().catch(() => null);
      if (!res.ok || (data && data.ok === false)) {
        throw new Error(`Telegram sendMessage failed (${res.status}): ${data?.description || 'unknown error'}`);
      }
      lastRes = data;
    }
    return lastRes;
  }

  async handleUpdate(update) {
    if (!update || typeof update !== 'object') return { accepted: false, reason: 'invalid_update' };
    if (Number.isInteger(update.update_id) && update.update_id >= this.#offset) {
      this.#offset = update.update_id + 1;
    }

    const msg = update.message;
    if (!msg || msg.chat?.id == null || typeof msg.text !== 'string') {
      return { accepted: false, reason: 'ignored' };
    }

    const chatId = String(msg.chat.id);
    const text = msg.text.trim();
    if (!text) {
      return { accepted: false, reason: 'empty' };
    }

    if (!this.#ownerChatId) {
      const candidate = extractPairingCandidate(text);
      if (candidate && safeEqual(candidate, this.#pairingCode)) {
        this.#ownerChatId = chatId;
        this.#pairingCode = '';
        this.#save();
        await this.sendMessage(chatId, 'PAILA paired successfully. You can now send orders directly.');
        return { accepted: true, paired: true, ownerChatId: chatId };
      }
      await this.sendMessage(chatId, 'Unauthorized. Send /start <pairingCode> to pair this chat.');
      return { accepted: false, reason: 'unpaired' };
    }

    if (chatId !== this.#ownerChatId) {
      await this.sendMessage(chatId, 'Unauthorized.');
      return { accepted: false, reason: 'unauthorized_chat' };
    }

    if (/^\/start(?:@\S+)?(?:\s+\S+)?$/i.test(text)) {
      await this.sendMessage(chatId, 'PAILA is already paired with this chat.');
      return { accepted: true, command: 'start' };
    }

    if (!this.#onOrder) {
      return { accepted: false, reason: 'no_order_handler' };
    }

    const orderResult = await this.#onOrder({
      prompt: text,
      source: 'telegram',
      replyChatId: chatId,
    });
    const reply = String(orderResult?.summary || orderResult?.text || orderResult?.error || 'Done.').trim();
    await this.sendMessage(chatId, reply);
    return { accepted: true, orderId: orderResult?.id || null };
  }

  async pollOnce() {
    if (!this.#botToken) return [];
    const controller = new AbortController();
    this.#abortController = controller;
    try {
      const url = `https://api.telegram.org/bot${this.#botToken}/getUpdates?timeout=25&offset=${this.#offset}`;
      const res = await this.#fetchFn(url, { method: 'GET', signal: controller.signal });
      if (!res.ok) {
        throw new Error(`Telegram getUpdates HTTP ${res.status}`);
      }
      const data = await res.json();
      if (!data?.ok || !Array.isArray(data.result)) {
        throw new Error(`Telegram getUpdates invalid response: ${data?.description || 'unknown'}`);
      }
      for (const update of data.result) {
        await this.handleUpdate(update);
      }
      return data.result;
    } finally {
      if (this.#abortController === controller) {
        this.#abortController = null;
      }
    }
  }

  async #pollLoop(onError) {
    while (this.#running) {
      try {
        await this.pollOnce();
        if (this.#running) {
          await new Promise((resolve) => setImmediate(resolve));
        }
      } catch (err) {
        if (!this.#running || err?.name === 'AbortError') break;
        if (typeof onError === 'function') {
          try {
            onError(err);
          } catch {
            // ignore
          }
        }
        await new Promise((resolve) => {
          this.#backoffResolve = resolve;
          this.#backoffTimer = setTimeout(() => {
            this.#backoffTimer = null;
            this.#backoffResolve = null;
            resolve();
          }, 2_000);
          this.#backoffTimer.unref?.();
        });
      }
    }
  }

  #load() {
    if (!fs.existsSync(this.#filePath)) return;
    try {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        this.#botToken = typeof parsed.botToken === 'string' ? parsed.botToken.trim() : '';
        this.#ownerChatId = parsed.ownerChatId != null ? String(parsed.ownerChatId).trim() : '';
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
      ownerChatId: this.#ownerChatId,
      pairingCode: this.#pairingCode,
    };
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#filePath);
  }
}
