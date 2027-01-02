import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';

export const MAX_LOG_BYTES = 1024 * 1024;
export const KEEP_LOG_BYTES = 512 * 1024;
export const MAX_ARTIFACT_AGE_MS = 7 * 24 * 60 * 60 * 1000;
export const MAX_ARTIFACT_DIR_BYTES = 100 * 1024 * 1024;
export const STALE_STATE_TMP_AGE_MS = 60 * 60 * 1000;
export const TMP_DIR_MAX_AGE_MS = 48 * 60 * 60 * 1000;
export const PAPERS_MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000;
export const GEMINI_LOG_MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000;
export const GEMINI_SESSION_MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000;
export const MAX_MEMORY_JSONL_BYTES = 5 * 1024 * 1024;
export const KEEP_MEMORY_JSONL_BYTES = 2.5 * 1024 * 1024;
export const TIER2_INTERVAL_MS = 24 * 60 * 60 * 1000;
export const TIER3_COOLDOWN_MS = 6 * 60 * 60 * 1000;
export const LOW_DISK_FREE_MB = 2048;
export const DISK_WARN_USED_PCT = 90;
export const DISK_WARN_FREE_MB = 5120;
export const NPM_CACHE_TRIGGER_BYTES = 50 * 1024 * 1024;
export const APT_ARCHIVE_MAX_AGE_MS = 24 * 60 * 60 * 1000;
const JSONL_LOCK_STALE_MS = 30_000;
const JSONL_CAP_MAX_RETRIES = 3;
const ANDROID_PACKAGE_RE = /^[a-zA-Z0-9._]+$/;

const TERMUX_PREFIX_HOME = '/data/data/com.termux/files/home';
const TERMUX_TMP_DIR = '/data/data/com.termux/files/usr/tmp';
const TERMUX_APT_ARCHIVES = '/data/data/com.termux/cache/apt/archives';

export const ANDROID_CORE_PACKAGES = [
  'io.paila.bridge',
  'com.termux',
  'com.termux.boot',
  'ch.heuscher.adbtunnel',
];

// `find -exec` instead of `for f in $(find ...)`: word splitting would delete non-allowlisted files
// for names containing spaces or globs.
const ANDROID_SCRATCH_CLEANUP_CMD = [
  'COUNT=$( {',
  'find /data/local/tmp -maxdepth 1 -type f -name "*.apk" -mtime +7 -exec rm -f {} \\; -print 2>/dev/null;',
  'find /data/local/tmp -maxdepth 1 -type f \\( -name "*.jpg" -o -name "*.png" -o -name "*.xml" \\) -mtime +1 -exec rm -f {} \\; -print 2>/dev/null;',
  'find /sdcard/ui.xml /sdcard/window_dump.xml -type f -mtime +1 -exec rm -f {} \\; -print 2>/dev/null;',
  '} | wc -l ); echo "CLEANED="$COUNT',
].join(' ');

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

function isInsideDir(childPath, parentDir) {
  if (!childPath || !parentDir) return false;
  const rel = path.relative(path.resolve(parentDir), path.resolve(childPath));
  return rel !== '' && !rel.startsWith('..') && !path.isAbsolute(rel);
}

function dirSizeBytes(dirPath) {
  let total = 0;
  try {
    for (const entry of fs.readdirSync(dirPath, { withFileTypes: true })) {
      const full = path.join(dirPath, entry.name);
      try {
        if (entry.isSymbolicLink()) continue;
        if (entry.isDirectory()) {
          total += dirSizeBytes(full);
        } else if (entry.isFile()) {
          total += fs.lstatSync(full).size;
        }
      } catch {
        // ignore racing entries
      }
    }
  } catch {
    // ignore
  }
  return total;
}

// A directory's own mtime does not change when nested files are appended to, so age checks
// must look at the whole tree. Throws if the tree cannot be read (callers then keep it).
function inspectTree(dirPath) {
  let newestMtimeMs = fs.lstatSync(dirPath).mtimeMs;
  let hasProtected = false;
  for (const entry of fs.readdirSync(dirPath, { withFileTypes: true })) {
    const full = path.join(dirPath, entry.name);
    if (entry.isSocket() || isProtectedTmpName(entry.name)) hasProtected = true;
    if (entry.isDirectory()) {
      const sub = inspectTree(full);
      newestMtimeMs = Math.max(newestMtimeMs, sub.newestMtimeMs);
      hasProtected = hasProtected || sub.hasProtected;
    } else {
      newestMtimeMs = Math.max(newestMtimeMs, fs.lstatSync(full).mtimeMs);
    }
  }
  return { newestMtimeMs, hasProtected };
}

