import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn as nodeSpawn } from 'node:child_process';

const GOOGLE_INIT_NOISE_RE = /^(?:ERROR:\s*logging before google\.Init[^\r\n]*|WARNING:\s*All log messages before absl::InitializeLog\(\)[^\r\n]*|warning:\s*--mode\s+\S+\s+is not available:[^\r\n]*)(?:\r?\n|$)/gmi;
const HEADLESS_DENIED_RE = /^jetski:\s*no output produced\b/im;

export function stripAgyStderrNoise(raw) {
  return String(raw || '')
    .replace(GOOGLE_INIT_NOISE_RE, '')
    .replace(/^\s*\r?\n+/, '')
    .trim();
}

export function buildConciseSummary(rawText, maxLen = 600) {
  const cleaned = stripAgyStderrNoise(rawText)
    .replace(/\r\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
  if (!cleaned) return '';
  if (cleaned.length <= maxLen) return cleaned;
  return `${cleaned.slice(0, Math.max(1, maxLen - 3)).trimEnd()}...`;
}

/**
 * Spawns the local Antigravity CLI (`agy`) in non-interactive `--print=<prompt>` mode.
 */
export class AgyRunner {
  #bin;
  #mode;
  #skipPermissions;
  #timeoutMs;
  #spawnFn;
  #tokenPaths;

  constructor({
    bin = 'agy',
    mode = 'auto',
    skipPermissions = process.platform === 'android',
    timeoutMs = 120_000,
    spawnFn = null,
    tokenPaths = null,
  } = {}) {
    this.#bin = String(bin || 'agy').trim() || 'agy';
    this.#mode = String(mode || 'auto').trim() || 'auto';
    this.#skipPermissions = Boolean(skipPermissions);
    this.#timeoutMs = Math.max(100, Number(timeoutMs) || 120_000);
    this.#spawnFn = typeof spawnFn === 'function' ? spawnFn : nodeSpawn;
    this.#tokenPaths = Array.isArray(tokenPaths) && tokenPaths.length > 0
      ? tokenPaths
      : [
          path.join(os.homedir(), '.gemini', 'antigravity-cli', 'antigravity-oauth-token-unified'),
          path.join(os.homedir(), '.gemini', 'antigravity-cli', 'antigravity-oauth-token'),
          path.join(os.homedir(), '.antigravity-config', 'antigravity-cli', 'antigravity-oauth-token-unified'),
          path.join(os.homedir(), '.antigravity-config', 'antigravity-cli', 'antigravity-oauth-token'),
        ];
  }

  async checkAvailable() {
    const loggedIn = this.#tokenPaths.some((p) => {
      try {
        return fs.existsSync(p);
      } catch {
        return false;
      }
    });

    const versionRes = await this.#exec(['--version'], Math.min(this.#timeoutMs, 5_000));
    const installed = !versionRes.spawnError && !versionRes.timedOut && versionRes.code === 0;
    return { installed, loggedIn };
  }

  async runPrompt(prompt, { conversationId = null } = {}) {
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

    const args = this.#skipPermissions
      ? [`--print=${cleanPrompt}`, '--dangerously-skip-permissions']
      : [`--print=${cleanPrompt}`, '--mode', this.#mode];
    const cleanConvId = conversationId ? String(conversationId).trim() : '';
    if (cleanConvId) {
      args.push('--conversation', cleanConvId);
    }

    const res = await this.#exec(args, this.#timeoutMs);
    const text = stripAgyStderrNoise(res.stdout);
    const stderrClean = stripAgyStderrNoise(res.stderr);

    if (res.timedOut) {
      const errMsg = `agy timed out after ${this.#timeoutMs}ms`;
      return {
        ok: false,
        text,
        summary: buildConciseSummary(text || errMsg),
        conversationId: cleanConvId || null,
        error: errMsg,
      };
    }

    if (res.spawnError) {
      const errMsg = res.spawnError.message || String(res.spawnError);
      return {
        ok: false,
        text: '',
        summary: buildConciseSummary(errMsg),
        conversationId: cleanConvId || null,
        error: errMsg,
      };
    }

    if (res.code !== 0) {
      const errMsg = stderrClean || text || `agy exited with code ${res.code}`;
      return {
        ok: false,
        text,
        summary: buildConciseSummary(text || errMsg),
        conversationId: cleanConvId || null,
        error: errMsg,
      };
    }

    if (HEADLESS_DENIED_RE.test(text) || (!text && HEADLESS_DENIED_RE.test(stderrClean))) {
      const errMsg = text || stderrClean;
      return {
        ok: false,
        text: '',
        summary: buildConciseSummary(errMsg),
        conversationId: cleanConvId || null,
        error: errMsg,
      };
    }

    const summary = buildConciseSummary(text || stderrClean);
    return {
      ok: true,
      text,
      summary,
      conversationId: cleanConvId || null,
      error: null,
    };
  }

  #exec(args, timeoutMs) {
    return new Promise((resolve) => {
      let settled = false;
      let timedOut = false;
      let timeoutTimer = null;
      let killTimer = null;
      const stdoutChunks = [];
      const stderrChunks = [];

      const finish = (result) => {
        if (settled) return;
        settled = true;
        if (timeoutTimer) clearTimeout(timeoutTimer);
        if (killTimer) clearTimeout(killTimer);
        resolve(result);
      };

      let child;
      try {
        child = this.#spawnFn(this.#bin, args, { stdio: ['ignore', 'pipe', 'pipe'] });
      } catch (err) {
        finish({ code: null, stdout: '', stderr: '', timedOut: false, spawnError: err });
        return;
      }

      if (child.stdout) {
        child.stdout.on('data', (chunk) => stdoutChunks.push(Buffer.from(chunk)));
      }
      if (child.stderr) {
        child.stderr.on('data', (chunk) => stderrChunks.push(Buffer.from(chunk)));
      }

      child.on('error', (err) => {
        finish({
          code: null,
          stdout: Buffer.concat(stdoutChunks).toString('utf8'),
          stderr: Buffer.concat(stderrChunks).toString('utf8'),
          timedOut,
          spawnError: err,
        });
      });

      child.on('close', (code) => {
        finish({
          code,
          stdout: Buffer.concat(stdoutChunks).toString('utf8'),
          stderr: Buffer.concat(stderrChunks).toString('utf8'),
          timedOut,
          spawnError: null,
        });
      });

      timeoutTimer = setTimeout(() => {
        timedOut = true;
        try {
          child.kill?.('SIGTERM');
        } catch {
          // ignore
        }
        killTimer = setTimeout(() => {
          try {
            child.kill?.('SIGKILL');
          } catch {
            // ignore
          }
          finish({
            code: null,
            stdout: Buffer.concat(stdoutChunks).toString('utf8'),
            stderr: Buffer.concat(stderrChunks).toString('utf8'),
            timedOut: true,
            spawnError: null,
          });
        }, 500);
      }, timeoutMs);
    });
  }
}
