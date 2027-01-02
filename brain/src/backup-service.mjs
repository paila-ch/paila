import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import {
  BACKUP_STATE_FILES,
  openWithContentKey,
  sealBackup,
  validatePublicKey,
} from './backup-format.mjs';
import { OrderStore } from './order-store.mjs';
import { ProposalStore } from './proposal-store.mjs';
import { LocalMemoryStore } from './memory-store.mjs';
import { UiProfileStore } from './ui-profile-store.mjs';

const DEFAULT_INTERVAL_MS = 7 * 24 * 60 * 60 * 1000;
const HOURLY_CHECK_MS = 60 * 60 * 1000;
const MAX_LOCAL_BACKUPS = 2;
const BACKUP_FILE_RE = /^paila-.*\.pailabk$/;

const ALLOWED_ENV_KEY_RE = /^(?:(?:PAILA_|TOLINO_)[A-Z0-9_]+|DERBUND_REFRESH_TOKEN)$/;
const KEEP_TARGET_ENV_KEYS = new Set([
  'PAILA_BRIDGE_TOKEN',
  'PAILA_BRIDGE_URL',
  'PAILA_OWNER_TOKEN',
  'PAILA_HOME',
  'PAILA_STATE_DIR',
  'PAILA_ENV_FILE',
  'PAILA_CONFIG_PATH',
  'PAILA_AGY_BIN',
  'PAILA_AGY_SKIP_PERMISSIONS',
  'PAILA_ACTIVE_SKILLS_DIR',
  'PAILA_CAPTURES_DIR',
  'PAILA_COMPANION_URL',
  'PAILA_MCP_CONFIG_PATH',
  'PAILA_MCP_SOURCE',
]);

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) return null;
    const parsed = JSON.parse(fs.readFileSync(filePath, 'utf8'));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function writeFileAtomic(filePath, data, { encoding = null, mode = 0o600 } = {}) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
  try {
    if (encoding) {
      fs.writeFileSync(tmp, data, { encoding, mode });
    } else {
      fs.writeFileSync(tmp, data, { mode });
    }
    fs.renameSync(tmp, filePath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

function formatBackupTimestamp(ms) {
  const d = new Date(ms);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getUTCFullYear()}${pad(d.getUTCMonth() + 1)}${pad(d.getUTCDate())}-${pad(d.getUTCHours())}${pad(d.getUTCMinutes())}`;
}

function readRegularFileStrict(fullPath, logicalPath) {
  let lst;
  try {
    lst = fs.lstatSync(fullPath);
  } catch (err) {
    if (err?.code === 'ENOENT') return null;
    throw err;
  }
  if (lst.isSymbolicLink()) {
    throw new Error(`Refusing symlinked backup source: ${logicalPath}`);
  }
  if (!lst.isFile()) {
    throw new Error(`Refusing non-regular backup source: ${logicalPath}`);
  }
  return fs.readFileSync(fullPath);
}

export function collectBackupFiles({ stateDir, envFile = '', configPath = process.env.PAILA_CONFIG_PATH || '' } = {}) {
  if (!stateDir) throw new TypeError('stateDir is required');
  const files = [];
  const skipped = [];

  if (configPath && String(configPath).trim()) {
    skipped.push(`PAILA_CONFIG_PATH (${path.basename(String(configPath).trim())}) is not backed up`);
  }

  const effectiveEnv = envFile || path.join(path.dirname(stateDir), 'paila.env');
  const envData = readRegularFileStrict(effectiveEnv, 'env/paila.env');
  if (envData !== null) {
    files.push({ path: 'env/paila.env', data: envData });
  } else {
    skipped.push('env/paila.env (missing)');
  }

  for (const name of BACKUP_STATE_FILES) {
    const logicalPath = `state/${name}`;
    const fullPath = path.join(stateDir, name);
    const data = readRegularFileStrict(fullPath, logicalPath);
    if (data !== null) {
      files.push({ path: logicalPath, data });
    } else {
      skipped.push(`${logicalPath} (missing)`);
    }
  }

  return { files, skipped };
}

export function validateRestoredFiles(files) {
  if (!Array.isArray(files)) {
    return { ok: false, counts: { files: 0, orders: 0, proposals: 0, memory: 0 }, errors: ['files must be an array'] };
  }
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-bk-val-'));
  const stateDir = path.join(tmpRoot, 'state');
  const envDir = path.join(tmpRoot, 'env');
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
  fs.mkdirSync(envDir, { recursive: true, mode: 0o700 });

  const errors = [];
  const counts = { files: files.length, orders: 0, proposals: 0, memory: 0 };

  try {
    let ordersRawCount = null;
    let hasOrders = false;
    let hasProposals = false;
    let hasMemory = false;
    let hasUiProfile = false;
    let memoryNonEmptyLines = [];

    for (const f of files) {
      if (!f || typeof f !== 'object' || typeof f.path !== 'string') {
        errors.push('Invalid file entry');
        continue;
      }
      const dataBuf = Buffer.isBuffer(f.data)
        ? f.data
        : (f.data instanceof Uint8Array ? Buffer.from(f.data) : null);
      if (!dataBuf) {
        errors.push(`Missing data for ${f.path}`);
        continue;
      }
      let targetPath = '';
      if (f.path === 'env/paila.env') {
        targetPath = path.join(envDir, 'paila.env');
      } else if (f.path.startsWith('state/')) {
        const name = f.path.slice('state/'.length);
        if (!BACKUP_STATE_FILES.includes(name)) {
          errors.push(`Unknown state file: ${f.path}`);
          continue;
        }
        targetPath = path.join(stateDir, name);
      } else {
        errors.push(`Unknown backup path: ${f.path}`);
        continue;
      }
      fs.writeFileSync(targetPath, dataBuf, { mode: 0o600 });

      if (f.path.endsWith('.json')) {
        try {
          const parsed = JSON.parse(dataBuf.toString('utf8'));
          if (!parsed || typeof parsed !== 'object') {
            errors.push(`Invalid JSON object in ${f.path}`);
            continue;
          }
          if (f.path === 'state/orders.json') {
            hasOrders = true;
            const list = Array.isArray(parsed)
              ? parsed
              : (Array.isArray(parsed.orders) ? parsed.orders : null);
            if (!list) {
              errors.push('Invalid structure in state/orders.json');
            } else {
              ordersRawCount = list.length;
            }
          } else if (f.path === 'state/proposals.json') {
            hasProposals = true;
            const list = Array.isArray(parsed)
              ? parsed
              : (Array.isArray(parsed.proposals) ? parsed.proposals : null);
            if (!list) {
              errors.push('Invalid structure in state/proposals.json');
            }
          } else if (f.path === 'state/ui-profile.json') {
            hasUiProfile = true;
          }
        } catch {
          errors.push(`Corrupt JSON in ${f.path}`);
        }
      } else if (f.path === 'state/memory.jsonl') {
        hasMemory = true;
        memoryNonEmptyLines = dataBuf
          .toString('utf8')
          .split('\n')
          .map((l) => l.trim())
          .filter(Boolean);
      }
    }

    if (hasOrders && ordersRawCount !== null) {
      try {
        const orderStore = new OrderStore({ stateDir, maxOrders: Math.max(100, ordersRawCount + 10) }).load();
        const loadedOrders = orderStore.listOrders({ limit: Math.max(100, ordersRawCount + 10) });
        counts.orders = loadedOrders.length;
        if (loadedOrders.length !== ordersRawCount) {
          errors.push(`Order count mismatch: source has ${ordersRawCount}, loaded ${loadedOrders.length}`);
        }
      } catch (err) {
        errors.push(`OrderStore failed to load: ${err?.message || err}`);
      }
    }

    if (hasProposals) {
      try {
        const propStore = new ProposalStore({ stateDir, maxProposals: 10_000 }).load();
        counts.proposals = propStore.listProposals({ limit: 10_000 }).length;
      } catch (err) {
        errors.push(`ProposalStore failed to load: ${err?.message || err}`);
      }
    }

    if (hasMemory) {
      try {
        let brokenEarly = 0;
        let brokenLast = 0;
        for (let i = 0; i < memoryNonEmptyLines.length; i += 1) {
          let valid = false;
          try {
            const obj = JSON.parse(memoryNonEmptyLines[i]);
            valid = Boolean(obj && typeof obj === 'object' && !Array.isArray(obj) && typeof obj.text === 'string');
          } catch {
            valid = false;
          }
          if (!valid) {
            if (i === memoryNonEmptyLines.length - 1) brokenLast += 1;
            else brokenEarly += 1;
          }
        }
        if (brokenEarly > 0) {
          errors.push(`Corrupt non-final line(s) in state/memory.jsonl (${brokenEarly})`);
        }
        const memStore = new LocalMemoryStore({
          stateDir,
          maxEntries: Math.max(5_000, memoryNonEmptyLines.length + 10),
        }).load();
        if (memStore.corruptLinesSkipped > 1 || (memStore.corruptLinesSkipped === 1 && brokenLast !== 1)) {
          errors.push(`Unexpected corrupt lines in state/memory.jsonl (${memStore.corruptLinesSkipped})`);
        }
        counts.memory = memStore.count();
        const expectedMemory = memoryNonEmptyLines.length - brokenEarly - brokenLast;
        if (counts.memory !== expectedMemory) {
          errors.push(`Memory count mismatch: expected ${expectedMemory}, loaded ${counts.memory}`);
        }
      } catch (err) {
        errors.push(`LocalMemoryStore failed to load: ${err?.message || err}`);
      }
    }

    if (hasUiProfile) {
      try {
        new UiProfileStore({ stateDir }).load().getProfile();
      } catch (err) {
        errors.push(`UiProfileStore failed to load: ${err?.message || err}`);
      }
    }
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }

  return { ok: errors.length === 0, counts, errors };
}

function parseEnvEntries(text) {
  const entries = [];
  for (const rawLine of String(text || '').split('\n')) {
    const line = rawLine.replace(/\r$/, '');
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const withoutExport = trimmed.startsWith('export ')
      ? trimmed.slice('export '.length).trimStart()
      : trimmed;
    const eq = withoutExport.indexOf('=');
    if (eq <= 0) continue;
    const key = withoutExport.slice(0, eq).trim();
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
    let val = withoutExport.slice(eq + 1);
    if (
      (val.startsWith('"') && val.endsWith('"') && val.length >= 2)
      || (val.startsWith("'") && val.endsWith("'") && val.length >= 2)
    ) {
      val = val.slice(1, -1);
    }
    entries.push({ key, val });
  }
  return entries;
}

function formatEnvValue(val) {
  const clean = String(val ?? '').replace(/[\r\n\u0000]/g, '');
  if (/^[A-Za-z0-9_./:@,+-]*$/.test(clean)) return clean;
  // run-brain.sh strips only the outer quotes, so inner quotes must stay unescaped.
  return `'${clean}'`;
}

function mergeEnvContent(targetText, backupText) {
  const targetEntries = parseEnvEntries(targetText);
  const backupEntries = parseEnvEntries(backupText);
  const merged = new Map();
  const skippedEnvKeys = [];

  for (const { key, val } of targetEntries) {
    merged.set(key, val);
  }
  for (const { key, val } of backupEntries) {
    if (!ALLOWED_ENV_KEY_RE.test(key) || KEEP_TARGET_ENV_KEYS.has(key)) {
      if (!skippedEnvKeys.includes(key)) skippedEnvKeys.push(key);
      continue;
    }
    merged.set(key, val);
  }

  const lines = [];
  for (const [key, val] of merged.entries()) {
    lines.push(`${key}=${formatEnvValue(val)}`);
  }
  return {
    content: lines.join('\n') + (lines.length ? '\n' : ''),
    skippedEnvKeys,
  };
}

function extractBotIdFromTelegramJson(files) {
  const tg = files.find((f) => f.path === 'state/telegram.json');
  if (!tg) return '';
  try {
    const parsed = JSON.parse(tg.data.toString('utf8'));
    if (parsed?.botId) return String(parsed.botId).trim();
    const m = String(parsed?.botToken || '').trim().match(/^(\d+):/);
    return m ? m[1] : '';
  } catch {
    return '';
  }
}

export function applyRestore({
  files,
  pailaHome,
  stateDir,
  envFile = '',
  nowFn = Date.now,
  renameFn = fs.renameSync,
} = {}) {
  if (!Array.isArray(files)) throw new TypeError('files must be an array');
  if (!stateDir) throw new TypeError('stateDir is required');
  const resolvedHome = pailaHome || path.dirname(stateDir);
  const resolvedEnvFile = envFile || path.join(resolvedHome, 'paila.env');
  const now = Number(nowFn()) || Date.now();
  const safetyDir = path.join(resolvedHome, `before-restore-${now}`);

  fs.mkdirSync(resolvedHome, { recursive: true, mode: 0o700 });
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
  fs.mkdirSync(path.dirname(resolvedEnvFile), { recursive: true, mode: 0o700 });
  fs.mkdirSync(safetyDir, { recursive: true, mode: 0o700 });

  const targets = [];
  const restored = [];
  let skippedEnvKeys = [];

  for (const f of files) {
    if (!f || typeof f !== 'object' || typeof f.path !== 'string') continue;
    const dataBuf = Buffer.isBuffer(f.data)
      ? f.data
      : (f.data instanceof Uint8Array ? Buffer.from(f.data) : null);
    if (!dataBuf) throw new TypeError(`Missing buffer for ${f.path}`);

    if (f.path === 'env/paila.env') {
      const targetText = fs.existsSync(resolvedEnvFile) ? fs.readFileSync(resolvedEnvFile, 'utf8') : '';
      const merged = mergeEnvContent(targetText, dataBuf.toString('utf8'));
      skippedEnvKeys = merged.skippedEnvKeys;
      targets.push({
        logicalPath: f.path,
        destPath: resolvedEnvFile,
        safetyPath: path.join(safetyDir, 'paila.env'),
        data: Buffer.from(merged.content, 'utf8'),
      });
      restored.push(f.path);
    } else if (f.path.startsWith('state/')) {
      const name = f.path.slice('state/'.length);
      if (!BACKUP_STATE_FILES.includes(name)) {
        throw new Error(`Refusing unknown state file during restore: ${f.path}`);
      }
      targets.push({
        logicalPath: f.path,
        destPath: path.join(stateDir, name),
        safetyPath: path.join(safetyDir, 'state', name),
        data: dataBuf,
      });
      restored.push(f.path);
    }
  }

  // Always write a fresh telegram-updates.json with ignoreBeforeMs = now.
  const botId = extractBotIdFromTelegramJson(files);
  const updatesPayload = Buffer.from(JSON.stringify({
    v: 1,
    botId,
    ignoreBeforeMs: now,
    updates: [],
  }, null, 2) + '\n', 'utf8');
  targets.push({
    logicalPath: 'state/telegram-updates.json',
    destPath: path.join(stateDir, 'telegram-updates.json'),
    safetyPath: path.join(safetyDir, 'state', 'telegram-updates.json'),
    data: updatesPayload,
  });

  // Also quarantine any existing gmail-channel.json so old unread mail does not run.
  const extraMovePaths = [];
  const existingGmailState = path.join(stateDir, 'gmail-channel.json');
  if (fs.existsSync(existingGmailState)) {
    extraMovePaths.push({
      destPath: existingGmailState,
      safetyPath: path.join(safetyDir, 'state', 'gmail-channel.json'),
    });
  }

  const staged = [];
  const movedToSafety = [];
  const placed = [];

  try {
    for (const item of targets) {
      const stagePath = `${item.destPath}.restore-stage.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
      fs.writeFileSync(stagePath, item.data, { mode: 0o600 });
      staged.push({ stagePath, destPath: item.destPath });
    }

    const toMove = [
      ...targets.map((t) => ({ destPath: t.destPath, safetyPath: t.safetyPath })),
      ...extraMovePaths,
    ];
    for (const item of toMove) {
      if (!fs.existsSync(item.destPath)) continue;
      fs.mkdirSync(path.dirname(item.safetyPath), { recursive: true, mode: 0o700 });
      fs.renameSync(item.destPath, item.safetyPath);
      movedToSafety.push(item);
    }

    for (const item of staged) {
      renameFn(item.stagePath, item.destPath);
      placed.push(item.destPath);
    }
  } catch (err) {
    for (const p of placed) {
      try { fs.unlinkSync(p); } catch { /* best effort */ }
    }
    for (const s of staged) {
      try { fs.unlinkSync(s.stagePath); } catch { /* best effort */ }
    }
    for (const m of movedToSafety.reverse()) {
      try {
        if (fs.existsSync(m.safetyPath)) {
          fs.renameSync(m.safetyPath, m.destPath);
        }
      } catch {
        // best effort rollback
      }
    }
    throw err;
  }

  return { restored, skippedEnvKeys, safetyDir };
}

