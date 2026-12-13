#!/usr/bin/env node
/**
 * Phase 3 Zero-Root Android Enterprise Device-Owner QR Provisioning Generator.
 *
 * Produces the standard Android Enterprise JSON payload (identical to Kotlin's
 * ProvisioningPayload.kt) plus an optional self-contained DE/EN setup sheet HTML.
 */

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const ADMIN_COMPONENT = 'io.paila.bridge/io.paila.bridge.admin.PailaDeviceAdminReceiver';
export const DEV_ADB_DPM_COMMAND = `adb shell dpm set-device-owner ${ADMIN_COMPONENT}`;
const ALLOWED_WIFI_SECURITY = new Set(['NONE', 'WPA', 'WEP', 'EAP']);
const CHECKSUM_RE = /^[A-Za-z0-9_-]{43}$/;

export function computeApkChecksum(apkPathOrBuffer) {
  const bytes = Buffer.isBuffer(apkPathOrBuffer)
    ? apkPathOrBuffer
    : fs.readFileSync(String(apkPathOrBuffer));
  return crypto.createHash('sha256').update(bytes).digest('base64url');
}

function validateHttpsUrl(raw) {
  if (typeof raw !== 'string') throw new TypeError('downloadUrl is required');
  const trimmed = raw.trim();
  if (!trimmed) throw new TypeError('downloadUrl is required');
  if (/^https:\/\/[^/?#]*@/i.test(trimmed)) {
    throw new TypeError('downloadUrl must not contain embedded user credentials');
  }
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new TypeError('downloadUrl must be a valid URL');
  }
  if (parsed.protocol !== 'https:' || !parsed.hostname) {
    throw new TypeError('downloadUrl must use https:// with a valid host');
  }
  if (parsed.username || parsed.password) {
    throw new TypeError('downloadUrl must not contain embedded user credentials');
  }
  return parsed.toString();
}

export function buildProvisioningPayload({
  downloadUrl,
  packageChecksum = '',
  apkPath = '',
  locale = 'de_CH',
  timeZone = 'Europe/Zurich',
  leaveAllSystemAppsEnabled = true,
  skipEncryption = false,
  wifi = null,
  ownerDisplayName = '',
  allowedRecipients = [],
} = {}) {
  const safeUrl = validateHttpsUrl(downloadUrl);
  const explicitChecksum = String(packageChecksum ?? '').trim();
  const computedChecksum = apkPath ? computeApkChecksum(apkPath) : '';
  if (explicitChecksum && computedChecksum && explicitChecksum !== computedChecksum) {
    throw new TypeError('packageChecksum does not match SHA-256 checksum of apkPath');
  }
  const checksum = explicitChecksum || computedChecksum;
  if (!CHECKSUM_RE.test(checksum)) {
    throw new TypeError('packageChecksum must be a 43-char URL-safe unpadded Base64 SHA-256 digest (or provide apkPath)');
  }
  const cleanLocale = String(locale ?? '').trim();
  const cleanTz = String(timeZone ?? '').trim();
  if (!cleanLocale) throw new TypeError('locale must be non-empty');
  if (!cleanTz) throw new TypeError('timeZone must be non-empty');

  const payload = {
    'android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME': ADMIN_COMPONENT,
    'android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION': safeUrl,
    'android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM': checksum,
    'android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED': Boolean(leaveAllSystemAppsEnabled),
    'android.app.extra.PROVISIONING_SKIP_ENCRYPTION': Boolean(skipEncryption),
    'android.app.extra.PROVISIONING_LOCALE': cleanLocale,
    'android.app.extra.PROVISIONING_TIME_ZONE': cleanTz,
  };

  if (wifi) {
    const ssid = String(wifi.ssid ?? '').trim();
    const sec = String(wifi.securityType ?? 'WPA').trim().toUpperCase();
    const password = wifi.password !== undefined && wifi.password !== null ? String(wifi.password) : '';
    if (!ssid) throw new TypeError('wifi.ssid must be non-empty');
    if (!ALLOWED_WIFI_SECURITY.has(sec)) {
      throw new TypeError(`Unsupported wifi.securityType: ${sec}`);
    }
    if (sec !== 'NONE' && !password) {
      throw new TypeError(`wifi.password is required for securityType ${sec}`);
    }
    if (sec === 'NONE' && password) {
      throw new TypeError('wifi.password must not be set for securityType NONE');
    }
    payload['android.app.extra.PROVISIONING_WIFI_SSID'] = ssid;
    payload['android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE'] = sec;
    if (sec !== 'NONE' && password) {
      payload['android.app.extra.PROVISIONING_WIFI_PASSWORD'] = password;
    }
    if (wifi.hidden) {
      payload['android.app.extra.PROVISIONING_WIFI_HIDDEN'] = true;
    }
  }

  const extras = {};
  const cleanOwner = String(ownerDisplayName ?? '').trim();
  if (cleanOwner) {
    extras.ownerDisplayName = cleanOwner;
  }
  const cleanRecipients = (Array.isArray(allowedRecipients)
    ? allowedRecipients
    : [allowedRecipients])
    .flatMap((s) => String(s ?? '').split(','))
    .map((s) => s.trim())
    .filter(Boolean);
  if (cleanRecipients.length > 0) {
    extras.allowedRecipientsCsv = cleanRecipients.join(',');
  }
  if (Object.keys(extras).length > 0) {
    payload['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'] = extras;
  }

  return payload;
}

