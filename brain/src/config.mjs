import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { validatePublicKey } from './backup-format.mjs';

export const DEFAULT_CONFIG = Object.freeze({
  bridgeUrl: 'http://127.0.0.1:8765',
  bridgeToken: '',
  stateDir: path.join(os.homedir(), '.paila', 'state'),
  mode: Object.freeze({
    pocketIntervalMs: 60_000,
    dockedIntervalMs: 15_000,
    lowPowerMultiplier: 3,
    chargeCapAlertPct: 90,
    batteryLowPct: 20,
    batteryLowMv: 3700,
    batteryLowMvSamples: 3,
    batteryLowMvHysteresis: 50,
    batteryHighMv: 4480,
    batteryOverMaxMv: 4550,
    batteryHighChargingGraceMs: 60 * 60_000,
    batteryTempLowPowerC: 38,
    batteryTempAlertC: 41,
    thermalThrottleLevel: 3,
  }),
  edgeVoice: Object.freeze({
    wakeWord: 'paila',
    sttEndpoint: '',
    ttsEndpoint: '',
    vadThresholdRms: 500,
    timeoutMs: 10_000,
  }),
  sip: Object.freeze({
    enabled: false,
    registrar: '',
    username: '',
    password: '',
    displayName: 'PAILA Assistant',
    allowedAutoAnswerNumbers: Object.freeze([]),
  }),
  ownerApproval: Object.freeze({
    webhookUrl: '',
    webhookToken: '',
    timeoutMs: 10_000,
  }),
  llm: Object.freeze({
    provider: 'gemini',
    model: 'gemini-3.5-flash-lite',
    fastEndpoint: '',
    frontierEndpoint: '',
    apiKey: '',
    timeoutMs: 20_000,
  }),
  runner: Object.freeze({
    backend: 'auto',
  }),
  companionApi: Object.freeze({
    host: '127.0.0.1',
    port: 8780,
  }),
  telegram: Object.freeze({
    botToken: '',
    ownerChatId: '',
    helpers: Object.freeze([]),
  }),
  support: Object.freeze({
    hubUrl: 'https://hub.paila.io',
    token: '',
  }),
  alive: Object.freeze({
    enabled: false,
    intervalMs: 15 * 60_000,
  }),
  google: Object.freeze({
    clientId: '',
    clientSecret: '',
  }),
  gmail: Object.freeze({
    enabled: true,
    pollIntervalMs: 60_000,
    allowedSenders: Object.freeze([]),
  }),
  agy: Object.freeze({
    bin: 'agy',
    mode: 'auto',
    model: '',
    skipPermissions: process.platform === 'android',
    timeoutMs: 120_000,
  }),
  adb: Object.freeze({
    enabled: false,
  }),
  tolino: Object.freeze({
    enabled: false,
    host: '0.0.0.0',
    port: null,
    readerToken: '',
    editionTime: '06:15',
    timezone: 'Europe/Zurich',
    audio: 'off',
    configError: '',
  }),
  backup: Object.freeze({
    publicKey: '',
    intervalMs: 7 * 86_400_000,
    configError: '',
  }),
  briefing: Object.freeze({
    time: '08:00',
    timeZone: 'Europe/Zurich',
  }),
});

function toPositiveInt(raw, fallback, { min = 1, max = 86_400_000 } = {}) {
  if (raw === undefined || raw === null || (typeof raw === 'string' && raw.trim() === '')) return fallback;
  if (typeof raw !== 'number' && typeof raw !== 'string') {
    throw new RangeError(`Expected integer in [${min}, ${max}], got "${raw}"`);
  }
  const n = Number(raw);
  if (!Number.isFinite(n) || !Number.isInteger(n) || n < min || n > max) {
    throw new RangeError(`Expected integer in [${min}, ${max}], got "${raw}"`);
  }
  return n;
}

function validateOptionalHttpUrl(raw, fieldName) {
  const trimmed = raw === undefined || raw === null ? '' : String(raw).trim();
  if (!trimmed) return '';
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new TypeError(`${fieldName} must be a valid HTTP(S) URL`);
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new TypeError(`${fieldName} must use http: or https:`);
  }
  return parsed.toString().replace(/\/+$/, '');
}

