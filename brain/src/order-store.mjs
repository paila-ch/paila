import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

const VALID_SOURCES = new Set(['app', 'voice', 'telegram', 'email', 'proposal', 'briefing']);
const VALID_STATUSES = new Set(['running', 'done', 'waiting_approval', 'error', 'cancelled', 'interrupted']);

const DEFAULT_INTERRUPTION_NOTE =
  'PAILA restarted before this was finished. Part of it may already be done. Nothing was repeated automatically.';

const SYNTHETIC_VOICE_PROMPTS = [
  'Bitte höre dir diese Sprachnachricht an und führe meine Anfrage direkt aus.',
  'Please listen to this voice message and handle my request directly.',
];
const SYNTHETIC_FILE_PROMPTS = [
  'Please inspect the attached file(s).',
  'Bitte schau dir die angehängte(n) Datei(en) an.',
];
const ATTACHED_FILES_RE = /(?:\r?\n)?\[Attached files:[^\]]*\]\s*$/;
const MAX_TAINT_REASONS = 10;

function normalizeTaintReasons(raw) {
  if (!Array.isArray(raw)) return [];
  const out = [];
  for (const item of raw) {
    const clean = String(item ?? '').trim().slice(0, 120);
    if (clean && !out.includes(clean)) {
      out.push(clean);
      if (out.length >= MAX_TAINT_REASONS) break;
    }
  }
  return out;
}

function isSyntheticPrompt(text, candidates) {
  const norm = text.trim().toLowerCase();
  if (norm.length < 16) return false;
  return candidates.some((c) => {
    const low = c.toLowerCase();
    return low === norm || (norm.length <= low.length && low.startsWith(norm));
  });
}

function makeTitle(prompt, source = '') {
  const stripped = String(prompt || '')
    .replace(ATTACHED_FILES_RE, '')
    .replace(/\s+/g, ' ')
    .trim();
  if (!stripped || isSyntheticPrompt(stripped, SYNTHETIC_VOICE_PROMPTS)) {
    if (String(source || '').toLowerCase() === 'voice' || isSyntheticPrompt(stripped, SYNTHETIC_VOICE_PROMPTS)) {
      return stripped.toLowerCase().startsWith('please') ? 'Voice message' : 'Sprachnachricht';
    }
    return stripped;
  }
  if (isSyntheticPrompt(stripped, SYNTHETIC_FILE_PROMPTS)) {
    return stripped.toLowerCase().startsWith('please') ? 'Attachment' : 'Anhang';
  }
  if (stripped.length <= 72) return stripped;
  const cut = stripped.slice(0, 71);
  const lastSpace = cut.lastIndexOf(' ');
  const bounded = lastSpace >= 36 ? cut.slice(0, lastSpace) : cut;
  return `${bounded.trimEnd()}…`;
}

export function isSyntheticVoicePromptText(rawText) {
  const body = String(rawText || '').replace(ATTACHED_FILES_RE, '').trim();
  return isSyntheticPrompt(body, SYNTHETIC_VOICE_PROMPTS);
}

/**
 * Atomic JSON store for PAILA orders and multi-turn conversation threads.
 * Persists to `<stateDir>/orders.json` with 0600 permissions.
 */
export class OrderStore {
  #filePath;
  #maxOrders;
  #orders = [];
  #loaded = false;

