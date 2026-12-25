/**
 * Pocket vs. Docked vs. Low-Power operating mode state machine.
 * Uses phone.device_status telemetry to balance responsiveness, 24/7 battery health,
 * and thermal safety on PAILA's dedicated smartphone.
 */
export class ModeController {
  #cfg;
  #currentMode = 'pocket';
  #lastTelemetry = null;
  #highVoltChargingSince = null;
  #lowVoltageStreak = 0;
  #lowVoltageActive = false;

  constructor(modeConfig = {}) {
    this.#cfg = {
      pocketIntervalMs: modeConfig.pocketIntervalMs ?? 60_000,
      dockedIntervalMs: modeConfig.dockedIntervalMs ?? 15_000,
      lowPowerMultiplier: modeConfig.lowPowerMultiplier ?? 3,
      chargeCapAlertPct: modeConfig.chargeCapAlertPct ?? 80,
      batteryLowPct: modeConfig.batteryLowPct ?? 20,
      batteryLowMv: modeConfig.batteryLowMv ?? 3700,
      batteryLowMvSamples: Math.max(1, Math.floor(modeConfig.batteryLowMvSamples ?? 3)),
      batteryLowMvHysteresis: Math.max(0, Math.floor(modeConfig.batteryLowMvHysteresis ?? 50)),
      batteryHighMv: modeConfig.batteryHighMv ?? 4380,
      batteryOverMaxMv: modeConfig.batteryOverMaxMv ?? 4480,
      batteryHighChargingGraceMs: modeConfig.batteryHighChargingGraceMs ?? 60 * 60_000,
      batteryTempLowPowerC: modeConfig.batteryTempLowPowerC ?? 38,
      batteryTempAlertC: modeConfig.batteryTempAlertC ?? 41,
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
  evaluate(telemetry = {}, { nowMs = Date.now() } = {}) {
    const safeTelemetry = telemetry && typeof telemetry === 'object' ? telemetry : {};
    this.#lastTelemetry = safeTelemetry;
    const batteryPct = Number.isFinite(safeTelemetry.batteryPct) ? safeTelemetry.batteryPct : -1;
    const batteryVoltageMv = Number.isFinite(safeTelemetry.batteryVoltageMv) && safeTelemetry.batteryVoltageMv > 0
      ? safeTelemetry.batteryVoltageMv
      : null;
    const batteryTempC = Number.isFinite(safeTelemetry.batteryTempC) && safeTelemetry.batteryTempC > 0
      ? safeTelemetry.batteryTempC
      : null;
    const charging = Boolean(safeTelemetry.charging);
    const nearProximity = safeTelemetry.nearProximity === true;
    const thermalStatus = Number.isFinite(safeTelemetry.thermalStatus) ? safeTelemetry.thermalStatus : 0;
    const networkType = String(safeTelemetry.networkType || 'unknown');
    const now = Number.isFinite(nowMs) ? nowMs : Date.now();

    const alerts = [];
    if (charging && batteryPct >= this.#cfg.chargeCapAlertPct) {
      alerts.push({
        code: 'charge_cap_warning',
        severity: 'medium',
        message: `Dedicated phone is charging at ${batteryPct}% (>=${this.#cfg.chargeCapAlertPct}% cap); enable charge limit to prevent 24/7 battery swelling.`,
      });
    }

    const lowByPct = !charging && batteryPct >= 0 && batteryPct <= this.#cfg.batteryLowPct;
    if (charging || batteryVoltageMv === null) {
      this.#lowVoltageStreak = 0;
      this.#lowVoltageActive = false;
    } else if (this.#lowVoltageActive) {
      if (batteryVoltageMv >= this.#cfg.batteryLowMv + this.#cfg.batteryLowMvHysteresis) {
        this.#lowVoltageActive = false;
        this.#lowVoltageStreak = 0;
      }
    } else if (batteryVoltageMv < this.#cfg.batteryLowMv) {
      this.#lowVoltageStreak += 1;
      const criticalSag = batteryVoltageMv < (this.#cfg.batteryLowMv - 200);
      if (this.#lowVoltageStreak >= this.#cfg.batteryLowMvSamples || batteryPct < 0 || lowByPct || criticalSag) {
        this.#lowVoltageActive = true;
      }
    } else {
      this.#lowVoltageStreak = 0;
    }
    const lowByVoltage = this.#lowVoltageActive;
    if (lowByPct || lowByVoltage) {
      const driftNote = lowByVoltage && !lowByPct && batteryPct >= 0
        ? ` (voltage ${batteryVoltageMv} mV vs reported ${batteryPct}% — possible BMS drift)`
        : batteryPct >= 0 && batteryVoltageMv !== null
          ? ` (${batteryPct}%, ${batteryVoltageMv} mV)`
          : batteryVoltageMv !== null
            ? ` (unknown %, ${batteryVoltageMv} mV, not charging)`
            : ` (${batteryPct}%, not charging)`;
      alerts.push({
        code: 'battery_low',
        severity: 'high',
        message: `PAILA battery low${driftNote}; switching to low_power mode.`,
      });
    }

    if (batteryVoltageMv !== null && batteryVoltageMv > this.#cfg.batteryOverMaxMv) {
      alerts.push({
        code: 'battery_overvoltage',
        severity: 'high',
        message: `Battery voltage ${batteryVoltageMv} mV exceeds safe max (${this.#cfg.batteryOverMaxMv} mV).`,
      });
      if (charging) {
        if (this.#highVoltChargingSince === null || now < this.#highVoltChargingSince) {
          this.#highVoltChargingSince = now;
        }
      } else {
        this.#highVoltChargingSince = null;
      }
    } else if (batteryVoltageMv !== null && batteryVoltageMv > this.#cfg.batteryHighMv) {
      if (!charging) {
        this.#highVoltChargingSince = null;
        alerts.push({
          code: 'battery_overvoltage',
          severity: 'medium',
          message: `Battery voltage ${batteryVoltageMv} mV is above ${this.#cfg.batteryHighMv} mV while not charging.`,
        });
      } else {
        if (this.#highVoltChargingSince === null || now < this.#highVoltChargingSince) {
          this.#highVoltChargingSince = now;
        } else if (now - this.#highVoltChargingSince >= this.#cfg.batteryHighChargingGraceMs) {
          const mins = Math.round((now - this.#highVoltChargingSince) / 60_000);
          alerts.push({
            code: 'battery_overvoltage',
            severity: 'medium',
            message: `Battery charging above ${this.#cfg.batteryHighMv} mV (${batteryVoltageMv} mV) for ${mins} min.`,
          });
        }
      }
    } else {
      this.#highVoltChargingSince = null;
    }

    const thermalByHal = thermalStatus >= this.#cfg.thermalThrottleLevel;
    const thermalByTempAlert = batteryTempC !== null && batteryTempC >= this.#cfg.batteryTempAlertC;
    const thermalByTempLowPower = batteryTempC !== null && batteryTempC >= this.#cfg.batteryTempLowPowerC;
    if (thermalByHal || thermalByTempAlert) {
      const detail = thermalByTempAlert && !thermalByHal
        ? `Battery temperature ${batteryTempC.toFixed(1)} °C reached ${this.#cfg.batteryTempAlertC} °C threshold`
        : `Thermal status ${thermalStatus} reached throttle threshold`;
      alerts.push({
        code: 'thermal_throttle',
        severity: 'high',
        message: `${detail}; reducing background work.`,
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
    if (thermalByHal || thermalByTempLowPower) {
      nextMode = 'low_power';
      reason = 'thermal_protection';
    } else if (lowByPct || lowByVoltage) {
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
