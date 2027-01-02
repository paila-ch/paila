/**
 * Adaptive PAILA Brain Heartbeat Loop.
 *
 * Connects the On-Phone Linux Brain to `paila-bridge` over localhost (or tunnel in Variant 1):
 * 1. Reads `phone.device_status` -> evaluates Pocket / Docked / Low-Power mode + battery-cap alerts.
 * 2. Ingests new notifications & SMS -> stores locally with `source: 'untrusted'` -> routes through IntelligenceRouter.
 * 3. Samples location, BLE, and NFC when power mode permits.
 * 4. Executes any router-planned tool calls (preserving untrusted taint) and relays pending Tier-2 approvals.
 */
export class BrainHeartbeat {
  #bridge;
  #memory;
  #modeController;
  #router;
  #approvalRelay;
  #voice;
  #seenNotifications = new Set();
  #seenSms = new Set();
  #lastNfcKey = null;
  #running = false;
  #timer = null;
  #loopId = 0;
  #lastTickOkAtMs = 0;
  #lastIntervalMs = 0;

  constructor({
    bridgeClient,
    memory,
    modeController,
    router,
    approvalRelay,
    voice = null,
  }) {
    if (!bridgeClient || !memory || !modeController || !router || !approvalRelay) {
      throw new TypeError('BrainHeartbeat requires bridgeClient, memory, modeController, router, and approvalRelay');
    }
    this.#bridge = bridgeClient;
    this.#memory = memory;
    this.#modeController = modeController;
    this.#router = router;
    this.#approvalRelay = approvalRelay;
    this.#voice = voice;
  }

  get lastTickOkAtMs() {
    return this.#lastTickOkAtMs;
  }

  get lastIntervalMs() {
    return this.#lastIntervalMs;
  }

