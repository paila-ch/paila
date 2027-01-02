function formatBridgeOutcomeText(toolName, latest) {
  const status = String(latest?.status || '').toLowerCase();
  const result = latest?.result && typeof latest.result === 'object' ? latest.result : null;
  if (status === 'executed') {
    const detail = String(result?.text || result?.summary || result?.note || '').trim();
    return detail ? `Approved action completed (${toolName}): ${detail}` : `Approved action completed (${toolName}).`;
  }
  if (status === 'denied') {
    return `Declined: ${toolName} was not executed.`;
  }
  if (status === 'expired') {
    return `Expired: ${toolName} was not decided in time.`;
  }
  if (status === 'failed') {
    const err = String(result?.error || result?.reason || 'Execution failed').trim();
    return `Failed (${toolName}): ${err}`;
  }
  return `Outcome unknown for ${toolName}. Please check before retrying.`;
}

function isTimeoutOrNetworkError(err) {
  const msg = String(err?.message || err || '');
  return err?.name === 'AbortError' || /timeout|timed out|abort|ECONN|ENOTFOUND|EHOSTUNREACH|fetch failed/i.test(msg);
}

/**
 * Coordinates pending owner approvals across `paila-bridge`, `OrderStore`, `ApprovalRelay`,
 * and Brain-executed external actions (`paila.*`).
 *
 * Invariant: A Brain action is claimed at most once and NEVER retried after a successful claim.
 * Results are recorded as deterministic `untrusted` messages and never fed back into the LLM automatically.
 */
export class ApprovalCoordinator {
  #bridgeClient;
  #orderStore;
  #approvalRelay;
  #notifyOwner;
  #pollMs;
  #nowFn;
  #tracked = new Map();
  #timer = null;
  #polling = false;
  #stopped = false;

  constructor({
    bridgeClient,
    orderStore = null,
    approvalRelay = null,
    notifyOwner = null,
    pollMs = 3000,
    nowFn = () => Date.now(),
  } = {}) {
    if (!bridgeClient) throw new TypeError('bridgeClient is required');
    this.#bridgeClient = bridgeClient;
    this.#orderStore = orderStore;
    this.#approvalRelay = approvalRelay;
    this.#notifyOwner = notifyOwner;
    this.#pollMs = Math.max(50, Number(pollMs) || 3000);
    this.#nowFn = nowFn;
  }

