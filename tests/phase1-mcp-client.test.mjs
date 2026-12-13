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

    if (req.method === 'POST' && req.url === '/approvals/decide') {
      if (auth !== `Bearer ${OWNER_TOKEN}`) {
        return send(401, { error: 'Owner authorization required' });
      }
      const { approvalId, approve } = JSON.parse(bodyText);
      const item = approvals.get(approvalId);
      if (!item) return send(404, { error: 'Unknown approvalId' });
      item.status = approve ? 'approved' : 'denied';
      const token = approve ? `pat_${crypto.randomBytes(12).toString('hex')}` : undefined;
      if (token) item._token = token;
      return send(200, { approval: item, ...(token ? { approvalToken: token } : {}) });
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
          if (meta.approvalId && meta.approvalToken) {
            const item = approvals.get(meta.approvalId);
            if (item && item.status === 'approved' && item._token === meta.approvalToken) {
              item.status = 'consumed';
              const payload = { ok: true, mode: 'sip', number: args.number };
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
            const denied = { status: 'denied', reason: 'Invalid approval' };
            return send(200, {
              jsonrpc: '2.0',
              id: rpc.id,
              result: {
                content: [{ type: 'text', text: JSON.stringify(denied) }],
                structuredContent: denied,
                isError: true,
              },
            });
          }
          const id = `apr_${crypto.randomBytes(6).toString('hex')}`;
          const reqObj = { id, toolName: name, status: 'pending', source: meta.source || 'trusted' };
          approvals.set(id, reqObj);
          const payload = { status: 'approval_required', approval: reqObj };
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

  it('executes Tier 0 autonomous tool and completes Tier 2 owner approval round-trip', async () => {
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

    // Owner approves and receives single-use approvalToken
    const decision = await ownerClient.decideApproval(approvalId, true);
    assert.ok(decision.approvalToken.startsWith('pat_'));

    // Retry with approval succeeds
    const second = await agentClient.callTool(
      'phone.call_place',
      { number: '+41310000000' },
      { approvalId, approvalToken: decision.approvalToken }
    );
    assert.equal(second.ok, true);
    assert.equal(second.data.number, '+41310000000');

    // Replay with consumed token is denied
    const replay = await agentClient.callTool(
      'phone.call_place',
      { number: '+41310000000' },
      { approvalId, approvalToken: decision.approvalToken }
    );
    assert.equal(replay.ok, false);
    assert.equal(replay.denied, true);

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

  it('supports ping, deny, untrusted source metadata, error mapping, and validation', async () => {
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
    const { approvalToken } = JSON.parse(approveOut);
    assert.ok(approvalToken.startsWith('pat_'));

    const { stdout: replayOut } = await execFileAsync(
      'node',
      [
        'bridge-client/src/cli.mjs',
        'call',
        'phone.call_place',
        '{"number":"+41315550000"}',
        `--approval-id=${pendingResult.data.approval.id}`,
        '--approval-token',
        approvalToken,
      ],
      { env }
    );
    assert.equal(JSON.parse(replayOut).ok, true);
  });
});
