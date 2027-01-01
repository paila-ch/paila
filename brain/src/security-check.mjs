// Local, deterministic security check of PAILA's own phone: no LLM, no network.
// Runs with every DevOps check. File permissions are repaired, the rest is reported.
import fs from 'node:fs';
import path from 'node:path';
import { isSecretPath, isToolGuardActive } from './tool-guard.mjs';

const LAN_SETUP_PORT = 8781;
// Only code that runs by itself. PAILA may add its own skills, so skills/ is left out.
const CODE_PATHS = ['brain', 'bridge-client', 'provisioning', 'scripts', 'package.json'];
const TCP_LISTEN = '0A';

const names = (files) => files.slice(0, 3).join(', ') + (files.length > 3 ? ` (+${files.length - 3})` : '');

const TEXTS = {
  permissions: {
    en: (f) => `The file ${f} with access keys can be read by other apps.`,
    de: (f) => `Die Datei ${f} mit Zugangsschlüsseln ist für andere Apps lesbar.`,
  },
  port: {
    en: (p) => `An unexpected network port is open (${p}).`,
    de: (p) => `Ein unerwarteter Netzwerk-Port ist offen (${p}).`,
  },
  toolGuard: {
    en: () => 'The protection against showing access keys is not active.',
    de: () => 'Der Schutz vor dem Anzeigen von Zugangsschlüsseln ist nicht aktiv.',
  },
  codeChanged: {
    en: (f) => `PAILA's program code was changed on the device: ${f}.`,
    de: (f) => `PAILAs Programmcode wurde auf dem Gerät verändert: ${f}.`,
  },
  localCommits: {
    en: (n) => `PAILA's program code has ${n} change(s) that do not come from the official source.`,
    de: (n) => `PAILAs Programmcode enthält ${n} Änderung(en), die nicht aus der offiziellen Quelle stammen.`,
  },
};

/** The issue in the owner's language. */
export function describeSecurityIssue(issue, language = 'en') {
  const entry = TEXTS[issue?.type];
  return entry ? (entry[language] || entry.en)(issue.detail) : '';
}

function secretFiles(dir) {
  let entries = [];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return [];
  }
  return entries.filter((e) => e.isFile() && isSecretPath(e.name)).map((e) => path.join(dir, e.name));
}

function checkPermissions({ dirs, issues, fixed }) {
  const uid = process.getuid?.();
  for (const file of new Set(dirs.flatMap(secretFiles))) {
    const name = path.basename(file);
    try {
      const st = fs.lstatSync(file);
      if (!st.isFile() || !(st.mode & 0o077)) continue;
      if (uid !== undefined && st.uid === uid) {
        fs.chmodSync(file, 0o600);
        if (!(fs.lstatSync(file).mode & 0o077)) {
          fixed.push(`Restricted access to ${name}`);
          continue;
        }
      }
    } catch (err) {
      if (err?.code === 'ENOENT') continue;
    }
    issues.push({ id: `permissions:${name}`, type: 'permissions', detail: name });
  }
}

/** TCP ports of this user that listen on more than loopback, from /proc/net/tcp and tcp6. */
export function parseListeningPorts(text, uid) {
  const ports = new Set();
  for (const line of String(text || '').split('\n').slice(1)) {
    const cols = line.trim().split(/\s+/);
    if (cols[3] !== TCP_LISTEN || Number(cols[7]) !== uid) continue;
    const [addr, port] = cols[1].split(':');
    const isLoopback = addr.length === 8
      ? addr.endsWith('7F')
      : addr === '00000000000000000000000001000000' || /^0{16}FFFF0000.{6}7F$/.test(addr);
    if (!isLoopback) ports.add(Number.parseInt(port, 16));
  }
  return [...ports].sort((a, b) => a - b);
}

function checkPorts({ procNetDir, allowedPorts, issues, skipped }) {
  const uid = process.getuid?.();
  const allowed = new Set([LAN_SETUP_PORT, ...allowedPorts.map(Number)]);
  const open = new Set();
  try {
    for (const file of ['tcp', 'tcp6']) {
      const full = path.join(procNetDir, file);
      if (file === 'tcp6' && !fs.existsSync(full)) continue;
      parseListeningPorts(fs.readFileSync(full, 'utf8'), uid).forEach((p) => open.add(p));
    }
  } catch {
    skipped.push('open ports (Android does not let apps read them)');
    return;
  }
  for (const port of open) {
    if (!allowed.has(port)) issues.push({ id: `port:${port}`, type: 'port', detail: port });
  }
}

async function checkCode({ repoRoot, execFn, issues, skipped }) {
  if (!fs.existsSync(path.join(repoRoot, '.git'))) {
    skipped.push('program code (not a git checkout)');
    return;
  }
  const git = async (...args) => String((await execFn('git', ['-C', repoRoot, ...args]))?.stdout || '');
  try {
    const status = await git('status', '--porcelain', '--', ...CODE_PATHS);
    const changed = [];
    for (const line of status.split('\n').filter(Boolean)) {
      const file = line.slice(3);
      // termux-fix-shebang rewrites the first line of shell scripts on every Termux install.
      if (file.endsWith('.sh') && !line.startsWith('??')) {
        const diff = await git('diff', 'HEAD', '--', file);
        const edits = diff.split('\n').filter((l) => /^[+-](?!\+\+ |-- )/.test(l));
        if (diff && !/^deleted file/m.test(diff) && edits.every((l) => /^[+-]#!/.test(l))) continue;
      }
      changed.push(file);
    }
    if (changed.length) {
      changed.sort();
      issues.push({ id: `code:${changed.join(',')}`, type: 'codeChanged', detail: names(changed) });
    }
    const local = Number((await git('rev-list', '--count', 'HEAD', '--not', '--remotes', '--tags')).trim()) || 0;
    if (local > 0) issues.push({ id: `commits:${local}`, type: 'localCommits', detail: local });
  } catch {
    skipped.push('program code (git failed)');
  }
}

/**
 * @returns {Promise<{ok: boolean, issues: {id: string, type: string, detail: any}[], fixed: string[], skipped: string[]}>}
 *   `skipped` names what could not be checked; `ok` only speaks for the rest.
 */
export async function runDeviceSecurityCheck({
  pailaHome,
  stateDir,
  repoRoot,
  hooksPath,
  hookScript,
  execFn,
  allowedPorts = [],
  // Elsewhere the same user runs unrelated servers, so ports only mean something on the phone.
  procNetDir = process.platform === 'android' ? '/proc/net' : '',
}) {
  const issues = [];
  const fixed = [];
  const skipped = [];
  checkPermissions({ dirs: [pailaHome, stateDir], issues, fixed });
  if (procNetDir) checkPorts({ procNetDir, allowedPorts, issues, skipped });
  else skipped.push('open ports (only checked on Android)');
  if (!fs.existsSync(hookScript)) skipped.push('tool guard (not part of this install)');
  else if (!isToolGuardActive({ hooksPath, hookScript })) issues.push({ id: 'toolGuard', type: 'toolGuard', detail: '' });
  await checkCode({ repoRoot, execFn, issues, skipped });
  return { ok: issues.length === 0, issues, fixed, skipped };
}
