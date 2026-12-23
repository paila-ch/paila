import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { buildConciseSummary } from './agy-runner.mjs';

const VALID_PROVIDERS = new Set(['gemini', 'openai']);
const DEFAULT_GEMINI_MODEL = 'gemini-3.5-flash-lite';
const DEFAULT_STT_MODEL = DEFAULT_GEMINI_MODEL;
const DEFAULT_OPENAI_MODEL = 'gpt-4o-mini';
const MAX_CONVERSATIONS = 50;
const MAX_TURNS_PER_CONVERSATION = 20;
const MAX_STT_AUDIO_BYTES = 10 * 1024 * 1024;
const AUDIO_MIME_RE = /^audio\/[a-zA-Z0-9.+-]{1,40}(?:;\s*[a-zA-Z0-9._=-]{1,40})*$/;
// Checked together with length % 4; a repeated group overflows the regex stack on multi-MB clips.
const BASE64_RE = /^[A-Za-z0-9+/]+={0,2}$/;
const LANG_TAG_RE = /^[a-zA-Z]{2,3}(?:-[a-zA-Z0-9]{2,8})?$/;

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

  async runPrompt(prompt, { conversationId = null, ephemeral = false, systemPrompt = null, signal = null } = {}) {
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

    if (signal?.aborted) {
      return {
        ok: false,
        text: '',
        summary: 'Cancelled by user.',
        conversationId: conversationId ? String(conversationId) : null,
        error: 'Cancelled by user.',
        cancelled: true,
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
    let timedOut = false;
    const onAbort = () => controller.abort(signal.reason);
    if (signal) {
      signal.addEventListener('abort', onAbort, { once: true });
    }
    const timer = setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, this.#timeoutMs);
    timer.unref?.();

    try {
      const replyText = this.#provider === 'gemini'
        ? await this.#callGemini(history, cleanPrompt, controller.signal, effectiveSystemPrompt)
        : await this.#callOpenAiCompatible(history, cleanPrompt, controller.signal, effectiveSystemPrompt);

      if (signal?.aborted) {
        return {
          ok: false,
          text: '',
          summary: 'Cancelled by user.',
          conversationId: convId,
          error: 'Cancelled by user.',
          cancelled: true,
        };
      }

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
      if (signal?.aborted) {
        return {
          ok: false,
          text: '',
          summary: 'Cancelled by user.',
          conversationId: convId,
          error: 'Cancelled by user.',
          cancelled: true,
        };
      }
      const isAbort = timedOut || err?.name === 'AbortError';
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
      if (signal) {
        signal.removeEventListener('abort', onAbort);
      }
    }
  }

  /**
   * Transcribes a base64-encoded audio clip via Gemini REST (`gemini-3.5-flash-lite` by default).
   * Reads the Gemini API key strictly from `<stateDir>/llm.json` (when backed by disk) or the
   * runner's private in-memory key, and never leaks the key in URLs, responses, or error messages.
   */
  async transcribeAudio({ dataBase64, mimeType = 'audio/wav', language = 'de', model = '' } = {}) {
    let sttModel = DEFAULT_STT_MODEL;
    try {
      sttModel = validateModelName(model, DEFAULT_STT_MODEL);
    } catch (err) {
      return {
        ok: false,
        code: 'INVALID_INPUT',
        status: 400,
        transcript: '',
        model: DEFAULT_STT_MODEL,
        error: err?.message || 'Invalid model name',
      };
    }

    if (typeof dataBase64 !== 'string') {
      return {
        ok: false,
        code: 'INVALID_INPUT',
        status: 400,
        transcript: '',
        model: sttModel,
        error: 'dataBase64 must be a non-empty base64 string',
      };
    }
    const cleanBase64 = dataBase64.replace(/\s+/g, '');
    if (!cleanBase64 || cleanBase64.length % 4 !== 0 || !BASE64_RE.test(cleanBase64)) {
      return {
        ok: false,
        code: 'INVALID_INPUT',
        status: 400,
        transcript: '',
        model: sttModel,
        error: 'dataBase64 must be a valid base64 audio payload',
      };
    }
    const decoded = Buffer.from(cleanBase64, 'base64');
    if (decoded.length === 0) {
      return {
        ok: false,
        code: 'INVALID_INPUT',
        status: 400,
        transcript: '',
        model: sttModel,
        error: 'Audio payload is empty',
      };
    }
    if (decoded.length > MAX_STT_AUDIO_BYTES) {
      return {
        ok: false,
        code: 'PAYLOAD_TOO_LARGE',
        status: 413,
        transcript: '',
        model: sttModel,
        error: 'Decoded audio exceeds 10 MB limit',
      };
    }

    const cleanMime = String(mimeType || 'audio/wav').trim();
    if (!AUDIO_MIME_RE.test(cleanMime)) {
      return {
        ok: false,
        code: 'INVALID_INPUT',
        status: 400,
        transcript: '',
        model: sttModel,
        error: 'Unsupported audio mimeType',
      };
    }

    const rawLang = String(language || 'de').trim();
    const cleanLang = LANG_TAG_RE.test(rawLang) ? rawLang : 'de';

    const creds = this.#resolveGeminiSttCredentials();
    if (!creds.apiKey) {
      return {
        ok: false,
        code: 'NOT_CONFIGURED',
        status: 503,
        transcript: '',
        model: sttModel,
        error: 'Gemini API key is not configured in llm.json',
      };
    }

    const base = creds.endpoint || 'https://generativelanguage.googleapis.com/v1beta';
    const url = `${base}/models/${encodeURIComponent(sttModel)}:generateContent`;
    const body = {
      contents: [
        {
          role: 'user',
          parts: [
            {
              text: `Transcribe the spoken audio verbatim (primary language: ${cleanLang}). Return ONLY the plain transcript text with no quotes, timestamps, markdown, or commentary. If no speech is audible, return an empty string.`,
            },
            {
              inlineData: {
                mimeType: cleanMime,
                data: cleanBase64,
              },
            },
          ],
        },
      ],
      generationConfig: {
        temperature: 0,
      },
    };

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.#timeoutMs);
    timer.unref?.();

    try {
      const res = await this.#fetchFn(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json',
          'x-goog-api-key': creds.apiKey,
        },
        body: JSON.stringify(body),
        signal: controller.signal,
      });
      const data = await res.json().catch(() => null);
      if (!res.ok) {
        const detail = this.#scrubSecret(data?.error?.message || `HTTP ${res.status}`, creds.apiKey);
        return {
          ok: false,
          code: res.status === 429 ? 'RATE_LIMITED' : 'UPSTREAM_ERROR',
          status: res.status === 429 ? 429 : 502,
          transcript: '',
          model: sttModel,
          error: `Gemini STT error (${res.status}): ${detail}`,
        };
      }
      const parts = data?.candidates?.[0]?.content?.parts;
      const transcript = Array.isArray(parts)
        ? parts.map((p) => (typeof p?.text === 'string' ? p.text : '')).join('').trim()
        : '';
      return {
        ok: true,
        transcript,
        model: sttModel,
      };
    } catch (err) {
      const isAbort = err?.name === 'AbortError';
      const rawMsg = isAbort
        ? `Gemini STT request timed out after ${this.#timeoutMs}ms`
        : (err?.message || 'Gemini STT request failed');
      return {
        ok: false,
        code: isAbort ? 'TIMEOUT' : 'UPSTREAM_ERROR',
        status: isAbort ? 504 : 502,
        transcript: '',
        model: sttModel,
        error: this.#scrubSecret(rawMsg, creds.apiKey),
      };
    } finally {
      clearTimeout(timer);
    }
  }

  #resolveGeminiSttCredentials() {
    if (this.#filePath) {
      if (!fs.existsSync(this.#filePath)) {
        return { apiKey: '', endpoint: '' };
      }
      try {
        const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
        if (!raw) return { apiKey: '', endpoint: '' };
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          return { apiKey: '', endpoint: '' };
        }
        const provider = typeof parsed.provider === 'string'
          ? parsed.provider.trim().toLowerCase()
          : 'gemini';
        if (provider && provider !== 'gemini') {
          return { apiKey: '', endpoint: '' };
        }
        const apiKey = typeof parsed.apiKey === 'string' ? parsed.apiKey.trim() : '';
        const endpoint = typeof parsed.endpoint === 'string' && parsed.endpoint.trim()
          ? validateOptionalUrl(parsed.endpoint)
          : '';
        return { apiKey, endpoint };
      } catch {
        return { apiKey: '', endpoint: '' };
      }
    }
    if (this.#provider !== 'gemini') {
      return { apiKey: '', endpoint: '' };
    }
    return { apiKey: this.#apiKey, endpoint: this.#endpoint };
  }

  #scrubSecret(message, secret) {
    const text = String(message ?? '');
    if (!secret) return text;
    return text.split(secret).join('[REDACTED]');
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
