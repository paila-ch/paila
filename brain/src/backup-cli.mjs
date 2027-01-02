#!/usr/bin/env node
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { loadConfig } from './config.mjs';
import {
  generateRecoveryKey,
  openBackup,
  sealBackup,
} from './backup-format.mjs';
import {
  applyRestore,
  BackupService,
  validateRestoredFiles,
} from './backup-service.mjs';
import { TelegramChannel } from './telegram-channel.mjs';

const EXIT_OK = 0;
const EXIT_USAGE = 2;
const EXIT_AUTH = 3;
const EXIT_CONTENT = 4;
const EXIT_DAEMON_RUNNING = 5;

const USAGE = `PAILA Encrypted Backup & Restore CLI
Usage:
  node brain/src/backup-cli.mjs keygen [--out <new-file>]
  node brain/src/backup-cli.mjs backup [--out <file>] [--no-upload]
  node brain/src/backup-cli.mjs verify <file> --key-file <file>
  node brain/src/backup-cli.mjs restore <file> --key-file <file> [--dry-run] --yes
  node brain/src/backup-cli.mjs status`;

function parseArgs(argv) {
  const cmd = argv[0] && !argv[0].startsWith('-') ? argv[0] : '';
  const flags = {};
  const positional = [];
  for (let i = cmd ? 1 : 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '-h' || a === '--help') {
      flags.help = true;
    } else if (a === '--no-upload') {
      flags.noUpload = true;
    } else if (a === '--dry-run') {
      flags.dryRun = true;
    } else if (a === '--yes') {
      flags.yes = true;
    } else if (a === '--out' || a === '--key-file') {
      const val = argv[i + 1];
      if (!val || val.startsWith('--')) {
        throw Object.assign(new Error(`Missing value for ${a}`), { exitCode: EXIT_USAGE });
      }
      flags[a === '--out' ? 'out' : 'keyFile'] = val;
      i += 1;
    } else if (a.startsWith('--out=') || a.startsWith('--key-file=')) {
      const eq = a.indexOf('=');
      const key = a.slice(2, eq) === 'out' ? 'out' : 'keyFile';
      flags[key] = a.slice(eq + 1);
    } else if (a === '--key' || a.startsWith('--key=') || a === '--recovery-key' || a.startsWith('--recovery-key=')) {
      throw Object.assign(
        new Error('Recovery key must never be passed as a CLI argument; use --key-file or interactive TTY prompt.'),
        { exitCode: EXIT_USAGE }
      );
    } else if (a.startsWith('-')) {
      throw Object.assign(new Error(`Unknown option: ${a}`), { exitCode: EXIT_USAGE });
    } else {
      positional.push(a);
    }
  }
  return { cmd, flags, positional };
}

function readKeyNoEchoFromTty() {
  if (!process.stdin.isTTY) {
    throw Object.assign(
      new Error('Recovery key requires --key-file when stdin is not a TTY.'),
      { exitCode: EXIT_USAGE }
    );
  }
  process.stderr.write('Enter PAILA recovery key: ');
  let line = '';
  let sttyChanged = false;
  try {
    try {
      execFileSync('stty', ['-echo'], { stdio: ['inherit', 'ignore', 'ignore'] });
      sttyChanged = true;
    } catch {
      // Fallback if stty unavailable
    }
    const fd = fs.openSync('/dev/tty', 'r');
    try {
      const buf = Buffer.alloc(1);
      while (true) {
        const n = fs.readSync(fd, buf, 0, 1, null);
        if (n === 0) break;
        const ch = buf.toString('utf8');
        if (ch === '\n' || ch === '\r') break;
        line += ch;
      }
    } finally {
      fs.closeSync(fd);
    }
  } finally {
    if (sttyChanged) {
      try { execFileSync('stty', ['echo'], { stdio: ['inherit', 'ignore', 'ignore'] }); } catch { /* ignore */ }
    }
    process.stderr.write('\n');
  }
  const clean = line.trim();
  if (!clean) {
    throw Object.assign(new Error('Empty recovery key.'), { exitCode: EXIT_AUTH });
  }
  return clean;
}

