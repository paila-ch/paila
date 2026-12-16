import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';

export const PAILA_SKILL_CATALOG = Object.freeze([
  // === DevOps & Meta ===
  {
    id: 'paila-devops',
    name: 'Self-DevOps & Optimizer',
    variant: 'meta',
    defaultEnabled: true,
    description: 'Keeps hardware, OS, local ADB, disk/logs, MCP config, git repo, and APK healthy, up to date, and self-optimized.',
  },
  {
    id: 'paila-skill-builder',
    name: 'Skill Builder',
    variant: 'meta',
    defaultEnabled: true,
    description: 'Create, edit, and activate custom on-device PAILA skills and recurring routines.',
  },
  {
    id: 'paila-multimodal-watcher',
    name: 'Multimodal Watcher',
    variant: 'meta',
    defaultEnabled: false,
    description: 'Combine camera, mic noise level, sensors, and notifications into custom watch triggers.',
  },
  // === Everyday Personal ===
  {
    id: 'paila-visual-filing',
    name: 'Visual Capture & Filing',
    variant: 'everyday',
    defaultEnabled: false,
    description: 'Snap receipts, letters, or whiteboards → OCR, summarize, file to Drive, and create Calendar/Tasks.',
  },
  {
    id: 'paila-voice-memo',
    name: 'Voice Memo → Action',
    variant: 'everyday',
    defaultEnabled: false,
    description: 'Record voice memos via mic → extract todos, drafts, and send a Telegram summary.',
  },
  {
    id: 'paila-inbox-triage',
    name: 'Inbox & Calendar Triage',
    variant: 'everyday',
    defaultEnabled: false,
    description: 'Check PAILA Gmail & Calendar, summarize key updates, draft replies, and remind aloud.',
  },
  {
    id: 'paila-web-runner',
    name: 'Web & App Runner',
    variant: 'everyday',
    defaultEnabled: false,
    description: 'Research web info, transit connections, or run Android app tasks via Accessibility UI.',
  },
  // === Care & Senior Companion ===
  {
    id: 'paila-daily-briefing',
    name: 'Gentle Daily Briefing',
    variant: 'care',
    defaultEnabled: false,
    description: 'Morning/evening spoken briefing via loudspeaker (weather, visits, reminders, family messages).',
  },
  {
    id: 'paila-letter-reader',
    name: 'Letter & Pill-Box Reader',
    variant: 'care',
    defaultEnabled: false,
    description: 'Hold any letter, prescription, or package to the camera → read and explain aloud in plain language.',
  },
  {
    id: 'paila-family-bridge',
    name: 'Family Photo & Voice Bridge',
    variant: 'care',
    defaultEnabled: false,
    description: 'Receive family photos/messages via Telegram or Gmail, read them aloud, and send voice replies.',
  },
  {
    id: 'paila-passive-safety',
    name: 'Passive Room Safety Check',
    variant: 'care',
    defaultEnabled: false,
    description: 'Opt-in room noise, sensor, and battery presence digest for caregivers.',
  },
  // === Docked Home / Desk Hub ===
  {
    id: 'paila-room-eyes',
    name: 'Room Eyes & Ears',
    variant: 'home',
    defaultEnabled: false,
    description: 'On-demand rear/front camera look and room noise check with photo sent to Telegram.',
  },
  {
    id: 'paila-intercom',
    name: 'Room Intercom Speaker',
    variant: 'home',
    defaultEnabled: false,
    description: 'Chime and speak Telegram announcements aloud in the room via loudspeaker.',
  },
  {
    id: 'paila-smart-home',
    name: 'Local Smart-Home Bridge',
    variant: 'home',
    defaultEnabled: false,
    description: 'Control local LAN smart-home devices (Homematic, Hue, MQTT, Home Assistant) from Wi-Fi.',
  },
  {
    id: 'paila-kitchen-sidekick',
    name: 'Kitchen & Desk Sidekick',
    variant: 'home',
    defaultEnabled: false,
    description: 'Hands-free timers/alarms, recipes read aloud, and shopping list synced to Google Tasks.',
  },
  // === On-the-Go / Field ===
  {
    id: 'paila-live-translator',
    name: 'Live Translator & Guide',
    variant: 'field',
    defaultEnabled: false,
    description: 'Snap a sign/menu or record short speech → translate and speak back aloud.',
  },
  {
    id: 'paila-nfc-routines',
    name: 'NFC Trigger Routines',
    variant: 'field',
    defaultEnabled: false,
    description: 'Map physical NFC tags to custom PAILA actions (timers, logs, reminders, announcements).',
  },
]);

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) return null;
    const parsed = JSON.parse(fs.readFileSync(filePath, 'utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString('hex')}`;
  try {
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, filePath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

/**
 * Manages activatable PAILA skills across all 5 variants and syncs active skill symlinks
 * into `~/.gemini/skills/` so `agy` discovers them immediately.
 */
export class PailaSkillManager {
  #stateFile;
  #skillsSourceDir;
  #activeSkillsDir;
  #enabledIds = new Set();

  constructor({
    stateDir,
    skillsSourceDir = '',
    activeSkillsDir = '',
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#stateFile = path.join(stateDir, 'skills.json');
    const repoRoot = path.resolve(path.dirname(new URL(import.meta.url).pathname), '../..');
    this.#skillsSourceDir = skillsSourceDir || path.join(repoRoot, 'skills');
    this.#activeSkillsDir = activeSkillsDir || path.join(os.homedir(), '.gemini', 'skills');

    const stored = readJsonSafe(this.#stateFile);
    if (Array.isArray(stored?.enabled)) {
      stored.enabled.forEach((id) => this.#enabledIds.add(String(id)));
    } else {
      PAILA_SKILL_CATALOG.filter((s) => s.defaultEnabled).forEach((s) => this.#enabledIds.add(s.id));
      this.#save();
    }
    this.syncSymlinks();
  }

  listSkills() {
    return PAILA_SKILL_CATALOG.map((s) => ({
      ...s,
      enabled: this.#enabledIds.has(s.id),
      installed: fs.existsSync(path.join(this.#skillsSourceDir, s.id, 'SKILL.md')),
    }));
  }

  setSkillEnabled(id, enabled) {
    const clean = String(id || '').trim();
    const meta = PAILA_SKILL_CATALOG.find((s) => s.id === clean);
    if (!meta) {
      return { ok: false, error: `Unknown skill: ${clean}` };
    }
    if (enabled) {
      this.#enabledIds.add(clean);
    } else {
      this.#enabledIds.delete(clean);
    }
    this.#save();
    this.syncSymlinks();
    return { ok: true, skill: { ...meta, enabled: this.#enabledIds.has(clean) }, skills: this.listSkills() };
  }

  setVariantEnabled(variant, enabled) {
    const clean = String(variant || '').trim().toLowerCase();
    const matching = PAILA_SKILL_CATALOG.filter((s) => s.variant === clean);
    if (matching.length === 0) {
      return { ok: false, error: `Unknown variant: ${clean}` };
    }
    for (const s of matching) {
      if (enabled) this.#enabledIds.add(s.id);
      else this.#enabledIds.delete(s.id);
    }
    this.#save();
    this.syncSymlinks();
    return { ok: true, variant: clean, enabled: Boolean(enabled), skills: this.listSkills() };
  }

  syncSymlinks() {
    try {
      fs.mkdirSync(this.#activeSkillsDir, { recursive: true, mode: 0o700 });
      for (const skill of PAILA_SKILL_CATALOG) {
        const src = path.join(this.#skillsSourceDir, skill.id);
        const dst = path.join(this.#activeSkillsDir, skill.id);
        const shouldEnable = this.#enabledIds.has(skill.id) && fs.existsSync(path.join(src, 'SKILL.md'));
        if (shouldEnable) {
          try {
            if (fs.lstatSync(dst).isSymbolicLink()) {
              if (fs.readlinkSync(dst) === src) continue;
              fs.unlinkSync(dst);
            } else {
              continue; // Don't overwrite a user's custom directory
            }
          } catch {
            // dst does not exist
          }
          fs.symlinkSync(src, dst, 'dir');
        } else {
          try {
            if (fs.lstatSync(dst).isSymbolicLink() && fs.readlinkSync(dst) === src) {
              fs.unlinkSync(dst);
            }
          } catch {
            // ignore
          }
        }
      }
    } catch {
      // Best-effort symlink sync
    }
  }

  #save() {
    writeJsonAtomic(this.#stateFile, {
      enabled: [...this.#enabledIds].sort(),
      updatedAt: new Date().toISOString(),
    });
  }
}
