import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn as nodeSpawn } from 'node:child_process';
import { StringDecoder } from 'node:string_decoder';

const GOOGLE_INIT_NOISE_RE = /^(?:ERROR:\s*logging before google\.Init[^\r\n]*|WARNING:\s*All log messages before absl::InitializeLog\(\)[^\r\n]*|warning:\s*--mode\s+\S+\s+is not available:[^\r\n]*)(?:\r?\n|$)/gmi;
const HEADLESS_DENIED_RE = /^jetski:\s*no output produced\b/im;

const AGY_ENV_ALLOWLIST = new Set([
  'HOME',
  'PATH',
  'PREFIX',
  'TMPDIR',
  'LANG',
  'TERM',
  'SHELL',
  'USER',
  'TZ',
  'LD_LIBRARY_PATH',
  'LD_PRELOAD',
  'ANDROID_ROOT',
  'ANDROID_DATA',
  'SSL_CERT_FILE',
  'SSL_CERT_DIR',
  'HTTPS_PROXY',
  'HTTP_PROXY',
  'NO_PROXY',
]);

/**
 * Builds a scrubbed environment for `agy` child processes using an explicit allowlist,
 * injecting only per-turn PAILA agent session coordinates when provided.
 */
export function buildAgyEnv(baseEnv = process.env, { agentUrl = '', agentToken = '' } = {}) {
  const env = {};
  if (baseEnv && typeof baseEnv === 'object') {
    for (const [key, value] of Object.entries(baseEnv)) {
      if (value === undefined || value === null) continue;
      if (AGY_ENV_ALLOWLIST.has(key) || key.startsWith('LC_')) {
        env[key] = String(value);
      }
    }
  }
  const cleanUrl = String(agentUrl || '').trim();
  const cleanToken = String(agentToken || '').trim();
  if (cleanUrl) env.PAILA_AGENT_URL = cleanUrl;
  if (cleanToken) env.PAILA_AGENT_TOKEN = cleanToken;
  return env;
}

export function stripAgyStderrNoise(raw) {
  return String(raw || '')
    .replace(GOOGLE_INIT_NOISE_RE, '')
    .replace(/^\s*\r?\n+/, '')
    .trim();
}

const TOOL_STEP_LABELS = {
  search_web: 'Searching the web…',
  google_web_search: 'Searching the web…',
  run_command: 'Running a command…',
  read_file: 'Reading a file…',
  view_file: 'Reading a file…',
  write_file: 'Updating a file…',
  write_to_file: 'Updating a file…',
  edit_file: 'Updating a file…',
  replace_file_content: 'Updating a file…',
  multi_replace_file_content: 'Updating a file…',
  list_dir: 'Browsing files…',
  find_by_name: 'Searching files…',
  grep_search: 'Searching files…',
  read_url_content: 'Opening a web page…',
  read_browser_page: 'Opening a web page…',
  open_browser_url: 'Opening a web page…',
  web_fetch: 'Opening a web page…',
  generate_image: 'Creating an image…',
  invoke_subagent: 'Delegating a task…',
  swarm: 'Coordinating agent team…',
  run_workflow: 'Running workflow…',
  call_mcp_tool: 'Using a tool…',
};

const AUDIO_FILE_RE = /\.(wav|m4a|mp3|ogg|opus|aac|flac|webm)$/i;