export function rotateLogInPlace(logPath, { maxBytes = MAX_LOG_BYTES, keepBytes = KEEP_LOG_BYTES } = {}) {
  try {
    if (!fs.existsSync(logPath)) return 0;
    const st = fs.lstatSync(logPath);
    if (!st.isFile() || st.size <= maxBytes) return 0;
    const tailLen = Math.min(keepBytes, st.size);
    const tail = Buffer.alloc(tailLen);
    const fd = fs.openSync(logPath, 'r');
    let readBytes = 0;
    try {
      while (readBytes < tailLen) {
        const n = fs.readSync(fd, tail, readBytes, tailLen - readBytes, st.size - tailLen + readBytes);
        if (n <= 0) break;
        readBytes += n;
      }
    } finally {
      fs.closeSync(fd);
    }
    fs.writeFileSync(logPath, readBytes === tailLen ? tail : tail.subarray(0, readBytes));
    return Math.max(0, st.size - readBytes);
  } catch {
    return 0;
  }
}

export function rotateLogsDir(logsDir, opts = {}) {
  if (!logsDir || !fs.existsSync(logsDir)) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(logsDir, { withFileTypes: true })) {
      if (!entry.name.endsWith('.log') || entry.isSymbolicLink() || !entry.isFile()) continue;
      freed += rotateLogInPlace(path.join(logsDir, entry.name), opts);
    }
  } catch {
    // ignore
  }
  return freed;
}

export function pruneArtifactDir(dirPath, { now = Date.now(), maxAgeMs = MAX_ARTIFACT_AGE_MS, maxDirBytes = MAX_ARTIFACT_DIR_BYTES } = {}) {
  if (!dirPath || !fs.existsSync(dirPath)) return 0;
  let freed = 0;
  try {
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
      const tooOld = (now - item.mtimeMs) > maxAgeMs;
      const overQuota = totalSize > maxDirBytes;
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

export function pruneStaleStateTmpFiles(stateDir, { now = Date.now(), maxAgeMs = STALE_STATE_TMP_AGE_MS } = {}) {
  if (!stateDir || !fs.existsSync(stateDir)) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(stateDir, { withFileTypes: true })) {
      if (!entry.isFile() || entry.isSymbolicLink() || !entry.name.includes('.tmp.')) continue;
      const full = path.join(stateDir, entry.name);
      try {
        const st = fs.lstatSync(full);
        if ((now - st.mtimeMs) > maxAgeMs) {
          fs.unlinkSync(full);
          freed += st.size;
        }
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore
  }
  return freed;
}

function isProtectedTmpName(name) {
  return name.endsWith('.pid')
    || name.endsWith('.lock')
    || name.endsWith('.sock')
    || name.includes('.lock.')
    || name.startsWith('paila-lock');
}

export function pruneTmpDir(tmpDir, { now = Date.now(), maxAgeMs = TMP_DIR_MAX_AGE_MS } = {}) {
  if (!tmpDir || !fs.existsSync(tmpDir)) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(tmpDir, { withFileTypes: true })) {
      if (entry.isSymbolicLink() || isProtectedTmpName(entry.name)) continue;
      const full = path.join(tmpDir, entry.name);
      try {
        const st = fs.lstatSync(full);
        if ((now - st.mtimeMs) <= maxAgeMs) continue;
        if (st.isFile()) {
          fs.unlinkSync(full);
          freed += st.size;
        } else if (st.isDirectory()) {
          const tree = inspectTree(full);
          if (tree.hasProtected || (now - tree.newestMtimeMs) <= maxAgeMs) continue;
          const size = dirSizeBytes(full);
          fs.rmSync(full, { recursive: true, force: true });
          freed += size;
        }
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore
  }
  return freed;
}

export function pruneOldEntries(dirPath, { now = Date.now(), maxAgeMs, allowDirs = false, skipPaths = new Set() } = {}) {
  if (!dirPath || !fs.existsSync(dirPath)) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(dirPath, { withFileTypes: true })) {
      if (entry.isSymbolicLink()) continue;
      const full = path.join(dirPath, entry.name);
      if (skipPaths.has(path.resolve(full))) continue;
      try {
        const st = fs.lstatSync(full);
        if ((now - st.mtimeMs) <= maxAgeMs) continue;
        if (st.isFile()) {
          fs.unlinkSync(full);
          freed += st.size;
        } else if (allowDirs && st.isDirectory()) {
          if ((now - inspectTree(full).newestMtimeMs) <= maxAgeMs) continue;
          const size = dirSizeBytes(full);
          fs.rmSync(full, { recursive: true, force: true });
          freed += size;
        }
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore
  }
  return freed;
}

export function pruneGeminiCliDir(geminiCliDir, { now = Date.now() } = {}) {
  if (!geminiCliDir || !fs.existsSync(geminiCliDir)) return 0;
  let freed = 0;
  const activeTargets = new Set();
  for (const linkName of ['cli.log', 'cli.log.tmp']) {
    try {
      const linkPath = path.join(geminiCliDir, linkName);
      if (fs.lstatSync(linkPath).isSymbolicLink()) {
        const target = fs.readlinkSync(linkPath);
        activeTargets.add(path.resolve(geminiCliDir, target));
      }
    } catch {
      // ignore
    }
  }
  freed += pruneOldEntries(path.join(geminiCliDir, 'log'), {
    now,
    maxAgeMs: GEMINI_LOG_MAX_AGE_MS,
    allowDirs: false,
    skipPaths: activeTargets,
  });
  freed += pruneOldEntries(path.join(geminiCliDir, 'crashes'), {
    now,
    maxAgeMs: GEMINI_LOG_MAX_AGE_MS,
    allowDirs: true,
  });
  freed += pruneOldEntries(path.join(geminiCliDir, 'brain'), {
    now,
    maxAgeMs: GEMINI_SESSION_MAX_AGE_MS,
    allowDirs: true,
  });
  freed += pruneOldEntries(path.join(geminiCliDir, 'conversations'), {
    now,
    maxAgeMs: GEMINI_SESSION_MAX_AGE_MS,
    allowDirs: false,
  });
  return freed;
}

function acquireFileLock(lockPath, { now = Date.now(), staleMs = JSONL_LOCK_STALE_MS } = {}) {
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const fd = fs.openSync(lockPath, 'wx', 0o600);
      try {
        fs.writeFileSync(fd, `${process.pid}\n`);
      } finally {
        fs.closeSync(fd);
      }
      return true;
    } catch (err) {
      if (err?.code !== 'EEXIST') return false;
      try {
        const st = fs.lstatSync(lockPath);
        if ((now - st.mtimeMs) > staleMs) {
          fs.unlinkSync(lockPath);
          continue;
        }
      } catch {
        continue;
      }
      return false;
    }
  }
  return false;
}

