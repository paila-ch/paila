import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFile as nodeExecFile } from 'node:child_process';
import { promisify } from 'node:util';
import { registerToolGuard } from './tool-guard.mjs';
import { PailaUpgradeManager } from './upgrade-manager.mjs';
import { runHousekeeping } from './housekeeping.mjs';
import { describeSecurityIssue, runDeviceSecurityCheck } from './security-check.mjs';
import { formatDeviceSecurityMessage } from './upgrade-messages.mjs';
import { loadCompat, checkPair } from './compat.mjs';

const execFileAsync = promisify(nodeExecFile);

const DEFAULT_INTERVAL_MS = 30 * 60 * 1000;
const SECURITY_REPEAT_MS = 24 * 60 * 60 * 1000; // an issue that comes and goes is reported once a day at most

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) return null;
    const parsed = JSON.parse(fs.readFileSync(filePath, 'utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString('hex')}`;
  try {
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, filePath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

function buildAdbEnv(baseEnv = process.env) {
  const env = {
    PATH: baseEnv.PATH || '/data/data/com.termux/files/usr/bin:/usr/bin:/bin',
    TMPDIR: baseEnv.TMPDIR || '/data/data/com.termux/files/usr/tmp',
  };
  for (const key of ['HOME', 'PREFIX', 'ANDROID_ROOT', 'ANDROID_DATA']) {
    if (baseEnv[key]) env[key] = baseEnv[key];
  }
  return env;
}

/**
 * Autonomous on-device Self-DevOps & Self-Optimization Service for PAILA.
 * Keeps hardware, OS state, local ADB, disk/logs, MCP registration, git repo,
 * and Android APK clean, up to date, and self-healed.
 */
export class PailaDevOpsService {
  #stateDir;
  #pailaHome;
  #repoRoot;
  #mcpConfigPath;
  #reportFile;
  #bridgeClient;
  #orderStore;
  #googleAccount;
  #telegramChannel;
  #backupService;
  #agyRunner;
  #upgradeManager;
  #intervalMs;
  #autoUpdate;
  #execFn;
  #fetchFn;
  #isBusyFn;
  #timer = null;
  #running = false;
  #lastReport = null;
  #bmsRebootStateFile;
  #bmsRebootDays;
  #bmsRebootHour;
  #bmsRebootTz;
  #adbEnabled;
  #adbBinPath;
  #nowFn;
  #uptimeFn;
  #modeCfg;
  #housekeepingCfg;
  #onUpgradeApplied;
  #language;
  #securityConfig;
  #securityStateFile;

  constructor({
    stateDir,
    pailaHome = '',
    repoRoot = '',
    mcpConfigPath = '',
    bridgeClient = null,
    orderStore = null,
    googleAccount = null,
    telegramChannel = null,
    backupService = null,
    agyRunner = null,
    upgradeManager = null,
    updateChannel = 'main',
    intervalMs = DEFAULT_INTERVAL_MS,
    autoUpdate = true,
    execFn = (cmd, args, opts = {}) => execFileAsync(cmd, args, { timeout: 25_000, maxBuffer: 2 * 1024 * 1024, ...opts }),
    fetchFn = fetch,
    isBusyFn = () => false,
    bmsRebootDays = 0,
    bmsRebootHour = 3,
    bmsRebootTz = 'Europe/Zurich',
    adbEnabled = false,
    adbBinPath = '/data/data/com.termux/files/usr/bin/adb',
    nowFn = () => Date.now(),
    uptimeFn = () => os.uptime(),
    modeConfig = {},
    housekeepingConfig = {},
    onUpgradeApplied = null,
    language = 'en',
    upgradeDetails = false,
    securityConfig = {},
    onNonUrgent = null,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#pailaHome = pailaHome || path.dirname(stateDir);
    this.#repoRoot = repoRoot || path.resolve(path.dirname(new URL(import.meta.url).pathname), '../..');
    this.#mcpConfigPath = mcpConfigPath;
    this.#reportFile = path.join(stateDir, 'devops-report.json');
    this.#securityStateFile = path.join(stateDir, 'security-state.json');
    this.#language = language === 'de' ? 'de' : 'en';
    this.#securityConfig = { ...securityConfig };
    this.#bmsRebootStateFile = path.join(stateDir, 'bms-reboot-state.json');
    const isNumOrNonEmptyStr = (v) => typeof v === 'number' || (typeof v === 'string' && v.trim() !== '');
    const parsedDays = isNumOrNonEmptyStr(bmsRebootDays) ? Number(bmsRebootDays) : NaN;
    this.#bmsRebootDays = Number.isFinite(parsedDays) && parsedDays > 0 ? Math.floor(parsedDays) : 0;
    const parsedHour = isNumOrNonEmptyStr(bmsRebootHour) ? Number(bmsRebootHour) : NaN;
    this.#bmsRebootHour = Number.isInteger(parsedHour) && parsedHour >= 0 && parsedHour <= 23 ? parsedHour : 3;
    this.#bmsRebootTz = String(bmsRebootTz || '').trim() || 'Europe/Zurich';
    this.#adbEnabled = Boolean(adbEnabled);
    this.#adbBinPath = String(adbBinPath || '/data/data/com.termux/files/usr/bin/adb');
    this.#nowFn = typeof nowFn === 'function' ? nowFn : () => Date.now();
    this.#uptimeFn = typeof uptimeFn === 'function' ? uptimeFn : () => os.uptime();
    this.#modeCfg = {
      batteryLowPct: Number.isFinite(modeConfig?.batteryLowPct) ? modeConfig.batteryLowPct : 20,
      batteryLowMv: Number.isFinite(modeConfig?.batteryLowMv) ? modeConfig.batteryLowMv : 3700,
      batteryHighMv: Number.isFinite(modeConfig?.batteryHighMv) ? modeConfig.batteryHighMv : 4480,
      batteryOverMaxMv: Number.isFinite(modeConfig?.batteryOverMaxMv) ? modeConfig.batteryOverMaxMv : 4550,
      batteryTempAlertC: Number.isFinite(modeConfig?.batteryTempAlertC) ? modeConfig.batteryTempAlertC : 41,
    };
    this.#housekeepingCfg = housekeepingConfig && typeof housekeepingConfig === 'object' && !Array.isArray(housekeepingConfig)
      ? { ...housekeepingConfig }
      : {};
    this.#onUpgradeApplied = typeof onUpgradeApplied === 'function' ? onUpgradeApplied : null;
    this.#bridgeClient = bridgeClient;
    this.#orderStore = orderStore;
    this.#googleAccount = googleAccount;
    this.#telegramChannel = telegramChannel;
    this.#backupService = backupService;
    this.#agyRunner = agyRunner;
    this.#intervalMs = Math.max(60_000, Number(intervalMs) || DEFAULT_INTERVAL_MS);
    this.#autoUpdate = Boolean(autoUpdate);
    this.#execFn = execFn;
    this.#fetchFn = fetchFn;
    this.#isBusyFn = isBusyFn;
    this.#upgradeManager = upgradeManager || new PailaUpgradeManager({
      stateDir: this.#stateDir,
      pailaHome: this.#pailaHome,
      repoRoot: this.#repoRoot,
      channel: updateChannel,
      agyRunner: this.#agyRunner,
      telegramChannel: this.#telegramChannel,
      execFn: this.#execFn,
      isBusyFn: this.#isBusyFn,
      language: this.#language,
      notifyDetails: upgradeDetails,
      onNonUrgent,
    });
    this.#lastReport = readJsonSafe(this.#reportFile);
  }

  getStatus() {
    return {
      ok: true,
      autoUpdate: this.#autoUpdate,
      intervalMs: this.#intervalMs,
      running: this.#running,
      upgradeState: this.#upgradeManager.getState(),
      lastReport: this.#lastReport,
    };
  }

  setOnUpgradeApplied(fn) {
    this.#onUpgradeApplied = typeof fn === 'function' ? fn : null;
  }

  start() {
    if (this.#timer) return;
    this.#timer = setInterval(() => {
      this.runCheck({ applyUpdates: this.#autoUpdate }).catch(() => {});
    }, this.#intervalMs);
    this.#timer.unref?.();
  }

  stop() {
    if (this.#timer) {
      clearInterval(this.#timer);
      this.#timer = null;
    }
  }

  async runCheck({ applyUpdates = false, forceUpgrade = false, pruneArtifacts = true } = {}) {
    if (this.#running) {
      return { ok: true, skipped: true, reason: 'DevOps check already in progress', lastReport: this.#lastReport };
    }
    this.#running = true;
    const startedAt = new Date(this.#nowFn()).toISOString();
    const actions = [];
    const warnings = [];
    const batteryWarnings = [];
    const recommendations = [];

    try {
      // 1. Hardware & Bridge health
      let bridgeOk = false;
      let bridgeApi = null;
      let deviceStatus = null;
      if (this.#bridgeClient) {
        try {
          const health = await this.#bridgeClient.health();
          bridgeOk = Boolean(health?.ok);
          if (bridgeOk) {
            bridgeApi = Number.isInteger(health?.apiLevel) && health.apiLevel >= 0 ? health.apiLevel : 0;
            const statusRes = await this.#bridgeClient.callTool('phone.device_status', {}, { source: 'trusted' });
            if (statusRes?.ok === false) {
              warnings.push(`Bridge phone.device_status failed: ${statusRes?.data?.error || 'unknown error'}`);
            }
            deviceStatus = statusRes?.data && typeof statusRes.data === 'object'
              ? statusRes.data
              : (statusRes?.batteryPct != null ? statusRes : null);
          }
        } catch (err) {
          warnings.push(`Bridge unreachable: ${err?.message || err}`);
        }
      }
      if (bridgeApi !== null) {
        try {
          const compat = loadCompat(this.#repoRoot);
          const pair = checkPair({ brain: compat, bridge: { bridgeApi, minBrainApi: 0 } });
          if (!pair.ok) {
            recommendations.push(
              pair.reason === 'app_too_old'
                ? 'PAILA Android app is too old for this Brain — update the PAILA app APK'
                : 'PAILA Brain and Android app API levels do not match — update PAILA'
            );
          }
        } catch {
          // Ignore malformed compat.json here; check-compat / upgrade gate handle it
        }
      }
      const batteryPct = Number.isFinite(deviceStatus?.batteryPct) && deviceStatus.batteryPct >= 0
        ? deviceStatus.batteryPct
        : null;
      const batteryVoltageMv = Number.isFinite(deviceStatus?.batteryVoltageMv) && deviceStatus.batteryVoltageMv > 0
        ? deviceStatus.batteryVoltageMv
        : null;
      const batteryTempC = Number.isFinite(deviceStatus?.batteryTempC)
        ? deviceStatus.batteryTempC
        : null;
      if (batteryPct !== null && batteryPct < this.#modeCfg.batteryLowPct && !deviceStatus.charging) {
        batteryWarnings.push(`Low battery (${batteryPct}%, unplugged)`);
      } else if (batteryVoltageMv !== null && batteryVoltageMv < this.#modeCfg.batteryLowMv && !deviceStatus.charging) {
        batteryWarnings.push(`Low battery voltage (${batteryVoltageMv} mV, reported ${batteryPct !== null ? `${batteryPct}%` : 'unknown'}, unplugged — possible BMS drift)`);
      }
      if (batteryVoltageMv !== null && (batteryVoltageMv > this.#modeCfg.batteryOverMaxMv || (!deviceStatus.charging && batteryVoltageMv > this.#modeCfg.batteryHighMv))) {
        batteryWarnings.push(`High battery voltage (${batteryVoltageMv} mV${deviceStatus.charging ? ', charging' : ', unplugged'})`);
      }
      if (batteryTempC !== null && batteryTempC >= this.#modeCfg.batteryTempAlertC) {
        batteryWarnings.push(`High battery temperature (${batteryTempC} °C)`);
      }
      warnings.push(...batteryWarnings);

      // 1b. Local Termux self-ADB check (only on Android Termux; needed for Android housekeeping & BMS reboot)
      const adb = await this.#checkLocalAdb();
      if (adb.reconnected) {
        actions.push('Reconnected local loopback ADB on 127.0.0.1:5555');
      }

      // 2. Tiered on-device housekeeping (logs, artifacts, tmp, state, Android ADB hygiene, low-disk cache purge)
      const housekeeping = await runHousekeeping({
        ...this.#housekeepingCfg,
        pailaHome: this.#pailaHome,
        stateDir: this.#stateDir,
        repoRoot: this.#repoRoot,
        nowFn: this.#nowFn,
        execFn: this.#execFn,
        adbEnabled: this.#adbEnabled,
        adbBinPath: this.#adbBinPath,
        adbConnected: adb.connected5555,
        prune: pruneArtifacts,
      });
      const bytesFreed = housekeeping.bytesFreed;
      actions.push(...housekeeping.actions);
      warnings.push(...housekeeping.warnings);

      // 3. Order performance & self-optimization metrics
      const orderMetrics = this.#analyzeOrders();
      if (orderMetrics.stuckRunning > 0) {
        warnings.push(`${orderMetrics.stuckRunning} order(s) stuck in running state > 10m`);
        recommendations.push('Review stuck orders or restart Brain daemon if runner is wedged');
      }
      if (orderMetrics.recentTimeoutCount >= 2) {
        recommendations.push('Multiple recent agy timeouts detected — consider checking network or switching default model');
      }

      // 4. Verify agy MCP registration & auth
      let agyStatus = null;
      if (this.#agyRunner) {
        try {
          agyStatus = await this.#agyRunner.checkAvailable();
          if (!agyStatus.installed) warnings.push('agy CLI not installed');
          if (!agyStatus.loggedIn) warnings.push('agy CLI not logged in');
        } catch {
          // ignore
        }
      }
      const mcpHealed = this.#ensureMcpRegistration();
      if (mcpHealed) actions.push('Re-registered global paila-phone MCP server in ~/.gemini/config/mcp_config.json');

      if (this.#ensureToolGuard()) actions.push('Registered agy tool guard in ~/.gemini/config/hooks.json');

      // 5. Google & Telegram health
      const google = this.#googleAccount ? this.#googleAccount.getStatus() : null;
      const telegram = this.#telegramChannel ? this.#telegramChannel.getStatus() : null;
      if (google && !google.connected) recommendations.push('Connect PAILA Google account in Settings');
      if (telegram && !telegram.paired) recommendations.push('Pair Telegram bot in Settings');

      const backupStatus = this.#backupService ? this.#backupService.getStatus() : null;
      if (backupStatus) {
        if (backupStatus.configError) {
          recommendations.push(`Backup configuration error: ${backupStatus.configError}`);
        } else if (backupStatus.enabled) {
          const maxAgeMs = 2 * (backupStatus.intervalMs || 7 * 86_400_000);
          if (!backupStatus.lastSuccessAtMs || (this.#nowFn() - backupStatus.lastSuccessAtMs) > maxAgeMs) {
            recommendations.push('Encrypted backup is overdue — verify backup status and Telegram pairing');
          }
        }
      }

      // 5b. Local security check; file permissions are repaired, the rest is reported
      const security = await runDeviceSecurityCheck({
        pailaHome: this.#pailaHome,
        stateDir: this.#stateDir,
        repoRoot: this.#repoRoot,
        execFn: this.#execFn,
        ...this.#toolGuardPaths(),
        ...this.#securityConfig,
      });
      actions.push(...security.fixed);
      // Not a warning: an open issue must not keep a healthy upgrade unverified.
      recommendations.push(...security.issues.map((i) => `Security: ${describeSecurityIssue(i)}`));

      // 6. Shadow-worktree verified upgrade with agy co-decision, rollback & boss Telegram info
      const software = await this.#upgradeManager.checkAndUpgrade({
        applyUpdates,
        force: forceUpgrade,
        deviceContext: {
          batteryPct: deviceStatus?.batteryPct ?? null,
          charging: deviceStatus?.charging ?? null,
          freeMemMb: Math.round(os.freemem() / (1024 * 1024)),
          recentTimeoutCount: orderMetrics.recentTimeoutCount,
          bridgeApi,
        },
        deviceSecurity: security,
      });
      // The message about an installed update already names the open issues.
      await this.#reportSecurityIssues(security.issues, { alreadySent: Boolean(software.updated && software.bossNotified) });
      if (software.updated) {
        actions.push(`Upgraded PAILA (${software.channel}) ${software.previousCommit} -> ${software.currentCommit} (agy: ${software.decision}, risk: ${software.risk})`);
      } else if (software.rolledBack) {
        warnings.push(`PAILA upgrade failed smoke check and was rolled back to ${software.currentCommit}`);
      } else if (software.decision === 'apply_failed' || software.decision === 'rollback_failed') {
        warnings.push(`PAILA upgrade ${software.decision}: ${software.error || software.reason}`);
      } else if (software.decision === 'defer' || software.decision === 'reject') {
        recommendations.push(`PAILA upgrade ${software.decision} (${software.targetRef}): ${software.reason}`);
      } else if (software.behind > 0) {
        recommendations.push(`PAILA repo is ${software.behind} commit(s) behind ${software.targetRef || 'origin/main'}`);
      }
      const softwareWarningsCount = warnings.length - batteryWarnings.length - housekeeping.warnings.length;
      if (!software.updated && !software.rolledBack && softwareWarningsCount === 0 && software.currentCommit) {
        this.#upgradeManager.markCurrentVerified(software.currentCommit);
      }

      const isCleanForPromotion = warnings.length === 0
        && orderMetrics.errors === 0
        && orderMetrics.stuckRunning === 0
        && !software.rolledBack;
      const stability = typeof this.#upgradeManager.evaluateStabilityNudge === 'function'
        ? await this.#upgradeManager.evaluateStabilityNudge({
            isClean: isCleanForPromotion,
            currentCommit: software.currentCommit,
          })
        : { active: false, cleanDays: 0, readyToPromote: false, nudged: false };
      if (stability.readyToPromote) {
        recommendations.push(
          `PAILA has been clean for ${stability.cleanDays} day(s) on main — run ./scripts/release.sh to cut a release/stable and switch PAILA_UPDATE_CHANNEL=stable`
        );
      }

      // 7. Periodic BMS OCV calibration reboot (opt-in, quiet hour, idle only)
      const uptimeSec = Math.round(this.#uptimeFn());
      const bmsReboot = this.#evaluateBmsReboot({ uptimeSec, adb });
      if (bmsReboot.reason === 'adb_disconnected') {
        recommendations.push(
          `Periodic BMS calibration reboot is due (uptime ${Math.floor(uptimeSec / 86400)}d >= ${this.#bmsRebootDays}d), but local ADB 127.0.0.1:5555 is disconnected`
        );
      } else if (bmsReboot.triggered) {
        actions.push(
          `Scheduled BMS OCV calibration reboot (uptime ${Math.floor(uptimeSec / 86400)}d >= ${this.#bmsRebootDays}d)`
        );
      }

      if (software.updated && !this.#onUpgradeApplied && !bmsReboot.triggered) {
        recommendations.push('Restart Brain daemon to activate the applied upgrade');
      }

      const report = {
        ok: warnings.length === 0,
        startedAt,
        finishedAt: new Date(this.#nowFn()).toISOString(),
        host: {
          platform: process.platform,
          arch: process.arch,
          uptimeSec,
          freeMemMb: Math.round(os.freemem() / (1024 * 1024)),
          totalMemMb: Math.round(os.totalmem() / (1024 * 1024)),
          load1m: Number(os.loadavg()[0].toFixed(2)),
        },
        bridgeOk,
        batteryPct: deviceStatus?.batteryPct ?? null,
        batteryVoltageMv: deviceStatus?.batteryVoltageMv ?? null,
        batteryTempC: deviceStatus?.batteryTempC ?? null,
        charging: deviceStatus?.charging ?? null,
        agy: agyStatus,
        googleConnected: Boolean(google?.connected),
        telegramPaired: Boolean(telegram?.paired),
        backup: backupStatus,
        software,
        stability,
        adb,
        bmsReboot,
        orderMetrics,
        bytesFreed,
        housekeeping,
        security,
        actions,
        warnings,
        recommendations,
      };
      this.#lastReport = report;
      writeJsonAtomic(this.#reportFile, report);
      if (bmsReboot.triggered) {
        await this.#executeBmsReboot(uptimeSec);
      } else if (software.updated && this.#onUpgradeApplied) {
        try {
          await this.#onUpgradeApplied(software);
        } catch (err) {
          const msg = err?.message || String(err);
          console.error(`[paila-devops] onUpgradeApplied callback failed: ${msg}`);
          warnings.push(`Upgrade applied (${software.currentCommit}), but restart callback failed: ${msg}`);
          report.ok = false;
          this.#lastReport = report;
          writeJsonAtomic(this.#reportFile, report);
        }
      }
      return report;
    } finally {
      this.#running = false;
    }
  }

  #analyzeOrders() {
    if (!this.#orderStore) {
      return { total: 0, done: 0, errors: 0, stuckRunning: 0, recentTimeoutCount: 0 };
    }
    const orders = this.#orderStore.listOrders({ limit: 50 });
    const now = Date.now();
    let done = 0;
    let errors = 0;
    let stuckRunning = 0;
    let recentTimeoutCount = 0;
    for (const o of orders) {
      if (o.status === 'done') done++;
      if (o.status === 'error') {
        errors++;
        if (String(o.summary || '').toLowerCase().includes('timed out')) {
          recentTimeoutCount++;
        }
      }
      if ((o.status === 'running' || o.status === 'pending') && (now - Number(o.updatedAt || 0)) > 10 * 60 * 1000) {
        stuckRunning++;
      }
    }
    return { total: orders.length, done, errors, stuckRunning, recentTimeoutCount };
  }

  #agyMcpConfigPath() {
    return this.#mcpConfigPath || process.env.PAILA_MCP_CONFIG_PATH || path.join(os.homedir(), '.gemini', 'config', 'mcp_config.json');
  }

  // Phones that update themselves never rerun bootstrap.sh, so the hook is also registered here.
  #ensureToolGuard() {
    try {
      return registerToolGuard(this.#toolGuardPaths());
    } catch {
      return false;
    }
  }

  #toolGuardPaths() {
    return {
      hooksPath: path.join(path.dirname(this.#agyMcpConfigPath()), 'hooks.json'),
      hookScript: path.join(this.#repoRoot, 'brain', 'src', 'tool-guard-hook.mjs'),
    };
  }

  /** Tell the owner once about each new issue, not again at every check. */
  async #reportSecurityIssues(issues, { alreadySent = false } = {}) {
    try {
      const now = this.#nowFn();
      const known = readJsonSafe(this.#securityStateFile)?.reported || {};
      const current = new Set(issues.map((i) => i.id));
      const reported = Object.fromEntries(Object.entries(known)
        .filter(([id, at]) => current.has(id) || now - Number(at) < SECURITY_REPEAT_MS));
      const fresh = issues.filter((i) => !(i.id in reported));
      if (fresh.length && !alreadySent) {
        const st = this.#telegramChannel?.getStatus?.();
        if (!st?.paired || !st?.ownerChatId) return;
        await this.#telegramChannel.sendMessage(st.ownerChatId, formatDeviceSecurityMessage(fresh, this.#language));
      }
      for (const { id } of fresh) reported[id] = now;
      if (JSON.stringify(reported) !== JSON.stringify(known)) writeJsonAtomic(this.#securityStateFile, { reported });
    } catch (err) {
      console.error(`[paila-devops] security notice failed: ${err?.message || err}`);
    }
  }

  #ensureMcpRegistration() {
    try {
      const cfgPath = this.#agyMcpConfigPath();
      const stdioScript = path.join(this.#repoRoot, 'bridge-client', 'src', 'mcp-stdio.mjs');
      if (!fs.existsSync(stdioScript)) return false;
      let doc = {};
      if (fs.existsSync(cfgPath)) {
        const raw = fs.readFileSync(cfgPath, 'utf8').trim();
        if (raw) {
          doc = JSON.parse(raw);
        }
      }
      if (!doc || typeof doc !== 'object' || Array.isArray(doc)) return false;
      const existing = doc.mcpServers?.['paila-phone'];
      if (
        existing
        && typeof existing === 'object'
        && existing.command === process.execPath
        && existing.args?.[0] === stdioScript
        && existing.env === undefined
      ) {
        return false;
      }
      if (!doc.mcpServers || typeof doc.mcpServers !== 'object') doc.mcpServers = {};
      doc.mcpServers['paila-phone'] = {
        command: process.execPath,
        args: [stdioScript],
      };
      writeJsonAtomic(cfgPath, doc);
      return true;
    } catch {
      return false;
    }
  }

  #getHourInTimeZone(ms) {
    try {
      const parts = new Intl.DateTimeFormat('en-GB', {
        timeZone: this.#bmsRebootTz,
        hour: '2-digit',
        hourCycle: 'h23',
      }).formatToParts(new Date(ms));
      const h = Number(parts.find((p) => p.type === 'hour')?.value);
      if (Number.isInteger(h) && h >= 0 && h <= 23) return h;
    } catch {
      // fall back to local system hour
    }
    return new Date(ms).getHours();
  }

  #evaluateBmsReboot({ uptimeSec, adb }) {
    if (this.#bmsRebootDays <= 0) return { enabled: false, triggered: false, reason: 'disabled' };
    if (!this.#adbEnabled) return { enabled: false, triggered: false, reason: 'adb_disabled' };
    const now = this.#nowFn();
    const minUptimeSec = this.#bmsRebootDays * 86_400;
    if (!Number.isFinite(uptimeSec) || uptimeSec < minUptimeSec) {
      return { enabled: true, triggered: false, reason: 'uptime_below_threshold' };
    }
    const hour = this.#getHourInTimeZone(now);
    if (hour !== this.#bmsRebootHour) return { enabled: true, triggered: false, reason: 'outside_window' };
    if (this.#isBusyFn()) return { enabled: true, triggered: false, reason: 'busy' };
    const prev = readJsonSafe(this.#bmsRebootStateFile);
    if (prev && Number.isFinite(prev.lastRebootAtMs) && (now - prev.lastRebootAtMs) < 24 * 3_600_000) {
      return { enabled: true, triggered: false, reason: 'cooldown' };
    }
    if (!adb?.connected5555) return { enabled: true, triggered: false, reason: 'adb_disconnected' };
    return { enabled: true, triggered: true, reason: 'due' };
  }

  async #executeBmsReboot(uptimeSec) {
    const now = this.#nowFn();
    const days = Math.floor(uptimeSec / 86_400);
    writeJsonAtomic(this.#bmsRebootStateFile, {
      lastRebootAtMs: now,
      lastRebootAt: new Date(now).toISOString(),
      uptimeSec,
      uptimeDays: days,
    });
    try {
      const st = this.#telegramChannel?.getStatus?.();
      if (st?.paired && st?.ownerChatId && typeof this.#telegramChannel.sendMessage === 'function') {
        await this.#telegramChannel.sendMessage(
          st.ownerChatId,
          `Rebooting PAILA for periodic BMS fuel-gauge calibration (uptime ${days}d >= ${this.#bmsRebootDays}d).`
        );
      }
    } catch {
      // best-effort notification
    }
    const env = buildAdbEnv(process.env);
    try {
      await this.#execFn(this.#adbBinPath, ['-s', '127.0.0.1:5555', 'reboot'], { env });
    } catch {
      // ignore if reboot command fails or process is terminated mid-call
    }
  }

  async #checkLocalAdb() {
    if (!this.#adbEnabled) {
      return { enabled: false, available: false, connected5555: false, reconnected: false, status: 'disabled' };
    }
    const res = { enabled: true, available: false, connected5555: false, reconnected: false };
    if (!fs.existsSync(this.#adbBinPath)) return res;
    res.available = true;
    const env = buildAdbEnv(process.env);
    try {
      const list = await this.#execFn(this.#adbBinPath, ['devices'], { env });
      if (String(list.stdout || '').includes('127.0.0.1:5555\tdevice')) {
        res.connected5555 = true;
        return res;
      }
      await this.#execFn(this.#adbBinPath, ['connect', '127.0.0.1:5555'], { env }).catch(() => {});
      const list2 = await this.#execFn(this.#adbBinPath, ['devices'], { env });
      if (String(list2.stdout || '').includes('127.0.0.1:5555\tdevice')) {
        res.connected5555 = true;
        res.reconnected = true;
      }
    } catch {
      // ignore
    }
    return res;
  }
}
