import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const VALID_PROFILES = Object.freeze(['standard', 'simple']);
export const VALID_THEMES = Object.freeze(['auto', 'paper', 'night', 'warm_day', 'amber_night']);
export const MAX_PINNED_ACTIONS = 3;
export const MAX_PINNED_LABEL_CHARS = 28;
export const MAX_PINNED_PROMPT_CHARS = 240;

const PROFILE_SET = new Set(VALID_PROFILES);
const THEME_SET = new Set(VALID_THEMES);
const UNSAFE_CHARS_RE = /[\r\n\t\u0000-\u001f\u007f-\u009f\u061c\u200e\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069]+/g;

function sanitizePlain(raw, maxChars) {
  if (typeof raw !== 'string') return '';
  return raw
    .replace(UNSAFE_CHARS_RE, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, maxChars)
    .replace(/[\uD800-\uDBFF]$/, '') // never keep half an emoji at the cut
    .trim();
}

export function sanitizePinnedActions(raw) {
  if (!Array.isArray(raw)) return [];
  const out = [];
  for (const item of raw) {
    if (out.length >= MAX_PINNED_ACTIONS) break;
    if (!item || typeof item !== 'object') continue;
    const label = sanitizePlain(item.label, MAX_PINNED_LABEL_CHARS);
    const prompt = sanitizePlain(item.prompt, MAX_PINNED_PROMPT_CHARS);
    if (label && prompt) {
      out.push({ label, prompt });
    }
  }
  return out;
}

/**
 * Persists the companion app's remote-controlled UI profile, skin theme, and up to 3
 * caregiver-pinned quick actions to `<stateDir>/ui-profile.json` (atomic write, mode 0600).
 */
export class UiProfileStore {
  #filePath;
  #state = {
    profile: 'standard',
    theme: 'auto',
    pinnedActions: [],
    updatedAt: 0,
  };

  constructor({ stateDir = '' } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, 'ui-profile.json');
  }

  get filePath() {
    return this.#filePath;
  }

  load() {
    if (!fs.existsSync(this.#filePath)) return this;
    try {
      const raw = fs.readFileSync(this.#filePath, 'utf8').trim();
      if (!raw) return this;
      const parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return this;
      const profile = typeof parsed.profile === 'string' && PROFILE_SET.has(parsed.profile.trim().toLowerCase())
        ? parsed.profile.trim().toLowerCase()
        : 'standard';
      const theme = typeof parsed.theme === 'string' && THEME_SET.has(parsed.theme.trim().toLowerCase())
        ? parsed.theme.trim().toLowerCase()
        : 'auto';
      const pinnedActions = sanitizePinnedActions(parsed.pinnedActions);
      const updatedAt = typeof parsed.updatedAt === 'number' && Number.isFinite(parsed.updatedAt) && parsed.updatedAt >= 0
        ? Math.floor(parsed.updatedAt)
        : 0;
      this.#state = { profile, theme, pinnedActions, updatedAt };
    } catch {
      // Ignore corrupt file and fall back to safe defaults.
    }
    return this;
  }

  getProfile() {
    return {
      profile: this.#state.profile,
      theme: this.#state.theme,
      pinnedActions: this.#state.pinnedActions.map((a) => ({ ...a })),
      updatedAt: this.#state.updatedAt,
    };
  }

  update({ profile, theme, pinnedActions } = {}, { nowMs = Date.now() } = {}) {
    const next = {
      profile: this.#state.profile,
      theme: this.#state.theme,
      pinnedActions: this.#state.pinnedActions.map((a) => ({ ...a })),
      updatedAt: this.#state.updatedAt,
    };
    let touched = false;

    if (profile !== undefined) {
      if (typeof profile !== 'string') {
        throw new TypeError(`profile must be one of: ${VALID_PROFILES.join(', ')}`);
      }
      const cleanProfile = profile.trim().toLowerCase();
      if (!PROFILE_SET.has(cleanProfile)) {
        throw new TypeError(`Invalid profile "${profile}". Expected one of: ${VALID_PROFILES.join(', ')}`);
      }
      next.profile = cleanProfile;
      touched = true;
    }

    if (theme !== undefined) {
      if (typeof theme !== 'string') {
        throw new TypeError(`theme must be one of: ${VALID_THEMES.join(', ')}`);
      }
      const cleanTheme = theme.trim().toLowerCase();
      if (!THEME_SET.has(cleanTheme)) {
        throw new TypeError(`Invalid theme "${theme}". Expected one of: ${VALID_THEMES.join(', ')}`);
      }
      next.theme = cleanTheme;
      touched = true;
    }

    if (pinnedActions !== undefined) {
      if (!Array.isArray(pinnedActions)) {
        throw new TypeError('pinnedActions must be an array');
      }
      next.pinnedActions = sanitizePinnedActions(pinnedActions);
      touched = true;
    }

    if (!touched) {
      throw new TypeError('At least one of profile, theme, or pinnedActions is required');
    }

    const safeNow = Number.isFinite(Number(nowMs)) && Number(nowMs) > 0 ? Math.floor(Number(nowMs)) : Date.now();
    next.updatedAt = Math.max(safeNow, this.#state.updatedAt + 1);
    this.#save(next);
    this.#state = next;
    return this.getProfile();
  }

  #save(state) {
    fs.mkdirSync(path.dirname(this.#filePath), { recursive: true, mode: 0o700 });
    const tmp = `${this.#filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    try {
      fs.writeFileSync(tmp, JSON.stringify(state, null, 2), { encoding: 'utf8', mode: 0o600 });
      fs.renameSync(tmp, this.#filePath);
    } catch (err) {
      try { fs.unlinkSync(tmp); } catch { /* ignore cleanup error */ }
      throw err;
    }
  }
}
