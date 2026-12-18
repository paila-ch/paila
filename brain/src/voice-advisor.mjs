import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const SHERPA_APK_VERSION = '2.0.3';
export const SHERPA_HF_API_URL =
  `https://huggingface.co/api/models/csukuangfj2/sherpa-onnx-apk/tree/main/tts-engine-new/${SHERPA_APK_VERSION}`;
export const SHERPA_HF_BASE_URL =
  `https://huggingface.co/csukuangfj2/sherpa-onnx-apk/resolve/main/tts-engine-new/${SHERPA_APK_VERSION}`;

const CATALOG_TTL_MS = 7 * 24 * 60 * 60 * 1000;
const MAX_CATALOG_PAGES = 10;
const MAX_CANDIDATES_FOR_LLM = 24;
const MAX_REJECTED_IDS = 120;
const VALID_SLOTS = ['low_power', 'female', 'male'];
const APK_FILENAME_RE = /^sherpa-onnx-2\.0\.3-(arm64-v8a|armeabi-v7a|x86_64|x86)-([a-z]{3})-tts-engine-([A-Za-z0-9._-]+)\.apk$/;

const LANG_MAP = Object.freeze({
  de: 'deu',
  deu: 'deu',
  ger: 'deu',
  en: 'eng',
  eng: 'eng',
  fr: 'fra',
  fra: 'fra',
  fre: 'fra',
  it: 'ita',
  ita: 'ita',
  es: 'spa',
  spa: 'spa',
  nl: 'nld',
  nld: 'nld',
  pt: 'por',
  por: 'por',
  pl: 'pol',
  pol: 'pol',
  sv: 'swe',
  swe: 'swe',
  da: 'dan',
  dan: 'dan',
  no: 'nor',
  nb: 'nor',
  nn: 'nor',
  nor: 'nor',
  fi: 'fin',
  fin: 'fin',
  cs: 'ces',
  ces: 'ces',
  hu: 'hun',
  hun: 'hun',
  ro: 'ron',
  ron: 'ron',
  uk: 'ukr',
  ukr: 'ukr',
  ru: 'rus',
  rus: 'rus',
  tr: 'tur',
  tur: 'tur',
  ja: 'jpn',
  jpn: 'jpn',
  ko: 'kor',
  kor: 'kor',
  zh: 'zho',
  zho: 'zho',
});

// Known voice speaker genders across Piper / OpenVoiceOS / Inflect / Kitten models.
const FEMALE_TOKENS = new Set([
  'dii', 'kerstin', 'ramona', 'eva_k', 'eva', 'lessac', 'amy', 'kathleen', 'cori',
  'alba', 'jenny_dioco', 'jenny', 'kristin', 'ljspeech', 'siwis', 'paola', 'lisa',
  'glados', 'glados_turret', 'southern_english_female', 'hfc_female',
]);
const MALE_TOKENS = new Set([
  'miro', 'thorsten', 'thorsten_emotional', 'karlsson', 'pavoque', 'ryan', 'alan',
  'danny', 'bryce', 'john', 'kusal', 'norman', 'joe', 'tom', 'gilles', 'riccardo',
  'northern_english_male', 'southern_english_male', 'hfc_male', 'inflect',
]);
const NOVELTY_TOKENS = ['glados', 'turret'];
// Multi-speaker/non-Piper engines that are heavier or need speaker-ID selection.
const MULTI_SPEAKER_MODELS = [
  'supertonic', 'kokoro', 'libritts', 'vctk', 'arctic', 'l2arctic', 'semaine', 'upmc', 'aru', 'kitten',
];

