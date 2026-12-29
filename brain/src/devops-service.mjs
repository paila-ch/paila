import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFile as nodeExecFile } from 'node:child_process';
import { promisify } from 'node:util';
import { registerToolGuard } from './tool-guard.mjs';
import { PailaUpgradeManager } from './upgrade-manager.mjs';

const execFileAsync = promisify(nodeExecFile);

const DEFAULT_INTERVAL_MS = 30 * 60 * 1000;
const MAX_LOG_BYTES = 1024 * 1024;
const KEEP_LOG_BYTES = 512 * 1024;
const MAX_ARTIFACT_AGE_MS = 7 * 24 * 60 * 60 * 1000;
const MAX_ARTIFACT_DIR_BYTES = 100 * 1024 * 1024;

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
  #adbBinPath;
  #nowFn;
  #uptimeFn;
  #modeCfg;
  #onUpgradeApplied;

  constructor({
    stateDir,
    pailaHome = '',
    repoRoot = '',
    mcpConfigPath = '',
    bridgeClient = null,
    orderStore = null,
    googleAccount = null,
    telegramChannel = null,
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
    adbBinPath = '/data/data/com.termux/files/usr/bin/adb',
    nowFn = () => Date.now(),
    uptimeFn = () => os.uptime(),
    modeConfig = {},
    onUpgradeApplied = null,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#pailaHome = pailaHome || path.dirname(stateDir);
    this.#repoRoot = repoRoot || path.resolve(path.dirname(new URL(import.meta.url).pathname), '../..');
    this.#mcpConfigPath = mcpConfigPath;
    this.#reportFile = path.join(stateDir, 'devops-report.json');
    this.#bmsRebootStateFile = path.join(stateDir, 'bms-reboot-state.json');
    const isNumOrNonEmptyStr = (v) => typeof v === 'number' || (typeof v === 'string' && v.trim() !== '');
    const parsedDays = isNumOrNonEmptyStr(bmsRebootDays) ? Number(bmsRebootDays) : NaN;
    this.#bmsRebootDays = Number.isFinite(parsedDays) && parsedDays > 0 ? Math.floor(parsedDays) : 0;
    const parsedHour = isNumOrNonEmptyStr(bmsRebootHour) ? Number(bmsRebootHour) : NaN;
    this.#bmsRebootHour = Number.isInteger(parsedHour) && parsedHour >= 0 && parsedHour <= 23 ? parsedHour : 3;
    this.#bmsRebootTz = String(bmsRebootTz || '').trim() || 'Europe/Zurich';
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
    this.#onUpgradeApplied = typeof onUpgradeApplied === 'function' ? onUpgradeApplied : null;
    this.#bridgeClient = bridgeClient;
    this.#orderStore = orderStore;
    this.#googleAccount = googleAccount;
    this.#telegramChannel = telegramChannel;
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
      let deviceStatus = null;
      if (this.#bridgeClient) {
        try {
          const health = await this.#bridgeClient.health();
          bridgeOk = Boolean(health?.ok);
          if (bridgeOk) {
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

      // 2. Disk hygiene & log rotation
      let bytesFreed = 0;
      if (pruneArtifacts) {
        bytesFreed += this.#pruneDir(path.join(this.#pailaHome, 'captures'));
        bytesFreed += this.#pruneDir(path.join(this.#pailaHome, 'uploads'));
        bytesFreed += this.#rotateLog(path.join(this.#pailaHome, 'logs', 'brain.log'));
        if (bytesFreed > 0) {
          actions.push(`Freed ${Math.round(bytesFreed / 1024)} KB of old captures/uploads/logs`);
        }
      }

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

      // 6. Shadow-worktree verified upgrade with agy co-decision, rollback & boss Telegram info
      const software = await this.#upgradeManager.checkAndUpgrade({
        applyUpdates,
        force: forceUpgrade,
        deviceContext: {
          batteryPct: deviceStatus?.batteryPct ?? null,
          charging: deviceStatus?.charging ?? null,
          freeMemMb: Math.round(os.freemem() / (1024 * 1024)),
          recentTimeoutCount: orderMetrics.recentTimeoutCount,
        },
      });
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
      const softwareWarningsCount = warnings.length - batteryWarnings.length;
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

      // 7. Local Termux self-ADB check (only on Android Termux)
      const adb = await this.#checkLocalAdb();
      if (adb.reconnected) {
        actions.push('Reconnected local loopback ADB on 127.0.0.1:5555');
      }

      // 8. Periodic BMS OCV calibration reboot (opt-in, quiet hour, idle only)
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
        software,
        stability,
        adb,
        bmsReboot,
        orderMetrics,
        bytesFreed,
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

  #pruneDir(dirPath) {
    if (!fs.existsSync(dirPath)) return 0;
    let freed = 0;
    try {
      const now = Date.now();
      const entries = fs.readdirSync(dirPath)
        .map((name) => {
          const full = path.join(dirPath, name);
          try {
            const st = fs.lstatSync(full);
            return st.isFile() ? { full, size: st.size, mtimeMs: st.mtimeMs } : null;
          } catch {
            return null;
          }
        })
        .filter(Boolean)
        .sort((a, b) => a.mtimeMs - b.mtimeMs);

      let totalSize = entries.reduce((sum, e) => sum + e.size, 0);
      for (const item of entries) {
        const tooOld = (now - item.mtimeMs) > MAX_ARTIFACT_AGE_MS;
        const overQuota = totalSize > MAX_ARTIFACT_DIR_BYTES;
        if (tooOld || overQuota) {
          try {
            fs.unlinkSync(item.full);
            freed += item.size;
            totalSize -= item.size;
          } catch {
            // ignore
          }
        }
      }
    } catch {
      // ignore
    }
    return freed;
  }

  #rotateLog(logPath) {
    try {
      if (!fs.existsSync(logPath)) return 0;
      const st = fs.statSync(logPath);
      if (st.size <= MAX_LOG_BYTES) return 0;
      const tail = Buffer.alloc(KEEP_LOG_BYTES);
      const fd = fs.openSync(logPath, 'r');
      let readBytes = 0;
      try {
        while (readBytes < KEEP_LOG_BYTES) {
          const n = fs.readSync(fd, tail, readBytes, KEEP_LOG_BYTES - readBytes, st.size - KEEP_LOG_BYTES + readBytes);
          if (n <= 0) break;
          readBytes += n;
        }
      } finally {
        fs.closeSync(fd);
      }
      fs.writeFileSync(logPath, readBytes === KEEP_LOG_BYTES ? tail : tail.subarray(0, readBytes));
      return st.size - readBytes;
    } catch {
      return 0;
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
      return registerToolGuard({
        hooksPath: path.join(path.dirname(this.#agyMcpConfigPath()), 'hooks.json'),
        hookScript: path.join(this.#repoRoot, 'brain', 'src', 'tool-guard-hook.mjs'),
      });
    } catch {
      return false;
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
      if (doc.mcpServers?.['paila-phone']?.args?.[0] === stdioScript) return false;
      if (!doc.mcpServers || typeof doc.mcpServers !== 'object') doc.mcpServers = {};
      doc.mcpServers['paila-phone'] = {
        command: process.execPath,
        args: [stdioScript],
        env: { PAILA_ENV_FILE: path.join(this.#pailaHome, 'paila.env') },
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
    const env = { ...process.env, TMPDIR: process.env.TMPDIR || '/data/data/com.termux/files/usr/tmp' };
    try {
      await this.#execFn(this.#adbBinPath, ['-s', '127.0.0.1:5555', 'reboot'], { env });
    } catch {
      // ignore if reboot command fails or process is terminated mid-call
    }
  }

  async #checkLocalAdb() {
    const res = { available: false, connected5555: false, reconnected: false };
    if (!fs.existsSync(this.#adbBinPath)) return res;
    res.available = true;
    const env = { ...process.env, TMPDIR: process.env.TMPDIR || '/data/data/com.termux/files/usr/tmp' };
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
