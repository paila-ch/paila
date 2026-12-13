import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

import {
  ADMIN_COMPONENT,
  DEV_ADB_DPM_COMMAND,
  computeApkChecksum,
  buildProvisioningPayload,
  redactProvisioningPayload,
  renderProvisioningSheetHtml,
} from '../provisioning/src/qr-generator.mjs';

const execFileAsync = promisify(execFile);

describe('Phase 3: Zero-Root Device-Owner QR Provisioning', () => {
  it('computes 43-char URL-safe Base64 SHA-256 APK checksum and builds valid payload', () => {
    const checksum = computeApkChecksum(Buffer.from('paila-apk-bytes', 'utf8'));
    assert.equal(checksum.length, 43);
    assert.match(checksum, /^[A-Za-z0-9_-]{43}$/);

    const payload = buildProvisioningPayload({
      downloadUrl: 'https://github.com/paila-ch/paila/releases/latest/download/paila-bridge.apk',
      packageChecksum: checksum,
      wifi: { ssid: 'PailaHome', securityType: 'wpa', password: 'wifi-secret-password', hidden: true },
      ownerDisplayName: 'Stephan',
      allowedRecipients: ['+41791234567', '+41790001122'],
    });

    assert.equal(payload['android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME'], ADMIN_COMPONENT);
    assert.equal(payload['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM'], checksum);
    assert.equal(payload['android.app.extra.PROVISIONING_WIFI_SSID'], 'PailaHome');
    assert.equal(payload['android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE'], 'WPA');
    assert.equal(payload['android.app.extra.PROVISIONING_WIFI_HIDDEN'], true);
    assert.equal(payload['android.app.extra.PROVISIONING_TIME_ZONE'], 'Europe/Zurich');
    assert.deepEqual(payload['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'], {
      ownerDisplayName: 'Stephan',
      allowedRecipientsCsv: '+41791234567,+41790001122',
    });

    const redacted = redactProvisioningPayload(payload);
    assert.equal(redacted['android.app.extra.PROVISIONING_WIFI_PASSWORD'], '<REDACTED>');
    assert.equal(payload['android.app.extra.PROVISIONING_WIFI_PASSWORD'], 'wifi-secret-password');
  });

  it('rejects insecure URLs, embedded credentials, invalid/mismatched checksums, and incomplete Wi-Fi credentials', () => {
    const validChecksum = computeApkChecksum(Buffer.from('abc'));
    assert.throws(
      () => buildProvisioningPayload({ downloadUrl: 'http://example.com/a.apk', packageChecksum: validChecksum }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({ downloadUrl: 'https://user:secret@paila.io/a.apk', packageChecksum: validChecksum }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({ downloadUrl: 'https://@paila.io/a.apk', packageChecksum: validChecksum }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({ downloadUrl: 'https://paila.io/a.apk', packageChecksum: 'bad' }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({
        downloadUrl: 'https://paila.io/a.apk',
        packageChecksum: validChecksum,
        wifi: { ssid: 'Home', securityType: 'WPA', password: '' },
      }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({
        downloadUrl: 'https://paila.io/a.apk',
        packageChecksum: validChecksum,
        wifi: { ssid: 'OpenLeak', securityType: 'NONE', password: 'accidental-secret' },
      }),
      TypeError
    );
    assert.throws(
      () => buildProvisioningPayload({
        downloadUrl: 'https://paila.io/a.apk',
        packageChecksum: validChecksum,
        wifi: { ssid: 'Home', securityType: 'WPA3', password: 'pw' },
      }),
      TypeError
    );

    const openWifiPayload = buildProvisioningPayload({
      downloadUrl: 'https://paila.io/a.apk',
      packageChecksum: validChecksum,
      wifi: { ssid: 'OpenGuest', securityType: 'none' },
      allowedRecipients: ['+41791234567, +41790001122 ', null],
    });
    assert.equal(openWifiPayload['android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE'], 'NONE');
    assert.equal('android.app.extra.PROVISIONING_WIFI_PASSWORD' in openWifiPayload, false);
    assert.deepEqual(openWifiPayload['android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE'], {
      allowedRecipientsCsv: '+41791234567,+41790001122',
    });

    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-p3-chk-'));
    try {
      const fakeApk = path.join(tmpDir, 'app.apk');
      fs.writeFileSync(fakeApk, 'real-apk-bytes');
      const otherChecksum = computeApkChecksum(Buffer.from('different-apk-bytes'));
      assert.throws(
        () => buildProvisioningPayload({
          downloadUrl: 'https://paila.io/a.apk',
          packageChecksum: otherChecksum,
          apkPath: fakeApk,
        }),
        TypeError
      );
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('renders XSS-safe HTML setup sheet with redacted Wi-Fi password by default', () => {
    const checksum = computeApkChecksum(Buffer.from('apk-data'));
    const payload = buildProvisioningPayload({
      downloadUrl: 'https://paila.io/releases/paila-bridge.apk',
      packageChecksum: checksum,
      wifi: { ssid: '<script>alert(1)</script>', securityType: 'WPA', password: 'super-secret-wifi-pass' },
      ownerDisplayName: '<b>Stephan</b>',
    });

    const html = renderProvisioningSheetHtml(payload);
    assert.ok(!html.includes('<script>alert(1)</script>'));
    assert.ok(html.includes('&lt;script&gt;alert(1)&lt;/script&gt;'));
    assert.ok(!html.includes('super-secret-wifi-pass'));
    assert.ok(html.includes('&lt;REDACTED&gt;'));
    assert.ok(html.includes(DEV_ADB_DPM_COMMAND));

    const htmlWithSecrets = renderProvisioningSheetHtml(payload, { includeSecrets: true });
    assert.ok(htmlWithSecrets.includes('super-secret-wifi-pass'));

    // Hand-constructed payload with embedded URL credentials must be redacted everywhere in HTML
    const rawCredPayload = {
      ...payload,
      'android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION':
        'https://deploy_user:deploy_secret_token@paila.io/releases/paila-bridge.apk',
    };
    const credRedactedHtml = renderProvisioningSheetHtml(rawCredPayload);
    assert.ok(!credRedactedHtml.includes('deploy_secret_token'));
    assert.ok(!credRedactedHtml.includes('deploy_user'));
  });

  it('runs qr-generator CLI end-to-end with APK file, env Wi-Fi secret, and HTML output', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-p3-'));
    try {
      const fakeApk = path.join(tmpDir, 'fake.apk');
      const outHtml = path.join(tmpDir, 'sheet.html');
      fs.writeFileSync(fakeApk, 'synthetic-apk-content');
      // Pre-create with permissive mode to verify CLI enforces 0600 on overwrite.
      fs.writeFileSync(outHtml, 'old', { mode: 0o644 });
      fs.chmodSync(outHtml, 0o644);

      const { stdout } = await execFileAsync(
        process.execPath,
        [
          'provisioning/src/qr-generator.mjs',
          '--url', 'https://paila.io/releases/app-debug.apk',
          '--apk', fakeApk,
          '--wifi-ssid', 'StudioWifi',
          '--wifi-security', 'WPA',
          '--wifi-pass-env', 'TEST_PAILA_WIFI_PW',
          '--owner', 'Stephan',
          '--html', outHtml,
          '--redact',
        ],
        {
          cwd: path.resolve('.'),
          env: { ...process.env, TEST_PAILA_WIFI_PW: 'hidden-pw-123' },
        }
      );

      const parsed = JSON.parse(stdout);
      assert.equal(parsed['android.app.extra.PROVISIONING_WIFI_PASSWORD'], '<REDACTED>');
      assert.equal(parsed['android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM'].length, 43);
      assert.ok(fs.existsSync(outHtml));
      assert.equal(fs.statSync(outHtml).mode & 0o777, 0o600);
      const html = fs.readFileSync(outHtml, 'utf8');
      assert.ok(!html.includes('hidden-pw-123'));

      // --include-secrets-in-html=0 and --redact=FALSE must parse boolean values strictly
      const outHtml2 = path.join(tmpDir, 'sheet-bool.html');
      const { stdout: unredactedOut } = await execFileAsync(
        process.execPath,
        [
          'provisioning/src/qr-generator.mjs',
          '--url', 'https://paila.io/releases/app-debug.apk',
          '--apk', fakeApk,
          '--wifi-ssid', 'StudioWifi',
          '--wifi-security', 'WPA',
          '--wifi-pass-env', 'TEST_PAILA_WIFI_PW',
          '--html', outHtml2,
          '--include-secrets-in-html=0',
          '--redact=FALSE',
        ],
        {
          cwd: path.resolve('.'),
          env: { ...process.env, TEST_PAILA_WIFI_PW: 'hidden-pw-123' },
        }
      );
      assert.equal(JSON.parse(unredactedOut)['android.app.extra.PROVISIONING_WIFI_PASSWORD'], 'hidden-pw-123');
      assert.ok(!fs.readFileSync(outHtml2, 'utf8').includes('hidden-pw-123'));

      // Refuses to follow a symlink for --html output
      const victimFile = path.join(tmpDir, 'victim.txt');
      const symlinkHtml = path.join(tmpDir, 'symlink.html');
      fs.writeFileSync(victimFile, 'untouched');
      fs.symlinkSync(victimFile, symlinkHtml);
      await assert.rejects(() =>
        execFileAsync(
          process.execPath,
          [
            'provisioning/src/qr-generator.mjs',
            '--url', 'https://paila.io/releases/app-debug.apk',
            '--apk', fakeApk,
            '--html', symlinkHtml,
          ],
          { cwd: path.resolve('.') }
        )
      );
      assert.equal(fs.readFileSync(victimFile, 'utf8'), 'untouched');

      // Orphan --wifi-pass-env without --wifi-ssid must fail instead of silently dropping Wi-Fi
      await assert.rejects(() =>
        execFileAsync(
          process.execPath,
          [
            'provisioning/src/qr-generator.mjs',
            '--url', 'https://paila.io/releases/app-debug.apk',
            '--apk', fakeApk,
            '--wifi-pass-env', 'TEST_PAILA_WIFI_PW',
          ],
          {
            cwd: path.resolve('.'),
            env: { ...process.env, TEST_PAILA_WIFI_PW: 'hidden-pw-123' },
          }
        )
      );
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});
