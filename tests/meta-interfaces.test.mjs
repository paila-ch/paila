import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { GoogleAccountManager } from '../brain/src/google-account.mjs';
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

test('GoogleAccountManager.callGoogleApi enforces googleapis.com allowlist and sendGmail attaches files', async () => {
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
      stateDir: tmpDir,
      clientId: 'cid',
      clientSecret: 'csec',
      fetchFn,
    });
    const start = mgr.startAuth({ redirectUri: 'http://127.0.0.1:8780/setup/google/callback' });
    await mgr.handleCallback({ code: 'c1', state: start.state });

    const blocked = await mgr.callGoogleApi({ url: 'https://evil.example.com/steal' });
    assert.equal(blocked.ok, false);
    assert.equal(blocked.status, 400);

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

test('mcp-stdio materializes captured media to savedPath and routes Brain meta-tools', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-mcp-media-'));
  const fakeJpgB64 = Buffer.from('x'.repeat(128)).toString('base64');
  let lastUrl = '';

  const fetchFn = async (url, init) => {
    lastUrl = url;
    if (url.endsWith('/mcp')) {
      const body = JSON.parse(init.body);
      if (body.method === 'tools/list') {
        return mkJson({ jsonrpc: '2.0', id: body.id, result: { tools: [{ name: 'phone.camera_snap' }] } });
      }
      return mkJson({
        jsonrpc: '2.0',
        id: body.id,
        result: {
          content: [{ type: 'text', text: JSON.stringify({ ok: true, lens: 'back', imageBase64: fakeJpgB64 }) }],
        },
      });
    }
    if (url.endsWith('/tools/google/gmail/send')) {
      return mkJson({ ok: true, messageId: 'm-99' });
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

    const snapped = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: 'phone_camera_snap', arguments: { lens: 'back' } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', capturesDir: tmpDir, fetchFn }
    );
    const payload = JSON.parse(snapped.result.content[0].text);
    assert.equal(payload.base64Omitted, true);
    assert.equal(payload.imageBase64, undefined);
    assert.ok(payload.savedPath && fs.existsSync(payload.savedPath));

    const mailRes = await forwardRpcMessage(
      { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'paila_google_gmail_send', arguments: { to: 'a@b.ch', subject: 'Hi', body: 'ok' } } },
      { bridgeUrl: 'http://127.0.0.1:8765', companionUrl: 'http://127.0.0.1:8780', bridgeToken: 't', fetchFn }
    );
    assert.equal(lastUrl, 'http://127.0.0.1:8780/tools/google/gmail/send');
    assert.equal(JSON.parse(mailRes.result.content[0].text).messageId, 'm-99');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
