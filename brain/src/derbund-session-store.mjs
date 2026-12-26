import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

export const DERBUND_SESSION_FILE = 'derbund-session.json';

function sha256Hex(value) {
  return crypto.createHash('sha256').update(String(value), 'utf8').digest('hex');
}

function atomicWriteWithFsync(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
  let fd = null;
  try {
    fd = fs.openSync(tmp, 'wx', 0o600);
    const buf = Buffer.from(content, 'utf8');
    fs.writeSync(fd, buf, 0, buf.length);
    fs.fsyncSync(fd);
    fs.closeSync(fd);
    fd = null;
    fs.renameSync(tmp, filePath);
  } catch (err) {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch { /* ignore */ }
    }
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
}

/**
 * Persists rotated Der Bund refreshToken separately from paila.env (D1) so restarts
 * launched by run-brain.sh keep the latest token while allowing a fresh env seed to override.
 */
export class DerbundSessionStore {
  #filePath;
  #seedToken;
  #seedHash;
  #now;

  constructor({ stateDir = '', seedToken = '', now = () => Date.now() } = {}) {
    if (!stateDir) throw new TypeError('stateDir is required');
    this.#filePath = path.join(stateDir, DERBUND_SESSION_FILE);
    this.#seedToken = String(seedToken || '').trim();
    this.#seedHash = this.#seedToken ? sha256Hex(this.#seedToken) : '';
    this.#now = typeof now === 'function' ? now : () => Date.now();
  }

  get filePath() {
    return this.#filePath;
  }

  load() {
    if (!this.#seedToken) {
      return '';
    }
    if (!fs.existsSync(this.#filePath)) {
      return this.#seedToken;
    }
    try {
      const parsed = JSON.parse(fs.readFileSync(this.#filePath, 'utf8'));
      if (
        parsed
        && parsed.v === 1
        && typeof parsed.seedHash === 'string'
        && typeof parsed.refreshToken === 'string'
        && parsed.refreshToken.trim()
        && parsed.seedHash === this.#seedHash
      ) {
        return parsed.refreshToken.trim();
      }
    } catch {
      // Corrupt session file: fall back to env seed token.
    }
    return this.#seedToken;
  }

  rotate(newToken) {
    const clean = String(newToken || '').trim();
    if (!clean || !this.#seedToken) return false;
    const payload = {
      v: 1,
      seedHash: this.#seedHash,
      refreshToken: clean,
      rotatedAt: new Date(this.#now()).toISOString(),
    };
    atomicWriteWithFsync(this.#filePath, JSON.stringify(payload, null, 2));
    return true;
  }
}