// Verified built-in fallback catalog (used offline or before the first Hugging Face sync).
const SEED_ENTRIES = Object.freeze([
  // German (deu)
  { lang3: 'deu', model: 'vits-piper-de_DE-eva_k-x_low', sizeMb: 48.1 },
  { lang3: 'deu', model: 'vits-piper-de_DE-dii-high', sizeMb: 86.0 },
  { lang3: 'deu', model: 'vits-piper-de_DE-miro-high', sizeMb: 85.9 },
  { lang3: 'deu', model: 'vits-piper-de_DE-kerstin-low', sizeMb: 85.8 },
  { lang3: 'deu', model: 'vits-piper-de_DE-ramona-low', sizeMb: 85.8 },
  { lang3: 'deu', model: 'vits-piper-de_DE-thorsten-medium', sizeMb: 86.0 },
  { lang3: 'deu', model: 'vits-piper-de_DE-thorsten-low', sizeMb: 85.8 },
  { lang3: 'deu', model: 'vits-piper-de_DE-thorsten-high', sizeMb: 130.9 },
  { lang3: 'deu', model: 'vits-piper-de_DE-karlsson-low', sizeMb: 85.8 },
  { lang3: 'deu', model: 'vits-piper-de_DE-pavoque-low', sizeMb: 85.9 },
  // English (eng)
  { lang3: 'eng', model: 'vits-inflect-en-nano-v2', sizeMb: 44.4 },
  { lang3: 'eng', model: 'vits-piper-en_US-lessac-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_US-ryan-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_US-amy-low', sizeMb: 85.8 },
  { lang3: 'eng', model: 'vits-piper-en_US-kathleen-low', sizeMb: 85.8 },
  { lang3: 'eng', model: 'vits-piper-en_US-danny-low', sizeMb: 85.8 },
  { lang3: 'eng', model: 'vits-piper-en_US-ryan-low', sizeMb: 85.9 },
  { lang3: 'eng', model: 'vits-piper-en_US-ryan-high', sizeMb: 131.0 },
  { lang3: 'eng', model: 'vits-piper-en_US-lessac-low', sizeMb: 85.9 },
  { lang3: 'eng', model: 'vits-piper-en_US-lessac-high', sizeMb: 130.9 },
  { lang3: 'eng', model: 'vits-piper-en_US-bryce-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_US-john-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_US-kristin-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_GB-alba-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_GB-cori-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_GB-cori-high', sizeMb: 131.0 },
  { lang3: 'eng', model: 'vits-piper-en_GB-alan-low', sizeMb: 85.8 },
  { lang3: 'eng', model: 'vits-piper-en_GB-alan-medium', sizeMb: 85.9 },
  { lang3: 'eng', model: 'vits-piper-en_GB-jenny_dioco-medium', sizeMb: 86.0 },
  { lang3: 'eng', model: 'vits-piper-en_GB-southern_english_female-low', sizeMb: 85.8 },
  // French (fra)
  { lang3: 'fra', model: 'vits-piper-fr_FR-siwis-low', sizeMb: 48.1 },
  { lang3: 'fra', model: 'vits-piper-fr_FR-siwis-medium', sizeMb: 86.0 },
  { lang3: 'fra', model: 'vits-piper-fr_FR-tom-medium', sizeMb: 86.0 },
  { lang3: 'fra', model: 'vits-piper-fr_FR-gilles-low', sizeMb: 85.8 },
  { lang3: 'fra', model: 'vits-piper-fr_FR-miro-high', sizeMb: 85.9 },
  // Italian (ita)
  { lang3: 'ita', model: 'vits-piper-it_IT-riccardo-x_low', sizeMb: 48.1 },
  { lang3: 'ita', model: 'vits-piper-it_IT-paola-medium', sizeMb: 85.9 },
  { lang3: 'ita', model: 'vits-piper-it_IT-dii-high', sizeMb: 86.0 },
  { lang3: 'ita', model: 'vits-piper-it_IT-miro-high', sizeMb: 85.9 },
]);

