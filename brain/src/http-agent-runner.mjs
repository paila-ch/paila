import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { buildConciseSummary } from './agy-runner.mjs';

const VALID_PROVIDERS = new Set(['gemini', 'openai']);
const DEFAULT_GEMINI_MODEL = 'gemini-3.5-flash-lite';
const DEFAULT_OPENAI_MODEL = 'gpt-4o-mini';
const MAX_CONVERSATIONS = 50;
const MAX_TURNS_PER_CONVERSATION = 20;

function validateOptionalUrl(raw) {
  const trimmed = String(raw ?? '').trim();
  if (!trimmed) return '';
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new TypeError('endpoint must be a valid HTTP(S) URL');
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new TypeError('endpoint must use http: or https:');
  }
  return parsed.toString().replace(/\/+$/, '');
}

function validateModelName(raw, fallback) {
  const trimmed = String(raw ?? '').trim();
  if (!trimmed) return fallback;
  if (!/^[A-Za-z0-9._:/-]{1,128}$/.test(trimmed)) {
    throw new TypeError('Invalid model name');
  }
  return trimmed;
}

/**
 * Pure-HTTP LLM runner for zero-Linux / zero-agy PAILA deployments.
 * Supports Gemini API (default) and OpenAI-compatible HTTP endpoints.
 * Persists runtime configuration to `<stateDir>/llm.json` (mode 0600).
 */
export class HttpAgentRunner {
  #filePath = '';
  #provider = 'gemini';
  #apiKey = '';
  #model = DEFAULT_GEMINI_MODEL;
  #endpoint = '';
  #timeoutMs = 30_000;
  #systemPrompt;
  #fetchFn;
  #conversations = new Map();

  constructor({
    stateDir = '',
    provider = 'gemini',
    apiKey = '',
    model = '',
    endpoint = '',
    timeoutMs = 30_000,
    systemPrompt = 'You are PAILA, a concise, helpful personal assistant running on its own dedicated smartphone.',
    fetchFn = fetch,
  } = {}) {
    if (stateDir) {
      this.#filePath = path.join(stateDir, 'llm.json');
      this.#load();
    }
    this.#timeoutMs = Math.max(500, Number(timeoutMs) || 30_000);
    this.#systemPrompt = String(systemPrompt || '').trim();
    this.#fetchFn = fetchFn;

    const cleanProvider = String(provider || '').trim().toLowerCase();
    if (cleanProvider && VALID_PROVIDERS.has(cleanProvider) && !this.#apiKey && !this.#endpoint) {
      this.#provider = cleanProvider;
    }
    if (String(apiKey || '').trim() && !this.#apiKey) {
      this.#apiKey = String(apiKey).trim();
    }
    if (String(endpoint || '').trim() && !this.#endpoint) {
      this.#endpoint = validateOptionalUrl(endpoint);
    }
    if (String(model || '').trim() && (!this.#model || this.#model === DEFAULT_GEMINI_MODEL)) {
      this.#model = validateModelName(model, this.#defaultModel());
    }
    if (!this.#model) {
      this.#model = this.#defaultModel();
    }
  }

  #defaultModel() {
    return this.#provider === 'openai' ? DEFAULT_OPENAI_MODEL : DEFAULT_GEMINI_MODEL;
  }