export class BackupService {
  #stateDir;
  #pailaHome;
  #envFile;
  #publicKey;
  #intervalMs;
  #telegramChannel;
  #isBusyFn;
  #nowFn;
  #stateFile;
  #backupsDir;
  #configError;
  #enabled;
  #state;
  #timer = null;
  #runPromise = null;
  #running = false;

  constructor({
    stateDir,
    pailaHome = '',
    envFile = '',
    publicKey = '',
    intervalMs = DEFAULT_INTERVAL_MS,
    configError = '',
    telegramChannel = null,
    isBusyFn = () => false,
    nowFn = Date.now,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateDir = stateDir;
    this.#pailaHome = pailaHome || path.dirname(stateDir);
    this.#envFile = envFile || path.join(this.#pailaHome, 'paila.env');
    this.#publicKey = String(publicKey || '').trim();
    this.#intervalMs = Math.max(60_000, Number(intervalMs) || DEFAULT_INTERVAL_MS);
    this.#telegramChannel = telegramChannel;
    this.#isBusyFn = typeof isBusyFn === 'function' ? isBusyFn : () => false;
    this.#nowFn = typeof nowFn === 'function' ? nowFn : Date.now;
    this.#stateFile = path.join(stateDir, 'backup-state.json');
    this.#backupsDir = path.join(this.#pailaHome, 'backups');

    let errMsg = String(configError || '').trim();
    if (!errMsg && this.#publicKey) {
      try {
        validatePublicKey(this.#publicKey);
      } catch (err) {
        errMsg = err?.message || 'Invalid backup public key';
      }
    }
    this.#configError = errMsg;
    this.#enabled = Boolean(this.#publicKey) && !this.#configError;
    const saved = readJsonSafe(this.#stateFile) || {};
    this.#state = {
      lastAttemptAtMs: Number.isFinite(saved.lastAttemptAtMs) ? saved.lastAttemptAtMs : 0,
      lastSuccessAtMs: Number.isFinite(saved.lastSuccessAtMs) ? saved.lastSuccessAtMs : 0,
      lastError: typeof saved.lastError === 'string' ? saved.lastError : '',
      bytes: Number.isFinite(saved.bytes) ? saved.bytes : 0,
      sha256: typeof saved.sha256 === 'string' ? saved.sha256 : '',
    };
  }

  getStatus() {
    return {
      enabled: this.#enabled,
      configError: this.#configError,
      intervalMs: this.#intervalMs,
      lastAttemptAtMs: this.#state.lastAttemptAtMs,
      lastSuccessAtMs: this.#state.lastSuccessAtMs,
      lastError: this.#state.lastError,
      bytes: this.#state.bytes,
      sha256: this.#state.sha256,
    };
  }

  async runOnce({ force = false, upload = true, outFile = '' } = {}) {
    if (!this.#enabled) {
      return { ok: false, skipped: true, reason: this.#configError || 'disabled' };
    }
    if (this.#running) {
      return { ok: false, skipped: true, reason: 'already_running' };
    }
    if (!force && this.#isBusyFn()) {
      return { ok: false, skipped: true, reason: 'busy' };
    }
    const now = this.#nowFn();
    if (!force && this.#state.lastSuccessAtMs > 0 && (now - this.#state.lastSuccessAtMs) < this.#intervalMs) {
      return { ok: true, skipped: true, reason: 'not_due' };
    }

    this.#running = true;
    const task = (async () => {
      let backupPath = '';
      try {
        const { files, skipped } = collectBackupFiles({
          stateDir: this.#stateDir,
          envFile: this.#envFile,
        });
        const createdAt = new Date(now).toISOString();
        const { buffer, contentKey } = sealBackup({
          files,
          publicKey: this.#publicKey,
          createdAt,
        });

        if (outFile) {
          backupPath = path.resolve(outFile);
        } else {
          fs.mkdirSync(this.#backupsDir, { recursive: true, mode: 0o700 });
          const baseName = `paila-${formatBackupTimestamp(now)}`;
          let candidate = path.join(this.#backupsDir, `${baseName}.pailabk`);
          if (fs.existsSync(candidate)) {
            candidate = path.join(this.#backupsDir, `${baseName}-${crypto.randomBytes(2).toString('hex')}.pailabk`);
          }
          backupPath = candidate;
        }
        writeFileAtomic(backupPath, buffer, { mode: 0o600 });

        // Mandatory automated restore verification on the written file before any upload.
        const diskBuf = fs.readFileSync(backupPath);
        const opened = openWithContentKey(diskBuf, contentKey);
        const validation = validateRestoredFiles(opened.files);
        if (!validation.ok) {
          try { fs.unlinkSync(backupPath); } catch { /* ignore */ }
          throw new Error(`Backup verification failed: ${validation.errors.join('; ')}`);
        }

        let uploaded = false;
        if (upload) {
          const tgStatus = this.#telegramChannel?.getStatus?.();
          if (!tgStatus?.configured || !tgStatus?.paired) {
            throw new Error('Telegram is not configured or paired for backup upload');
          }
          const caption = `Encrypted PAILA backup (${createdAt.slice(0, 10)})`;
          const upRes = await this.#telegramChannel.sendMedia({
            documentPath: backupPath,
            caption,
          });
          if (!upRes?.ok) {
            throw new Error(upRes?.error || 'Telegram backup upload failed');
          }
          uploaded = true;
        }

        const sha256 = crypto.createHash('sha256').update(diskBuf).digest('hex');
        this.#state = {
          lastAttemptAtMs: now,
          lastSuccessAtMs: now,
          lastError: '',
          bytes: diskBuf.length,
          sha256,
        };
        writeFileAtomic(this.#stateFile, JSON.stringify(this.#state, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });

        return {
          ok: true,
          filePath: backupPath,
          bytes: diskBuf.length,
          sha256,
          counts: validation.counts,
          skipped,
          uploaded,
        };
      } catch (err) {
        const safeMsg = String(err?.message || 'Backup failed').slice(0, 300);
        this.#state = {
          ...this.#state,
          lastAttemptAtMs: now,
          lastError: safeMsg,
        };
        try {
          writeFileAtomic(this.#stateFile, JSON.stringify(this.#state, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
        } catch {
          // ignore state persistence error
        }
        return { ok: false, error: safeMsg };
      } finally {
        // Also after a failed upload: the hourly retry would otherwise fill the disk.
        if (!outFile) {
          try { this.#pruneLocalBackups(); } catch { /* best effort */ }
        }
        this.#running = false;
        this.#runPromise = null;
      }
    })();

    this.#runPromise = task;
    return task;
  }

  start() {
    if (!this.#enabled || this.#timer) return false;
    this.#timer = setInterval(() => {
      this.runOnce({ force: false, upload: true }).catch(() => {});
    }, HOURLY_CHECK_MS);
    this.#timer.unref?.();
    return true;
  }

  async stop() {
    if (this.#timer) {
      clearInterval(this.#timer);
      this.#timer = null;
    }
    if (this.#runPromise) {
      await this.#runPromise.catch(() => {});
    }
  }

  #pruneLocalBackups() {
    if (!fs.existsSync(this.#backupsDir)) return;
    const entries = fs.readdirSync(this.#backupsDir, { withFileTypes: true })
      .filter((e) => e.isFile() && BACKUP_FILE_RE.test(e.name))
      .map((e) => {
        const full = path.join(this.#backupsDir, e.name);
        const st = fs.statSync(full);
        return { full, mtimeMs: st.mtimeMs, name: e.name };
      })
      .sort((a, b) => (b.mtimeMs - a.mtimeMs) || b.name.localeCompare(a.name));
    for (const old of entries.slice(MAX_LOCAL_BACKUPS)) {
      try { fs.unlinkSync(old.full); } catch { /* ignore */ }
    }
  }
}