  track({ approval, orderId = null, execute = null, onApprovalExecuted = null, onCleanup = null } = {}) {
    if (!approval || !approval.id) {
      throw new TypeError('approval with id is required');
    }
    if (this.#stopped) return null;
    const id = String(approval.id);
    if (this.#tracked.has(id)) {
      return this.#tracked.get(id);
    }

    const entry = {
      id,
      approval: { ...approval, status: String(approval.status || 'pending').toLowerCase() },
      toolName: String(approval.toolName || ''),
      executor: String(approval.executor || (execute ? 'brain' : 'bridge')).toLowerCase(),
      orderId: orderId ? String(orderId) : null,
      execute: typeof execute === 'function' ? execute : null,
      onApprovalExecuted: typeof onApprovalExecuted === 'function' ? onApprovalExecuted : null,
      onCleanup: typeof onCleanup === 'function' ? onCleanup : null,
      lastKnownStatus: String(approval.status || 'pending').toLowerCase(),
      claimed: false,
      completing: false,
      createdAtMs: this.#nowFn(),
      relayPromise: null,
    };
    this.#tracked.set(id, entry);

    if (entry.orderId && this.#orderStore) {
      try {
        this.#orderStore.addPendingApproval(entry.orderId, id);
      } catch {
        // Order may not exist in standalone tests
      }
    }

    if (this.#approvalRelay) {
      entry.relayPromise = Promise.resolve()
        .then(() => this.#approvalRelay.relayPending([entry.approval]))
        .catch(() => {});
    }

    this.#ensurePolling();
    return entry;
  }

  async pollOnce() {
    if (this.#stopped || this.#tracked.size === 0 || this.#polling) return [];
    this.#polling = true;
    const outcomes = [];
    try {
      const entries = [...this.#tracked.values()];
      for (const entry of entries) {
        if (!this.#tracked.has(entry.id)) continue;

        if (entry.relayPromise) {
          await entry.relayPromise;
          entry.relayPromise = null;
        }
        if (
          this.#approvalRelay &&
          entry.lastKnownStatus === 'pending' &&
          !this.#approvalRelay.hasNotified(entry.id)
        ) {
          await this.#approvalRelay.relayPending([entry.approval]).catch(() => {});
        }

        if (entry.claimed || entry.completing) {
          continue;
        }

        let latest;
        try {
          latest = await this.#bridgeClient.getApproval(entry.id);
        } catch (err) {
          const isNotFound = err?.status === 404;
          const afterYes = entry.lastKnownStatus === 'approved' || entry.lastKnownStatus === 'executing';
          if (isNotFound || afterYes || entry.toolName === 'phone.device_reboot') {
            outcomes.push(
              await this.#finalizeEntry(entry, 'unknown', {
                text: this.#unknownOutcomeText(entry, err?.message),
              })
            );
          }
          continue;
        }

        if (!latest || typeof latest !== 'object') continue;
        const status = String(latest.status || '').toLowerCase();
        entry.lastKnownStatus = status;

        if (status === 'pending') {
          continue;
        }

        if (status === 'approved') {
          if (entry.executor === 'brain' || entry.execute) {
            outcomes.push(await this.#claimAndExecuteBrain(entry));
          }
          continue;
        }

        if (status === 'executing') {
          if (entry.executor === 'brain' || entry.execute) {
            // Our claim response was lost (or someone else claimed): never execute, never wait forever.
            outcomes.push(
              await this.#finalizeEntry(entry, 'unknown', {
                text: this.#unknownOutcomeText(entry, 'claim not confirmed'),
              })
            );
          }
          continue;
        }

        if (status === 'executed' || status === 'failed' || status === 'denied' || status === 'expired') {
          outcomes.push(await this.#finalizeFromBridgeStatus(entry, latest));
        }
      }
    } finally {
      this.#polling = false;
      if (this.#tracked.size === 0) {
        this.#stopTimer();
      }
    }
    return outcomes.filter(Boolean);
  }

  async cancelForOrder(orderId) {
    const targetId = String(orderId || '').trim();
    if (!targetId) return [];
    const cancelled = [];
    for (const entry of [...this.#tracked.values()]) {
      if (entry.orderId !== targetId) continue;
      if (entry.claimed || entry.completing) continue;
      this.#tracked.delete(entry.id);
      cancelled.push(entry.id);
      await this.#bridgeClient.cancelApproval(entry.id).catch(() => {});
      try { entry.onCleanup?.(); } catch { /* ignore */ }
      if (this.#orderStore) {
        try {
          this.#orderStore.resolvePendingApproval(targetId, entry.id, { nextStatus: 'cancelled' });
        } catch {
          // Ignore missing order
        }
      }
    }
    if (this.#tracked.size === 0) {
      this.#stopTimer();
    }
    return cancelled;
  }

  trackedCount() {
    return this.#tracked.size;
  }

  stop() {
    this.#stopped = true;
    this.#stopTimer();
    this.#tracked.clear();
  }

  async #claimAndExecuteBrain(entry) {
    entry.completing = true;
    try {
      await this.#bridgeClient.claimApproval(entry.id);
    } catch (err) {
      entry.completing = false;
      if (err?.status === 409) {
        // Never execute on 409. Inspect current status if reachable to finalize terminal states.
        try {
          const latest = await this.#bridgeClient.getApproval(entry.id);
          const st = String(latest?.status || '').toLowerCase();
          if (st === 'executed' || st === 'failed' || st === 'denied' || st === 'expired') {
            return await this.#finalizeFromBridgeStatus(entry, latest);
          }
          if (st === 'executing') {
            this.#tracked.delete(entry.id);
            return await this.#finalizeEntry(entry, 'unknown', {
              text: this.#unknownOutcomeText(entry, 'Approval already claimed elsewhere'),
            });
          }
        } catch {
          // Leave pending/paused or unreachable for next poll
        }
      }
      return null;
    }

    // Claim succeeded — mark claimed immediately so it can NEVER be retried.
    entry.claimed = true;

    if (!entry.execute) {
      const result = { ok: false, error: 'No Brain executor registered' };
      await this.#bridgeClient.completeApproval(entry.id, { ok: false, result }).catch(() => {});
      return this.#finalizeEntry(entry, 'failed', {
        text: `Failed (${entry.toolName}): ${result.error}`,
      });
    }