  /**
   * Run one complete adaptive heartbeat cycle.
   */
  async tick() {
    const summary = {
      ts: Date.now(),
      mode: null,
      alerts: [],
      ingestedNotifications: 0,
      ingestedSms: 0,
      sensorEvents: 0,
      toolExecutions: [],
      relayedApprovals: [],
      ownerAlerts: [],
      errors: [],
    };

    // 1. Telemetry & Pocket/Docked/Low-Power evaluation
    const statusRes = await this.#bridge.callTool('phone.device_status', {}, { source: 'trusted' });
    const telemetry = statusRes.ok && statusRes.data ? statusRes.data : {};
    const modeEval = this.#modeController.evaluate(telemetry);
    summary.mode = modeEval.mode;
    summary.heartbeatIntervalMs = modeEval.heartbeatIntervalMs;
    summary.alerts = modeEval.alerts;

    if (modeEval.transitioned) {
      this.#memory.remember({
        kind: 'sensor',
        source: 'trusted',
        text: `Operating mode switched from ${modeEval.previousMode} to ${modeEval.mode} (${modeEval.reason})`,
        metadata: { batteryPct: telemetry.batteryPct, charging: telemetry.charging },
      });
    }

    // 2. Notifications ingestion (always untrusted!)
    const notifRes = await this.#bridge.callTool('phone.notifications_list', { limit: 25 }, { source: 'trusted' });
    const notifications = notifRes.ok && Array.isArray(notifRes.data?.notifications)
      ? notifRes.data.notifications
      : [];

    for (const n of notifications) {
      if (!n || !n.key) continue;
      const dedupeKey = `notif:${n.key}:${n.postTimeMs}`;
      if (this.#seenNotifications.has(dedupeKey) || this.#memory.hasDedupeKey?.(dedupeKey)) continue;
      this.#seenNotifications.add(dedupeKey);
      if (this.#seenNotifications.size > 1000) {
        const first = this.#seenNotifications.values().next().value;
        this.#seenNotifications.delete(first);
      }

      const text = `${n.title ? `${n.title}: ` : ''}${n.text || ''}`.trim();
      if (!text) continue;

      this.#memory.remember({
        kind: 'notification',
        source: 'untrusted',
        text,
        metadata: { key: n.key, packageName: n.packageName, canReply: Boolean(n.canReply) },
        dedupeKey,
      });
      summary.ingestedNotifications++;

      try {
        const routed = await this.#router.route({
          kind: 'notification',
          source: 'untrusted',
          text,
          metadata: { key: n.key, packageName: n.packageName, sender: n.title || n.packageName },
          offlineOnly: modeEval.features.offlineOnly,
        });
        await this.#applyRouteResult(routed, summary);
      } catch (err) {
        summary.errors.push({ stage: 'route', kind: 'notification', key: n.key, error: err?.message || String(err) });
      }
    }

    // 3. SMS ingestion (always untrusted!)
    const smsRes = await this.#bridge.callTool('phone.sms_list', { limit: 10 }, { source: 'trusted' });
    const messages = smsRes.ok && Array.isArray(smsRes.data?.messages) ? smsRes.data.messages : [];
    for (const m of messages) {
      if (!m || m.direction !== 'incoming' || m.id == null) continue;
      const dedupeKey = `sms:${m.id}:${m.timestampMs}`;
      if (this.#seenSms.has(dedupeKey) || this.#memory.hasDedupeKey?.(dedupeKey)) continue;
      this.#seenSms.add(dedupeKey);
      if (this.#seenSms.size > 1000) {
        const first = this.#seenSms.values().next().value;
        this.#seenSms.delete(first);
      }

      const text = String(m.body || '').trim();
      if (!text) continue;

      this.#memory.remember({
        kind: 'sms',
        source: 'untrusted',
        text: `SMS from ${m.address || 'unknown'}: ${text}`,
        metadata: { id: m.id, address: m.address, timestampMs: m.timestampMs },
        dedupeKey,
      });
      summary.ingestedSms++;

      try {
        const routed = await this.#router.route({
          kind: 'sms',
          source: 'untrusted',
          text,
          metadata: { sender: m.address || 'unknown', id: m.id },
          offlineOnly: modeEval.features.offlineOnly,
        });
        await this.#applyRouteResult(routed, summary);
      } catch (err) {
        summary.errors.push({ stage: 'route', kind: 'sms', id: m.id, error: err?.message || String(err) });
      }
    }

    // 4. Context sensors (NFC) when power mode permits
    if (modeEval.features.pollSensors) {
      const nfcRes = await this.#bridge.callTool('phone.nfc_last', {}, { source: 'trusted' });
      if (nfcRes.ok && nfcRes.data?.available && nfcRes.data.uid) {
        const nfcKey = `nfc:${nfcRes.data.uid}:${nfcRes.data.timestampMs ?? ''}`;
        if (nfcKey !== this.#lastNfcKey && !this.#memory.hasDedupeKey?.(nfcKey)) {
          this.#lastNfcKey = nfcKey;
          this.#memory.remember({
            kind: 'nfc',
            source: 'untrusted',
            text: `NFC tag tapped: ${nfcRes.data.uid}`,
            metadata: nfcRes.data,
            dedupeKey: nfcKey,
          });
          summary.sensorEvents++;
        }
      }
    }

    // 5. Pending Tier-2 approval relay
    const approvalsRes = await this.#bridge.callTool('phone.approvals_list', { onlyPending: true }, { source: 'trusted' });
    const pending = approvalsRes.ok && Array.isArray(approvalsRes.data?.approvals)
      ? approvalsRes.data.approvals
      : [];
    if (pending.length > 0) {
      summary.relayedApprovals = await this.#approvalRelay.relayPending(pending);
    }

    return summary;
  }

  /**
   * Handle an explicit owner voice/text command (trusted channel).
   */
  async handleOwnerCommand(commandText, { speakReply = false } = {}) {
    const clean = String(commandText || '').trim();
    if (!clean) return { ok: false, error: 'Empty command' };

    const offlineOnly = this.#modeController.lastTelemetry?.networkType === 'offline';
    const routed = await this.#router.route({
      kind: 'voice',
      source: 'trusted',
      text: clean,
      offlineOnly,
    });

    // Store after routing (and skip read-only recall queries) so recall never matches the active query itself.
    if (routed.intent !== 'memory_recall') {
      this.#memory.remember({
        kind: 'voice',
        source: 'trusted',
        text: clean,
      });
    }

    const executions = [];
    for (const tc of routed.toolCalls) {
      const safeSource = routed.source === 'untrusted' || tc.meta?.source === 'untrusted' ? 'untrusted' : 'trusted';
      const res = await this.#bridge.callTool(tc.name, tc.arguments, { source: safeSource });
      executions.push({ name: tc.name, ok: res.ok, approvalRequired: res.approvalRequired, data: res.data });
      if (res.approvalRequired && res.data?.approval) {
        await this.#approvalRelay.relayPending([res.data.approval]);
      }
    }

    if (speakReply && routed.replyText && this.#voice) {
      await this.#voice.speak(routed.replyText, { source: 'trusted' });
    }

    return {
      ok: true,
      tier: routed.tier,
      intent: routed.intent,
      replyText: routed.replyText,
      executions,
    };
  }

  start({ onTick = null, onError = null } = {}) {
    if (this.#running) return;
    this.#running = true;
    const loopId = ++this.#loopId;

    const scheduleNext = async () => {
      if (!this.#running || this.#loopId !== loopId) return;
      let delay = 30_000;
      try {
        const res = await this.tick();
        delay = res.heartbeatIntervalMs || delay;
        this.#lastTickOkAtMs = Date.now();
        this.#lastIntervalMs = delay;
        if (onTick) await onTick(res);
      } catch (err) {
        if (onError) {
          try {
            await onError(err);
          } catch {
            // Ignore secondary callback errors so the daemon loop stays alive.
          }
        }
      }
      if (this.#running && this.#loopId === loopId) {
        this.#timer = setTimeout(scheduleNext, delay);
        this.#timer.unref?.();
      }
    };

    scheduleNext();
  }

  stop() {
    this.#running = false;
    this.#loopId++;
    if (this.#timer) {
      clearTimeout(this.#timer);
      this.#timer = null;
    }
  }

  async #applyRouteResult(routed, summary) {
    if (routed.ownerAlert) {
      summary.ownerAlerts.push(routed.ownerAlert);
    }
    for (const tc of routed.toolCalls || []) {
      const res = await this.#bridge.callTool(tc.name, tc.arguments, { source: 'untrusted' });
      summary.toolExecutions.push({
        name: tc.name,
        source: 'untrusted',
        ok: res.ok,
        approvalRequired: res.approvalRequired,
      });
    }
  }
}
