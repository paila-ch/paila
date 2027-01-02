import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import crypto from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { PailaMcpClient, BridgeError } from '../bridge-client/src/mcp-client.mjs';

const execFileAsync = promisify(execFile);

const BRIDGE_TOKEN = 'test_bridge_tok_01';
const OWNER_TOKEN = 'test_owner_tok_02';

function createMockBridgeServer() {
  const approvals = new Map();

  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const bodyText = Buffer.concat(chunks).toString('utf8');
    const auth = req.headers.authorization || '';

    const send = (status, obj) => {
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(obj));
    };

    if (req.method === 'GET' && req.url === '/health') {
      return send(200, { ok: true, service: 'paila-bridge', version: '0.1.0' });
    }

    if (req.method === 'GET' && req.url === '/approvals') {
      if (auth !== `Bearer ${BRIDGE_TOKEN}` && auth !== `Bearer ${OWNER_TOKEN}`) {
        return send(401, { error: 'Unauthorized' });
      }
      return send(200, { approvals: [...approvals.values()] });
    }

    if (req.method === 'POST' && req.url === '/approvals/request') {
      if (auth !== `Bearer ${BRIDGE_TOKEN}`) {
        return send(401, { error: 'Unauthorized' });
      }
      const { toolName, arguments: args = {}, source = 'untrusted' } = JSON.parse(bodyText);
      const id = `apr_${crypto.randomBytes(6).toString('hex')}`;
      const item = {
        id,
        toolName,
        executor: 'brain',
        source,
        argsSummary: JSON.stringify(args),
        status: 'pending',
      };
      approvals.set(id, item);
      return send(202, { approval: item });
    }

    if (req.method === 'GET' && req.url.startsWith('/approvals/')) {
      if (auth !== `Bearer ${BRIDGE_TOKEN}` && auth !== `Bearer ${OWNER_TOKEN}`) {
        return send(401, { error: 'Unauthorized' });
      }
      const id = decodeURIComponent(req.url.slice('/approvals/'.length));
      const item = approvals.get(id);
      if (!item) return send(404, { error: 'Unknown approvalId' });
      return send(200, item);
    }

    const actionMatch = req.method === 'POST' && req.url.match(/^\/approvals\/([^/]+)\/(claim|complete|cancel)$/);
    if (actionMatch) {
      if (auth !== `Bearer ${BRIDGE_TOKEN}`) {
        return send(401, { error: 'Unauthorized' });
      }
      const id = decodeURIComponent(actionMatch[1]);
      const action = actionMatch[2];
      const item = approvals.get(id);
      if (!item) return send(409, { error: 'Unknown approvalId' });
      if (action === 'claim') {
        if (item.status !== 'approved') return send(409, { error: 'Cannot claim' });
        item.status = 'executing';
        return send(200, { approval: item });
      }
      if (action === 'complete') {
        if (item.status !== 'executing') return send(409, { error: 'Not executing' });
        const { ok, result } = JSON.parse(bodyText);
        item.status = ok ? 'executed' : 'failed';
        item.result = result ?? {};
        return send(200, { ok: true });
      }
      if (action === 'cancel') {
        if (item.status !== 'pending') return send(409, { error: 'Not pending' });
        item.status = 'denied';
        return send(200, { ok: true });
      }
    }

    if (req.method === 'POST' && req.url === '/approvals/decide') {
      if (auth !== `Bearer ${OWNER_TOKEN}`) {
        return send(401, { error: 'Owner authorization required' });
      }
      const { approvalId, approve } = JSON.parse(bodyText);
      const item = approvals.get(approvalId);
      if (!item) return send(404, { error: 'Unknown approvalId' });
      if (item.status !== 'pending') return send(409, { error: 'Already decided', approval: item });
      if (!approve) {
        item.status = 'denied';
      } else if (item.executor === 'brain') {
        item.status = 'approved';
      } else {
        item.status = 'executed';
        item.result = { ok: true, mode: 'sip', number: item._args?.number || '' };
      }
      return send(200, { approval: item });
    }

    if (req.method === 'POST' && req.url === '/mcp') {
      if (auth !== `Bearer ${BRIDGE_TOKEN}`) {
        return send(401, { error: 'Unauthorized' });
      }
      const rpc = JSON.parse(bodyText);
      if (rpc.method === 'ping') {
        return send(200, { jsonrpc: '2.0', id: rpc.id, result: {} });
      }
      if (rpc.method === 'initialize') {
        return send(200, {
          jsonrpc: '2.0',
          id: rpc.id,
          result: {
            protocolVersion: '2025-03-26',
            capabilities: { tools: {} },
            serverInfo: { name: 'paila-bridge', version: '0.1.0' },
          },
        });
      }
      if (rpc.method === 'tools/list') {
        return send(200, {
          jsonrpc: '2.0',
          id: rpc.id,
          result: {
            tools: [
              { name: 'phone.device_status', description: 'Status', annotations: { pailaTier: 0 } },
              { name: 'phone.call_place', description: 'Place call', annotations: { pailaTier: 2 } },
            ],
          },
        });
      }
      if (rpc.method === 'tools/call') {
        const { name, arguments: args = {}, _meta: meta = {} } = rpc.params;
        if (name === 'phone.device_status') {
          if (args.simulateError) {
            const errPayload = { ok: false, error: 'Simulated hardware error' };
            return send(200, {
              jsonrpc: '2.0',
              id: rpc.id,
              result: {
                content: [{ type: 'text', text: JSON.stringify(errPayload) }],
                structuredContent: errPayload,
                isError: false,
              },
            });
          }
          const payload = { batteryPct: 82, charging: true, modeHint: 'docked' };
          return send(200, {
            jsonrpc: '2.0',
            id: rpc.id,
            result: {
              content: [{ type: 'text', text: JSON.stringify(payload) }],
              structuredContent: payload,
              isError: false,
            },
          });
        }
        if (name === 'phone.call_place') {
          const id = `apr_${crypto.randomBytes(6).toString('hex')}`;
          const reqObj = {
            id,
            toolName: name,
            executor: 'bridge',
            status: 'pending',
            source: meta.source || 'trusted',
            _args: args,
          };
          approvals.set(id, reqObj);
          const payload = { status: 'approval_required', approval: { id, toolName: name, executor: 'bridge', status: 'pending', source: reqObj.source } };
          return send(200, {
            jsonrpc: '2.0',
            id: rpc.id,
            result: {
              content: [{ type: 'text', text: JSON.stringify(payload) }],
              structuredContent: payload,
              isError: true,
            },
          });
        }
      }
      return send(200, {
        jsonrpc: '2.0',
        id: rpc.id,
        error: { code: -32601, message: 'Method not found' },
      });
    }

    send(404, { error: 'Not found' });
  });

  return server;
}