function readRecoveryKey(keyFile) {
  if (keyFile) {
    const resolved = path.resolve(keyFile);
    const lst = fs.lstatSync(resolved);
    if (lst.isSymbolicLink() || !lst.isFile()) {
      throw Object.assign(new Error('Key file must be a regular non-symlink file.'), { exitCode: EXIT_USAGE });
    }
    const content = fs.readFileSync(resolved, 'utf8').trim();
    if (!content) {
      throw Object.assign(new Error('Key file is empty.'), { exitCode: EXIT_AUTH });
    }
    return content;
  }
  return readKeyNoEchoFromTty();
}

function mapFormatErrorExit(err) {
  if (err?.code === 'BAD_KEY' || err?.code === 'AUTH_FAILED') return EXIT_AUTH;
  if (err?.code === 'BAD_FORMAT' || err?.code === 'TOO_LARGE' || err?.code === 'BAD_CONTENT') return EXIT_CONTENT;
  return err?.exitCode || 1;
}

async function isDaemonRunning(companionPort) {
  try {
    const res = await fetch(`http://127.0.0.1:${companionPort}/health`, {
      signal: AbortSignal.timeout(1500),
    });
    return res.ok || res.status > 0;
  } catch {
    return false;
  }
}

async function cmdKeygen(flags) {
  if (!flags.out && (!process.stdin.isTTY || !process.stdout.isTTY)) {
    throw Object.assign(
      new Error('keygen without --out requires an interactive TTY.'),
      { exitCode: EXIT_USAGE }
    );
  }
  const { recoveryKey, publicKey } = generateRecoveryKey();
  // Round-trip self-test before outputting keys.
  const probe = Buffer.from('PAILA_KEYGEN_SELF_TEST\n', 'utf8');
  const { buffer } = sealBackup({
    files: [{ path: 'env/paila.env', data: probe }],
    publicKey,
    createdAt: new Date().toISOString(),
  });
  const opened = openBackup(buffer, { recoveryKey });
  if (!opened.files[0]?.data?.equals(probe)) {
    throw new Error('Recovery key self-test failed');
  }

  if (flags.out) {
    const outPath = path.resolve(flags.out);
    fs.mkdirSync(path.dirname(outPath), { recursive: true, mode: 0o700 });
    fs.writeFileSync(outPath, `${recoveryKey}\n`, { encoding: 'utf8', mode: 0o600, flag: 'wx' });
    console.log(`Saved recovery key to ${outPath} (mode 0600). Keep it away from the phone!`);
  } else {
    console.log(`Recovery key (store offline, away from the phone):\n${recoveryKey}\n`);
  }
  console.log(`Add to paila.env:\nPAILA_BACKUP_PUBLIC_KEY=${publicKey}`);
}

async function cmdBackup(flags) {
  const cfg = loadConfig();
  const pailaHome = process.env.PAILA_HOME || path.dirname(cfg.stateDir);
  const envFile = process.env.PAILA_ENV_FILE || path.join(pailaHome, 'paila.env');
  const tg = (!flags.noUpload && cfg.telegram?.botToken)
    ? new TelegramChannel({
        botToken: cfg.telegram.botToken,
        ownerChatId: cfg.telegram.ownerChatId,
        stateDir: cfg.stateDir,
      })
    : null;
  const service = new BackupService({
    stateDir: cfg.stateDir,
    pailaHome,
    envFile,
    publicKey: cfg.backup?.publicKey || '',
    intervalMs: cfg.backup?.intervalMs,
    configError: cfg.backup?.configError || '',
    telegramChannel: tg,
  });
  const res = await service.runOnce({
    force: true,
    upload: !flags.noUpload,
    outFile: flags.out || '',
  });
  if (!res.ok) {
    throw Object.assign(new Error(res.error || res.reason || 'Backup failed'), { exitCode: 1 });
  }
  console.log(JSON.stringify(res, null, 2));
}