  constructor({ stateDir, maxOrders = 100 } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, 'orders.json');
    this.#maxOrders = Math.max(1, Number(maxOrders) || 100);
  }

  get filePath() {
    return this.#filePath;
  }

  load() {
    if (this.#loaded) return this;
    this.#orders = [];
    if (fs.existsSync(this.#filePath)) {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (raw) {
        const parsed = JSON.parse(raw);
        const list = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.orders) ? parsed.orders : []);
        for (const item of list) {
          if (item && typeof item === 'object' && typeof item.id === 'string' && typeof item.prompt === 'string') {
            this.#orders.push(this.#normalizeOrder(item));
          }
        }
        if (this.#orders.length > this.#maxOrders) {
          this.#orders = this.#orders.slice(-this.#maxOrders);
        }
      }
    }
    this.#loaded = true;
    return this;
  }

  createOrder({ prompt, source = 'app', tainted = false, taintReasons = [], foreign = null } = {}) {
    this.load();
    const cleanPrompt = String(prompt ?? '').trim();
    const hasForeign = Boolean(foreign && typeof foreign === 'object');
    const foreignText = hasForeign ? String(foreign.text ?? '').trim() : '';
    const foreignKind = hasForeign ? (String(foreign.kind ?? 'forward').trim().toLowerCase() || 'forward') : '';
    if (!cleanPrompt && !foreignText) {
      throw new TypeError('Order prompt must be non-empty');
    }
    const cleanSource = source == null ? 'app' : String(source).trim().toLowerCase();
    if (!VALID_SOURCES.has(cleanSource)) {
      throw new TypeError(`Invalid order source "${source}"`);
    }

    const now = Date.now();
    const normalizedReasons = normalizeTaintReasons([
      ...(Array.isArray(taintReasons) ? taintReasons : []),
      ...(hasForeign ? [`foreign:${foreignKind}`] : []),
    ]);
    const isTainted = Boolean(tainted) || hasForeign || normalizedReasons.length > 0;
    const messages = [];
    if (cleanPrompt) {
      messages.push({ role: 'user', text: cleanPrompt, ts: now });
    }
    if (foreignText) {
      messages.push({ role: 'user', text: foreignText, ts: now, untrusted: true });
    }
    const order = {
      id: `ord_${crypto.randomBytes(6).toString('hex')}`,
      source: cleanSource,
      title: makeTitle(cleanPrompt || foreignText, cleanSource),
      prompt: cleanPrompt,
      status: 'running',
      summary: '',
      steps: [],
      messages,
      pendingApprovalIds: [],
      conversationId: null,
      tainted: isTainted,
      taintReasons: normalizedReasons,
      ...(hasForeign ? { quarantined: true, untrusted: true } : {}),
      createdAt: now,
      updatedAt: now,
    };

    this.#orders.push(order);
    if (this.#orders.length > this.#maxOrders) {
      this.#orders = this.#orders.slice(-this.#maxOrders);
    }
    this.#save();
    return structuredClone(order);
  }

  getOrder(id) {
    this.load();
    const key = String(id || '').trim();
    if (!key) return null;
    const found = this.#orders.find((o) => o.id === key);
    return found ? structuredClone(found) : null;
  }

  listOrders({ limit = 20 } = {}) {
    this.load();
    const safeLimit = Math.max(1, Math.min(this.#maxOrders, Number(limit) || 20));
    return [...this.#orders]
      .reverse()
      .sort((a, b) => b.updatedAt - a.updatedAt)
      .slice(0, safeLimit)
      .map((o) => structuredClone(o));
  }

  appendMessage(id, { role, text, untrusted = false } = {}) {
    this.load();
    const order = this.#findMutable(id);
    const cleanRole = String(role || '').trim().toLowerCase();
    if (cleanRole !== 'user' && cleanRole !== 'assistant') {
      throw new TypeError(`Invalid message role "${role}"`);
    }
    const cleanText = String(text ?? '').trim();
    if (!cleanText) {
      throw new TypeError('Message text must be non-empty');
    }
    const now = Date.now();
    const msg = { role: cleanRole, text: cleanText, ts: now };
    if (untrusted === true) {
      msg.untrusted = true;
    }
    order.messages.push(msg);
    order.updatedAt = now;
    this.#save();
    return structuredClone(order);
  }

  /**
   * Inserts or updates a trailing streaming draft assistant message while a turn is running.
   */
  upsertDraftMessage(id, text) {
    this.load();
    const order = this.#findMutable(id);
    const cleanText = String(text ?? '').trim();
    if (!cleanText) return structuredClone(order);
    const now = Date.now();
    const last = order.messages[order.messages.length - 1];
    if (last && last.role === 'assistant' && last.draft === true) {
      if (last.text === cleanText) return structuredClone(order);
      last.text = cleanText;
      last.ts = now;
    } else {
      order.messages.push({ role: 'assistant', text: cleanText, ts: now, draft: true });
    }
    order.updatedAt = now;
    this.#save();
    return structuredClone(order);
  }

  /**
   * Replaces a trailing draft assistant message with the final reply (or drops the draft if empty).
   * If no trailing draft exists and `text` is non-empty, appends a normal assistant message.
   */
  finalizeDraftMessage(id, text, meta = {}) {
    this.load();
    const order = this.#findMutable(id);
    const cleanText = String(text ?? '').trim();
    const last = order.messages[order.messages.length - 1];
    const hasDraft = Boolean(last && last.role === 'assistant' && last.draft === true);
    if (!hasDraft && !cleanText) return structuredClone(order);
    const now = Date.now();
    if (hasDraft) {
      order.messages.pop();
    }
    if (cleanText) {
      const msg = { role: 'assistant', text: cleanText, ts: now };
      if (meta?.untrusted === true || meta?.isolated === true) {
        msg.untrusted = true;
      }
      order.messages.push(msg);
    }
    order.updatedAt = now;
    this.#save();
    return structuredClone(order);
  }

  /**
   * Replaces the last user message in an order (dropping any trailing assistant reply after it)
   * and marks the order as running so it can be re-executed cleanly.
   */
  editLastUserMessage(id, text) {
    this.load();
    const order = this.#findMutable(id);
    const cleanText = String(text ?? '').trim();
    if (!cleanText) {
      throw new TypeError('Message text must be non-empty');
    }
    let lastUserIdx = -1;
    for (let i = order.messages.length - 1; i >= 0; i--) {
      if (order.messages[i]?.role === 'user') {
        lastUserIdx = i;
        break;
      }
    }
    if (lastUserIdx >= 0 && order.messages[lastUserIdx]?.untrusted === true) {
      const err = new Error('Cannot edit an untrusted message');
      err.status = 409;
      err.code = 'UNTRUSTED_MESSAGE';
      throw err;
    }
    const now = Date.now();
    if (lastUserIdx >= 0) {
      order.messages = order.messages.slice(0, lastUserIdx);
    }
    order.messages.push({ role: 'user', text: cleanText, ts: now });
    if (lastUserIdx <= 0) {
      order.prompt = cleanText;
      order.title = makeTitle(cleanText, order.source);
    }
    order.summary = '';
    order.conversationId = null;
    order.status = 'running';
    order.updatedAt = now;
    this.#save();
    return structuredClone(order);
  }

  /**
   * Replaces a synthetic voice prompt in the last user message with the recognized transcript,
   * preserving any trailing `[Attached files: ...]` block. Also updates the order title if it
   * is still the generic synthetic voice title.
   */
  setLastUserTranscript(id, transcript) {
    this.load();
    const order = this.#findMutable(id);
    const clean = String(transcript ?? '').replace(/\s+/g, ' ').trim();
    if (!clean) return structuredClone(order);
    let lastUserIdx = -1;
    for (let i = order.messages.length - 1; i >= 0; i--) {
      if (order.messages[i]?.role === 'user') {
        lastUserIdx = i;
        break;
      }
    }
    if (lastUserIdx >= 0 && order.messages[lastUserIdx]?.untrusted === true) {
      const err = new Error('Cannot edit an untrusted message');
      err.status = 409;
      err.code = 'UNTRUSTED_MESSAGE';
      throw err;
    }
    if (lastUserIdx < 0) return structuredClone(order);
    const orig = String(order.messages[lastUserIdx].text || '');
    const attachMatch = orig.match(ATTACHED_FILES_RE);
    const body = orig.replace(ATTACHED_FILES_RE, '').trim();
    if (!isSyntheticPrompt(body, SYNTHETIC_VOICE_PROMPTS)) {
      return structuredClone(order);
    }
    const suffix = attachMatch ? `\n${attachMatch[0].trim()}` : '';
    const nextText = `${clean}${suffix}`;
    if (order.messages[lastUserIdx].text === nextText) return structuredClone(order);
    order.messages[lastUserIdx].text = nextText;
    if (lastUserIdx === 0) order.prompt = nextText;
    if (lastUserIdx === 0 || order.title === 'Sprachnachricht' || order.title === 'Voice message') {
      order.title = makeTitle(nextText, order.source);
    }
    order.updatedAt = Date.now();
    this.#save();
    return structuredClone(order);
  }

  markInterrupted(id, { reason = 'crash', note = '', now = Date.now() } = {}) {
    this.load();
    const order = this.#orders.find((o) => o.id === String(id || '').trim());
    if (!order || order.status !== 'running') return null;
    this.#applyInterrupted(order, { reason, note, now });
    this.#save();
    return structuredClone(order);
  }

  recoverInterrupted({ beforeMs = Date.now(), note = '', excludeIds = [] } = {}) {
    this.load();
    const exclude = new Set(
      (Array.isArray(excludeIds) ? excludeIds : []).map((v) => String(v || '').trim()).filter(Boolean)
    );
    const recovered = [];
    const now = Date.now();
    for (const order of this.#orders) {
      if (order.status !== 'running') continue;
      if (exclude.has(order.id)) continue;
      if (Number.isFinite(beforeMs) && !(order.updatedAt < beforeMs)) continue;
      this.#applyInterrupted(order, { reason: 'crash', note, now });
      recovered.push(structuredClone(order));
    }
    if (recovered.length > 0) {
      this.#save();
    }
    return recovered;
  }

  beginRetry(id) {
    this.load();
    const order = this.#orders.find((o) => o.id === String(id || '').trim());
    if (!order || order.status !== 'interrupted') return null;
    let lastUserIdx = -1;
    for (let i = order.messages.length - 1; i >= 0; i--) {
      if (order.messages[i]?.role === 'user') {
        lastUserIdx = i;
        break;
      }
    }
    order.messages = lastUserIdx >= 0 ? order.messages.slice(0, lastUserIdx + 1) : [];
    order.summary = '';
    order.pendingApprovalIds = [];
    delete order.interruption;
    order.status = 'running';
    order.updatedAt = Date.now();
    this.#save();
    return structuredClone(order);
  }

  markInterruptionNotified(id) {
    this.load();
    const order = this.#orders.find((o) => o.id === String(id || '').trim());
    if (!order || order.status !== 'interrupted' || !order.interruption) return null;
    if (order.interruption.notified === true) return structuredClone(order);
    order.interruption = { ...order.interruption, notified: true };
    order.updatedAt = Date.now();
    this.#save();
    return structuredClone(order);
  }

  #applyInterrupted(order, { reason = 'crash', note = '', now = Date.now() } = {}) {
    const cleanReason = reason === 'shutdown' ? 'shutdown' : 'crash';
    const cleanNote = String(note || '').trim() || DEFAULT_INTERRUPTION_NOTE;
    const at = Number.isFinite(now) ? now : Date.now();
    let lastUserIdx = -1;
    for (let i = order.messages.length - 1; i >= 0; i--) {
      if (order.messages[i]?.role === 'user') {
        lastUserIdx = i;
        break;
      }
    }
    order.messages = lastUserIdx >= 0 ? order.messages.slice(0, lastUserIdx + 1) : [];
    order.steps.push({ ts: at, label: 'Interrupted by restart', ok: false });
    order.messages.push({ role: 'assistant', text: cleanNote, ts: at });
    order.summary = cleanNote;
    order.status = 'interrupted';
    order.pendingApprovalIds = [];
    order.interruption = { at, reason: cleanReason, notified: false };
    order.updatedAt = at;
  }

  hasRunningOrder() {
    this.load();
    return this.#orders.some((o) => o.status === 'running' || o.status === 'pending');
  }

  saveLiveTranscript({ messages = [], title = '', summary = '' } = {}) {
    this.load();
    const now = Date.now();
    const cleanMessages = (Array.isArray(messages) ? messages : [])
      .filter((m) => m && (m.role === 'user' || m.role === 'assistant') && typeof m.text === 'string')
      .map((m) => ({
        role: m.role,
        text: m.text.trim(),
        ts: Number.isFinite(m.ts) && m.ts > 0 ? m.ts : now,
      }))
      .filter((m) => m.text.length > 0);
    if (cleanMessages.length === 0) {
      throw new TypeError('Live transcript must contain at least one message');
    }
    const firstUser = cleanMessages.find((m) => m.role === 'user')?.text || cleanMessages[0].text;
    const lastAssistant = [...cleanMessages].reverse().find((m) => m.role === 'assistant')?.text || '';
    const cleanTitle = typeof title === 'string' ? title.trim() : '';
    const cleanSummary = typeof summary === 'string' ? summary.trim() : '';
    const order = this.#normalizeOrder({
      id: `ord_${crypto.randomBytes(6).toString('hex')}`,
      title: makeTitle(cleanTitle || firstUser, 'voice'),
      prompt: firstUser,
      source: 'voice',
      status: 'done',
      createdAt: cleanMessages[0].ts,
      updatedAt: now,
      steps: [{ ts: now, label: 'Live Chat', ok: true }],
      summary: (cleanSummary || lastAssistant || firstUser).slice(0, 4000),
      conversationId: null,
      messages: cleanMessages,
    });
    this.#orders.push(order);
    if (this.#orders.length > this.#maxOrders) {
      this.#orders = this.#orders.slice(-this.#maxOrders);
    }
    this.#save();
    return structuredClone(order);
  }

  addStep(id, { label, ok = true } = {}) {
    this.load();
    const order = this.#findMutable(id);
    const cleanLabel = String(label ?? '').trim();
    if (!cleanLabel) {
      throw new TypeError('Step label must be non-empty');
    }
    const now = Date.now();
    order.steps.push({ ts: now, label: cleanLabel, ok: Boolean(ok) });
    order.updatedAt = now;
    this.#save();
    return structuredClone(order);
  }

  addPendingApproval(id, approvalId) {
    this.load();
    const order = this.#findMutable(id);
    const cleanApprovalId = String(approvalId || '').trim();
    if (!cleanApprovalId) {
      throw new TypeError('approvalId must be non-empty');
    }
    if (!order.pendingApprovalIds.includes(cleanApprovalId)) {
      order.pendingApprovalIds.push(cleanApprovalId);
    }
    if (order.status === 'done') {
      order.status = 'waiting_approval';
    }
    order.updatedAt = Date.now();
    this.#save();
    return structuredClone(order);
  }

  resolvePendingApproval(id, approvalId, { nextStatus = 'done', summary = null } = {}) {
    this.load();
    const order = this.#findMutable(id);
    const cleanApprovalId = String(approvalId || '').trim();
    if (cleanApprovalId) {
      order.pendingApprovalIds = order.pendingApprovalIds.filter((x) => x !== cleanApprovalId);
    }
    if (order.status === 'waiting_approval' && order.pendingApprovalIds.length === 0) {
      const target = String(nextStatus || 'done').trim().toLowerCase();
      order.status = VALID_STATUSES.has(target) ? target : 'done';
      if (summary !== null && summary !== undefined) {
        order.summary = String(summary);
      }
    }
    order.updatedAt = Date.now();
    this.#save();
    return structuredClone(order);
  }

  updateOrder(id, patch = {}) {
    this.load();
    const order = this.#findMutable(id);
    if (!patch || typeof patch !== 'object' || Array.isArray(patch)) {
      throw new TypeError('Order patch must be an object');
    }

    if (Array.isArray(patch.pendingApprovalIds)) {
      order.pendingApprovalIds = [...new Set(
        patch.pendingApprovalIds.map((v) => String(v || '').trim()).filter(Boolean)
      )];
    }
    if (patch.status !== undefined) {
      const cleanStatus = String(patch.status).trim().toLowerCase();
      if (!VALID_STATUSES.has(cleanStatus)) {
        throw new TypeError(`Invalid order status "${patch.status}"`);
      }
      order.status = order.pendingApprovalIds.length > 0 && cleanStatus === 'done'
        ? 'waiting_approval'
        : cleanStatus;
    }
    if (patch.summary !== undefined) {
      order.summary = String(patch.summary ?? '');
    }
    if (patch.conversationId !== undefined) {
      order.conversationId = patch.conversationId ? String(patch.conversationId) : null;
    }
    if (patch.title !== undefined) {
      const cleanTitle = makeTitle(patch.title);
      if (cleanTitle) order.title = cleanTitle;
    }
    if (patch.untrusted === true) {
      order.untrusted = true;
    }
    if (patch.tainted === false) {
      throw new TypeError('Order taint cannot be cleared');
    }
    if (patch.tainted === true) {
      order.tainted = true;
    }
    if (Array.isArray(patch.taintReasons) && patch.taintReasons.length > 0) {
      order.tainted = true;
      order.taintReasons = normalizeTaintReasons([...order.taintReasons, ...patch.taintReasons]);
    }

    order.updatedAt = Number.isFinite(patch.updatedAt) ? patch.updatedAt : Date.now();
    this.#save();
    return structuredClone(order);
  }

  taintOrder(id, reason = '') {
    this.load();
    const order = this.#findMutable(id);
    const cleanReason = String(reason ?? '').trim().slice(0, 120);
    let changed = false;
    if (!order.tainted) {
      order.tainted = true;
      changed = true;
    }
    if (cleanReason && !order.taintReasons.includes(cleanReason) && order.taintReasons.length < MAX_TAINT_REASONS) {
      order.taintReasons.push(cleanReason);
      changed = true;
    }
    if (changed) {
      order.updatedAt = Date.now();
      this.#save();
    }
    return structuredClone(order);
  }

  #findMutable(id) {
    const key = String(id || '').trim();
    const found = this.#orders.find((o) => o.id === key);
    if (!found) {
      throw new Error(`Order not found: ${key}`);
    }
    return found;
  }

  #normalizeOrder(raw) {
    const now = Date.now();
    const messages = Array.isArray(raw.messages)
      ? raw.messages
          .filter((m) => m && (m.role === 'user' || m.role === 'assistant') && typeof m.text === 'string')
          // Drop any `draft` flag: no turn survives a restart, so a persisted draft is never resumed.
          .map((m) => {
            const msg = { role: m.role, text: m.text, ts: Number.isFinite(m.ts) ? m.ts : now };
            if (m.untrusted === true) msg.untrusted = true;
            return msg;
          })
      : [];
    const quarantined = raw.quarantined === true;
    // Orders saved before taint tracking: a resumable conversation may hold untrusted content.
    const unknownTaint = typeof raw.tainted !== 'boolean' && typeof raw.conversationId === 'string' && raw.conversationId !== '';
    const untrusted = raw.untrusted === true || quarantined || messages.some((m) => m.untrusted === true);
    const rawInt = raw.interruption;
    const validInterruption = Boolean(
      rawInt
      && typeof rawInt === 'object'
      && !Array.isArray(rawInt)
      && Number.isFinite(rawInt.at)
      && (rawInt.reason === 'crash' || rawInt.reason === 'shutdown')
      && typeof rawInt.notified === 'boolean'
    );
    return {
      id: String(raw.id),
      source: VALID_SOURCES.has(raw.source) ? raw.source : 'app',
      title: makeTitle(raw.title || raw.prompt || (messages[0]?.text ?? ''), raw.source),
      prompt: String(raw.prompt),
      status: VALID_STATUSES.has(raw.status) ? raw.status : 'error',
      summary: typeof raw.summary === 'string' ? raw.summary : '',
      steps: Array.isArray(raw.steps)
        ? raw.steps
            .filter((s) => s && typeof s.label === 'string')
            .map((s) => ({ ts: Number.isFinite(s.ts) ? s.ts : now, label: s.label, ok: s.ok !== false }))
        : [],
      messages,
      pendingApprovalIds: Array.isArray(raw.pendingApprovalIds)
        ? [...new Set(raw.pendingApprovalIds.map((v) => String(v || '').trim()).filter(Boolean))]
        : [],
      conversationId: typeof raw.conversationId === 'string' && raw.conversationId ? raw.conversationId : null,
      tainted: raw.tainted === true || unknownTaint,
      taintReasons: unknownTaint ? ['legacy:unknown'] : normalizeTaintReasons(raw.taintReasons),
      ...(validInterruption
        ? { interruption: { at: rawInt.at, reason: rawInt.reason, notified: rawInt.notified } }
        : {}),
      ...(quarantined ? { quarantined: true } : {}),
      ...(untrusted ? { untrusted: true } : {}),
      createdAt: Number.isFinite(raw.createdAt) ? raw.createdAt : now,
      updatedAt: Number.isFinite(raw.updatedAt) ? raw.updatedAt : now,
    };
  }

  #save() {
    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    const body = JSON.stringify({ orders: this.#orders }, null, 2);
    fs.writeFileSync(tmp, body, { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, this.#filePath);
  }
}
