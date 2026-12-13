import crypto from 'node:crypto';

function normalizePhone(raw) {
  return String(raw || '').trim().replace(/[\s\-().]/g, '');
}

function isValidDialTarget(number) {
  return /^[+0-9*#]{3,24}$/.test(number);
}

/**
 * Default safe SIP transport used when no external SIP stack (e.g. baresip / LiveKit SIP)
 * is attached. Records session lifecycle cleanly for testing and dry runs.
 */
export class DryRunSipTransport {
  #sessions = new Map();

  async dial({ sessionId, number, displayName }) {
    const rec = { sessionId, number, displayName, state: 'active', startedAtMs: Date.now() };
    this.#sessions.set(sessionId, rec);
    return rec;
  }

  async hangup(sessionId) {
    const rec = this.#sessions.get(sessionId);
    if (!rec) return false;
    rec.state = 'ended';
    rec.endedAtMs = Date.now();
    return true;
  }
}

/**
 * SIP/VoIP Voice Call Coordinator.
 *
 * Solves stock Android's restriction on cellular audio-uplink injection:
 * - Outbound calls ALWAYS go through `phone.call_place` (`mode: 'sip'`) on `paila-bridge` first,
 *   ensuring deterministic Tier-2 Owner Approval is enforced before dialing the SIP trunk.
 * - Inbound calls from unknown numbers are tagged `source: 'untrusted'` (screening mode).
 */
export class SipVoiceCoordinator {
  #cfg;
  #bridgeClient;
  #transport;
  #sessions = new Map();

  constructor({ config = {}, bridgeClient, transport = new DryRunSipTransport() } = {}) {
    if (!bridgeClient) throw new TypeError('bridgeClient is required');
    this.#cfg = {
      enabled: Boolean(config.enabled),
      registrar: String(config.registrar || ''),
      username: String(config.username || ''),
      displayName: String(config.displayName || 'PAILA Assistant'),
      allowedAutoAnswerNumbers: new Set((config.allowedAutoAnswerNumbers || []).map(normalizePhone).filter(Boolean)),
    };
    this.#bridgeClient = bridgeClient;
    this.#transport = transport;
  }

  /**
   * Place an outbound SIP call. Always gates through `phone.call_place` on `paila-bridge`.
   */
  async placeOutboundCall(number, { source = 'trusted', approvalId = null, approvalToken = null } = {}) {
    if (!this.#cfg.enabled) {
      return { ok: false, state: 'disabled', error: 'SIP calling is disabled in config' };
    }
    const normalized = normalizePhone(number);
    if (!isValidDialTarget(normalized)) {
      return { ok: false, state: 'invalid', error: 'Invalid phone number' };
    }

    const safeSource = source === 'trusted' ? 'trusted' : 'untrusted';
    const meta = { source: safeSource };
    if (approvalId) {
      meta.approvalId = String(approvalId);
    }
    if (approvalToken) {
      meta.approvalToken = String(approvalToken);
    }

    const gateRes = await this.#bridgeClient.callTool(
      'phone.call_place',
      { number: normalized, mode: 'sip' },
      meta
    );

    if (!gateRes.ok) {
      return {
        ok: false,
        state: gateRes.approvalRequired ? 'pending_approval' : 'denied',
        approvalRequired: gateRes.approvalRequired,
        approval: gateRes.data?.approval || null,
        reason: gateRes.data?.reason || gateRes.data?.error || 'Blocked by PolicyGate',
      };
    }

    const sessionId = `sip_${crypto.randomBytes(6).toString('hex')}`;
    const dialRes = await this.#transport.dial({
      sessionId,
      number: normalized,
      registrar: this.#cfg.registrar,
      username: this.#cfg.username,
      displayName: this.#cfg.displayName,
    });

    const session = {
      sessionId,
      direction: 'outbound',
      number: normalized,
      source: safeSource,
      state: dialRes?.state || 'active',
      startedAtMs: Date.now(),
    };
    this.#sessions.set(sessionId, session);
    return { ok: true, session };
  }

  /**
   * Classify an inbound SIP call: allowlisted callers get direct assistant handling,
   * everyone else enters `untrusted` screening mode (transcribe & summarize only).
   */
  handleInboundCall({ callerNumber, callerName = '' } = {}) {
    const normalized = normalizePhone(callerNumber);
    const allowlisted = Boolean(normalized && this.#cfg.allowedAutoAnswerNumbers.has(normalized));
    const sessionId = `sip_${crypto.randomBytes(6).toString('hex')}`;
    const session = {
      sessionId,
      direction: 'inbound',
      number: normalized || 'anonymous',
      callerName: String(callerName || ''),
      // Even allowlisted external voice callers stay untrusted unless cryptographically verified
      source: 'untrusted',
      screeningMode: !allowlisted,
      autoAnswer: Boolean(this.#cfg.enabled && allowlisted),
      state: this.#cfg.enabled ? 'ringing' : 'rejected_disabled',
      startedAtMs: Date.now(),
    };
    this.#sessions.set(sessionId, session);
    return session;
  }

  async hangup(sessionId) {
    const session = this.#sessions.get(sessionId);
    if (!session) return { ok: false, error: 'Unknown sessionId' };
    if (session.state === 'ended') return { ok: true, session };
    await this.#transport.hangup(sessionId);
    session.state = 'ended';
    session.endedAtMs = Date.now();
    return { ok: true, session };
  }

  listSessions() {
    return [...this.#sessions.values()];
  }
}
