/**
 * Pocket vs. Docked vs. Low-Power operating mode state machine.
 * Uses phone.device_status telemetry to balance responsiveness, 24/7 battery health,
 * and thermal safety on PAILA's dedicated smartphone.
 */
export class ModeController {
  #cfg;
  #currentMode = 'pocket';
  #lastTelemetry = null;

  constructor(modeConfig = {}) {
    this.#cfg = {
      pocketIntervalMs: modeConfig.pocketIntervalMs ?? 60_000,
      dockedIntervalMs: modeConfig.dockedIntervalMs ?? 15_000,
      lowPowerMultiplier: modeConfig.lowPowerMultiplier ?? 3,
      chargeCapAlertPct: modeConfig.chargeCapAlertPct ?? 80,
      batteryLowPct: modeConfig.batteryLowPct ?? 20,
      thermalThrottleLevel: modeConfig.thermalThrottleLevel ?? 3,
    };
  }

  get mode() {
    return this.#currentMode;
  }

  get lastTelemetry() {
    return this.#lastTelemetry;
  }

  /**
   * Evaluate latest `phone.device_status` telemetry and compute mode, heartbeat interval,
   * active feature flags, and operational alerts.
   */
  evaluate(telemetry = {}) {
    const safeTelemetry = telemetry && typeof telemetry === 'object' ? telemetry : {};
    this.#lastTelemetry = safeTelemetry;
    const batteryPct = Number.isFinite(safeTelemetry.batteryPct) ? safeTelemetry.batteryPct : -1;
    const charging = Boolean(safeTelemetry.charging);
    const nearProximity = safeTelemetry.nearProximity === true;
    const thermalStatus = Number.isFinite(safeTelemetry.thermalStatus) ? safeTelemetry.thermalStatus : 0;
    const networkType = String(safeTelemetry.networkType || 'unknown');

    const alerts = [];
    if (charging && batteryPct >= this.#cfg.chargeCapAlertPct) {
      alerts.push({
        code: 'charge_cap_warning',
        severity: 'medium',
        message: `Dedicated phone is charging at ${batteryPct}% (>=${this.#cfg.chargeCapAlertPct}% cap); enable charge limit to prevent 24/7 battery swelling.`,
      });
    }
    if (!charging && batteryPct >= 0 && batteryPct <= this.#cfg.batteryLowPct) {
      alerts.push({
        code: 'battery_low',
        severity: 'high',
        message: `PAILA battery low (${batteryPct}%, not charging); switching to low_power mode.`,
      });
    }
    if (thermalStatus >= this.#cfg.thermalThrottleLevel) {
      alerts.push({
        code: 'thermal_throttle',
        severity: 'high',
        message: `Thermal status ${thermalStatus} reached throttle threshold; reducing background work.`,
      });
    }
    if (networkType === 'offline') {
      alerts.push({
        code: 'offline_edge_only',
        severity: 'info',
        message: 'Phone is offline; operating in Edge Tier-0 local-only mode.',
      });
    }

    let nextMode = 'pocket';
    let reason = 'on_battery_mobile';
    if (thermalStatus >= this.#cfg.thermalThrottleLevel) {
      nextMode = 'low_power';
      reason = 'thermal_protection';
    } else if (!charging && batteryPct >= 0 && batteryPct <= this.#cfg.batteryLowPct) {
      nextMode = 'low_power';
      reason = 'battery_conservation';
    } else if (charging && !nearProximity) {
      nextMode = 'docked';
      reason = 'charging_on_desk';
    } else if (nearProximity) {
      nextMode = 'pocket';
      reason = 'in_pocket_proximity';
    }

    const previousMode = this.#currentMode;
    this.#currentMode = nextMode;

    const heartbeatIntervalMs = nextMode === 'docked'
      ? this.#cfg.dockedIntervalMs
      : nextMode === 'low_power'
        ? this.#cfg.pocketIntervalMs * this.#cfg.lowPowerMultiplier
        : this.#cfg.pocketIntervalMs;

    const features = {
      pollSensors: nextMode !== 'low_power',
      pollBleAndNfc: nextMode !== 'low_power',
      ambientDeskTts: nextMode === 'docked',
      visionCaptureReady: nextMode === 'docked',
      offlineOnly: networkType === 'offline',
    };

    return {
      mode: nextMode,
      previousMode,
      transitioned: previousMode !== nextMode,
      reason,
      heartbeatIntervalMs,
      features,
      alerts,
    };
  }
}