function parseTelegramHelpers(raw) {
  const result = [];
  const seen = new Set();
  const add = (chatIdRaw, nameRaw) => {
    const chatId = String(chatIdRaw ?? '').trim();
    if (!/^-?\d{4,20}$/.test(chatId) || seen.has(chatId)) return;
    const name = String(nameRaw ?? '')
      .replace(/[\r\n\t\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, ' ')
      .trim()
      .slice(0, 40) || `Helper ${chatId.slice(-4)}`;
    seen.add(chatId);
    result.push({ chatId, name });
  };
  if (Array.isArray(raw)) {
    for (const item of raw) {
      if (item && typeof item === 'object') {
        add(item.chatId ?? item.id, item.name);
      } else if (typeof item === 'string') {
        const trimmed = item.trim();
        if (!trimmed) continue;
        const idx = trimmed.indexOf(':');
        if (idx > 0) add(trimmed.slice(0, idx), trimmed.slice(idx + 1));
        else add(trimmed, '');
      }
    }
    return result;
  }
  if (typeof raw === 'string' && raw.trim()) {
    for (const part of raw.split(',')) {
      const trimmed = part.trim();
      if (!trimmed) continue;
      const idx = trimmed.indexOf(':');
      if (idx > 0) add(trimmed.slice(0, idx), trimmed.slice(idx + 1));
      else add(trimmed, '');
    }
  }
  return result;
}

function parseCsvList(raw) {
  if (Array.isArray(raw)) {
    return raw.map((v) => String(v).trim()).filter(Boolean);
  }
  if (typeof raw !== 'string' || !raw.trim()) return [];
  return raw.split(',').map((v) => v.trim()).filter(Boolean);
}

function resolveStateDir(raw) {
  const trimmed = typeof raw === 'string' ? raw.trim() : '';
  if (!trimmed) return DEFAULT_CONFIG.stateDir;
  if (trimmed === '~') return os.homedir();
  if (trimmed.startsWith('~/')) return path.resolve(os.homedir(), trimmed.slice(2));
  return path.resolve(trimmed);
}

function redactUrlCredentials(rawUrl) {
  if (!rawUrl) return '';
  try {
    const parsed = new URL(rawUrl);
    if (!parsed.username && !parsed.password) return rawUrl;
    if (parsed.username) parsed.username = 'REDACTED';
    if (parsed.password) parsed.password = 'REDACTED';
    return parsed.toString().replace(/\/+$/, '');
  } catch {
    return rawUrl;
  }
}

function isValidTimeZone(tz) {
  try {
    Intl.DateTimeFormat(undefined, { timeZone: tz });
    return true;
  } catch {
    return false;
  }
}

// off: no recordings; open: only articles opened on the reader; all: also the first ones ahead.
const TOLINO_AUDIO_MODES = ['off', 'open', 'all'];

function parseTolinoConfig({ env, fileCfg, bridgeToken, companionPort }) {
  const rawPort = env.TOLINO_LAN_PORT ?? fileCfg.tolino?.port;
  const rawToken = env.TOLINO_READER_TOKEN ?? fileCfg.tolino?.readerToken;
  const rawEditionTime = env.TOLINO_EDITION_TIME ?? fileCfg.tolino?.editionTime;
  const rawTimezone = env.TOLINO_TIMEZONE ?? fileCfg.tolino?.timezone;
  const audio = String(env.TOLINO_AUDIO ?? fileCfg.tolino?.audio ?? '').trim().toLowerCase() || DEFAULT_CONFIG.tolino.audio;

  const portStr = rawPort === undefined || rawPort === null ? '' : String(rawPort).trim();
  const readerToken = rawToken === undefined || rawToken === null ? '' : String(rawToken).trim();
  const editionTimeStr = rawEditionTime === undefined || rawEditionTime === null || String(rawEditionTime).trim() === ''
    ? DEFAULT_CONFIG.tolino.editionTime
    : String(rawEditionTime).trim();
  const timezoneStr = rawTimezone === undefined || rawTimezone === null || String(rawTimezone).trim() === ''
    ? DEFAULT_CONFIG.tolino.timezone
    : String(rawTimezone).trim();

  const base = {
    enabled: false,
    host: '0.0.0.0',
    port: null,
    readerToken: '',
    editionTime: DEFAULT_CONFIG.tolino.editionTime,
    timezone: DEFAULT_CONFIG.tolino.timezone,
    audio: DEFAULT_CONFIG.tolino.audio,
    configError: '',
  };

  if (!portStr && !readerToken) {
    return base;
  }

  if (!portStr || !readerToken) {
    return {
      ...base,
      configError: 'Both TOLINO_LAN_PORT and TOLINO_READER_TOKEN must be set to enable Tolino reader',
    };
  }

  const portNum = Number(portStr);
  if (!Number.isFinite(portNum) || !Number.isInteger(portNum) || portNum < 1024 || portNum > 65_535) {
    return {
      ...base,
      configError: 'TOLINO_LAN_PORT must be an integer between 1024 and 65535',
    };
  }
  const reservedPorts = new Set([8765, 8781, companionPort]);
  if (reservedPorts.has(portNum)) {
    return {
      ...base,
      configError: `TOLINO_LAN_PORT must not conflict with reserved port ${portNum}`,
    };
  }

  if (readerToken.length < 32) {
    return {
      ...base,
      configError: 'TOLINO_READER_TOKEN must be at least 32 characters',
    };
  }
  if (bridgeToken && readerToken === bridgeToken) {
    return {
      ...base,
      configError: 'TOLINO_READER_TOKEN must differ from PAILA_BRIDGE_TOKEN',
    };
  }

  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(editionTimeStr)) {
    return {
      ...base,
      configError: 'TOLINO_EDITION_TIME must use 24-hour HH:MM format',
    };
  }

  if (!isValidTimeZone(timezoneStr)) {
    return {
      ...base,
      configError: 'TOLINO_TIMEZONE must be a valid IANA timezone',
    };
  }

  if (!TOLINO_AUDIO_MODES.includes(audio)) {
    return {
      ...base,
      configError: `TOLINO_AUDIO must be one of ${TOLINO_AUDIO_MODES.join(', ')}`,
    };
  }

  return {
    enabled: true,
    host: '0.0.0.0',
    port: portNum,
    readerToken,
    editionTime: editionTimeStr,
    timezone: timezoneStr,
    audio,
    configError: '',
  };
}

