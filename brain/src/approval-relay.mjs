function sanitizeOneLine(raw, maxLen = 120) {
  return String(raw ?? '')
    .replace(/[\r\n\t\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, maxLen);
}

function parseSummaryFields(argsSummary) {
  try {
    const parsed = JSON.parse(String(argsSummary || '{}'));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return {};
  }
}

function formatExpiryTime(expiresAtMs) {
  const ts = Number(expiresAtMs);
  if (!Number.isFinite(ts) || ts <= 0) return '15 min';
  try {
    return new Date(ts).toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit' });
  } catch {
    return '15 min';
  }
}

export function describeApprovalAction(req) {
  const toolName = String(req?.toolName || '').trim();
  const fields = parseSummaryFields(req?.argsSummary);
  switch (toolName) {
    case 'phone.call_place': {
      const num = sanitizeOneLine(fields.number || '', 40);
      return num ? `call ${num}` : 'place a phone call';
    }
    case 'phone.sms_send': {
      const to = sanitizeOneLine(fields.to || '', 40);
      return to ? `send SMS to ${to}` : 'send an SMS';
    }
    case 'phone.notify_reply': {
      const pkg = sanitizeOneLine(fields.packageName || '', 48);
      return pkg ? `reply to notification (${pkg})` : 'reply to a notification';
    }
    case 'phone.ui_act': {
      const pkg = sanitizeOneLine(fields.packageName || '', 48);
      return pkg ? `act inside ${pkg}` : 'perform a UI action';
    }
    case 'paila.gmail_send': {
      const to = sanitizeOneLine(fields.to || '', 60);
      return to ? `send email to ${to}` : 'send an email';
    }
    case 'paila.telegram_send': {
      const recipient = sanitizeOneLine(fields.recipient || '', 40);
      return recipient ? `send Telegram message to ${recipient}` : 'send Telegram message to you';
    }
    case 'paila.google_api': {
      const method = sanitizeOneLine(fields.method || 'GET', 10).toUpperCase();
      let hostPath = '';
      if (fields.url) {
        try {
          const u = new URL(String(fields.url));
          hostPath = `${u.host}${u.pathname}`;
        } catch {
          hostPath = sanitizeOneLine(String(fields.url).replace(/^https?:\/\//i, ''), 64);
        }
      }
      return hostPath ? `Google ${method} ${hostPath}` : `Google ${method} request`;
    }
    default:
      return sanitizeOneLine(toolName || 'sensitive action', 60);
  }
}

export function formatApprovalNotice(req) {
  const action = describeApprovalAction(req);
  const byTime = formatExpiryTime(req?.expiresAtMs);
  return `PAILA needs your OK: ${action}. Please decide on PAILA's phone by ${byTime}.`;
}

/**
 * Owner Approval Relay.
 *
 * Watches pending Tier-2 approvals on `paila-bridge` and forwards concise, sanitized
 * approval notices (without decision buttons) to the owner's own phone.
 *
 * Security invariant: The Brain NEVER holds `ownerToken` and can only notify the owner;
 * approval happens on the dedicated phone UI or via the owner's own authenticated channel.
 */
export class ApprovalRelay {
  #cfg;
  #notifyFn;
  #notifiedIds = new Set();

  constructor({ config = {}, notifyFn = null } = {}) {
    const rawWebhookUrl = String(config.webhookUrl || '').trim();
    let webhookUrl = '';
    if (rawWebhookUrl) {
      let parsed;
      try {
        parsed = new URL(rawWebhookUrl);
      } catch {
        throw new TypeError('ownerApproval.webhookUrl must be a valid HTTP(S) URL');
      }
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
        throw new TypeError('ownerApproval.webhookUrl must use http: or https:');
      }
      webhookUrl = parsed.toString().replace(/\/+$/, '');
    }
    this.#cfg = {
      webhookUrl,
      webhookToken: String(config.webhookToken || ''),
      timeoutMs: config.timeoutMs ?? 10_000,
    };
    this.#notifyFn = notifyFn;
  }

  /**
   * Relay any newly pending Tier-2 approvals once (deduplicated by approval id).
   * @param {Array<Record<string, unknown>>} approvals
   */
  async relayPending(approvals = []) {
    const dispatched = [];
    for (const req of approvals) {
      if (!req || req.status !== 'pending' || !req.id) continue;
      if (this.#notifiedIds.has(req.id)) continue;

      const payload = {
        type: 'paila_approval_required',
        approvalId: String(req.id),
        toolName: String(req.toolName || ''),
        source: String(req.source || 'unknown'),
        reason: String(req.reason || ''),
        argsSummary: String(req.argsSummary || '').slice(0, 200),
        expiresAtMs: req.expiresAtMs ?? null,
        text: formatApprovalNotice(req),
      };

      const delivered = await this.#send(payload);
      if (delivered.ok) {
        this.#notifiedIds.add(req.id);
        if (this.#notifiedIds.size > 1000) {
          const oldest = this.#notifiedIds.values().next().value;
          this.#notifiedIds.delete(oldest);
        }
      }
      dispatched.push({ approvalId: req.id, ...delivered });
    }
    return dispatched;
  }

  hasNotified(approvalId) {
    return this.#notifiedIds.has(approvalId);
  }

  async #send(payload) {
    if (this.#notifyFn) {
      try {
        const res = await this.#notifyFn(payload);
        if (res?.skipped === true) {
          // Fall through to webhook / local_only when callback channel is unconfigured.
        } else if (res === false || res?.ok === false) {
          return { ok: false, channel: 'callback', error: res?.error || 'delivery failed' };
        } else {
          return { ok: true, channel: 'callback' };
        }
      } catch (err) {
        return { ok: false, channel: 'callback', error: err?.message || String(err) };
      }
    }
    if (!this.#cfg.webhookUrl) {
      return { ok: true, channel: 'local_only' };
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.#cfg.timeoutMs);
    try {
      const headers = { 'Content-Type': 'application/json' };
      if (this.#cfg.webhookToken) {
        headers.Authorization = `Bearer ${this.#cfg.webhookToken}`;
      }
      const res = await fetch(this.#cfg.webhookUrl, {
        method: 'POST',
        headers,
        body: JSON.stringify(payload),
        signal: controller.signal,
      });
      return res.ok
        ? { ok: true, channel: 'webhook', status: res.status }
        : { ok: false, channel: 'webhook', status: res.status };
    } catch (err) {
      return { ok: false, channel: 'webhook', error: err?.message || String(err) };
    } finally {
      clearTimeout(timer);
    }
  }
}