export function redactProvisioningPayload(payload) {
  if (!payload || typeof payload !== 'object') return payload;
  const copy = { ...payload };
  if (
    copy['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'] &&
    typeof copy['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'] === 'object'
  ) {
    copy['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'] = {
      ...copy['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'],
    };
  }
  if ('android.app.extra.PROVISIONING_WIFI_PASSWORD' in copy) {
    copy['android.app.extra.PROVISIONING_WIFI_PASSWORD'] = '<REDACTED>';
  }
  const rawUrl = copy['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION'];
  if (typeof rawUrl === 'string' && rawUrl) {
    try {
      const parsed = new URL(rawUrl);
      if (parsed.username || parsed.password) {
        if (parsed.username) parsed.username = 'REDACTED';
        if (parsed.password) parsed.password = 'REDACTED';
        copy['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION'] = parsed.toString();
      }
    } catch {
    }
  }
  return copy;
}

export function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

export function renderProvisioningSheetHtml(payload, { includeSecrets = false } = {}) {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    throw new TypeError('payload must be a provisioning JSON object');
  }
  const displayPayload = includeSecrets ? payload : redactProvisioningPayload(payload);
  const prettyJson = JSON.stringify(displayPayload, null, 2);
  const checksum = displayPayload['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM'] || '';
  const url = displayPayload['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION'] || '';

  return `<!doctype html>
<html lang="de">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>PAILA Phase 3 — Zero-Root QR Provisioning Sheet</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background: #08111f; color: #f8fafc; margin: 0; padding: 32px 20px; line-height: 1.6; }
    .wrap { max-width: 820px; margin: 0 auto; }
    h1 { font-size: 1.8rem; margin-bottom: 8px; }
    p, li { color: #cbd5e1; }
    .card { background: #111d31; border: 1px solid rgba(148,163,184,0.2); border-radius: 14px; padding: 20px; margin: 18px 0; }
    pre { background: #050a14; padding: 14px; border-radius: 10px; overflow-x: auto; color: #38bdf8; font-size: 0.85rem; }
    code { color: #34d399; }
  </style>
</head>
<body>
  <div class="wrap">
    <h1>PAILA — Ein-Scan Device-Owner Einrichtung</h1>
    <p>Richte ein dediziertes Android-Zweithandy ohne Root per QR-Code als PAILA-Gerät ein.</p>

    <div class="card">
      <h2>1. Factory-Reset &amp; QR-Scan (Consumer-Weg)</h2>
      <ol>
        <li>Dediziertes Android-Smartphone auf Werkseinstellungen zurücksetzen.</li>
        <li>Auf dem Willkommensbildschirm <strong>6× schnell an derselben Stelle tippen</strong>, um den Android-Enterprise-QR-Scanner zu öffnen.</li>
        <li>JSON-Payload unten mit einem lokalen QR-Generator (z. B. <code>qrencode</code>) als QR-Code anzeigen und scannen.</li>
        <li>Android lädt <code>${escapeHtml(url)}</code> (SHA-256: <code>${escapeHtml(checksum)}</code>), setzt PAILA als Device Owner und startet das Live-Status-Gesicht.</li>
      </ol>
    </div>

    <div class="card">
      <h2>2. Entwickler-Weg via ADB (ohne Factory-Reset, sofern keine Konten aktiv)</h2>
      <pre>${escapeHtml(DEV_ADB_DPM_COMMAND)}</pre>
    </div>

    <div class="card">
      <h2>3. Android Enterprise Provisioning JSON${includeSecrets ? '' : ' (Wi-Fi Passwort redaktiert)'}</h2>
      <pre>${escapeHtml(prettyJson)}</pre>
    </div>
  </div>
</body>
</html>
`;
}

const USAGE = `PAILA Phase 3 — Zero-Root QR Provisioning Generator
Usage:
  node provisioning/src/qr-generator.mjs --url <https://.../paila-bridge.apk> (--apk <file.apk> | --checksum <43-char-b64url>)
    [--locale de_CH] [--tz Europe/Zurich] [--owner <name>] [--allow-recipients "+41...,+41..."]
    [--wifi-ssid <ssid> --wifi-security WPA|NONE|WEP|EAP --wifi-pass-env <ENV_VAR> --wifi-hidden]
    [--html <output.html> [--include-secrets-in-html]] [--redact]`;