function parseBackupConfig({ env, fileCfg }) {
  const rawPub = env.PAILA_BACKUP_PUBLIC_KEY ?? fileCfg.backup?.publicKey ?? '';
  const publicKey = String(rawPub ?? '').trim();
  const rawDays = env.PAILA_BACKUP_INTERVAL_DAYS ?? fileCfg.backup?.intervalDays;
  const defaultIntervalMs = 7 * 86_400_000;

  let intervalMs = defaultIntervalMs;
  if (rawDays !== undefined && rawDays !== null && String(rawDays).trim() !== '') {
    const days = Number(rawDays);
    if (!Number.isFinite(days) || !Number.isInteger(days) || days < 1 || days > 30) {
      return {
        publicKey: '',
        intervalMs: defaultIntervalMs,
        configError: 'PAILA_BACKUP_INTERVAL_DAYS must be an integer between 1 and 30',
      };
    }
    intervalMs = days * 86_400_000;
  }

  if (!publicKey) {
    return {
      publicKey: '',
      intervalMs,
      configError: '',
    };
  }

  try {
    validatePublicKey(publicKey);
  } catch (err) {
    return {
      publicKey: '',
      intervalMs,
      configError: err?.message || 'Invalid PAILA_BACKUP_PUBLIC_KEY',
    };
  }

  return {
    publicKey,
    intervalMs,
    configError: '',
  };
}

/**
 * Load PAILA Brain configuration from optional JSON file + environment overrides.
 */