export function formatToolStepLabel(toolName, toolInfo = null) {
  const summary = typeof toolInfo?.parameters?.toolSummary === 'string'
    ? toolInfo.parameters.toolSummary.replace(/[\s\p{Cc}]+/gu, ' ').trim().slice(0, 120)
    : '';
  if (summary) return summary.endsWith('…') || summary.endsWith('...') ? summary : `${summary}…`;
  const key = String(toolName || toolInfo?.name || '').trim();
  if (key === 'read_file' || key === 'view_file') {
    const filePath = String(
      toolInfo?.parameters?.Path ??
      toolInfo?.parameters?.path ??
      toolInfo?.parameters?.TargetFile ??
      toolInfo?.parameters?.AbsolutePath ??
      ''
    ).trim();
    if (AUDIO_FILE_RE.test(filePath)) {
      return 'Listening to voice message…';
    }
  }
  if (key && Object.prototype.hasOwnProperty.call(TOOL_STEP_LABELS, key)) {
    return TOOL_STEP_LABELS[key];
  }
  if (key) {
    const clean = key.replace(/[_-]+/g, ' ').trim();
    if (clean) return `${clean.charAt(0).toUpperCase()}${clean.slice(1)}…`;
  }
  return 'Using a tool…';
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
  #model;
  #skipPermissions;
  #timeoutMs;
  #spawnFn;
  #tokenPaths;

  constructor({
    bin = 'agy',
    mode = 'auto',
    model = '',
    skipPermissions = process.platform === 'android',
    timeoutMs = 120_000,
    spawnFn = null,
    tokenPaths = null,
  } = {}) {
    this.#bin = String(bin || 'agy').trim() || 'agy';
    this.#mode = String(mode || 'auto').trim() || 'auto';
    this.#model = String(model || '').trim();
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

    const env = buildAgyEnv(process.env);
    const versionRes = await this.#exec(['--version'], Math.min(this.#timeoutMs, 5_000), null, null, env);
    const installed = !versionRes.spawnError && !versionRes.timedOut && versionRes.code === 0;
    return { installed, loggedIn };
  }

  async runPrompt(
    prompt,
    { conversationId = null, onProgress = null, signal = null, timeoutMs = null, agentSession = null } = {}
  ) {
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

    const effectiveTimeoutMs = Number.isFinite(Number(timeoutMs)) && Number(timeoutMs) >= 100
      ? Number(timeoutMs)
      : this.#timeoutMs;

    const useStream = typeof onProgress === 'function';
    const args = this.#skipPermissions
      ? [`--print=${cleanPrompt}`, '--dangerously-skip-permissions']
      : [`--print=${cleanPrompt}`, '--mode', this.#mode];
    if (this.#model) {
      args.push('--model', this.#model);
    }
    if (useStream) {
      args.push('--output-format', 'stream-json');
    }
    const cleanConvId = conversationId ? String(conversationId).trim() : '';
    if (cleanConvId) {
      args.push('--conversation', cleanConvId);
    }

    let parsedStreamEvents = 0;
    let streamConvId = cleanConvId || null;
    let streamText = '';
    let streamFinalResponse = null;
    let streamError = null;
    const seenToolSteps = new Set();

    const handleStreamLine = (rawLine) => {
      const line = rawLine.trim();
      if (!line || line[0] !== '{') return;
      let msg;
      try {
        msg = JSON.parse(line);
      } catch {
        return;
      }
      if (!msg || typeof msg !== 'object' || typeof msg.event !== 'string') return;
      parsedStreamEvents += 1;

      if (msg.event === 'init') {
        const cid = typeof msg.conversation_id === 'string' && msg.conversation_id.trim()
          ? msg.conversation_id.trim()
          : (typeof msg.init?.conversation_id === 'string' ? msg.init.conversation_id.trim() : '');
        if (cid) streamConvId = cid;
        return;
      }

      if (msg.event === 'step_update' && msg.step_update && typeof msg.step_update === 'object') {
        const su = msg.step_update;
        if (typeof su.conversation_id === 'string' && su.conversation_id.trim()) {
          streamConvId = su.conversation_id.trim();
        }
        if (su.step_type === 'tool' && su.state === 'ACTIVE') {
          const stepKey = `${su.step_index ?? ''}:${su.tool_name ?? su.tool_info?.name ?? ''}`;
          if (!seenToolSteps.has(stepKey)) {
            seenToolSteps.add(stepKey);
            const label = formatToolStepLabel(su.tool_name, su.tool_info);
            try {
              onProgress({
                type: 'step',
                label,
                toolName: su.tool_name || su.tool_info?.name || '',
                toolInfo: su.tool_info || null,
              });
            } catch {
              // Never let a progress listener abort execution
            }
          }
        } else if (su.step_type === 'agent_response' && typeof su.text_delta === 'string' && su.text_delta.length > 0) {
          streamText += su.text_delta;
          try {
            onProgress({ type: 'text', text: streamText, delta: su.text_delta });
          } catch {
            // ignore listener errors
          }
        }
        return;
      }

      if (msg.event === 'result' && msg.result && typeof msg.result === 'object') {
        const r = msg.result;
        if (typeof r.conversation_id === 'string' && r.conversation_id.trim()) {
          streamConvId = r.conversation_id.trim();
        }
        if (typeof r.response === 'string') {
          streamFinalResponse = r.response;
        }
        if (r.status && String(r.status).toUpperCase() !== 'SUCCESS') {
          const errDetail = typeof r.error === 'string'
            ? r.error.trim()
            : (typeof r.error?.message === 'string' ? r.error.message.trim() : '');
          streamError = errDetail || `agy failed with status ${r.status}`;
        }
      }
    };

    const env = buildAgyEnv(process.env, agentSession || {});
    const res = await this.#exec(args, effectiveTimeoutMs, useStream ? handleStreamLine : null, signal, env);
    const hasStream = useStream && parsedStreamEvents > 0;
    const rawText = hasStream
      ? (streamFinalResponse?.trim() ? streamFinalResponse : streamText)
      : res.stdout;
    const text = stripAgyStderrNoise(rawText);
    const stderrClean = stripAgyStderrNoise(res.stderr);
    const outConvId = streamConvId || cleanConvId || null;

    if (res.aborted) {
      return {
        ok: false,
        text,
        summary: 'Cancelled by user.',
        conversationId: outConvId,
        error: 'Cancelled by user.',
        cancelled: true,
      };
    }

    if (res.timedOut) {
      const errMsg = `agy timed out after ${effectiveTimeoutMs}ms`;
      return {
        ok: false,
        text,
        summary: buildConciseSummary(text || errMsg),
        conversationId: outConvId,
        error: errMsg,
      };
    }

    if (res.spawnError) {
      const errMsg = res.spawnError.message || String(res.spawnError);
      return {
        ok: false,
        text: '',
        summary: buildConciseSummary(errMsg),
        conversationId: outConvId,
        error: errMsg,
      };
    }

    if (res.code !== 0) {
      const errMsg = streamError || stderrClean || text || `agy exited with code ${res.code}`;
      return {
        ok: false,
        text,
        summary: buildConciseSummary(text || errMsg),
        conversationId: outConvId,
        error: errMsg,
      };
    }

    if (streamError) {
      return {
        ok: false,
        text,
        summary: buildConciseSummary(text || streamError),
        conversationId: outConvId,
        error: streamError,
      };
    }

    if (HEADLESS_DENIED_RE.test(text) || (!text && HEADLESS_DENIED_RE.test(stderrClean))) {
      const errMsg = text || stderrClean;
      return {
        ok: false,
        text: '',
        summary: buildConciseSummary(errMsg),
        conversationId: outConvId,
        error: errMsg,
      };
    }

    const summary = buildConciseSummary(text || stderrClean);
    return {
      ok: true,
      text,
      summary,
      conversationId: outConvId,
      error: null,
    };
  }

  #exec(args, timeoutMs, onStdoutLine = null, signal = null, env = null) {
    return new Promise((resolve) => {
      let settled = false;
      let timedOut = false;
      let aborted = false;
      let timeoutTimer = null;
      let killTimer = null;
      const stdoutChunks = [];
      const stderrChunks = [];

      const stdoutDecoder = new StringDecoder('utf8');
      let lineBuffer = '';
      const flushLineBuffer = () => {
        if (!onStdoutLine) return;
        lineBuffer += stdoutDecoder.end();
        if (!lineBuffer) return;
        const tail = lineBuffer;
        lineBuffer = '';
        onStdoutLine(tail);
      };

      const killTree = (childProc, sig) => {
        if (this.#spawnFn === nodeSpawn && process.platform !== 'win32' && Number.isInteger(childProc?.pid) && childProc.pid > 0) {
          try {
            process.kill(-childProc.pid, sig);
            return;
          } catch {
            // Fall back to direct child signal if process group already exited.
          }
        }
        try {
          childProc?.kill?.(sig);
        } catch {
          // ignore
        }
      };

      let onAbort = null;
      const finish = (result) => {
        if (settled) return;
        settled = true;
        flushLineBuffer();
        if (timeoutTimer) clearTimeout(timeoutTimer);
        if (killTimer) clearTimeout(killTimer);
        if (signal && onAbort) {
          try {
            signal.removeEventListener('abort', onAbort);
          } catch {
            // ignore
          }
        }
        resolve(result);
      };

      if (signal?.aborted) {
        finish({ code: null, stdout: '', stderr: '', timedOut: false, aborted: true, spawnError: null });
        return;
      }

      let child;
      try {
        const spawnOpts = { stdio: ['ignore', 'pipe', 'pipe'] };
        if (env) spawnOpts.env = env;
        if (this.#spawnFn === nodeSpawn && process.platform !== 'win32') {
          spawnOpts.detached = true;
        }
        child = this.#spawnFn(this.#bin, args, spawnOpts);
      } catch (err) {
        finish({ code: null, stdout: '', stderr: '', timedOut: false, aborted: false, spawnError: err });
        return;
      }

      const terminateChild = (reason) => {
        if (settled) return;
        if (reason === 'abort') aborted = true;
        else timedOut = true;
        killTree(child, 'SIGTERM');
        if (!killTimer) {
          killTimer = setTimeout(() => {
            killTree(child, 'SIGKILL');
            finish({
              code: null,
              stdout: Buffer.concat(stdoutChunks).toString('utf8'),
              stderr: Buffer.concat(stderrChunks).toString('utf8'),
              timedOut,
              aborted,
              spawnError: null,
            });
          }, 500);
        }
      };

      if (signal) {
        onAbort = () => terminateChild('abort');
        signal.addEventListener('abort', onAbort, { once: true });
      }

      if (child.stdout) {
        child.stdout.on('data', (chunk) => {
          const buf = Buffer.from(chunk);
          stdoutChunks.push(buf);
          if (onStdoutLine) {
            lineBuffer += stdoutDecoder.write(buf);
            let nlIdx;
            while ((nlIdx = lineBuffer.indexOf('\n')) !== -1) {
              const line = lineBuffer.slice(0, nlIdx);
              lineBuffer = lineBuffer.slice(nlIdx + 1);
              onStdoutLine(line);
            }
          }
        });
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
          aborted,
          spawnError: err,
        });
      });

      child.on('close', (code) => {
        finish({
          code,
          stdout: Buffer.concat(stdoutChunks).toString('utf8'),
          stderr: Buffer.concat(stderrChunks).toString('utf8'),
          timedOut,
          aborted,
          spawnError: null,
        });
      });

      timeoutTimer = setTimeout(() => terminateChild('timeout'), timeoutMs);
    });
  }
}
