#!/usr/bin/env node
/**
 * One-command white-glove ADB provisioner for PAILA's dedicated smartphone.
 * Targets ONLY PAILA's own dedicated device over USB/ADB — never the boss's phone.
 */
import fs from 'node:fs';
import path from 'node:path';
import { execFile as nodeExecFile } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';

const execFileAsync = promisify(nodeExecFile);

export const PAILA_PACKAGE = 'io.paila.bridge';
export const PAILA_ADMIN_RECEIVER = 'io.paila.bridge/io.paila.bridge.admin.PailaDeviceAdminReceiver';
export const PAILA_MAIN_ACTIVITY = 'io.paila.bridge/.MainActivity';

const USAGE = `PAILA ADB Provisioner (White-Glove Dedicated Phone Setup)
Usage:
  node provisioning/src/provision-adb.mjs [options]

Options:
  --serial <id>             Target ADB device serial (optional if only one device is connected)
  --apk <path>              Install/upgrade io.paila.bridge APK
  --termux-apk <path>       Install optional Termux APK
  --termux-boot-apk <path>  Install optional Termux:Boot APK (and launch once for BOOT_COMPLETED)
  --adb-tunnel-apk <path>   Install optional adb-tunnel APK
  --set-device-owner        Run dpm set-device-owner for PailaDeviceAdminReceiver
  --launch                  Launch PAILA MainActivity after setup
  --verify                  Check bridge health (127.0.0.1:8765/health) via adb forward
  --dry-run                 Print planned ADB commands without executing them
  -h, --help                Show this help`;

function defaultExec(cmd, args) {
  return execFileAsync(cmd, args, { maxBuffer: 4 * 1024 * 1024 });
}

export function buildAdbArgs(serial, rest) {
  return serial ? ['-s', serial, ...rest] : [...rest];
}

export function parseAdbDevices(stdout) {
  const devices = [];
  for (const line of String(stdout || '').split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('List of devices')) continue;
    const parts = trimmed.split(/\s+/);
    if (parts.length >= 2 && parts[1] === 'device') {
      devices.push(parts[0]);
    }
  }
  return devices;
}

function validateFileExists(filePath, label) {
  const resolved = path.resolve(filePath);
  if (!fs.existsSync(resolved)) {
    throw new Error(`${label} not found: ${resolved}`);
  }
  return resolved;
}

/**
 * Provision a dedicated PAILA phone over ADB.
 */