export function loadConfig({ env = process.env, configPath = env.PAILA_CONFIG_PATH || '' } = {}) {
  let fileCfg = {};
  if (configPath && fs.existsSync(configPath)) {
    const raw = fs.readFileSync(configPath, 'utf8');
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new TypeError('PAILA config file must contain a JSON object');
    }
    fileCfg = parsed;
  }

  const bridgeUrl = validateOptionalHttpUrl(
    env.PAILA_BRIDGE_URL ?? fileCfg.bridgeUrl ?? DEFAULT_CONFIG.bridgeUrl,
    'bridgeUrl'
  );
  if (!bridgeUrl) {
    throw new TypeError('bridgeUrl is required');
  }

  const cfg = {
    bridgeUrl,
    bridgeToken: String(env.PAILA_BRIDGE_TOKEN ?? fileCfg.bridgeToken ?? ''),
    stateDir: resolveStateDir(env.PAILA_STATE_DIR ?? fileCfg.stateDir),
    mode: {
      pocketIntervalMs: toPositiveInt(
        env.PAILA_POCKET_INTERVAL_MS ?? fileCfg.mode?.pocketIntervalMs,
        DEFAULT_CONFIG.mode.pocketIntervalMs,
        { min: 1_000, max: 3_600_000 }
      ),
      dockedIntervalMs: toPositiveInt(
        env.PAILA_DOCKED_INTERVAL_MS ?? fileCfg.mode?.dockedIntervalMs,
        DEFAULT_CONFIG.mode.dockedIntervalMs,
        { min: 1_000, max: 3_600_000 }
      ),
      lowPowerMultiplier: toPositiveInt(
        env.PAILA_LOW_POWER_MULTIPLIER ?? fileCfg.mode?.lowPowerMultiplier,
        DEFAULT_CONFIG.mode.lowPowerMultiplier,
        { min: 1, max: 20 }
      ),
      chargeCapAlertPct: toPositiveInt(
        env.PAILA_CHARGE_CAP_ALERT_PCT ?? fileCfg.mode?.chargeCapAlertPct,
        DEFAULT_CONFIG.mode.chargeCapAlertPct,
        { min: 50, max: 100 }
      ),
      batteryLowPct: toPositiveInt(
        env.PAILA_BATTERY_LOW_PCT ?? fileCfg.mode?.batteryLowPct,
        DEFAULT_CONFIG.mode.batteryLowPct,
        { min: 5, max: 50 }
      ),
      batteryLowMv: toPositiveInt(
        env.PAILA_BATTERY_LOW_MV ?? fileCfg.mode?.batteryLowMv,
        DEFAULT_CONFIG.mode.batteryLowMv,
        { min: 3000, max: 4000 }
      ),
      batteryLowMvSamples: toPositiveInt(
        env.PAILA_BATTERY_LOW_MV_SAMPLES ?? fileCfg.mode?.batteryLowMvSamples,
        DEFAULT_CONFIG.mode.batteryLowMvSamples,
        { min: 1, max: 10 }
      ),
      batteryLowMvHysteresis: toPositiveInt(
        env.PAILA_BATTERY_LOW_MV_HYSTERESIS ?? fileCfg.mode?.batteryLowMvHysteresis,
        DEFAULT_CONFIG.mode.batteryLowMvHysteresis,
        { min: 0, max: 300 }
      ),
      batteryHighMv: toPositiveInt(
        env.PAILA_BATTERY_HIGH_MV ?? fileCfg.mode?.batteryHighMv,
        DEFAULT_CONFIG.mode.batteryHighMv,
        { min: 4000, max: 4550 }
      ),
      batteryOverMaxMv: toPositiveInt(
        env.PAILA_BATTERY_OVER_MAX_MV ?? fileCfg.mode?.batteryOverMaxMv,
        DEFAULT_CONFIG.mode.batteryOverMaxMv,
        { min: 4100, max: 4550 }
      ),
      batteryHighChargingGraceMs: toPositiveInt(
        env.PAILA_BATTERY_HIGH_CHARGING_GRACE_MS ?? fileCfg.mode?.batteryHighChargingGraceMs,
        DEFAULT_CONFIG.mode.batteryHighChargingGraceMs,
        { min: 60_000, max: 6 * 3_600_000 }
      ),
      batteryTempLowPowerC: toPositiveInt(
        env.PAILA_BATTERY_TEMP_LOW_POWER_C ?? fileCfg.mode?.batteryTempLowPowerC,
        DEFAULT_CONFIG.mode.batteryTempLowPowerC,
        { min: 30, max: 50 }
      ),
      batteryTempAlertC: toPositiveInt(
        env.PAILA_BATTERY_TEMP_ALERT_C ?? fileCfg.mode?.batteryTempAlertC,
        DEFAULT_CONFIG.mode.batteryTempAlertC,
        { min: 32, max: 55 }
      ),
      thermalThrottleLevel: toPositiveInt(
        env.PAILA_THERMAL_THROTTLE_LEVEL ?? fileCfg.mode?.thermalThrottleLevel,
        DEFAULT_CONFIG.mode.thermalThrottleLevel,
        { min: 1, max: 6 }
      ),
    },
    edgeVoice: {
      wakeWord: String(env.PAILA_WAKE_WORD ?? fileCfg.edgeVoice?.wakeWord ?? DEFAULT_CONFIG.edgeVoice.wakeWord)
        .trim()
        .toLowerCase() || 'paila',
      sttEndpoint: validateOptionalHttpUrl(
        env.PAILA_STT_ENDPOINT ?? fileCfg.edgeVoice?.sttEndpoint ?? '',
        'edgeVoice.sttEndpoint'
      ),
      ttsEndpoint: validateOptionalHttpUrl(
        env.PAILA_TTS_ENDPOINT ?? fileCfg.edgeVoice?.ttsEndpoint ?? '',
        'edgeVoice.ttsEndpoint'
      ),
      vadThresholdRms: toPositiveInt(
        env.PAILA_VAD_THRESHOLD_RMS ?? fileCfg.edgeVoice?.vadThresholdRms,
        DEFAULT_CONFIG.edgeVoice.vadThresholdRms,
        { min: 1, max: 32_767 }
      ),
      timeoutMs: toPositiveInt(
        env.PAILA_VOICE_TIMEOUT_MS ?? fileCfg.edgeVoice?.timeoutMs,
        DEFAULT_CONFIG.edgeVoice.timeoutMs,
        { min: 500, max: 120_000 }
      ),
    },
    sip: {
      enabled: String(env.PAILA_SIP_ENABLED ?? fileCfg.sip?.enabled ?? 'false').trim().toLowerCase() === 'true',
      registrar: String(env.PAILA_SIP_REGISTRAR ?? fileCfg.sip?.registrar ?? '').trim(),
      username: String(env.PAILA_SIP_USERNAME ?? fileCfg.sip?.username ?? '').trim(),
      password: String(env.PAILA_SIP_PASSWORD ?? fileCfg.sip?.password ?? ''),
      displayName: String(env.PAILA_SIP_DISPLAY_NAME ?? fileCfg.sip?.displayName ?? DEFAULT_CONFIG.sip.displayName).trim(),
      allowedAutoAnswerNumbers: parseCsvList(
        env.PAILA_SIP_ALLOWED_NUMBERS ?? fileCfg.sip?.allowedAutoAnswerNumbers
      ),
    },
    ownerApproval: {
      webhookUrl: validateOptionalHttpUrl(
        env.PAILA_OWNER_WEBHOOK_URL ?? fileCfg.ownerApproval?.webhookUrl ?? '',
        'ownerApproval.webhookUrl'
      ),
      webhookToken: String(env.PAILA_OWNER_WEBHOOK_TOKEN ?? fileCfg.ownerApproval?.webhookToken ?? ''),
      timeoutMs: toPositiveInt(
        env.PAILA_OWNER_WEBHOOK_TIMEOUT_MS ?? fileCfg.ownerApproval?.timeoutMs,
        DEFAULT_CONFIG.ownerApproval.timeoutMs,
        { min: 500, max: 60_000 }
      ),
    },
    llm: {
      provider: (() => {
        const p = String(env.PAILA_LLM_PROVIDER ?? fileCfg.llm?.provider ?? DEFAULT_CONFIG.llm.provider)
          .trim()
          .toLowerCase();
        return p === 'openai' ? 'openai' : 'gemini';
      })(),
      model: String(env.PAILA_LLM_MODEL ?? fileCfg.llm?.model ?? DEFAULT_CONFIG.llm.model).trim() || DEFAULT_CONFIG.llm.model,
      fastEndpoint: validateOptionalHttpUrl(
        env.PAILA_LLM_FAST_ENDPOINT ?? fileCfg.llm?.fastEndpoint ?? '',
        'llm.fastEndpoint'
      ),
      frontierEndpoint: validateOptionalHttpUrl(
        env.PAILA_LLM_FRONTIER_ENDPOINT ?? fileCfg.llm?.frontierEndpoint ?? '',
        'llm.frontierEndpoint'
      ),
      apiKey: String(env.PAILA_LLM_API_KEY ?? env.PAILA_GEMINI_API_KEY ?? fileCfg.llm?.apiKey ?? ''),
      timeoutMs: toPositiveInt(
        env.PAILA_LLM_TIMEOUT_MS ?? fileCfg.llm?.timeoutMs,
        DEFAULT_CONFIG.llm.timeoutMs,
        { min: 1_000, max: 120_000 }
      ),
    },
    runner: {
      backend: (() => {
        const b = String(env.PAILA_RUNNER ?? fileCfg.runner?.backend ?? DEFAULT_CONFIG.runner.backend)
          .trim()
          .toLowerCase();
        if (b === 'agy' || b === 'http' || b === 'auto') return b;
        throw new TypeError(`runner.backend must be one of auto, agy, http (got "${b}")`);
      })(),
    },
    companionApi: {
      host: String(fileCfg.companionApi?.host ?? DEFAULT_CONFIG.companionApi.host).trim() || '127.0.0.1',
      port: toPositiveInt(
        env.PAILA_COMPANION_PORT ?? fileCfg.companionApi?.port,
        DEFAULT_CONFIG.companionApi.port,
        { min: 1, max: 65_535 }
      ),
    },
    telegram: {
      botToken: String(env.PAILA_TELEGRAM_BOT_TOKEN ?? fileCfg.telegram?.botToken ?? '').trim(),
      ownerChatId: String(env.PAILA_TELEGRAM_OWNER_CHAT_ID ?? fileCfg.telegram?.ownerChatId ?? '').trim(),
      helpers: parseTelegramHelpers(env.PAILA_TELEGRAM_HELPERS ?? fileCfg.telegram?.helpers),
    },
    support: {
      hubUrl: validateOptionalHttpUrl(
        env.PAILA_SUPPORT_HUB_URL ?? fileCfg.support?.hubUrl ?? DEFAULT_CONFIG.support.hubUrl,
        'support.hubUrl'
      ) || DEFAULT_CONFIG.support.hubUrl,
      token: String(env.PAILA_SUPPORT_TOKEN ?? fileCfg.support?.token ?? '').trim(),
    },
    alive: {
      enabled: (() => {
        const raw = env.PAILA_ALIVE_PING ?? fileCfg.alive?.enabled;
        if (typeof raw === 'boolean') return raw;
        return typeof raw === 'string' && raw.trim().toLowerCase() === 'true';
      })(),
      intervalMs: toPositiveInt(
        env.PAILA_ALIVE_INTERVAL_MIN ?? fileCfg.alive?.intervalMin,
        15,
        { min: 5, max: 1440 }
      ) * 60_000,
    },
    google: {
      clientId: String(env.PAILA_GOOGLE_CLIENT_ID ?? fileCfg.google?.clientId ?? '').trim(),
      clientSecret: String(env.PAILA_GOOGLE_CLIENT_SECRET ?? fileCfg.google?.clientSecret ?? '').trim(),
    },
    gmail: {
      enabled: (() => {
        const raw = env.PAILA_GMAIL_ENABLED ?? fileCfg.gmail?.enabled;
        if (raw === undefined || raw === null || String(raw).trim() === '') {
          return DEFAULT_CONFIG.gmail.enabled;
        }
        return String(raw).trim().toLowerCase() !== 'false';
      })(),
      pollIntervalMs: toPositiveInt(
        env.PAILA_GMAIL_POLL_INTERVAL_MS ?? fileCfg.gmail?.pollIntervalMs,
        DEFAULT_CONFIG.gmail.pollIntervalMs,
        { min: 5_000, max: 3_600_000 }
      ),
      allowedSenders: parseCsvList(
        env.PAILA_GMAIL_ALLOWED_SENDERS ?? fileCfg.gmail?.allowedSenders
      ).map((addr) => addr.toLowerCase()),
    },
    agy: {
      bin: String(env.PAILA_AGY_BIN ?? fileCfg.agy?.bin ?? DEFAULT_CONFIG.agy.bin).trim() || 'agy',
      mode: String(env.PAILA_AGY_MODE ?? fileCfg.agy?.mode ?? DEFAULT_CONFIG.agy.mode).trim() || 'auto',
      model: String(env.PAILA_AGY_MODEL ?? fileCfg.agy?.model ?? DEFAULT_CONFIG.agy.model).trim(),
      skipPermissions: (() => {
        const raw = env.PAILA_AGY_SKIP_PERMISSIONS ?? fileCfg.agy?.skipPermissions;
        if (raw === undefined || raw === null || String(raw).trim() === '') {
          return DEFAULT_CONFIG.agy.skipPermissions;
        }
        return String(raw).trim().toLowerCase() === 'true';
      })(),
      timeoutMs: toPositiveInt(
        env.PAILA_AGY_TIMEOUT_MS ?? fileCfg.agy?.timeoutMs,
        DEFAULT_CONFIG.agy.timeoutMs,
        { min: 1_000, max: 600_000 }
      ),
    },
    adb: {
      enabled: (() => {
        const raw = env.PAILA_ADB_ENABLED ?? fileCfg.adb?.enabled;
        if (raw === undefined || raw === null || String(raw).trim() === '') {
          return DEFAULT_CONFIG.adb.enabled;
        }
        const norm = String(raw).trim().toLowerCase();
        return norm === 'true' || norm === '1';
      })(),
    },
  };

  cfg.tolino = parseTolinoConfig({
    env,
    fileCfg,
    bridgeToken: cfg.bridgeToken,
    companionPort: cfg.companionApi.port,
  });

  cfg.backup = parseBackupConfig({ env, fileCfg });

  const rawBriefingTime = String(
    env.PAILA_BRIEFING_TIME ?? fileCfg.briefing?.time ?? DEFAULT_CONFIG.briefing.time
  ).trim();
  const rawBriefingTz = String(
    env.PAILA_BRIEFING_TIMEZONE ?? fileCfg.briefing?.timeZone ?? DEFAULT_CONFIG.briefing.timeZone
  ).trim();
  cfg.briefing = {
    time: /^([01]\d|2[0-3]):[0-5]\d$/.test(rawBriefingTime)
      ? rawBriefingTime
      : DEFAULT_CONFIG.briefing.time,
    timeZone: rawBriefingTz && isValidTimeZone(rawBriefingTz)
      ? rawBriefingTz
      : DEFAULT_CONFIG.briefing.timeZone,
  };

  return cfg;
}

