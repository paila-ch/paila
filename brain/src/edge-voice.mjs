/**
 * Edge Tier-0 Voice Pipeline:
 * - PCM16 RMS Voice Activity Detection (VAD) so silence never wakes STT or cloud models.
 * - Local wake-word matching & command extraction.
 * - Pluggable local STT (e.g. whisper.cpp / moonshine HTTP daemon) & local TTS
 *   (Piper / Kokoro HTTP daemon with fallback to `phone.audio_speak` on paila-bridge).
 */

/**
 * Compute RMS energy of signed 16-bit little-endian PCM audio and decide if speech is present.
 */
export function detectVoiceActivity(pcmBuffer, { thresholdRms = 500 } = {}) {
  if (!Buffer.isBuffer(pcmBuffer) || pcmBuffer.length < 2) {
    return { active: false, rms: 0, samples: 0 };
  }
  const safeThreshold = Number.isFinite(thresholdRms) && thresholdRms > 0 ? thresholdRms : 500;
  const samples = Math.floor(pcmBuffer.length / 2);
  let sumSq = 0;
  for (let i = 0; i < samples; i++) {
    const sample = pcmBuffer.readInt16LE(i * 2);
    sumSq += sample * sample;
  }
  const rms = Math.sqrt(sumSq / samples);
  return {
    active: rms >= safeThreshold,
    rms: Number(rms.toFixed(2)),
    samples,
  };
}

/**
 * Detect wake word at the beginning of a transcript (e.g. "Hey PAILA, what's my battery?").
 */
export function detectWakeWord(transcript, wakeWord = 'paila') {
  const raw = String(transcript || '').trim();
  const cleanWake = String(wakeWord || 'paila').trim().toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
  if (!raw || !cleanWake) {
    return { triggered: false, command: '' };
  }
  const pattern = new RegExp(`^(?:(?:hey|ok|okay|hi|hallo)[\\s,]+)?${cleanWake}(?:$|[\\s,:;!?.-]+([\\s\\S]*)$)`, 'iu');
  const match = raw.match(pattern);
  if (!match) {
    return { triggered: false, command: '' };
  }
  return {
    triggered: true,
    command: (match[1] || '').trim(),
  };
}

export class EdgeVoicePipeline {
  #cfg;
  #bridgeClient;
  #sttFn;
  #ttsFn;

  constructor({ config = {}, bridgeClient = null, sttFn = null, ttsFn = null } = {}) {
    this.#cfg = {
      wakeWord: config.wakeWord || 'paila',
      sttEndpoint: config.sttEndpoint || '',
      ttsEndpoint: config.ttsEndpoint || '',
      vadThresholdRms: config.vadThresholdRms ?? 500,
      timeoutMs: config.timeoutMs ?? 10_000,
    };
    this.#bridgeClient = bridgeClient;
    this.#sttFn = sttFn;
    this.#ttsFn = ttsFn;
  }

  /**
   * Process a raw PCM16 audio chunk locally: VAD -> local STT -> wake-word check.
   */
  async processAudioChunk(pcmBuffer, { requireWakeWord = true } = {}) {
    const vad = detectVoiceActivity(pcmBuffer, { thresholdRms: this.#cfg.vadThresholdRms });
    if (!vad.active) {
      return { heard: false, triggered: false, vad, transcript: '', command: '' };
    }

    const transcript = await this.transcribe(pcmBuffer);
    if (!transcript) {
      return { heard: true, triggered: false, vad, transcript: '', command: '' };
    }

    if (!requireWakeWord) {
      return { heard: true, triggered: true, vad, transcript, command: transcript };
    }

    const wake = detectWakeWord(transcript, this.#cfg.wakeWord);
    return {
      heard: true,
      triggered: wake.triggered,
      vad,
      transcript,
      command: wake.command,
    };
  }

  async transcribe(pcmBuffer) {
    if (this.#sttFn) {
      return String((await this.#sttFn(pcmBuffer)) || '').trim();
    }
    if (!this.#cfg.sttEndpoint) {
      throw new Error('No local STT backend configured (set PAILA_STT_ENDPOINT or sttFn)');
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.#cfg.timeoutMs);
    try {
      const res = await fetch(this.#cfg.sttEndpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'audio/L16; rate=16000; channels=1' },
        body: pcmBuffer,
        signal: controller.signal,
      });
      if (!res.ok) {
        throw new Error(`Local STT HTTP ${res.status}`);
      }
      const data = await res.json();
      return String(data?.text || '').trim();
    } finally {
      clearTimeout(timer);
    }
  }

  async speak(text, { source = 'trusted', allowBridgeFallback = true } = {}) {
    const clean = String(text || '').trim();
    if (!clean) return { ok: false, error: 'Empty TTS text' };
    const safeSource = source === 'trusted' ? 'trusted' : 'untrusted';

    if (this.#ttsFn) {
      return this.#ttsFn(clean);
    }
    let localFailure = null;
    if (this.#cfg.ttsEndpoint) {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), this.#cfg.timeoutMs);
      try {
        const res = await fetch(this.#cfg.ttsEndpoint, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ text: clean }),
          signal: controller.signal,
        });
        if (res.ok) {
          return { ok: true, backend: 'local_http', status: res.status };
        }
        localFailure = { ok: false, backend: 'local_http', status: res.status };
      } catch (err) {
        localFailure = { ok: false, backend: 'local_http', error: err?.message || String(err) };
      } finally {
        clearTimeout(timer);
      }
    }
    if (allowBridgeFallback && this.#bridgeClient) {
      const res = await this.#bridgeClient.callTool('phone.audio_speak', { text: clean }, { source: safeSource });
      return { ok: res.ok, backend: 'bridge_tts', data: res.data, ...(localFailure ? { localFailure } : {}) };
    }
    return localFailure || { ok: false, error: 'No TTS backend available' };
  }
}
