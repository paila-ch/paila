/**
 * Zero-dependency MCP JSON-RPC 2.0 client for PAILA Hardware Bridge.
 * Works identically in Variant 1 (remote brain over WireGuard/Tailscale/SSH tunnel)
 * and Variant 2 (on-phone Linux brain over http://127.0.0.1:8765).
 */

export class BridgeError extends Error {
  constructor(message, { status = 0, code = null, details = null } = {}) {
    super(message);
    this.name = 'BridgeError';
    this.status = status;
    this.code = code;
    this.details = details;
  }
}

export class PailaMcpClient {
  #baseUrl;
  #bridgeToken;
  #ownerToken;
  #timeoutMs;
  #nextId = 1;

  constructor({
    baseUrl = 'http://127.0.0.1:8765',
    bridgeToken = '',
    ownerToken = '',
    timeoutMs = 15_000,
  } = {}) {
    this.#baseUrl = String(baseUrl).replace(/\/+$/, '');
    this.#bridgeToken = bridgeToken;
    this.#ownerToken = ownerToken;
    this.#timeoutMs = timeoutMs;
  }

  async health() {
    return this.#request('GET', '/health', { auth: 'none' });
  }

  async initialize() {
    return this.#rpc('initialize', {
      protocolVersion: '2025-03-26',
      clientInfo: { name: 'paila-brain', version: '0.1.0' },
      capabilities: {},
    });
  }

  async ping() {
    return this.#rpc('ping', {});
  }

  async listTools() {
    const result = await this.#rpc('tools/list', {});
    return result?.tools ?? [];
  }

  /**
   * Call a smartphone hardware tool on paila-bridge.
   * @param {string} name - e.g. 'phone.device_status'
   * @param {Record<string, unknown>} [args]
   * @param {{ source?: 'trusted'|'untrusted' }} [meta]
   */
  async callTool(name, args = {}, meta = {}) {
    if (!name || typeof name !== 'string' || !name.trim()) {
      throw new BridgeError('Tool name must be a non-empty string');
    }
    if (args != null && (typeof args !== 'object' || Array.isArray(args))) {
      throw new BridgeError('Tool arguments must be a JSON object');
    }
    if (meta != null && (typeof meta !== 'object' || Array.isArray(meta))) {
      throw new BridgeError('Tool _meta must be a JSON object');
    }
    const params = {
      name,
      arguments: args ?? {},
    };
    if (meta && Object.keys(meta).length > 0) {
      params._meta = meta;
    }
    const result = await this.#rpc('tools/call', params);
    const structured = result?.structuredContent ?? parseFirstTextContent(result?.content);
    const failed = Boolean(result?.isError) || structured?.ok === false;
    return {
      ok: !failed,
      isError: failed,
      approvalRequired: structured?.status === 'approval_required',
      denied: structured?.status === 'denied',
      data: structured,
      raw: result,
    };
  }

  async listApprovals() {
    const res = await this.#request('GET', '/approvals', { auth: 'bridge_or_owner' });
    return res?.approvals ?? [];
  }

  async getApproval(id) {
    if (!id || typeof id !== 'string' || !id.trim()) {
      throw new BridgeError('approvalId must be a non-empty string');
    }
    const res = await this.#request('GET', `/approvals/${encodeURIComponent(id.trim())}`, {
      auth: 'bridge_or_owner',
    });
    return res?.approval ?? res;
  }

  async requestApproval({ toolName, arguments: args = {}, source = 'untrusted' } = {}) {
    if (!toolName || typeof toolName !== 'string' || !toolName.trim()) {
      throw new BridgeError('toolName must be a non-empty string');
    }
    if (args != null && (typeof args !== 'object' || Array.isArray(args))) {
      throw new BridgeError('arguments must be a JSON object');
    }
    const res = await this.#request('POST', '/approvals/request', {
      auth: 'bridge',
      body: {
        toolName: toolName.trim(),
        arguments: args ?? {},
        source: String(source || 'untrusted'),
      },
    });
    return res?.approval ?? res;
  }

  async claimApproval(id) {
    if (!id || typeof id !== 'string' || !id.trim()) {
      throw new BridgeError('approvalId must be a non-empty string');
    }
    const res = await this.#request('POST', `/approvals/${encodeURIComponent(id.trim())}/claim`, {
      auth: 'bridge',
    });
    return res?.approval ?? res;
  }

  async completeApproval(id, { ok, result = {} } = {}) {
    if (!id || typeof id !== 'string' || !id.trim()) {
      throw new BridgeError('approvalId must be a non-empty string');
    }
    return this.#request('POST', `/approvals/${encodeURIComponent(id.trim())}/complete`, {
      auth: 'bridge',
      body: {
        ok: Boolean(ok),
        result: result && typeof result === 'object' && !Array.isArray(result) ? result : {},
      },
    });
  }

  async cancelApproval(id) {
    if (!id || typeof id !== 'string' || !id.trim()) {
      throw new BridgeError('approvalId must be a non-empty string');
    }
    return this.#request('POST', `/approvals/${encodeURIComponent(id.trim())}/cancel`, {
      auth: 'bridge',
    });
  }

  async decideApproval(approvalId, approve) {
    if (!this.#ownerToken) {
      throw new BridgeError('ownerToken is required to decide Tier-2 approvals');
    }
    if (!approvalId || typeof approvalId !== 'string' || !approvalId.trim()) {
      throw new BridgeError('approvalId must be a non-empty string');
    }
    return this.#request('POST', '/approvals/decide', {
      auth: 'owner',
      body: { approvalId, approve: Boolean(approve) },
    });
  }

  async #rpc(method, params) {
    const id = this.#nextId++;
    const response = await this.#request('POST', '/mcp', {
      auth: 'bridge',
      body: { jsonrpc: '2.0', id, method, params },
    });
    if (response?.error) {
      throw new BridgeError(response.error.message || 'MCP JSON-RPC error', {
        code: response.error.code,
        details: response.error,
      });
    }
    return response?.result;
  }

  async #request(method, endpoint, { auth = 'bridge', body = null } = {}) {
    const headers = { Accept: 'application/json' };
    if (auth === 'bridge') {
      if (!this.#bridgeToken) {
        throw new BridgeError('bridgeToken is required for MCP calls');
      }
      headers.Authorization = `Bearer ${this.#bridgeToken}`;
    } else if (auth === 'owner') {
      headers.Authorization = `Bearer ${this.#ownerToken}`;
    } else if (auth === 'bridge_or_owner') {
      const token = this.#bridgeToken || this.#ownerToken;
      if (!token) {
        throw new BridgeError('bridgeToken or ownerToken is required to list approvals');
      }
      headers.Authorization = `Bearer ${token}`;
    }
    if (body !== null) {
      headers['Content-Type'] = 'application/json';
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.#timeoutMs);
    try {
      const res = await fetch(`${this.#baseUrl}${endpoint}`, {
        method,
        headers,
        body: body !== null ? JSON.stringify(body) : undefined,
        signal: controller.signal,
      });
      const text = await res.text();
      let json = null;
      try {
        json = text ? JSON.parse(text) : null;
      } catch {
        json = { raw: text };
      }
      if (!res.ok) {
        throw new BridgeError(json?.error || `Bridge HTTP ${res.status}`, {
          status: res.status,
          details: json,
        });
      }
      return json;
    } catch (err) {
      if (err instanceof BridgeError) throw err;
      if (err?.name === 'AbortError') {
        throw new BridgeError(`Bridge request timed out after ${this.#timeoutMs}ms`);
      }
      throw new BridgeError(`Bridge request failed: ${err?.message || err}`);
    } finally {
      clearTimeout(timer);
    }
  }
}

function parseFirstTextContent(content) {
  if (!Array.isArray(content) || content.length === 0) return null;
  const first = content[0];
  if (first?.type !== 'text' || typeof first.text !== 'string') return null;
  try {
    return JSON.parse(first.text);
  } catch {
    return { text: first.text };
  }
}