    try {
      const execRes = await entry.execute();
      const ok = Boolean(execRes?.ok !== false);
      const detail = String(execRes?.text || execRes?.summary || '').trim();
      const resultPayload = execRes?.result && typeof execRes.result === 'object'
        ? execRes.result
        : { ok, text: detail };
      await this.#bridgeClient.completeApproval(entry.id, { ok, result: resultPayload }).catch(() => {});
      const text = detail
        ? (ok ? `Approved action completed (${entry.toolName}): ${detail}` : `Failed (${entry.toolName}): ${detail}`)
        : (ok ? `Approved action completed (${entry.toolName}).` : `Failed (${entry.toolName}).`);
      return this.#finalizeEntry(entry, ok ? 'executed' : 'failed', { text });
    } catch (err) {
      const msg = err?.message || String(err);
      const unknown = isTimeoutOrNetworkError(err);
      const finalStatus = unknown ? 'unknown' : 'failed';
      const text = unknown
        ? this.#unknownOutcomeText(entry, msg)
        : `Failed (${entry.toolName}): ${msg}`;
      await this.#bridgeClient
        .completeApproval(entry.id, { ok: false, result: { ok: false, error: text } })
        .catch(() => {});
      return this.#finalizeEntry(entry, finalStatus, { text });
    }
  }

  async #finalizeFromBridgeStatus(entry, latest) {
    const status = String(latest.status || '').toLowerCase();
    let finalStatus = status;
    let text = formatBridgeOutcomeText(entry.toolName, latest);

    if (status === 'executed' && entry.onApprovalExecuted) {
      try {
        const hookRes = await entry.onApprovalExecuted(latest);
        if (hookRes?.text) {
          text = String(hookRes.text);
        }
      } catch (err) {
        finalStatus = 'failed';
        text = `Failed (${entry.toolName}): ${err?.message || err}`;
      }
    }

    return this.#finalizeEntry(entry, finalStatus, { text });
  }

  async #finalizeEntry(entry, finalStatus, { text }) {
    this.#tracked.delete(entry.id);
    if (this.#tracked.size === 0) {
      this.#stopTimer();
    }
    try { entry.onCleanup?.(); } catch { /* ignore */ }

    const ok = finalStatus === 'executed';
    const stepLabelMap = {
      executed: `Approved action completed: ${entry.toolName}`,
      denied: `Approval declined: ${entry.toolName}`,
      expired: `Approval expired: ${entry.toolName}`,
      failed: `Approved action failed: ${entry.toolName}`,
      unknown: `Approval outcome unknown: ${entry.toolName}`,
    };
    const stepLabel = stepLabelMap[finalStatus] || `Approval ${finalStatus}: ${entry.toolName}`;

    if (entry.orderId && this.#orderStore) {
      try {
        this.#orderStore.addStep(entry.orderId, { label: stepLabel, ok });
        this.#orderStore.appendMessage(entry.orderId, {
          role: 'assistant',
          text,
          untrusted: true,
        });
        const nextStatus = finalStatus === 'failed' || finalStatus === 'expired' || finalStatus === 'unknown'
          ? 'error'
          : 'done';
        this.#orderStore.resolvePendingApproval(entry.orderId, entry.id, {
          nextStatus,
          summary: text,
        });
      } catch {
        // Ignore if order was deleted/trimmed
      }
    }

    if (this.#notifyOwner) {
      try {
        await this.#notifyOwner(text, {
          approvalId: entry.id,
          orderId: entry.orderId,
          status: finalStatus,
          toolName: entry.toolName,
        });
      } catch {
        // Notification errors must not break coordination
      }
    }

    return {
      approvalId: entry.id,
      orderId: entry.orderId,
      toolName: entry.toolName,
      status: finalStatus,
      ok,
      text,
    };
  }

  #unknownOutcomeText(entry, reason = '') {
    const suffix = reason ? ` (${reason})` : '';
    return `Outcome unknown for ${entry.toolName}${suffix}. Please check before retrying.`;
  }

  #ensurePolling() {
    if (this.#stopped || this.#timer || this.#tracked.size === 0) return;
    this.#timer = setInterval(() => {
      this.pollOnce().catch(() => {});
    }, this.#pollMs);
    this.#timer.unref?.();
  }

  #stopTimer() {
    if (this.#timer) {
      clearInterval(this.#timer);
      this.#timer = null;
    }
  }
}
