import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { GoogleAccountManager } from '../brain/src/google-account.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { forwardRpcMessage } from '../bridge-client/src/mcp-stdio.mjs';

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

test('mcp-stdio materializes captured media cleanly (including structuredContent and batch) and routes Brain meta-tools', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-mcp-media-'));
  const fakeJpgB64 = Buffer.from('x'.repeat(128)).toString('base64');
  const seenRequests = [];

  const fetchFn = async (url, init) => {
    seenRequests.push({ url, method: init?.method || 'GET', body: init?.body ? JSON.parse(init.body) : null });
    if (url.endsWith('/mcp')) {
      const body = JSON.parse(init.body);
      if (body.method === 'tools/list') {
        return mkJson({ jsonrpc: '2.0', id: body.id, result: { tools: [{ name: 'phone.camera_snap' }] } });
      }
      if (body.params?.name === 'phone.batch') {
        const batchPayload = {
          ok: true,
          count: 2,
          results: [
            { tool: 'phone.camera_snap', ok: true, result: { ok: true, lens: 'back', imageBase64: fakeJpgB64 } },
            { tool: 'phone.camera_snap', ok: true, result: { ok: true, lens: 'back', imageBase64: fakeJpgB64 } },
          ],
        };
        return mkJson({
          jsonrpc: '2.0',
          id: body.id,
          result: {
            content: [{ type: 'text', text: JSON.stringify(batchPayload) }],
            structuredContent: batchPayload,
          },
        });
      }
      const snapPayload = { ok: true, lens: 'back', imageBase64: fakeJpgB64 };
      return mkJson({
        jsonrpc: '2.0',
        id: body.id,
        result: {
          content: [{ type: 'text', text: JSON.stringify(snapPayload) }],
          structuredContent: snapPayload,
        },
      });
    }
    if (url.endsWith('/tools/google/gmail/send')) {
      return mkJson({ ok: true, messageId: 'm-99' });
    }
    if (url.endsWith('/devops/run')) {
      return mkJson({ ok: true, bridgeOk: true });
    }
    if (url.endsWith('/skills/paila-room-eyes/toggle')) {
      return mkJson({ ok: true, skill: { id: 'paila-room-eyes', enabled: true } });
    }
    if (url.endsWith('/skills')) {
      return mkJson({ ok: true, skills: [] });
    }
    return mkJson({ error: 'not found' }, 404);
  };

  try {
    const listed = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 1, method: 'tools/list' },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    const names = listed.result.tools.map((t) => t.name);
    assert.ok(names.includes('phone_camera_snap'));
    assert.ok(names.includes('paila_google_gmail_send'));
    assert.ok(names.includes('paila_google_api'));
    assert.ok(names.includes('paila_telegram_send'));
    assert.ok(names.includes('paila_devops_check'));
    assert.ok(names.includes('paila_skills_manage'));

    const snapped = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_camera_snap', arguments: { lens: 'back' } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', capturesDir: tmpDir, fetchFn }
    );
    const payload = JSON.parse(snapped.result.content[0].text);
    assert.equal(payload.base64Omitted, true);
    assert.equal(payload.imageBase64, undefined);
    assert.equal(snapped.result.structuredContent.imageBase64, undefined);
    assert.equal(snapped.result.structuredContent.base64Omitted, true);
    assert.ok(payload.savedPath && fs.existsSync(payload.savedPath));

    // Batch with two identical lens captures must create two distinct files
    const batched = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'phone_batch', arguments: { calls: [] } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', capturesDir: tmpDir, fetchFn }
    );
    const batchOut = JSON.parse(batched.result.content[0].text);
    assert.notEqual(batchOut.results[0].result.savedPath, batchOut.results[1].result.savedPath);
    assert.ok(fs.existsSync(batchOut.results[0].result.savedPath));
    assert.ok(fs.existsSync(batchOut.results[1].result.savedPath));

    const mailRes = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'paila_google_gmail_send', arguments: { to: 'a@b.ch', subject: 'Hi', body: 'ok' } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    assert.equal(seenRequests.at(-1).url, 'http://127.0.0.1:8780/tools/google/gmail/send');
    assert.equal(JSON.parse(mailRes.result.content[0].text).messageId, 'm-99');

    const devopsRes = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'paila_devops_check', arguments: { applyUpdates: false } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    assert.equal(JSON.parse(devopsRes.result.content[0].text).bridgeOk, true);

    const badSkill = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'paila_skills_manage', arguments: { action: 'toggle' } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    assert.equal(badSkill.result.isError, true);

    const okSkill = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'paila_skills_manage', arguments: { action: 'toggle', skillId: 'paila-room-eyes', enabled: true } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    assert.equal(okSkill.result.isError, false);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