function openAndValidateBackup(fileArg, keyFile) {
  if (!fileArg) {
    throw Object.assign(new Error('Backup file path is required.'), { exitCode: EXIT_USAGE });
  }
  const resolved = path.resolve(fileArg);
  if (!fs.existsSync(resolved)) {
    throw Object.assign(new Error(`Backup file not found: ${resolved}`), { exitCode: EXIT_USAGE });
  }
  const recoveryKey = readRecoveryKey(keyFile);
  const buf = fs.readFileSync(resolved);
  let opened;
  try {
    opened = openBackup(buf, { recoveryKey });
  } catch (err) {
    throw Object.assign(new Error(err?.message || 'Failed to open backup'), {
      exitCode: mapFormatErrorExit(err),
      code: err?.code,
    });
  }
  const validation = validateRestoredFiles(opened.files);
  if (!validation.ok) {
    throw Object.assign(
      new Error(`Invalid backup content: ${validation.errors.join('; ')}`),
      { exitCode: EXIT_CONTENT }
    );
  }
  return { opened, validation };
}

async function cmdVerify(flags, positional) {
  const { opened, validation } = openAndValidateBackup(positional[0], flags.keyFile);
  console.log(`Created: ${opened.createdAt}`);
  console.log(`Files (${opened.files.length}): ${opened.files.map((f) => f.path).join(', ')}`);
  console.log(`Counts: orders=${validation.counts.orders}, proposals=${validation.counts.proposals}, memory=${validation.counts.memory}`);
}

async function cmdRestore(flags, positional) {
  const cfg = loadConfig();
  if (!flags.dryRun && !flags.yes) {
    throw Object.assign(
      new Error('Refusing restore without --yes (or pass --dry-run to inspect).'),
      { exitCode: EXIT_USAGE }
    );
  }
  if (await isDaemonRunning(cfg.companionApi?.port ?? 8780)) {
    throw Object.assign(
      new Error('PAILA Brain daemon is running. Stop the daemon before restoring.'),
      { exitCode: EXIT_DAEMON_RUNNING }
    );
  }
  const { opened, validation } = openAndValidateBackup(positional[0], flags.keyFile);
  if (flags.dryRun) {
    console.log(`[dry-run] Created: ${opened.createdAt}`);
    console.log(`[dry-run] Files (${opened.files.length}): ${opened.files.map((f) => f.path).join(', ')}`);
    console.log(`[dry-run] Counts: orders=${validation.counts.orders}, proposals=${validation.counts.proposals}, memory=${validation.counts.memory}`);
    return;
  }
  const pailaHome = process.env.PAILA_HOME || path.dirname(cfg.stateDir);
  const envFile = process.env.PAILA_ENV_FILE || path.join(pailaHome, 'paila.env');
  const res = applyRestore({
    files: opened.files,
    pailaHome,
    stateDir: cfg.stateDir,
    envFile,
  });
  console.log(JSON.stringify({ ok: true, createdAt: opened.createdAt, counts: validation.counts, ...res }, null, 2));
}

async function cmdStatus() {
  const cfg = loadConfig();
  const pailaHome = process.env.PAILA_HOME || path.dirname(cfg.stateDir);
  const envFile = process.env.PAILA_ENV_FILE || path.join(pailaHome, 'paila.env');
  const service = new BackupService({
    stateDir: cfg.stateDir,
    pailaHome,
    envFile,
    publicKey: cfg.backup?.publicKey || '',
    intervalMs: cfg.backup?.intervalMs,
    configError: cfg.backup?.configError || '',
  });
  console.log(JSON.stringify(service.getStatus(), null, 2));
}

async function main() {
  const { cmd, flags, positional } = parseArgs(process.argv.slice(2));
  if (flags.help || !cmd) {
    console.log(USAGE);
    process.exitCode = flags.help ? EXIT_OK : EXIT_USAGE;
    return;
  }
  if (cmd === 'keygen') {
    await cmdKeygen(flags);
  } else if (cmd === 'backup') {
    await cmdBackup(flags);
  } else if (cmd === 'verify') {
    await cmdVerify(flags, positional);
  } else if (cmd === 'restore') {
    await cmdRestore(flags, positional);
  } else if (cmd === 'status') {
    await cmdStatus();
  } else {
    throw Object.assign(new Error(`Unknown command: ${cmd}`), { exitCode: EXIT_USAGE });
  }
}

const isEntry = (() => {
  if (!process.argv[1]) return false;
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
  }
})();

if (isEntry) {
  main().catch((err) => {
    console.error(`[paila-backup] ${err?.message || err}`);
    process.exit(err?.exitCode || mapFormatErrorExit(err) || 1);
  });
}