function parseBoolFlagValue(key, raw) {
  const norm = String(raw).trim().toLowerCase();
  if (norm === 'true' || norm === '1' || norm === 'yes') return true;
  if (norm === 'false' || norm === '0' || norm === 'no') return false;
  throw new Error(`Invalid boolean value for --${key}: ${raw}`);
}

function writePrivateFileAtomic(outPath, content) {
  let existingStat = null;
  try {
    existingStat = fs.lstatSync(outPath);
  } catch (err) {
    if (err?.code !== 'ENOENT') throw err;
  }
  if (existingStat?.isSymbolicLink()) {
    throw new Error(`Refusing to write provisioning sheet through symlink: ${outPath}`);
  }
  const dir = path.dirname(outPath);
  fs.mkdirSync(dir, { recursive: true });
  const tmpPath = path.join(dir, `.paila-qr-${process.pid}-${crypto.randomBytes(6).toString('hex')}.tmp`);
  try {
    fs.writeFileSync(tmpPath, content, { encoding: 'utf8', mode: 0o600, flag: 'wx' });
    fs.chmodSync(tmpPath, 0o600);
    fs.renameSync(tmpPath, outPath);
  } catch (err) {
    try {
      fs.rmSync(tmpPath, { force: true });
    } catch {
    }
    throw err;
  }
}

function parseArgs(argv) {
  const flags = {};
  const boolFlags = new Set(['help', 'redact', 'wifi-hidden', 'include-secrets-in-html']);
  const valueFlags = new Set([
    'url', 'apk', 'checksum', 'locale', 'tz', 'owner', 'allow-recipients',
    'wifi-ssid', 'wifi-security', 'wifi-pass-env', 'html',
  ]);
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '-h' || a === '--help') {
      flags.help = true;
    } else if (a.startsWith('--')) {
      const eq = a.indexOf('=');
      const key = eq !== -1 ? a.slice(2, eq) : a.slice(2);
      if (!boolFlags.has(key) && !valueFlags.has(key)) {
        throw new Error(`Unknown option --${key}`);
      }
      if (eq !== -1) {
        flags[key] = boolFlags.has(key) ? parseBoolFlagValue(key, a.slice(eq + 1)) : a.slice(eq + 1);
      } else if (boolFlags.has(key)) {
        flags[key] = true;
      } else {
        const next = argv[i + 1];
        if (next === undefined || next.startsWith('--')) {
          throw new Error(`Missing value for --${key}`);
        }
        flags[key] = next;
        i++;
      }
    } else {
      throw new Error(`Unexpected positional argument: ${a}`);
    }
  }
  return flags;
}

async function main() {
  const flags = parseArgs(process.argv.slice(2));
  if (flags.help || Object.keys(flags).length === 0) {
    console.log(USAGE);
    return;
  }

  const hasAnyWifiFlag =
    flags['wifi-ssid'] !== undefined ||
    flags['wifi-security'] !== undefined ||
    flags['wifi-pass-env'] !== undefined ||
    Boolean(flags['wifi-hidden']);
  let wifi = null;
  if (hasAnyWifiFlag) {
    const passEnv = flags['wifi-pass-env'] ?? '';
    wifi = {
      ssid: flags['wifi-ssid'] ?? '',
      securityType: flags['wifi-security'] ?? 'WPA',
      password: passEnv ? (process.env[passEnv] || '') : '',
      hidden: Boolean(flags['wifi-hidden']),
    };
  }

  const payload = buildProvisioningPayload({
    downloadUrl: flags.url,
    packageChecksum: flags.checksum ?? '',
    apkPath: flags.apk ?? '',
    locale: flags.locale ?? 'de_CH',
    timeZone: flags.tz ?? 'Europe/Zurich',
    wifi,
    ownerDisplayName: flags.owner ?? '',
    allowedRecipients: flags['allow-recipients'] ?? [],
  });

  if (flags.html !== undefined) {
    const htmlTarget = String(flags.html).trim();
    if (!htmlTarget) {
      throw new Error('--html output path must be non-empty');
    }
    const html = renderProvisioningSheetHtml(payload, {
      includeSecrets: Boolean(flags['include-secrets-in-html']),
    });
    const outPath = path.resolve(htmlTarget);
    writePrivateFileAtomic(outPath, html);
  }

  const output = flags.redact ? redactProvisioningPayload(payload) : payload;
  console.log(JSON.stringify(output, null, 2));
}

const isEntry = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isEntry) {
  main().catch((err) => {
    console.error(`[paila-provisioning] ${err.message}`);
    process.exit(1);
  });
}