export async function provisionDevice(
  options = {},
  { execFn = defaultExec, fetchFn = fetch } = {}
) {
  const {
    serial = '',
    apk = '',
    termuxApk = '',
    termuxBootApk = '',
    adbTunnelApk = '',
    setDeviceOwner = false,
    launch = false,
    verify = false,
    dryRun = false,
  } = options;

  const actions = [];
  const runAdb = async (args, label) => {
    const fullArgs = buildAdbArgs(resolvedSerial, args);
    actions.push({ label, cmd: ['adb', ...fullArgs] });
    if (dryRun) {
      return { stdout: '', stderr: '' };
    }
    return execFn('adb', fullArgs);
  };

  let resolvedSerial = String(serial || '').trim();
  if (!resolvedSerial && !dryRun) {
    const { stdout } = await execFn('adb', ['devices']);
    const online = parseAdbDevices(stdout);
    if (online.length === 0) {
      throw new Error('No online ADB devices found. Connect PAILA phone via USB or pass --serial.');
    }
    if (online.length > 1) {
      throw new Error(`Multiple ADB devices connected (${online.join(', ')}). Pass --serial <id>.`);
    }
    resolvedSerial = online[0];
  }

  if (apk) {
    const apkPath = dryRun ? path.resolve(apk) : validateFileExists(apk, 'PAILA APK');
    await runAdb(['install', '-r', apkPath], 'install-paila-apk');
  }

  if (termuxApk) {
    const tPath = dryRun ? path.resolve(termuxApk) : validateFileExists(termuxApk, 'Termux APK');
    await runAdb(['install', '-r', tPath], 'install-termux-apk');
  }

  if (termuxBootApk) {
    const tbPath = dryRun ? path.resolve(termuxBootApk) : validateFileExists(termuxBootApk, 'Termux:Boot APK');
    await runAdb(['install', '-r', tbPath], 'install-termux-boot-apk');
    await runAdb(
      ['shell', 'monkey', '-p', 'com.termux.boot', '-c', 'android.intent.category.LAUNCHER', '1'],
      'activate-termux-boot'
    ).catch(() => {});
  }

  if (adbTunnelApk) {
    const atPath = dryRun ? path.resolve(adbTunnelApk) : validateFileExists(adbTunnelApk, 'adb-tunnel APK');
    await runAdb(['install', '-r', atPath], 'install-adb-tunnel-apk');
  }

  if (setDeviceOwner) {
    await runAdb(['shell', 'dpm', 'set-device-owner', PAILA_ADMIN_RECEIVER], 'set-device-owner');
  }

  if (launch) {
    await runAdb(['shell', 'am', 'start', '-n', PAILA_MAIN_ACTIVITY], 'launch-paila');
  }

  let health = null;
  if (verify) {
    const localPort = 18765;
    await runAdb(['forward', `tcp:${localPort}`, 'tcp:8765'], 'forward-bridge-health');
    try {
      if (dryRun) {
        health = { ok: true, dryRun: true };
      } else {
        const res = await fetchFn(`http://127.0.0.1:${localPort}/health`);
        health = { ok: res.ok, status: res.status };
      }
    } finally {
      await runAdb(['forward', '--remove', `tcp:${localPort}`], 'unforward-bridge-health').catch(() => {});
    }
  }

  return {
    ok: true,
    serial: resolvedSerial || '<auto>',
    dryRun: Boolean(dryRun),
    actions,
    health,
  };
}

export function parseCliArgs(argv) {
  const opts = {
    serial: '',
    apk: '',
    termuxApk: '',
    termuxBootApk: '',
    adbTunnelApk: '',
    setDeviceOwner: false,
    launch: false,
    verify: false,
    dryRun: false,
    help: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '-h' || a === '--help') {
      opts.help = true;
    } else if (a === '--set-device-owner') {
      opts.setDeviceOwner = true;
    } else if (a === '--launch') {
      opts.launch = true;
    } else if (a === '--verify') {
      opts.verify = true;
    } else if (a === '--dry-run') {
      opts.dryRun = true;
    } else if (a === '--serial' || a === '--apk' || a === '--termux-apk' || a === '--termux-boot-apk' || a === '--adb-tunnel-apk') {
      const val = argv[++i];
      if (!val || val.startsWith('--')) {
        throw new Error(`Missing value for ${a}`);
      }
      if (a === '--serial') opts.serial = val;
      if (a === '--apk') opts.apk = val;
      if (a === '--termux-apk') opts.termuxApk = val;
      if (a === '--termux-boot-apk') opts.termuxBootApk = val;
      if (a === '--adb-tunnel-apk') opts.adbTunnelApk = val;
    } else {
      throw new Error(`Unknown option: ${a}`);
    }
  }
  return opts;
}

async function main() {
  const opts = parseCliArgs(process.argv.slice(2));
  if (opts.help || (!opts.apk && !opts.termuxApk && !opts.termuxBootApk && !opts.adbTunnelApk && !opts.setDeviceOwner && !opts.launch && !opts.verify)) {
    console.log(USAGE);
    return;
  }
  const result = await provisionDevice(opts);
  console.log(JSON.stringify(result, null, 2));
}

const isEntry = (() => {
  if (!process.argv[1]) return false;
  const selfPath = fileURLToPath(import.meta.url);
  try {
    return fs.realpathSync(process.argv[1]) === fs.realpathSync(selfPath);
  } catch {
    return path.resolve(process.argv[1]) === selfPath;
  }
})();

if (isEntry) {
  main().catch((err) => {
    console.error(`[paila-provision-adb] ${err.message}`);
    process.exit(1);
  });
}