function releaseFileLock(lockPath) {
  try {
    fs.unlinkSync(lockPath);
  } catch {
    // ignore
  }
}

export function isFactLine(line) {
  const trimmed = String(line || '').trim();
  if (!trimmed) return false;
  try {
    const parsed = JSON.parse(trimmed);
    return Boolean(parsed && typeof parsed === 'object' && parsed.kind === 'fact');
  } catch {
    return false;
  }
}

function readMatchingHeadLines(filePath, headEndOffset, keepLine) {
  if (!headEndOffset || headEndOffset <= 0 || typeof keepLine !== 'function') {
    return Buffer.alloc(0);
  }
  const chunkSize = 64 * 1024;
  const buf = Buffer.alloc(chunkSize);
  const keptChunks = [];
  let remainder = Buffer.alloc(0);
  let pos = 0;
  const fd = fs.openSync(filePath, 'r');
  try {
    while (pos < headEndOffset) {
      const toRead = Math.min(chunkSize, headEndOffset - pos);
      const n = fs.readSync(fd, buf, 0, toRead, pos);
      if (n <= 0) break;
      pos += n;
      const combined = remainder.length > 0
        ? Buffer.concat([remainder, buf.subarray(0, n)])
        : buf.subarray(0, n);
      let lineStart = 0;
      while (lineStart < combined.length) {
        const nl = combined.indexOf(0x0a, lineStart);
        if (nl === -1) break;
        const lineBuf = combined.subarray(lineStart, nl);
        const lineStr = lineBuf.toString('utf8').replace(/\r$/, '');
        if (lineStr && keepLine(lineStr)) {
          keptChunks.push(Buffer.from(`${lineStr}\n`, 'utf8'));
        }
        lineStart = nl + 1;
      }
      remainder = lineStart < combined.length
        ? Buffer.from(combined.subarray(lineStart))
        : Buffer.alloc(0);
    }
    if (remainder.length > 0) {
      const lineStr = remainder.toString('utf8').replace(/\r$/, '');
      if (lineStr && keepLine(lineStr)) {
        keptChunks.push(Buffer.from(`${lineStr}\n`, 'utf8'));
      }
    }
  } finally {
    fs.closeSync(fd);
  }
  return keptChunks.length > 0 ? Buffer.concat(keptChunks) : Buffer.alloc(0);
}

