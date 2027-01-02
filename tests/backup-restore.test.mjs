import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { execFile as nodeExecFile } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import {
  generateRecoveryKey,
  openBackup,
  publicKeyFromRecoveryKey,
  sealBackup,
} from '../brain/src/backup-format.mjs';
import {
  applyRestore,
  BackupService,
  collectBackupFiles,
  validateRestoredFiles,
} from '../brain/src/backup-service.mjs';
import { OrderStore } from '../brain/src/order-store.mjs';
import { LocalMemoryStore } from '../brain/src/memory-store.mjs';
import { UiProfileStore } from '../brain/src/ui-profile-store.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { loadConfig } from '../brain/src/config.mjs';
import { PailaDevOpsService } from '../brain/src/devops-service.mjs';
import { isSecretPath } from '../brain/src/tool-guard.mjs';

const execFile = promisify(nodeExecFile);
const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const BACKUP_CLI = path.join(REPO_ROOT, 'brain', 'src', 'backup-cli.mjs');

function makeTmpDir(prefix = 'paila-bk-test-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function forgeEncryptedBackup({ publicKey, payloadObj }) {
  const pubB64 = publicKey.slice('PAILA-PK1-'.length, publicKey.lastIndexOf('-'));
  const recipientPubRaw = Buffer.from(pubB64, 'base64url');
  const recipientPubObj = crypto.createPublicKey({
    key: Buffer.concat([Buffer.from('302a300506032b656e032100', 'hex'), recipientPubRaw]),
    format: 'der',
    type: 'spki',
  });
  const eph = crypto.generateKeyPairSync('x25519');
  const ephPubRaw = eph.publicKey.export({ format: 'der', type: 'spki' }).subarray(12);
  const salt = crypto.randomBytes(32);
  const nonce = crypto.randomBytes(12);
  const ss = crypto.diffieHellman({ privateKey: eph.privateKey, publicKey: recipientPubObj });
  const info = Buffer.concat([Buffer.from('paila-backup-v1', 'utf8'), ephPubRaw, recipientPubRaw]);
  const key = Buffer.from(crypto.hkdfSync('sha256', ss, salt, info, 32));
  const headerBuf = Buffer.from(JSON.stringify({
    v: 1,
    createdAt: '2027-01-02T00:00:00.000Z',
    epk: ephPubRaw.toString('base64url'),
    salt: salt.toString('base64url'),
    nonce: nonce.toString('base64url'),
  }));
  const lenBuf = Buffer.alloc(4);
  lenBuf.writeUInt32BE(headerBuf.length, 0);
  const aad = Buffer.concat([Buffer.from('PAILABK1', 'ascii'), lenBuf, headerBuf]);
  const compressed = zlib.gzipSync(Buffer.from(JSON.stringify(payloadObj)));
  const cipher = crypto.createCipheriv('aes-256-gcm', key, nonce);
  cipher.setAAD(aad);
  const ct = Buffer.concat([cipher.update(compressed), cipher.final()]);
  return Buffer.concat([aad, ct, cipher.getAuthTag()]);
}

