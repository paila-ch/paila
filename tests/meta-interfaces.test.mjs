import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { GoogleAccountManager } from '../brain/src/google-account.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';

function mkJson(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async text() {
      return JSON.stringify(body);
    },
    async json() {
      return body;
    },
  };
}

test('GoogleAccountManager.callGoogleApi enforces googleapis.com allowlist and sendGmail validates/attaches files safely', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-meta-'));
  const jpgPath = path.join(tmpDir, 'snap.jpg');
  fs.writeFileSync(jpgPath, Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]));

  const calls = [];
  const fetchFn = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('oauth2.googleapis.com/token')) {
      return mkJson({ access_token: 'tok-abc', refresh_token: 'ref-1', expires_in: 3600, scope: 'https://mail.google.com/' });
    }
    if (url.includes('openidconnect.googleapis.com/v1/userinfo')) {
      return mkJson({ email: 'luciasassistent@gmail.com', name: 'Lucias Assistent' });
    }
    if (url.includes('gmail.googleapis.com/gmail/v1/users/me/messages/send')) {
      return mkJson({ id: 'msg_123' });
    }
    return mkJson({ ok: true });
  };

  try {
    const mgr = new GoogleAccountManager({
      stateDir: path.join(tmpDir, 'state'),
      clientId: 'cid',
      clientSecret: 'csec',
      fetchFn,
    });
    const start = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    await mgr.handleCallback({ code: 'c1', state: start.state });

    const blocked = await mgr.callGoogleApi({ url: 'https://evil.example.com/steal' });
    assert.equal(blocked.ok, false);
    assert.equal(blocked.status, 400);

    const blockedCreds = await mgr.callGoogleApi({ url: 'https://user:pass@gmail.googleapis.com/gmail/v1/users/me/profile' });
    assert.equal(blockedCreds.ok, false);
    assert.equal(blockedCreds.status, 400);

    const dirAttach = await mgr.sendGmail({ to: 'a@b.com', subject: 'Dir', body: 'x', attachmentPaths: [tmpDir] });
    assert.equal(dirAttach.ok, false);
    assert.equal(dirAttach.status, 400);

    const secretAttach = await mgr.sendGmail({
      to: 'a@b.com',
      subject: 'Secret',
      body: 'x',
      attachmentPaths: [mgr.accountFile],
    });
    assert.equal(secretAttach.ok, false);
    assert.equal(secretAttach.status, 400);

    // Symlink with an innocent name pointing at a credential/state file must be refused too.
    const linkPath = path.join(tmpDir, 'innocent.jpg');
    fs.symlinkSync(mgr.accountFile, linkPath);
    const linkAttach = await mgr.sendGmail({ to: 'a@b.com', subject: 'Link', body: 'x', attachmentPaths: [linkPath] });
    assert.equal(linkAttach.ok, false);
    assert.equal(linkAttach.status, 400);
    const stateFile = path.join(tmpDir, 'state', 'orders.json');
    fs.writeFileSync(stateFile, '{}');
    const stateAttach = await mgr.sendGmail({ to: 'a@b.com', subject: 'State', body: 'x', attachmentPaths: [stateFile] });
    assert.equal(stateAttach.ok, false);
    assert.equal(stateAttach.status, 400);

    const sent = await mgr.sendGmail({
      to: 'test@example.com',
      subject: 'Camera Test',
      body: 'Attached photo',
      attachmentPaths: [jpgPath],
    });
    assert.equal(sent.ok, true);
    assert.equal(sent.messageId, 'msg_123');
    assert.deepEqual(sent.attachments, ['snap.jpg']);

    const gmailCall = calls.find((c) => c.url.includes('messages/send'));
    assert.ok(gmailCall);
    assert.equal(gmailCall.init.headers.Authorization, 'Bearer tok-abc');
    const decodedMime = Buffer.from(JSON.parse(gmailCall.init.body).raw, 'base64url').toString('utf8');
    assert.match(decodedMime, /multipart\/mixed/);
    assert.match(decodedMime, /filename="snap\.jpg"/);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('TelegramChannel.sendMedia uploads files safely and rejects directories or credential files', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-tg-media-'));
  const imgPath = path.join(tmpDir, 'room.jpg');
  fs.writeFileSync(imgPath, Buffer.from('jpeg-data'));
  let sentMethod = '';

  const tg = new TelegramChannel({
    stateDir: tmpDir,
    botToken: '123:ABC',
    ownerChatId: '999',
    fetchFn: async (url) => {
      sentMethod = url;
      return mkJson({ ok: true, result: { message_id: 42 } });
    },
  });

  try {
    const dirRes = await tg.sendMedia({ photoPath: tmpDir });
    assert.equal(dirRes.ok, false);

    const secRes = await tg.sendMedia({ documentPath: path.join(tmpDir, 'telegram.json') });
    assert.equal(secRes.ok, false);

    const credPath = path.join(tmpDir, 'telegram.json');
    if (!fs.existsSync(credPath)) fs.writeFileSync(credPath, '{}');
    const linkPath = path.join(tmpDir, 'innocent.jpg');
    fs.symlinkSync(credPath, linkPath);
    const linkRes = await tg.sendMedia({ photoPath: linkPath });
    assert.equal(linkRes.ok, false);
    assert.match(linkRes.error, /protected credential/);

    const okRes = await tg.sendMedia({ photoPath: imgPath, caption: 'Room' });
    assert.equal(okRes.ok, true);
    assert.equal(okRes.messageId, 42);
    assert.match(sentMethod, /\/sendPhoto$/);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