export function capJsonlFile(filePath, {
  maxBytes = MAX_MEMORY_JSONL_BYTES,
  keepBytes = KEEP_MEMORY_JSONL_BYTES,
  now = Date.now(),
  maxRetries = JSONL_CAP_MAX_RETRIES,
  keepLine = null,
} = {}) {
  if (!filePath || !Number.isFinite(keepBytes) || keepBytes <= 0) return 0;
  const lockPath = `${filePath}.lock`;
  let locked = false;
  try {
    if (!fs.existsSync(filePath)) return 0;
    locked = acquireFileLock(lockPath, { now });
    if (!locked) return 0;

    const attempts = Math.max(1, Math.floor(maxRetries));
    for (let attempt = 0; attempt < attempts; attempt++) {
      const before = fs.lstatSync(filePath);
      if (!before.isFile() || before.size <= maxBytes) return 0;

      const tailLen = Math.min(Math.floor(keepBytes), before.size);
      const startOffset = before.size - tailLen;
      const buf = Buffer.alloc(tailLen);
      let prevByte = -1;
      const fd = fs.openSync(filePath, 'r');
      let readBytes = 0;
      try {
        if (startOffset > 0) {
          const prev = Buffer.alloc(1);
          if (fs.readSync(fd, prev, 0, 1, startOffset - 1) === 1) {
            prevByte = prev[0];
          }
        }
        while (readBytes < tailLen) {
          const n = fs.readSync(fd, buf, readBytes, tailLen - readBytes, startOffset + readBytes);
          if (n <= 0) break;
          readBytes += n;
        }
      } finally {
        fs.closeSync(fd);
      }

      let slice = buf.subarray(0, readBytes);
      let trimStart = 0;
      // Discard incomplete leading record unless we started at a record boundary.
      if (startOffset > 0 && prevByte !== 0x0a) {
        const firstNl = slice.indexOf(0x0a);
        if (firstNl === -1) return 0;
        trimStart = firstNl + 1;
        slice = slice.subarray(trimStart);
      }
      const tailStartOffset = startOffset + trimStart;
      // Discard incomplete trailing record if tail does not end with a newline.
      if (slice.length > 0 && slice[slice.length - 1] !== 0x0a) {
        const lastNl = slice.lastIndexOf(0x0a);
        if (lastNl === -1) return 0;
        slice = slice.subarray(0, lastNl + 1);
      }
      const keptHead = typeof keepLine === 'function'
        ? readMatchingHeadLines(filePath, tailStartOffset, keepLine)
        : Buffer.alloc(0);
      const outBuf = keptHead.length > 0 ? Buffer.concat([keptHead, slice]) : slice;
      if (outBuf.length === 0 || outBuf.length >= before.size) return 0;

      const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString('hex')}`;
      try {
        fs.writeFileSync(tmp, outBuf, { mode: 0o600 });
        const after = fs.lstatSync(filePath);
        if (
          after.ino !== before.ino
          || after.size !== before.size
          || after.mtimeMs !== before.mtimeMs
          || after.ctimeMs !== before.ctimeMs
        ) {
          try { fs.unlinkSync(tmp); } catch { /* ignore */ }
          continue;
        }
        fs.renameSync(tmp, filePath);
        return Math.max(0, before.size - outBuf.length);
      } catch (err) {
        try { fs.unlinkSync(tmp); } catch { /* ignore */ }
        throw err;
      }
    }
    return 0;
  } catch {
    return 0;
  } finally {
    if (locked) releaseFileLock(lockPath);
  }
}

export function cleanAptArchives(aptArchivesDir, { now = Date.now(), maxAgeMs = APT_ARCHIVE_MAX_AGE_MS } = {}) {
  if (!aptArchivesDir || !fs.existsSync(aptArchivesDir)) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(aptArchivesDir, { withFileTypes: true })) {
      if (!entry.isFile() || entry.isSymbolicLink() || !entry.name.endsWith('.deb')) continue;
      const full = path.join(aptArchivesDir, entry.name);
      try {
        const st = fs.lstatSync(full);
        if (!st.isFile()) continue;
        if (maxAgeMs > 0 && (now - st.mtimeMs) <= maxAgeMs) continue;
        fs.unlinkSync(full);
        freed += st.size;
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore
  }
  return freed;
}

export function cleanNpmCache(npmCacheDir, { triggerBytes = NPM_CACHE_TRIGGER_BYTES } = {}) {
  if (!npmCacheDir || !fs.existsSync(npmCacheDir)) return 0;
  const size = dirSizeBytes(npmCacheDir);
  if (size <= triggerBytes) return 0;
  let freed = 0;
  try {
    for (const entry of fs.readdirSync(npmCacheDir, { withFileTypes: true })) {
      const full = path.join(npmCacheDir, entry.name);
      try {
        const itemSize = entry.isDirectory() ? dirSizeBytes(full) : fs.lstatSync(full).size;
        fs.rmSync(full, { recursive: true, force: true });
        freed += itemSize;
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore
  }
  return freed;
}

export function readDiskUsage(targetPath) {
  try {
    const stat = fs.statfsSync(targetPath);
    const blockSize = Number(stat.bsize || 4096);
    const totalBytes = Number(stat.blocks || 0) * blockSize;
    const freeBytes = Number(stat.bavail ?? stat.bfree ?? 0) * blockSize;
    if (!Number.isFinite(totalBytes) || totalBytes <= 0) return null;
    const totalMb = Math.round(totalBytes / (1024 * 1024));
    const freeMb = Math.round(freeBytes / (1024 * 1024));
    const usedPct = Math.max(0, Math.min(100, Math.round(((totalBytes - freeBytes) / totalBytes) * 100)));
    return { totalMb, freeMb, usedPct };
  } catch {
    return null;
  }
}

function buildAdbEnv(baseEnv = process.env) {
  const env = {
    PATH: baseEnv.PATH || '/data/data/com.termux/files/usr/bin:/usr/bin:/bin',
    TMPDIR: baseEnv.TMPDIR || TERMUX_TMP_DIR,
  };
  for (const key of ['HOME', 'PREFIX', 'ANDROID_ROOT', 'ANDROID_DATA']) {
    if (baseEnv[key]) env[key] = baseEnv[key];
  }
  return env;
}

/**
 * Runs Android-level housekeeping via local loopback ADB (127.0.0.1:5555):
 *  - Tier 2: strict-allowlist scratch cleanup (/data/local/tmp/*.apk|jpg|png|xml, /sdcard/ui.xml|window_dump.xml)
 *            and Doze battery-whitelist self-heal for core PAILA packages.
 *  - Tier 3 (low-disk gated): `pm trim-caches 4G` to safely evict expendable OS-wide app caches.
 */
export async function runAndroidHousekeeping({
  adbBinPath = '/data/data/com.termux/files/usr/bin/adb',
  adbEnabled = true,
  adbConnected = false,
  execFn = null,
  runTier2 = false,
  runTier3 = false,
  corePackages = ANDROID_CORE_PACKAGES,
} = {}) {
  const result = {
    ran: false,
    ...(adbEnabled ? {} : { status: 'disabled' }),
    scratchCleaned: 0,
    dozeHealed: [],
    cacheTrimmed: false,
  };
  if (!adbEnabled || !adbConnected || !execFn || (!runTier2 && !runTier3)) return result;

  const env = buildAdbEnv(process.env);
  const adbShell = (cmd) => execFn(adbBinPath, ['-s', '127.0.0.1:5555', 'shell', cmd], { env });
  result.ran = true;

  if (runTier2) {
    // 1. Strict-allowlist scratch cleanup
    try {
      const out = await adbShell(ANDROID_SCRATCH_CLEANUP_CMD);
      const m = String(out?.stdout || '').match(/CLEANED=(\d+)/);
      if (m) result.scratchCleaned = Number(m[1]) || 0;
    } catch {
      // best-effort
    }

    // 2. Doze whitelist self-heal for installed core PAILA packages
    try {
      const [wlOut, pkgOut] = await Promise.all([
        adbShell('dumpsys deviceidle whitelist'),
        adbShell('pm list packages'),
      ]);
      const whitelist = new Set(
        String(wlOut?.stdout || '')
          .split(/\r?\n/)
          .map((line) => line.split(',')[1]?.trim())
          .filter(Boolean)
      );
      const installed = new Set(
        String(pkgOut?.stdout || '')
          .split(/\r?\n/)
          .map((line) => line.replace(/^package:/, '').trim())
          .filter(Boolean)
      );
      for (const pkg of corePackages) {
        if (!ANDROID_PACKAGE_RE.test(pkg)) continue;
        if (installed.has(pkg) && !whitelist.has(pkg)) {
          try {
            await adbShell(`dumpsys deviceidle whitelist +${pkg}`);
            result.dozeHealed.push(pkg);
          } catch {
            // best-effort
          }
        }
      }
    } catch {
      // best-effort
    }
  }

  if (runTier3) {
    try {
      await adbShell('pm trim-caches 4G');
      result.cacheTrimmed = true;
    } catch {
      // best-effort
    }
  }

  return result;
}

/**
 * Runs tiered on-device housekeeping for PAILA:
 *  - Tier 1 (every tick): rotate all logs/*.log, prune captures/uploads, prune stale state *.tmp.*, check disk.
 *  - Tier 2 (daily or under disk pressure): prune $TMPDIR (>48h), state/papers (>14d),
 *    ~/.gemini/antigravity-cli logs/sessions, cap memory.jsonl.
 *  - Tier 3 (low-disk gated: free < 2 GB, 6h cooldown): clean APT .deb archives, npm cache (>50 MB), git gc --auto.
 */
export async function runHousekeeping({
  pailaHome,
  stateDir = path.join(pailaHome, 'state'),
  repoRoot = '',
  homeDir = os.homedir(),
  tmpDir,
  geminiCliDir,
  aptArchivesDir,
  npmCacheDir,
  nowFn = () => Date.now(),
  diskUsageFn = readDiskUsage,
  execFn = null,
  adbEnabled = false,
  adbBinPath = '/data/data/com.termux/files/usr/bin/adb',
  adbConnected = false,
  prune = true,
  lowDiskFreeMb = LOW_DISK_FREE_MB,
  diskWarnUsedPct = DISK_WARN_USED_PCT,
  diskWarnFreeMb = DISK_WARN_FREE_MB,
} = {}) {
  const now = nowFn();
  const byCategory = {
    logs: 0,
    artifacts: 0,
    stateTmp: 0,
    tmpDir: 0,
    papers: 0,
    geminiCli: 0,
    memoryJsonl: 0,
    caches: 0,
  };
  const actions = [];
  const warnings = [];

  const disk = diskUsageFn ? diskUsageFn(pailaHome) : null;
  const lowDisk = Boolean(disk && disk.freeMb < lowDiskFreeMb);
  const diskWarn = Boolean(disk && (lowDisk || (disk.usedPct >= diskWarnUsedPct && disk.freeMb < diskWarnFreeMb)));
  if (diskWarn) {
    warnings.push(`Low disk space (${disk.freeMb} MB free, ${disk.usedPct}% used of ${disk.totalMb} MB)`);
  }

  let tier2Ran = false;
  let tier3Ran = false;
  let android = {
    ran: false,
    ...(adbEnabled ? {} : { status: 'disabled' }),
    scratchCleaned: 0,
    dozeHealed: [],
    cacheTrimmed: false,
  };

  if (prune) {
    // Resolve optional external paths conservatively so tests and secondary instances never touch host dirs:
    // the user's ~/.gemini and ~/.npm are only touched by the default ~/.paila install or inside Termux home.
    const inUserHome = path.resolve(pailaHome) === path.join(path.resolve(homeDir), '.paila')
      || (isInsideDir(pailaHome, homeDir) && isInsideDir(pailaHome, TERMUX_PREFIX_HOME));
    const inTermux = isInsideDir(pailaHome, TERMUX_PREFIX_HOME) || path.resolve(pailaHome).startsWith('/data/data/com.termux/');
    const resolvedTmpDir = tmpDir !== undefined
      ? tmpDir
      : (inTermux && fs.existsSync(TERMUX_TMP_DIR) ? TERMUX_TMP_DIR : '');
    const resolvedGeminiDir = geminiCliDir !== undefined
      ? geminiCliDir
      : (inUserHome ? path.join(homeDir, '.gemini', 'antigravity-cli') : '');
    const resolvedAptDir = aptArchivesDir !== undefined
      ? aptArchivesDir
      : (inTermux ? TERMUX_APT_ARCHIVES : '');
    const resolvedNpmDir = npmCacheDir !== undefined
      ? npmCacheDir
      : (inUserHome ? path.join(homeDir, '.npm', '_cacache') : '');

    // Tier 1: every tick
    byCategory.artifacts += pruneArtifactDir(path.join(pailaHome, 'captures'), { now });
    byCategory.artifacts += pruneArtifactDir(path.join(pailaHome, 'uploads'), { now });
    byCategory.logs += rotateLogsDir(path.join(pailaHome, 'logs'));
    byCategory.stateTmp += pruneStaleStateTmpFiles(stateDir, { now });

    const stateFile = path.join(stateDir, 'housekeeping-state.json');
    const prevState = readJsonSafe(stateFile) || {};
    const lastTier2Ms = Number(prevState.lastTier2AtMs || 0);
    const lastTier3Ms = Number(prevState.lastTier3AtMs || 0);
    let stateChanged = false;
    const nextState = { ...prevState };

    // Tier 2: daily (or immediately under low disk pressure)
    if (lowDisk || (now - lastTier2Ms) >= TIER2_INTERVAL_MS) {
      tier2Ran = true;
      byCategory.tmpDir += pruneTmpDir(resolvedTmpDir, { now });
      byCategory.papers += pruneOldEntries(path.join(stateDir, 'papers'), {
        now,
        maxAgeMs: PAPERS_MAX_AGE_MS,
        allowDirs: true,
      });
      byCategory.geminiCli += pruneGeminiCliDir(resolvedGeminiDir, { now });
      byCategory.memoryJsonl += capJsonlFile(path.join(stateDir, 'memory.jsonl'), {
        now,
        keepLine: isFactLine,
      });
      nextState.lastTier2AtMs = now;
      nextState.lastTier2At = new Date(now).toISOString();
      stateChanged = true;
    }

    // Tier 3: low-disk gated only (< lowDiskFreeMb free), with 6h cooldown
    if (lowDisk && (now - lastTier3Ms) >= TIER3_COOLDOWN_MS) {
      tier3Ran = true;
      byCategory.caches += cleanAptArchives(resolvedAptDir, { now });
      byCategory.caches += cleanNpmCache(resolvedNpmDir);
      if (repoRoot && execFn && fs.existsSync(path.join(repoRoot, '.git'))) {
        try {
          await execFn('git', ['-C', repoRoot, 'gc', '--auto']);
        } catch {
          // best-effort
        }
      }
      nextState.lastTier3AtMs = now;
      nextState.lastTier3At = new Date(now).toISOString();
      stateChanged = true;
    }

    if (tier2Ran || tier3Ran) {
      android = await runAndroidHousekeeping({
        adbBinPath,
        adbEnabled,
        adbConnected,
        execFn,
        runTier2: tier2Ran,
        runTier3: tier3Ran,
      });
    }

    if (stateChanged) {
      try {
        writeJsonAtomic(stateFile, nextState);
      } catch (err) {
        warnings.push(`Failed to persist housekeeping state (${stateFile}): ${err?.message || err}`);
      }
    }
  }

  const bytesFreed = Object.values(byCategory).reduce((sum, n) => sum + n, 0);
  if (bytesFreed > 0) {
    const parts = Object.entries(byCategory)
      .filter(([, v]) => v > 0)
      .map(([k, v]) => `${k}=${Math.round(v / 1024)}KB`);
    actions.push(`Housekeeping freed ${Math.round(bytesFreed / 1024)} KB (${parts.join(', ')})`);
  }
  if (android.scratchCleaned > 0) {
    actions.push(`Android housekeeping removed ${android.scratchCleaned} stale scratch file(s)`);
  }
  if (android.dozeHealed.length > 0) {
    actions.push(`Android Doze whitelist self-healed: ${android.dozeHealed.join(', ')}`);
  }
  if (android.cacheTrimmed) {
    actions.push('Android OS-wide app caches trimmed (pm trim-caches 4G)');
  }
  if (tier3Ran) {
    actions.push(`Triggered low-disk Tier 3 cache cleanup (free=${disk?.freeMb ?? '?'} MB)`);
  }

  return {
    bytesFreed,
    byCategory,
    disk,
    tier2Ran,
    tier3Ran,
    android,
    actions,
    warnings,
  };
}