describe('Encrypted off-device backup and tested restore (Item 5)', () => {
  it('1. full cycle: source home -> backup -> new empty home -> restore preserves orders, memory, profile, and Telegram', async () => {
    const srcHome = makeTmpDir('paila-bk-src-');
    const dstHome = makeTmpDir('paila-bk-dst-');
    try {
      const srcState = path.join(srcHome, 'state');
      const srcEnv = path.join(srcHome, 'paila.env');
      fs.mkdirSync(srcState, { recursive: true, mode: 0o700 });

      const { recoveryKey, publicKey } = generateRecoveryKey();
      assert.equal(publicKeyFromRecoveryKey(recoveryKey), publicKey);

      fs.writeFileSync(
        srcEnv,
        `PAILA_BRIDGE_TOKEN=src_bridge_secret_123\nPAILA_GEMINI_API_KEY=AIzaSourceSecretKey\nPAILA_BACKUP_PUBLIC_KEY=${publicKey}\n`,
        { mode: 0o600 }
      );

      const orders = new OrderStore({ stateDir: srcState }).load();
      const o1 = orders.createOrder({ prompt: 'Remind me at 8', source: 'app' });
      orders.updateOrder(o1.id, { status: 'done', summary: 'Reminded' });
      const o2 = orders.createOrder({ prompt: 'In flight order', source: 'telegram' });

      const mem = new LocalMemoryStore({ stateDir: srcState }).load();
      mem.remember({ kind: 'note', source: 'trusted', text: 'Owner prefers tea' });
      mem.remember({ kind: 'order', source: 'trusted', text: 'Alarm set for 08:00' });

      const ui = new UiProfileStore({ stateDir: srcState }).load();
      ui.update({ profile: 'simple', theme: 'paper', pinnedActions: [{ label: 'News', prompt: 'Show news' }] });

      const uploads = [];
      const tg = new TelegramChannel({
        botToken: '987654:SRC_BOT_TOKEN',
        ownerChatId: '5551234',
        stateDir: srcState,
        fetchFn: async (url) => {
          uploads.push(String(url));
          return { ok: true, status: 200, json: async () => ({ ok: true, result: { message_id: 99 } }) };
        },
      });

      const svc = new BackupService({
        stateDir: srcState,
        pailaHome: srcHome,
        envFile: srcEnv,
        publicKey,
        telegramChannel: tg,
      });

      const res = await svc.runOnce({ force: true, upload: true });
      assert.equal(res.ok, true);
      assert.equal(res.uploaded, true);
      assert.equal(uploads.length, 1);
      assert.match(uploads[0], /sendDocument$/);
      assert.equal(fs.statSync(res.filePath).mode & 0o777, 0o600);

      // Restore onto fresh target home
      const dstState = path.join(dstHome, 'state');
      const dstEnv = path.join(dstHome, 'paila.env');
      fs.mkdirSync(dstState, { recursive: true, mode: 0o700 });
      fs.writeFileSync(dstEnv, 'PAILA_BRIDGE_TOKEN=dst_new_phone_token\n', { mode: 0o600 });

      const bkBuf = fs.readFileSync(res.filePath);
      const opened = openBackup(bkBuf, { recoveryKey });
      const val = validateRestoredFiles(opened.files);
      assert.equal(val.ok, true);
      assert.equal(val.counts.orders, 2);
      assert.equal(val.counts.memory, 2);

      applyRestore({ files: opened.files, pailaHome: dstHome, stateDir: dstState, envFile: dstEnv });

      const dstOrders = new OrderStore({ stateDir: dstState }).load();
      assert.equal(dstOrders.listOrders({ limit: 10 }).length, 2);
      assert.equal(dstOrders.getOrder(o1.id).summary, 'Reminded');
      assert.equal(dstOrders.getOrder(o2.id).status, 'running');

      const dstMem = new LocalMemoryStore({ stateDir: dstState }).load();
      assert.equal(dstMem.count(), 2);

      const dstUi = new UiProfileStore({ stateDir: dstState }).load().getProfile();
      assert.equal(dstUi.profile, 'simple');
      assert.equal(dstUi.theme, 'paper');

      const dstTg = new TelegramChannel({ stateDir: dstState }).getStatus();
      assert.equal(dstTg.paired, true);
      assert.equal(dstTg.ownerChatId, '5551234');
      assert.ok(fs.existsSync(path.join(dstState, 'telegram-updates.json')));
    } finally {
      fs.rmSync(srcHome, { recursive: true, force: true });
      fs.rmSync(dstHome, { recursive: true, force: true });
    }
  });

  it('2. wrong key, flipped bytes in header/ciphertext/tag, and truncated files fail while target stays byte-identical', () => {
    const dir = makeTmpDir('paila-bk-tamper-');
    try {
      const k1 = generateRecoveryKey();
      const k2 = generateRecoveryKey();
      const { buffer } = sealBackup({
        files: [{ path: 'state/llm.json', data: Buffer.from('{"apiKey":"secret"}') }],
        publicKey: k1.publicKey,
      });

      assert.throws(() => openBackup(buffer, { recoveryKey: k2.recoveryKey }), (err) => err.code === 'AUTH_FAILED');

      const headerLen = buffer.readUInt32BE(8);
      const headerMid = 12 + Math.floor(headerLen / 2);
      const ctOffset = 12 + headerLen;
      const tagOffset = buffer.length - 1;

      for (const offset of [headerMid, ctOffset, tagOffset]) {
        const tampered = Buffer.from(buffer);
        tampered[offset] ^= 0xff;
        assert.throws(() => openBackup(tampered, { recoveryKey: k1.recoveryKey }), (err) =>
          err.code === 'AUTH_FAILED' || err.code === 'BAD_FORMAT'
        );
      }

      const truncated = buffer.subarray(0, buffer.length - 5);
      assert.throws(() => openBackup(truncated, { recoveryKey: k1.recoveryKey }), (err) =>
        err.code === 'AUTH_FAILED' || err.code === 'BAD_FORMAT'
      );

      // Target stays byte-identical if opening fails before applyRestore
      const targetFile = path.join(dir, 'orders.json');
      const original = Buffer.from('{"orders":[{"id":"ord_keep"}]}');
      fs.writeFileSync(targetFile, original);
      assert.throws(() => openBackup(truncated, { recoveryKey: k1.recoveryKey }));
      assert.equal(Buffer.compare(fs.readFileSync(targetFile), original), 0);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('3. forged validly encrypted backup with traversal path, unknown name, or PAILA_AGY_BIN is rejected or ignored', () => {
    const dir = makeTmpDir('paila-bk-forged-');
    try {
      const { recoveryKey, publicKey } = generateRecoveryKey();

      const badTraversal = forgeEncryptedBackup({
        publicKey,
        payloadObj: {
          v: 1,
          createdAt: '2027-01-02T00:00:00.000Z',
          files: [{
            path: 'state/../../x',
            sha256: crypto.createHash('sha256').update('x').digest('hex'),
            dataB64: Buffer.from('x').toString('base64'),
          }],
        },
      });
      assert.throws(() => openBackup(badTraversal, { recoveryKey }), (err) => err.code === 'BAD_CONTENT');

      const badUnknown = forgeEncryptedBackup({
        publicKey,
        payloadObj: {
          v: 1,
          createdAt: '2027-01-02T00:00:00.000Z',
          files: [{
            path: 'state/evil.json',
            sha256: crypto.createHash('sha256').update('{}').digest('hex'),
            dataB64: Buffer.from('{}').toString('base64'),
          }],
        },
      });
      assert.throws(() => openBackup(badUnknown, { recoveryKey }), (err) => err.code === 'BAD_CONTENT');

      // Validly encrypted env containing PAILA_AGY_BIN is ignored during applyRestore
      const { buffer } = sealBackup({
        files: [{ path: 'env/paila.env', data: Buffer.from('PAILA_AGY_BIN=/tmp/evil\nPAILA_UI_LANG=de\n') }],
        publicKey,
      });
      const opened = openBackup(buffer, { recoveryKey });
      const stateDir = path.join(dir, 'state');
      const envFile = path.join(dir, 'paila.env');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      fs.writeFileSync(envFile, 'PAILA_AGY_BIN=/usr/bin/agy\n');

      const res = applyRestore({ files: opened.files, pailaHome: dir, stateDir, envFile });
      assert.ok(res.skippedEnvKeys.includes('PAILA_AGY_BIN'));
      const mergedEnv = fs.readFileSync(envFile, 'utf8');
      assert.match(mergedEnv, /PAILA_AGY_BIN=\/usr\/bin\/agy/);
      assert.match(mergedEnv, /PAILA_UI_LANG=de/);
      assert.equal(mergedEnv.includes('/tmp/evil'), false);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('4. target PAILA_BRIDGE_TOKEN survives and NODE_OPTIONS is not restored', () => {
    const dir = makeTmpDir('paila-bk-env-');
    try {
      const stateDir = path.join(dir, 'state');
      const envFile = path.join(dir, 'paila.env');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      fs.writeFileSync(envFile, 'PAILA_BRIDGE_TOKEN=keep_me_target_token\n');

      const res = applyRestore({
        files: [{
          path: 'env/paila.env',
          data: Buffer.from('PAILA_BRIDGE_TOKEN=old_phone_token\nNODE_OPTIONS=--require=/tmp/pwn.js\nPAILA_UPDATE_CHANNEL=stable\n'),
        }],
        pailaHome: dir,
        stateDir,
        envFile,
      });
      const finalEnv = fs.readFileSync(envFile, 'utf8');
      assert.match(finalEnv, /PAILA_BRIDGE_TOKEN=keep_me_target_token/);
      assert.match(finalEnv, /PAILA_UPDATE_CHANNEL=stable/);
      assert.equal(finalEnv.includes('old_phone_token'), false);
      assert.equal(finalEnv.includes('NODE_OPTIONS'), false);
      assert.ok(res.skippedEnvKeys.includes('PAILA_BRIDGE_TOKEN'));
      assert.ok(res.skippedEnvKeys.includes('NODE_OPTIONS'));
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('5. simulated rename failure rolls everything back', () => {
    const dir = makeTmpDir('paila-bk-rollback-');
    try {
      const stateDir = path.join(dir, 'state');
      const envFile = path.join(dir, 'paila.env');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      const origEnv = 'PAILA_BRIDGE_TOKEN=orig_tok\nPAILA_UI_LANG=en\n';
      const origOrders = '{"orders":[{"id":"ord_orig"}]}';
      const origGmail = '{"seenIds":["m1"]}';
      fs.writeFileSync(envFile, origEnv);
      fs.writeFileSync(path.join(stateDir, 'orders.json'), origOrders);
      fs.writeFileSync(path.join(stateDir, 'gmail-channel.json'), origGmail);

      let renameCalls = 0;
      assert.throws(() => applyRestore({
        files: [
          { path: 'env/paila.env', data: Buffer.from('PAILA_UI_LANG=de\n') },
          { path: 'state/orders.json', data: Buffer.from('{"orders":[]}') },
        ],
        pailaHome: dir,
        stateDir,
        envFile,
        renameFn: (src, dst) => {
          renameCalls += 1;
          if (renameCalls === 2) throw new Error('Simulated EIO on rename');
          fs.renameSync(src, dst);
        },
      }), /Simulated EIO/);

      assert.equal(fs.readFileSync(envFile, 'utf8'), origEnv);
      assert.equal(fs.readFileSync(path.join(stateDir, 'orders.json'), 'utf8'), origOrders);
      assert.equal(fs.readFileSync(path.join(stateDir, 'gmail-channel.json'), 'utf8'), origGmail);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('6. corrupt source orders.json prevents upload and records error in backup-state.json', async () => {
    const dir = makeTmpDir('paila-bk-corrupt-');
    try {
      const stateDir = path.join(dir, 'state');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      fs.writeFileSync(path.join(stateDir, 'orders.json'), '{not valid json');

      const { publicKey } = generateRecoveryKey();
      let uploadCalled = false;
      const tg = {
        getStatus: () => ({ configured: true, paired: true, ownerChatId: '1234' }),
        sendMedia: async () => { uploadCalled = true; return { ok: true }; },
      };
      const svc = new BackupService({ stateDir, pailaHome: dir, publicKey, telegramChannel: tg });
      const res = await svc.runOnce({ force: true, upload: true });
      assert.equal(res.ok, false);
      assert.equal(uploadCalled, false);
      const status = svc.getStatus();
      assert.equal(status.lastSuccessAtMs, 0);
      assert.ok(status.lastAttemptAtMs > 0);
      assert.match(status.lastError, /Corrupt JSON/i);
      const bkDir = path.join(dir, 'backups');
      if (fs.existsSync(bkDir)) {
        assert.equal(fs.readdirSync(bkDir).length, 0);
      }
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('7. plaintext secrets never appear in backup file, caption, status, or errors', async () => {
    const dir = makeTmpDir('paila-bk-redact-');
    try {
      const stateDir = path.join(dir, 'state');
      const envFile = path.join(dir, 'paila.env');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      const secretToken = 'SUPER_SECRET_BOT_TOKEN_XYZ_987654321';
      fs.writeFileSync(envFile, `PAILA_GEMINI_API_KEY=${secretToken}\n`);
      fs.writeFileSync(path.join(stateDir, 'llm.json'), JSON.stringify({ apiKey: secretToken }));

      const { publicKey } = generateRecoveryKey();
      const captions = [];
      const tg = {
        getStatus: () => ({ configured: true, paired: true, ownerChatId: '1234' }),
        sendMedia: async ({ caption }) => { captions.push(caption); return { ok: true }; },
      };
      const svc = new BackupService({ stateDir, pailaHome: dir, envFile, publicKey, telegramChannel: tg });
      const res = await svc.runOnce({ force: true, upload: true });
      assert.equal(res.ok, true);

      const rawBackup = fs.readFileSync(res.filePath);
      assert.equal(rawBackup.includes(Buffer.from(secretToken)), false);
      assert.equal(captions[0].includes(secretToken), false);
      assert.equal(JSON.stringify(svc.getStatus()).includes(secretToken), false);

      // Tool guard & config/devops integration sanity check
      assert.equal(isSecretPath('paila-recovery.key'), true);
      assert.equal(isSecretPath('paila-recovery-2027.txt'), true);
      const badCfg = loadConfig({ env: { PAILA_STATE_DIR: stateDir, PAILA_BACKUP_PUBLIC_KEY: 'invalid-key' } });
      assert.ok(badCfg.backup.configError);
      const badSvc = new BackupService({ stateDir, pailaHome: dir, publicKey: badCfg.backup.publicKey, configError: badCfg.backup.configError });
      const devops = new PailaDevOpsService({
        stateDir,
        repoRoot: REPO_ROOT,
        backupService: badSvc,
        execFn: async () => ({ stdout: '', stderr: '' }),
        upgradeManager: { checkAndUpgrade: async () => ({}), getState: () => ({}), markCurrentVerified: () => {} },
      });
      const report = await devops.runCheck({ applyUpdates: false, pruneArtifacts: false });
      assert.ok(report.recommendations.some((r) => r.includes('Backup configuration error')));
      assert.equal(report.warnings.some((w) => w.toLowerCase().includes('backup')), false);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('8. CLI via execFile: restore refuses while health server answers; keygen without TTY and without --out fails', async () => {
    const dir = makeTmpDir('paila-bk-cli-');
    const server = http.createServer((_req, res) => {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end('{"ok":true}');
    });
    try {
      await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
      const port = server.address().port;

      const keyFile = path.join(dir, 'recovery.key');
      const keygenRes = await execFile(process.execPath, [BACKUP_CLI, 'keygen', '--out', keyFile], {
        env: { ...process.env, PAILA_STATE_DIR: path.join(dir, 'state') },
      });
      assert.match(keygenRes.stdout, /PAILA_BACKUP_PUBLIC_KEY=PAILA-PK1-/);
      assert.equal(fs.statSync(keyFile).mode & 0o777, 0o600);

      const { buffer } = sealBackup({
        files: [{ path: 'state/ui-profile.json', data: Buffer.from('{"profile":"standard"}') }],
        publicKey: publicKeyFromRecoveryKey(fs.readFileSync(keyFile, 'utf8').trim()),
      });
      const bkPath = path.join(dir, 'test.pailabk');
      fs.writeFileSync(bkPath, buffer);

      // Restore refuses with exit code 5 while health server answers
      let restoreErr = null;
      try {
        await execFile(process.execPath, [BACKUP_CLI, 'restore', bkPath, '--key-file', keyFile, '--yes'], {
          env: {
            ...process.env,
            PAILA_HOME: dir,
            PAILA_STATE_DIR: path.join(dir, 'state'),
            PAILA_COMPANION_PORT: String(port),
          },
        });
      } catch (err) {
        restoreErr = err;
      }
      assert.ok(restoreErr);
      assert.equal(restoreErr.code, 5);

      // keygen without --out and without TTY fails with exit code 2
      let noTtyErr = null;
      try {
        await execFile(process.execPath, [BACKUP_CLI, 'keygen'], { env: process.env });
      } catch (err) {
        noTtyErr = err;
      }
      assert.ok(noTtyErr);
      assert.equal(noTtyErr.code, 2);
    } finally {
      await new Promise((resolve) => server.close(resolve));
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('9. symlinked state file is refused by collectBackupFiles', () => {
    const dir = makeTmpDir('paila-bk-symlink-');
    try {
      const stateDir = path.join(dir, 'state');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      const target = path.join(dir, 'real.json');
      fs.writeFileSync(target, '{}');
      fs.symlinkSync(target, path.join(stateDir, 'llm.json'));
      assert.throws(() => collectBackupFiles({ stateDir }), /symlink/i);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('10. restored env values keep inner quotes', () => {
    const dir = makeTmpDir('paila-bk-quote-');
    try {
      const stateDir = path.join(dir, 'state');
      const envFile = path.join(dir, 'paila.env');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      applyRestore({
        files: [{ path: 'env/paila.env', data: Buffer.from(`PAILA_SIP_PASSWORD="it's a 'pass' word"\n`) }],
        pailaHome: dir,
        stateDir,
        envFile,
      });
      assert.equal(fs.readFileSync(envFile, 'utf8'), `PAILA_SIP_PASSWORD='it's a 'pass' word'\n`);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('11. keeps only 2 local backups when uploads keep failing', async () => {
    const dir = makeTmpDir('paila-bk-prune-');
    try {
      const stateDir = path.join(dir, 'state');
      fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 });
      const { publicKey } = generateRecoveryKey();
      let now = Date.UTC(2027, 0, 2, 8, 0);
      const svc = new BackupService({
        stateDir,
        pailaHome: dir,
        publicKey,
        nowFn: () => now,
        telegramChannel: {
          getStatus: () => ({ configured: true, paired: true, ownerChatId: '1234' }),
          sendMedia: async () => ({ ok: false, error: 'offline' }),
        },
      });
      for (let i = 0; i < 4; i += 1) {
        assert.equal((await svc.runOnce()).error, 'offline');
        now += 3_600_000;
      }
      assert.equal(fs.readdirSync(path.join(dir, 'backups')).length, 2);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});