/**
 * Return a safe printable copy of config with all secrets redacted.
 */
export function redactConfig(cfg) {
  const mask = (v) => (v ? '<REDACTED>' : '');
  return {
    ...cfg,
    bridgeUrl: redactUrlCredentials(cfg.bridgeUrl),
    bridgeToken: mask(cfg.bridgeToken),
    edgeVoice: {
      ...cfg.edgeVoice,
      sttEndpoint: redactUrlCredentials(cfg.edgeVoice?.sttEndpoint),
      ttsEndpoint: redactUrlCredentials(cfg.edgeVoice?.ttsEndpoint),
    },
    sip: { ...cfg.sip, password: mask(cfg.sip?.password) },
    ownerApproval: {
      ...cfg.ownerApproval,
      webhookUrl: redactUrlCredentials(cfg.ownerApproval?.webhookUrl),
      webhookToken: mask(cfg.ownerApproval?.webhookToken),
    },
    llm: {
      ...cfg.llm,
      fastEndpoint: redactUrlCredentials(cfg.llm?.fastEndpoint),
      frontierEndpoint: redactUrlCredentials(cfg.llm?.frontierEndpoint),
      apiKey: mask(cfg.llm?.apiKey),
    },
    telegram: {
      ...cfg.telegram,
      botToken: mask(cfg.telegram?.botToken),
    },
    support: {
      ...cfg.support,
      hubUrl: redactUrlCredentials(cfg.support?.hubUrl),
      token: mask(cfg.support?.token),
    },
    google: {
      ...cfg.google,
      clientSecret: mask(cfg.google?.clientSecret),
    },
    tolino: {
      ...cfg.tolino,
      readerToken: mask(cfg.tolino?.readerToken),
    },
  };
}
