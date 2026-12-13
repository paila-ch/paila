/**
 * Owner Approval Relay.
 *
 * Watches pending Tier-2 approvals on `paila-bridge` and forwards concise, sanitized
 * approval prompts to the owner's own phone (e.g. Telegram/Threema/companion webhook).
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
        await this.#notifyFn(payload);
        return { ok: true, channel: 'callback' };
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