  isConfigured() {
    if (this.#provider === 'gemini') {
      return Boolean(this.#apiKey);
    }
    return Boolean(this.#endpoint);
  }

  getStatus() {
    return {
      configured: this.isConfigured(),
      provider: this.#provider,
      model: this.#model,
      endpoint: this.#endpoint ? this.#redactUrl(this.#endpoint) : '',
    };
  }

  async checkAvailable() {
    const status = this.getStatus();
    return {
      installed: true,
      loggedIn: status.configured,
      ...status,
    };
  }

  configure({ provider, apiKey, model, endpoint } = {}) {
    if (provider !== undefined) {
      const p = String(provider || '').trim().toLowerCase();
      if (!VALID_PROVIDERS.has(p)) {
        throw new TypeError(`Unsupported provider "${provider}" (expected gemini or openai)`);
      }
      this.#provider = p;
      if (model === undefined) {
        this.#model = this.#defaultModel();
      }
    }
    if (apiKey !== undefined) {
      this.#apiKey = String(apiKey || '').trim();
    }
    if (endpoint !== undefined) {
      this.#endpoint = validateOptionalUrl(endpoint);
    }
    if (model !== undefined) {
      this.#model = validateModelName(model, this.#defaultModel());
    }
    if (this.#filePath) {
      this.#save();
    }
    return this.getStatus();
  }

  async runPrompt(prompt, { conversationId = null, ephemeral = false, systemPrompt = null } = {}) {
    const cleanPrompt = String(prompt ?? '').trim();
    if (!cleanPrompt) {
      return {
        ok: false,
        text: '',
        summary: 'Prompt must be non-empty',
        conversationId: conversationId ? String(conversationId) : null,
        error: 'Prompt must be non-empty',
      };
    }

    if (!this.isConfigured()) {
      return {
        ok: false,
        text: '',
        summary: 'HTTP LLM runner is not configured (set Gemini API key or LLM endpoint)',
        conversationId: conversationId ? String(conversationId) : null,
        error: 'HTTP LLM runner is not configured',
      };
    }

    const convId = ephemeral
      ? null
      : (conversationId ? String(conversationId) : `http_${crypto.randomBytes(6).toString('hex')}`);
    const history = ephemeral ? [] : this.#getHistory(convId);
    const effectiveSystemPrompt = systemPrompt !== null ? String(systemPrompt).trim() : this.#systemPrompt;

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.#timeoutMs);
    timer.unref?.();

    try {
      const replyText = this.#provider === 'gemini'
        ? await this.#callGemini(history, cleanPrompt, controller.signal, effectiveSystemPrompt)
        : await this.#callOpenAiCompatible(history, cleanPrompt, controller.signal, effectiveSystemPrompt);

      if (!ephemeral && convId) {
        this.#appendHistory(convId, cleanPrompt, replyText);
      }
      const summary = buildConciseSummary(replyText) || replyText;
      return {
        ok: true,
        text: replyText,
        summary,
        conversationId: convId,
      };
    } catch (err) {
      const isAbort = err?.name === 'AbortError';
      const msg = isAbort
        ? `LLM request timed out after ${this.#timeoutMs}ms`
        : (err?.message || 'LLM request failed');
      return {
        ok: false,
        text: '',
        summary: buildConciseSummary(msg) || msg,
        conversationId: convId,
        error: msg,
      };
    } finally {
      clearTimeout(timer);
    }
  }

  async #callGemini(history, prompt, signal, systemPrompt = this.#systemPrompt) {
    const base = this.#endpoint || 'https://generativelanguage.googleapis.com/v1beta';
    const url = `${base}/models/${encodeURIComponent(this.#model)}:generateContent`;
    const contents = [
      ...history.map((m) => ({
        role: m.role === 'assistant' ? 'model' : 'user',
        parts: [{ text: m.text }],
      })),
      { role: 'user', parts: [{ text: prompt }] },
    ];
    const body = { contents };
    if (systemPrompt) {
      body.systemInstruction = { parts: [{ text: systemPrompt }] };
    }
    const headers = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
    };
    if (this.#apiKey) {
      headers['x-goog-api-key'] = this.#apiKey;
    }

    const res = await this.#fetchFn(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
      signal,
    });
    const data = await res.json().catch(() => null);
    if (!res.ok) {
      const detail = data?.error?.message || `HTTP ${res.status}`;
      throw new Error(`Gemini API error (${res.status}): ${detail}`);
    }
    const parts = data?.candidates?.[0]?.content?.parts;
    const text = Array.isArray(parts)
      ? parts.map((p) => (typeof p?.text === 'string' ? p.text : '')).join('').trim()
      : '';
    if (!text) {
      throw new Error('Gemini API returned an empty response');
    }
    return text;
  }

  async #callOpenAiCompatible(history, prompt, signal, systemPrompt = this.#systemPrompt) {
    const url = this.#endpoint;
    const messages = [];
    if (systemPrompt) {
      messages.push({ role: 'system', content: systemPrompt });
    }
    for (const m of history) {
      messages.push({ role: m.role, content: m.text });
    }
    messages.push({ role: 'user', content: prompt });

    const headers = {
      'Content-Type': 'application/json',
      Accept: 'application/json',
    };
    if (this.#apiKey) {
      headers.Authorization = `Bearer ${this.#apiKey}`;
    }

    const res = await this.#fetchFn(url, {
      method: 'POST',
      headers,
      body: JSON.stringify({ model: this.#model, messages }),
      signal,
    });
    const data = await res.json().catch(() => null);
    if (!res.ok) {
      const detail = data?.error?.message || data?.error || `HTTP ${res.status}`;
      throw new Error(`LLM HTTP error (${res.status}): ${detail}`);
    }
    const text = String(
      data?.choices?.[0]?.message?.content ?? data?.text ?? data?.summary ?? ''
    ).trim();
    if (!text) {
      throw new Error('LLM endpoint returned an empty response');
    }
    return text;
  }

  #getHistory(convId) {
    return this.#conversations.get(convId) || [];
  }

  #appendHistory(convId, userText, assistantText) {
    const existing = this.#conversations.get(convId) || [];
    const next = [...existing, { role: 'user', text: userText }, { role: 'assistant', text: assistantText }];
    const trimmed = next.slice(-MAX_TURNS_PER_CONVERSATION * 2);
    this.#conversations.delete(convId);
    this.#conversations.set(convId, trimmed);
    while (this.#conversations.size > MAX_CONVERSATIONS) {
      const oldestKey = this.#conversations.keys().next().value;
      this.#conversations.delete(oldestKey);
    }
  }

  #redactUrl(rawUrl) {
    try {
      const parsed = new URL(rawUrl);
      if (parsed.username) parsed.username = 'REDACTED';
      if (parsed.password) parsed.password = 'REDACTED';
      return parsed.toString().replace(/\/+$/, '');
    } catch {
      return rawUrl;
    }
  }

  #load() {
    if (!this.#filePath || !fs.existsSync(this.#filePath)) return;
    try {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (!raw) return;
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        if (typeof parsed.provider === 'string' && VALID_PROVIDERS.has(parsed.provider)) {
          this.#provider = parsed.provider;
        }
        if (typeof parsed.apiKey === 'string') {
          this.#apiKey = parsed.apiKey.trim();
        }
        if (typeof parsed.model === 'string' && parsed.model.trim()) {
          this.#model = parsed.model.trim();
        }
        if (typeof parsed.endpoint === 'string' && parsed.endpoint.trim()) {
          this.#endpoint = validateOptionalUrl(parsed.endpoint);
        }
      }
    } catch {
      // Ignore corrupt config file
    }
  }

  #save() {
    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    const payload = {
      provider: this.#provider,
      apiKey: this.#apiKey,
      model: this.#model,
      endpoint: this.#endpoint,
    };
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2), { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#filePath);
  }
}