describe('Phase 1: PailaMcpClient + Hardware Bridge Contract', () => {
  let server;
  let baseUrl;

  before(async () => {
    server = createMockBridgeServer();
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address();
    baseUrl = `http://127.0.0.1:${port}`;
  });

  after(async () => {
    await new Promise((resolve) => server.close(resolve));
  });

  it('checks health, initializes MCP, and lists hardware tools', async () => {
    const client = new PailaMcpClient({ baseUrl, bridgeToken: BRIDGE_TOKEN });
    const h = await client.health();
    assert.equal(h.ok, true);
    assert.equal(h.service, 'paila-bridge');

    const init = await client.initialize();
    assert.equal(init.serverInfo.name, 'paila-bridge');

    const tools = await client.listTools();
    assert.equal(tools.length, 2);
    assert.equal(tools[0].name, 'phone.device_status');
  });

  it('rejects unauthenticated requests cleanly', async () => {
    const badClient = new PailaMcpClient({ baseUrl, bridgeToken: 'wrong' });
    await assert.rejects(() => badClient.listTools(), (err) => {
      assert.ok(err instanceof BridgeError);
      assert.equal(err.status, 401);
      return true;
    });
  });

  it('executes Tier 0 autonomous tool and completes Tier 2 and external approval lifecycles without tokens', async () => {
    const agentClient = new PailaMcpClient({ baseUrl, bridgeToken: BRIDGE_TOKEN });
    const ownerClient = new PailaMcpClient({ baseUrl, bridgeToken: BRIDGE_TOKEN, ownerToken: OWNER_TOKEN });

    const status = await agentClient.callTool('phone.device_status');
    assert.equal(status.ok, true);
    assert.equal(status.data.modeHint, 'docked');

    // Tier 2 without approval -> approval_required
    const first = await agentClient.callTool('phone.call_place', { number: '+41310000000' });
    assert.equal(first.ok, false);
    assert.equal(first.approvalRequired, true);
    const approvalId = first.data.approval.id;
    assert.ok(approvalId.startsWith('apr_'));

    // Agent without ownerToken cannot approve
    await assert.rejects(() => agentClient.decideApproval(approvalId, true), BridgeError);

    // Owner approves; response contains no approvalToken / pat_
    const decision = await ownerClient.decideApproval(approvalId, true);
    assert.equal(decision.approvalToken, undefined);
    assert.equal(decision.approval.status, 'executed');

    const detail = await agentClient.getApproval(approvalId);
    assert.equal(detail.status, 'executed');
    assert.equal(detail.result.number, '+41310000000');

    // External Brain approval lifecycle: request -> decide -> claim (once) -> complete
    const extReq = await agentClient.requestApproval({
      toolName: 'paila.gmail_send',
      arguments: { to: 'a@b.ch', subject: 'Hi', body: 'Hello' },
      source: 'untrusted',
    });
    assert.equal(extReq.status, 'pending');
    const extDecided = await ownerClient.decideApproval(extReq.id, true);
    assert.equal(extDecided.approval.status, 'approved');
    const claimed = await agentClient.claimApproval(extReq.id);
    assert.equal(claimed.status, 'executing');
    await assert.rejects(() => agentClient.claimApproval(extReq.id), (err) => err.status === 409);
    await agentClient.completeApproval(extReq.id, { ok: true, result: { messageId: 'm1' } });
    const extDetail = await agentClient.getApproval(extReq.id);
    assert.equal(extDetail.status, 'executed');
    assert.equal(extDetail.result.messageId, 'm1');

    // Owner-only client (without bridgeToken) can list approvals
    const ownerOnlyClient = new PailaMcpClient({ baseUrl, ownerToken: OWNER_TOKEN });
    const listed = await ownerOnlyClient.listApprovals();
    assert.ok(Array.isArray(listed));
    assert.ok(listed.some((a) => a.id === approvalId));

    // Handler returning { ok: false } is surfaced as ok: false / isError: true
    const failedTool = await agentClient.callTool('phone.device_status', { simulateError: true });
    assert.equal(failedTool.ok, false);
    assert.equal(failedTool.isError, true);
  });

  it('supports ping, deny, cancel, untrusted source metadata, error mapping, and validation', async () => {
    const agentClient = new PailaMcpClient({ baseUrl, bridgeToken: BRIDGE_TOKEN });
    const ownerClient = new PailaMcpClient({ baseUrl, bridgeToken: BRIDGE_TOKEN, ownerToken: OWNER_TOKEN });

    const pong = await agentClient.ping();
    assert.deepEqual(pong, {});

    // Client-side validation rejects non-object arguments / _meta and blank names
    await assert.rejects(() => agentClient.callTool('  '), BridgeError);
    await assert.rejects(() => agentClient.callTool('phone.device_status', ['bad']), BridgeError);
    await assert.rejects(() => agentClient.callTool('phone.device_status', {}, 'untrusted'), BridgeError);
    await assert.rejects(() => ownerClient.decideApproval('', true), BridgeError);

    // Unknown JSON-RPC method surfaces BridgeError with JSON-RPC code
    await assert.rejects(() => agentClient.callTool('phone.does_not_exist'), (err) => {
      assert.ok(err instanceof BridgeError);
      assert.equal(err.code, -32601);
      return true;
    });

    // Untrusted source flows through _meta and can be denied by owner
    const pending = await agentClient.callTool('phone.call_place', { number: '+41310000002' }, { source: 'untrusted' });
    assert.equal(pending.approvalRequired, true);
    assert.equal(pending.data.approval.source, 'untrusted');

    const denied = await ownerClient.decideApproval(pending.data.approval.id, false);
    assert.equal(denied.approval.status, 'denied');
    assert.equal(denied.approvalToken, undefined);

    // Cancel pending approval
    const ext2 = await agentClient.requestApproval({ toolName: 'paila.telegram_send', arguments: { text: 'hi' } });
    await agentClient.cancelApproval(ext2.id);
    assert.equal((await agentClient.getApproval(ext2.id)).status, 'denied');
  });

  it('executes bridge CLI commands including --key=value flags and exit codes', async () => {
    const env = {
      ...process.env,
      PAILA_BRIDGE_URL: baseUrl,
      PAILA_BRIDGE_TOKEN: BRIDGE_TOKEN,
      PAILA_OWNER_TOKEN: OWNER_TOKEN,
    };

    const { stdout: healthOut } = await execFileAsync('node', ['bridge-client/src/cli.mjs', 'health'], { env });
    assert.equal(JSON.parse(healthOut).ok, true);

    const { stdout: okCallOut } = await execFileAsync(
      'node',
      ['bridge-client/src/cli.mjs', 'call', 'phone.device_status'],
      { env }
    );
    assert.equal(JSON.parse(okCallOut).ok, true);

    // approval_required exits with code 1 and prints JSON result
    let pendingResult;
    await assert.rejects(
      () => execFileAsync(
        'node',
        ['bridge-client/src/cli.mjs', 'call', 'phone.call_place', '{"number":"+41315550000"}', '--source=untrusted'],
        { env }
      ),
      (err) => {
        assert.equal(err.code, 1);
        pendingResult = JSON.parse(err.stdout);
        return true;
      }
    );
    assert.equal(pendingResult.approvalRequired, true);
    assert.equal(pendingResult.data.approval.source, 'untrusted');

    const { stdout: approveOut } = await execFileAsync(
      'node',
      ['bridge-client/src/cli.mjs', 'approve', pendingResult.data.approval.id],
      { env }
    );
    const decided = JSON.parse(approveOut);
    assert.equal(decided.approvalToken, undefined);
    assert.equal(decided.approval.status, 'executed');
  });
});