function readJsonSafe(filePath) {
  try {
    if (!fs.existsSync(filePath)) return null;
    const raw = fs.readFileSync(filePath, 'utf8').trim();
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
  fs.renameSync(tmp, filePath);
}

export function normalizeLangCode(raw) {
  const clean = String(raw || '').trim().toLowerCase().replace(/_/g, '-');
  if (!clean) return 'deu';
  if (LANG_MAP[clean]) return LANG_MAP[clean];
  const base = clean.split('-')[0];
  if (LANG_MAP[base]) return LANG_MAP[base];
  if (/^[a-z]{3}$/.test(base)) return base;
  return 'deu';
}

export function normalizeAbi(raw) {
  const clean = String(raw || '').trim().toLowerCase();
  if (clean === 'arm64-v8a' || clean === 'armeabi-v7a' || clean === 'x86_64' || clean === 'x86') {
    return clean;
  }
  return 'arm64-v8a';
}

export function classifyQualityTier(model) {
  const lower = String(model || '').toLowerCase();
  if (lower.includes('-x_low') || lower.includes('-nano')) return 'x_low';
  if (lower.includes('-micro') || lower.includes('-low')) return 'low';
  if (lower.includes('-high')) return 'high';
  return 'medium';
}

export function inferGender(model) {
  const lower = String(model || '').toLowerCase();
  if (lower.includes('inflect-en-nano')) return 'male';
  if (lower.includes('_female') || lower.includes('-female')) return 'female';
  if (lower.includes('_male') || lower.includes('-male')) return 'male';
  const stripped = lower
    .replace(/^vits-piper-[a-z]{2}_[a-z]{2}-/, '')
    .replace(/-(x_low|low|medium|high)$/, '');
  if (FEMALE_TOKENS.has(stripped)) return 'female';
  if (MALE_TOKENS.has(stripped)) return 'male';
  for (const tok of stripped.split(/[-_]/)) {
    if (FEMALE_TOKENS.has(tok)) return 'female';
    if (MALE_TOKENS.has(tok)) return 'male';
  }
  return 'unknown';
}

export function formatVoiceDisplayName(model) {
  const raw = String(model || '');
  const piper = raw.match(/^vits-piper-([a-z]{2}_[A-Z]{2})-(.+?)(?:-(x_low|low|medium|high))?$/);
  if (piper) {
    const [, loc, speaker, quality] = piper;
    const prettySpeaker = speaker
      .split(/[_-]+/)
      .filter(Boolean)
      .map((w) => w.charAt(0).toUpperCase() + w.slice(1))
      .join(' ');
    const tag = loc === 'en_GB' ? ' (UK)' : loc === 'en_US' ? ' (US)' : '';
    const q = quality === 'x_low' ? ' x-low' : quality ? ` ${quality}` : '';
    return `${prettySpeaker}${tag}${q}`.trim();
  }
  if (raw.startsWith('vits-inflect-')) {
    return raw.replace('vits-inflect-', 'Inflect ').replace(/-/g, ' ');
  }
  if (raw.startsWith('kitten-')) {
    return raw.replace('kitten-', 'Kitten ').replace(/-/g, ' ');
  }
  if (raw.startsWith('sherpa-onnx-supertonic-')) {
    return 'Supertonic 3 (multi)';
  }
  return raw.replace(/^vits-/, '').replace(/[-_]+/g, ' ').trim();
}

export function parseApkFilename(filename) {
  const base = path.basename(String(filename || ''));
  const m = base.match(APK_FILENAME_RE);
  if (!m) return null;
  const [, abi, lang3, model] = m;
  return {
    filename: base,
    id: model,
    lang3,
    abi,
    model,
    modelDirPrefix: model,
    apkArtifactSuffix: model,
    displayName: formatVoiceDisplayName(model),
    qualityTier: classifyQualityTier(model),
    gender: inferGender(model),
    isNovelty: NOVELTY_TOKENS.some((t) => model.toLowerCase().includes(t)),
    isMultiSpeaker: MULTI_SPEAKER_MODELS.some((t) => model.toLowerCase().includes(t)),
    url: `${SHERPA_HF_BASE_URL}/${base}`,
  };
}

export function buildSeedCatalog(abi = 'arm64-v8a') {
  const safeAbi = normalizeAbi(abi);
  return SEED_ENTRIES.map((e) => {
    const filename = `sherpa-onnx-${SHERPA_APK_VERSION}-${safeAbi}-${e.lang3}-tts-engine-${e.model}.apk`;
    const parsed = parseApkFilename(filename);
    const sizeBytes = Math.round(e.sizeMb * 1024 * 1024);
    return { ...parsed, sizeBytes, sizeMb: Number(e.sizeMb.toFixed(1)) };
  }).filter(Boolean);
}

function parseNextLink(linkHeader) {
  if (typeof linkHeader !== 'string') return null;
  for (const part of linkHeader.split(',')) {
    const match = part.match(/<([^>]+)>\s*;\s*rel="next"/i);
    if (match) {
      try {
        const u = new URL(match[1]);
        if (u.protocol === 'https:' && u.hostname === 'huggingface.co') return u.toString();
      } catch {
        return null;
      }
    }
  }
  return null;
}

export function parseVoiceLlmResponse(rawText) {
  const text = String(rawText || '').trim();
  if (!text) return null;
  const fenced = text.match(/```(?:json)?\s*([\s\S]*?)```/i);
  const candidate = fenced ? fenced[1].trim() : text;
  const first = candidate.indexOf('{');
  const last = candidate.lastIndexOf('}');
  if (first === -1 || last <= first) return null;
  try {
    const parsed = JSON.parse(candidate.slice(first, last + 1));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function tierPreferenceOrder(totalMemMb, cpuCores, slot) {
  const mem = Number.isFinite(totalMemMb) && totalMemMb > 0 ? totalMemMb : 4096;
  const cores = Number.isFinite(cpuCores) && cpuCores > 0 ? cpuCores : 8;
  if (slot === 'low_power' || mem <= 2500 || cores <= 4) {
    return { x_low: 0, low: 1, medium: 2, high: 3 };
  }
  if (mem >= 5500) {
    return { medium: 0, high: 1, low: 2, x_low: 3 };
  }
  return { medium: 0, high: 1, low: 2, x_low: 3 };
}

function scoreCandidate(c, slot, { totalMemMb = 4096, cpuCores = 8 } = {}) {
  const tierRank = tierPreferenceOrder(totalMemMb, cpuCores, slot);
  let score = (tierRank[c.qualityTier] ?? 4) * 100;
  // Prefer single-speaker Piper/Inflect models for plug-and-play TTS compatibility.
  if (c.isMultiSpeaker) score += 250;
  if (c.isNovelty) score += 500;
  if (c.model.startsWith('vits-piper-')) score -= 15;
  // Prefer Dii/Miro (high quality at medium 86 MB size) on mid/high devices.
  if (slot !== 'low_power' && c.qualityTier === 'high' && c.sizeMb > 0 && c.sizeMb <= 95) {
    score -= 105;
  }
  if (slot === 'low_power') {
    score += Math.min(200, c.sizeMb || 90);
  } else {
    // Slightly favour US over GB only as a deterministic tie-breaker; keep both easily reachable via Next.
    if (c.sizeMb > 115 && (totalMemMb || 4096) < 5500) score += 80;
    score += (c.sizeMb || 86) * 0.2;
  }
  return score;
}

function formatSuggestion(entry, slot, reason = '') {
  return {
    id: entry.id,
    lang3: entry.lang3,
    abi: entry.abi,
    model: entry.model,
    modelDirPrefix: entry.modelDirPrefix,
    apkArtifactSuffix: entry.apkArtifactSuffix,
    displayName: entry.displayName,
    sizeMb: entry.sizeMb ?? 0,
    qualityTier: entry.qualityTier,
    gender: entry.gender,
    slot,
    reason: String(reason || '').replace(/[\r\n]+/g, ' ').trim().slice(0, 140),
    url: entry.url,
    filename: entry.filename,
  };
}

function defaultReasonForSlot(entry, slot, totalMemMb) {
  const sizeLabel = entry.sizeMb > 0 ? `${entry.sizeMb} MB` : 'compact';
  if (slot === 'low_power') {
    return `Lightest offline option (${entry.qualityTier}, ${sizeLabel})`;
  }
  const tierHint = totalMemMb > 0 && totalMemMb <= 3500 ? 'lightweight for this device' : 'balanced offline quality';
  return `${entry.gender === 'female' ? 'Female' : entry.gender === 'male' ? 'Male' : 'Voice'} · ${tierHint} (${sizeLabel})`;
}

/**
 * Curates offline Sherpa-ONNX TTS voice suggestions per language and device power profile.
 * Uses the local Brain LLM when idle, strictly validated against the real Hugging Face catalog,
 * with deterministic offline ranking as fallback.
 */
export class VoiceAdvisor {
  #catalogFile;
  #stateFile;
  #agyRunner;
  #httpRunner;
  #isBusyFn;
  #fetchFn;
  #nowFn;
  #catalogTtlMs;

  constructor({
    stateDir,
    agyRunner = null,
    httpRunner = null,
    isBusyFn = () => false,
    fetchFn = fetch,
    nowFn = () => Date.now(),
    catalogTtlMs = CATALOG_TTL_MS,
  } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#catalogFile = path.join(stateDir, 'voice-catalog.json');
    this.#stateFile = path.join(stateDir, 'voice-suggestions.json');
    this.#agyRunner = agyRunner;
    this.#httpRunner = httpRunner;
    this.#isBusyFn = typeof isBusyFn === 'function' ? isBusyFn : () => false;
    this.#fetchFn = fetchFn;
    this.#nowFn = typeof nowFn === 'function' ? nowFn : () => Date.now();
    this.#catalogTtlMs = catalogTtlMs;
  }

  async getCatalog({ abi = 'arm64-v8a', forceRefresh = false } = {}) {
    const safeAbi = normalizeAbi(abi);
    const cached = readJsonSafe(this.#catalogFile);
    const fresh = cached && Array.isArray(cached.entries) && cached.entries.length > 0
      && (this.#nowFn() - Number(cached.fetchedAtMs || 0)) < this.#catalogTtlMs;
    if (fresh && !forceRefresh) {
      const abiEntries = cached.entries.filter((e) => e.abi === safeAbi);
      if (abiEntries.length > 0) return { entries: abiEntries, source: 'cache' };
    }

    try {
      const remote = await this.#fetchHuggingFaceCatalog();
      if (remote.length > 0) {
        writeJsonAtomic(this.#catalogFile, {
          version: SHERPA_APK_VERSION,
          fetchedAtMs: this.#nowFn(),
          entries: remote,
        });
        const abiEntries = remote.filter((e) => e.abi === safeAbi);
        if (abiEntries.length > 0) return { entries: abiEntries, source: 'huggingface' };
      }
    } catch {
      // Fall through to stale cache or built-in seed catalog.
    }

    if (cached && Array.isArray(cached.entries)) {
      const abiEntries = cached.entries.filter((e) => e.abi === safeAbi);
      if (abiEntries.length > 0) return { entries: abiEntries, source: 'stale_cache' };
    }
    return { entries: buildSeedCatalog(safeAbi), source: 'seed' };
  }

  async #fetchHuggingFaceCatalog() {
    const entries = [];
    let url = SHERPA_HF_API_URL;
    for (let page = 0; page < MAX_CATALOG_PAGES && url; page++) {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 10_000);
      try {
        const res = await this.#fetchFn(url, {
          signal: controller.signal,
          headers: { 'User-Agent': 'PAILA-Brain/1.0' },
        });
        if (!res?.ok) break;
        const rows = await res.json();
        if (!Array.isArray(rows)) break;
        for (const row of rows) {
          const parsed = parseApkFilename(row?.path || '');
          if (!parsed) continue;
          const sizeBytes = Number(row?.size) || 0;
          entries.push({
            ...parsed,
            sizeBytes,
            sizeMb: sizeBytes > 0 ? Number((sizeBytes / (1024 * 1024)).toFixed(1)) : 0,
          });
        }
        url = parseNextLink(res.headers?.get?.('link') || '');
      } finally {
        clearTimeout(timer);
      }
    }
    return entries;
  }

  #buildPools(langEntries, device) {
    const low = [...langEntries].sort((a, b) => scoreCandidate(a, 'low_power', device) - scoreCandidate(b, 'low_power', device));
    const female = langEntries
      .filter((e) => e.gender === 'female')
      .sort((a, b) => scoreCandidate(a, 'female', device) - scoreCandidate(b, 'female', device));
    const male = langEntries
      .filter((e) => e.gender === 'male')
      .sort((a, b) => scoreCandidate(a, 'male', device) - scoreCandidate(b, 'male', device));
    const fallbackAll = [...langEntries].sort((a, b) => scoreCandidate(a, 'female', device) - scoreCandidate(b, 'female', device));
    return {
      low_power: low,
      female: female.length > 0 ? female : fallbackAll,
      male: male.length > 0 ? male : fallbackAll,
    };
  }

  async #pickWithLlm({ lang3, device, pools, rejectedSet, targetSlots }) {
    if (this.#isBusyFn()) return null;
    const runner = await this.#selectIdleRunner();
    if (!runner) return null;

    const perSlot = Math.max(4, Math.floor(MAX_CANDIDATES_FOR_LLM / targetSlots.length));
    const candidateLines = [];
    const allowedBySlot = {};
    for (const slot of targetSlots) {
      const avail = pools[slot].filter((c) => !rejectedSet.has(c.id));
      const list = (avail.length > 0 ? avail : pools[slot]).slice(0, perSlot);
      allowedBySlot[slot] = new Map(list.map((c) => [c.id, c]));
      candidateLines.push(
        `Slot "${slot}":`,
        ...list.map((c) => `- ${c.id} | ${c.sizeMb} MB | tier=${c.qualityTier} | gender=${c.gender}${c.isMultiSpeaker ? ' | multi-speaker' : ''}`)
      );
    }

    const prompt = [
      'You are PAILA picking offline TTS voice APK IDs from a verified catalog.',
      'Do NOT call any tools, run commands, or invent IDs. Pick ONLY exact IDs listed under each slot.',
      `Language: ${lang3}`,
      `Device: model=${device.model || 'unknown'}, abi=${device.abi}, ramMb=${device.totalMemMb || 'unknown'}, cores=${device.cpuCores || 'unknown'}`,
      `Rules: "low_power" = smallest/lowest-CPU voice; "female" = best natural female voice for this device RAM/CPU; "male" = best natural male voice for this device RAM/CPU. Avoid multi-speaker or novelty voices unless no others fit. Keep the 3 picks distinct if possible.`,
      '',
      ...candidateLines,
      '',
      'Reply with ONLY a single JSON object containing the requested slot key(s):',
      `{${targetSlots.map((s) => `"${s}":{"id":"exact_id","reason":"short 6-10 word reason"}`).join(',')}}`,
    ].join('\n');

    try {
      const res = await runner.runPrompt(prompt);
      if (!res?.ok) return null;
      const parsed = parseVoiceLlmResponse(res.text || res.summary || '');
      if (!parsed) return null;
      const out = {};
      for (const slot of targetSlots) {
        const picked = parsed[slot];
        const id = typeof picked === 'string' ? picked.trim() : String(picked?.id || '').trim();
        const entry = allowedBySlot[slot].get(id);
        if (entry) {
          out[slot] = formatSuggestion(entry, slot, typeof picked === 'object' ? picked?.reason : '');
        }
      }
      return Object.keys(out).length > 0 ? out : null;
    } catch {
      return null;
    }
  }

  async #selectIdleRunner() {
    if (this.#agyRunner && typeof this.#agyRunner.runPrompt === 'function') {
      try {
        const avail = typeof this.#agyRunner.checkAvailable === 'function'
          ? await this.#agyRunner.checkAvailable()
          : { installed: true, loggedIn: true };
        if (avail?.installed && avail?.loggedIn) return this.#agyRunner;
      } catch {
        // Fall through to httpRunner.
      }
    }
    if (this.#httpRunner && typeof this.#httpRunner.runPrompt === 'function') {
      try {
        const ok = typeof this.#httpRunner.isConfigured === 'function' ? this.#httpRunner.isConfigured() : true;
        if (ok) return this.#httpRunner;
      } catch {
        return null;
      }
    }
    return null;
  }

  #loadState() {
    const doc = readJsonSafe(this.#stateFile);
    return doc && typeof doc === 'object' && !Array.isArray(doc) ? doc : {};
  }

  #saveSlotState(key, record) {
    const doc = this.#loadState();
    doc[key] = record;
    writeJsonAtomic(this.#stateFile, doc);
  }

  #pickDeterministic(pools, slot, rejectedSet, usedIds, totalMemMb) {
    const pool = pools[slot] || [];
    const nonRejected = pool.filter((c) => !rejectedSet.has(c.id));
    let wrapped = false;
    let sourcePool = nonRejected;
    if (sourcePool.length === 0) {
      sourcePool = pool;
      wrapped = pool.length > 0;
    }
    const distinct = sourcePool.find((c) => !usedIds.has(c.id)) || sourcePool[0];
    if (!distinct) return { suggestion: null, wrapped: false, remaining: 0 };
    const remaining = Math.max(0, nonRejected.filter((c) => c.id !== distinct.id && !usedIds.has(c.id)).length);
    return {
      suggestion: formatSuggestion(distinct, slot, defaultReasonForSlot(distinct, slot, totalMemMb)),
      wrapped,
      remaining,
    };
  }

  async suggest({
    lang = 'deu',
    abi = 'arm64-v8a',
    totalMemMb = 0,
    cpuCores = 0,
    model = '',
    useLlm = false,
    forceRefresh = false,
  } = {}) {
    const lang3 = normalizeLangCode(lang);
    const safeAbi = normalizeAbi(abi);
    const device = {
      abi: safeAbi,
      totalMemMb: Number.isFinite(Number(totalMemMb)) ? Math.max(0, Math.round(Number(totalMemMb))) : 0,
      cpuCores: Number.isFinite(Number(cpuCores)) ? Math.max(0, Math.round(Number(cpuCores))) : 0,
      model: String(model || '').replace(/[\r\n]+/g, ' ').trim().slice(0, 60),
    };
    const key = `${lang3}:${safeAbi}`;
    const state = this.#loadState()[key];

    const catalog = await this.getCatalog({ abi: safeAbi, forceRefresh });
    const langEntries = catalog.entries.filter((e) => e.lang3 === lang3);
    if (langEntries.length === 0) {
      return {
        ok: false,
        lang: lang3,
        abi: safeAbi,
        error: `No offline Sherpa voices found for language "${lang3}" (${safeAbi})`,
        catalogCount: 0,
      };
    }

    const byId = new Map(langEntries.map((e) => [e.id, e]));
    if (!forceRefresh && state?.slots && VALID_SLOTS.every((s) => state.slots[s] && byId.has(state.slots[s].id))) {
      const pools = this.#buildPools(langEntries, device);
      const rejectedSet = new Set(Array.isArray(state.rejectedIds) ? state.rejectedIds : []);
      const remaining = {};
      for (const s of VALID_SLOTS) {
        remaining[s] = pools[s].filter((c) => !rejectedSet.has(c.id) && c.id !== state.slots[s].id).length;
      }
      return {
        ok: true,
        lang: lang3,
        abi: safeAbi,
        source: state.source || 'cache',
        catalogSource: catalog.source,
        catalogCount: langEntries.length,
        slots: state.slots,
        rejectedIds: [...rejectedSet],
        remaining,
        wrapped: false,
      };
    }

    const pools = this.#buildPools(langEntries, device);
    const rejectedSet = new Set();
    let llmPicks = null;
    if (useLlm) {
      llmPicks = await this.#pickWithLlm({ lang3, device, pools, rejectedSet, targetSlots: VALID_SLOTS });
    }

    const slots = {};
    const usedIds = new Set();
    const remaining = {};
    for (const slot of VALID_SLOTS) {
      if (llmPicks?.[slot] && !usedIds.has(llmPicks[slot].id)) {
        slots[slot] = llmPicks[slot];
        usedIds.add(slots[slot].id);
        remaining[slot] = pools[slot].filter((c) => c.id !== slots[slot].id).length;
      } else {
        const picked = this.#pickDeterministic(pools, slot, rejectedSet, usedIds, device.totalMemMb);
        slots[slot] = picked.suggestion;
        if (picked.suggestion) usedIds.add(picked.suggestion.id);
        remaining[slot] = picked.remaining;
      }
    }

    const source = llmPicks ? 'llm' : (catalog.source === 'seed' ? 'seed' : 'catalog');
    const record = {
      updatedAtMs: this.#nowFn(),
      source,
      slots,
      rejectedIds: [],
    };
    this.#saveSlotState(key, record);

    return {
      ok: true,
      lang: lang3,
      abi: safeAbi,
      source,
      catalogSource: catalog.source,
      catalogCount: langEntries.length,
      slots,
      rejectedIds: [],
      remaining,
      wrapped: false,
    };
  }

  async next({
    lang = 'deu',
    abi = 'arm64-v8a',
    totalMemMb = 0,
    cpuCores = 0,
    model = '',
    slot = 'all',
    current = {},
    rejectedIds = null,
    useLlm = true,
  } = {}) {
    const lang3 = normalizeLangCode(lang);
    const safeAbi = normalizeAbi(abi);
    const targetSlots = slot === 'all' ? VALID_SLOTS : (VALID_SLOTS.includes(slot) ? [slot] : null);
    if (!targetSlots) {
      return { ok: false, error: `Invalid slot "${slot}" (expected low_power, female, male, or all)` };
    }

    const device = {
      abi: safeAbi,
      totalMemMb: Number.isFinite(Number(totalMemMb)) ? Math.max(0, Math.round(Number(totalMemMb))) : 0,
      cpuCores: Number.isFinite(Number(cpuCores)) ? Math.max(0, Math.round(Number(cpuCores))) : 0,
      model: String(model || '').replace(/[\r\n]+/g, ' ').trim().slice(0, 60),
    };
    const key = `${lang3}:${safeAbi}`;
    const prevState = this.#loadState()[key] || {};

    const catalog = await this.getCatalog({ abi: safeAbi });
    const langEntries = catalog.entries.filter((e) => e.lang3 === lang3);
    if (langEntries.length === 0) {
      return {
        ok: false,
        lang: lang3,
        abi: safeAbi,
        error: `No offline Sherpa voices found for language "${lang3}" (${safeAbi})`,
      };
    }

    const pools = this.#buildPools(langEntries, device);
    const byId = new Map(langEntries.map((e) => [e.id, e]));
    const rejectedList = Array.isArray(rejectedIds)
      ? rejectedIds.map((x) => String(x || '').trim()).filter(Boolean)
      : (Array.isArray(prevState.rejectedIds) ? [...prevState.rejectedIds] : []);
    const rejectedSet = new Set(rejectedList);

    const activeSlots = {};
    for (const s of VALID_SLOTS) {
      const providedId = current?.[s]?.id ?? current?.[s];
      if (typeof providedId === 'string' && byId.has(providedId)) {
        activeSlots[s] = prevState.slots?.[s]?.id === providedId
          ? prevState.slots[s]
          : formatSuggestion(byId.get(providedId), s, defaultReasonForSlot(byId.get(providedId), s, device.totalMemMb));
      } else if (prevState.slots?.[s] && byId.has(prevState.slots[s].id)) {
        activeSlots[s] = prevState.slots[s];
      }
    }

    // Mark the currently shown voice(s) for the rotated slot(s) as rejected.
    for (const s of targetSlots) {
      if (activeSlots[s]?.id) rejectedSet.add(activeSlots[s].id);
    }

    // Wrap cleanly when every candidate in a target slot has been skipped.
    let wrapped = false;
    for (const s of targetSlots) {
      if (pools[s].every((c) => rejectedSet.has(c.id))) {
        wrapped = true;
        for (const c of pools[s]) {
          if (c.id !== activeSlots[s]?.id) rejectedSet.delete(c.id);
        }
        // Keep the immediately previous voice rejected if there's more than 1 option.
        if (pools[s].length <= 1 && activeSlots[s]?.id) {
          rejectedSet.delete(activeSlots[s].id);
        }
      }
    }

    const keptUsedIds = new Set(
      VALID_SLOTS.filter((s) => !targetSlots.includes(s)).map((s) => activeSlots[s]?.id).filter(Boolean)
    );
    let llmPicks = null;
    if (useLlm) {
      llmPicks = await this.#pickWithLlm({ lang3, device, pools, rejectedSet, targetSlots });
    }

    const nextSlots = { ...activeSlots };
    const remaining = {};
    for (const s of targetSlots) {
      const llmPick = llmPicks?.[s];
      if (llmPick && !rejectedSet.has(llmPick.id) && !keptUsedIds.has(llmPick.id)) {
        nextSlots[s] = llmPick;
        keptUsedIds.add(llmPick.id);
      } else {
        const picked = this.#pickDeterministic(pools, s, rejectedSet, keptUsedIds, device.totalMemMb);
        nextSlots[s] = picked.suggestion;
        if (picked.suggestion) keptUsedIds.add(picked.suggestion.id);
        if (picked.wrapped) wrapped = true;
      }
    }
    // Ensure non-target slots are populated if caller skipped calling suggest() first.
    for (const s of VALID_SLOTS) {
      if (!nextSlots[s]) {
        const picked = this.#pickDeterministic(pools, s, rejectedSet, keptUsedIds, device.totalMemMb);
        nextSlots[s] = picked.suggestion;
        if (picked.suggestion) keptUsedIds.add(picked.suggestion.id);
      }
      remaining[s] = pools[s].filter((c) => !rejectedSet.has(c.id) && c.id !== nextSlots[s]?.id).length;
    }

    const trimmedRejected = [...rejectedSet].slice(-MAX_REJECTED_IDS);
    const source = llmPicks ? 'llm' : (catalog.source === 'seed' ? 'seed' : 'catalog');
    this.#saveSlotState(key, {
      updatedAtMs: this.#nowFn(),
      source,
      slots: nextSlots,
      rejectedIds: trimmedRejected,
    });

    return {
      ok: true,
      lang: lang3,
      abi: safeAbi,
      source,
      catalogSource: catalog.source,
      catalogCount: langEntries.length,
      slot,
      slots: nextSlots,
      rejectedIds: trimmedRejected,
      remaining,
      wrapped,
    };
  }
}
