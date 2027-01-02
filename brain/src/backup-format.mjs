import crypto from 'node:crypto';
import zlib from 'node:zlib';

export const BACKUP_STATE_FILES = Object.freeze([
  'telegram.json',
  'google-account.json',
  'google-oauth-client.json',
  'llm.json',
  'memory.jsonl',
  'orders.json',
  'proposals.json',
  'ui-profile.json',
  'skills.json',
  'reading-state.json',
  'tool-guard.json',
  'app-usage.json',
  'tolino-usage.json',
  'alive-state.json',
]);

export const MAX_HEADER_BYTES = 4 * 1024;
export const MAX_SINGLE_FILE_BYTES = 8 * 1024 * 1024;
export const MAX_RAW_TOTAL_BYTES = 32 * 1024 * 1024;
export const MAX_BACKUP_BYTES = 45 * 1024 * 1024;

const MAGIC = Buffer.from('PAILABK1', 'ascii');
const RK_PREFIX = 'PAILA-RK1-';
const PK_PREFIX = 'PAILA-PK1-';
const HKDF_INFO_PREFIX = Buffer.from('paila-backup-v1', 'utf8');

const X25519_SPKI_PREFIX = Buffer.from('302a300506032b656e032100', 'hex');
const X25519_PKCS8_PREFIX = Buffer.from('302e020100300506032b656e04220420', 'hex');

const ALLOWED_PATHS = new Set([
  'env/paila.env',
  ...BACKUP_STATE_FILES.map((name) => `state/${name}`),
]);

function backupError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function keyChecksum(prefix, rawKeyBytes) {
  return crypto
    .createHash('sha256')
    .update(prefix, 'ascii')
    .update(rawKeyBytes)
    .digest('hex')
    .slice(0, 8);
}

function formatKey(prefix, rawKeyBytes) {
  const b64 = rawKeyBytes.toString('base64url');
  const sum = keyChecksum(prefix, rawKeyBytes);
  return `${prefix}${b64}-${sum}`;
}

function parseFormattedKey(raw, prefix, label) {
  if (typeof raw !== 'string') {
    throw backupError('BAD_KEY', `Invalid ${label}`);
  }
  const trimmed = raw.trim();
  if (!trimmed.startsWith(prefix)) {
    throw backupError('BAD_KEY', `Invalid ${label} prefix`);
  }
  const body = trimmed.slice(prefix.length);
  const dashIdx = body.lastIndexOf('-');
  if (dashIdx <= 0) {
    throw backupError('BAD_KEY', `Invalid ${label} format`);
  }
  const b64 = body.slice(0, dashIdx);
  const sum = body.slice(dashIdx + 1);
  if (!/^[A-Za-z0-9_-]{43}$/.test(b64) || !/^[0-9a-f]{8}$/.test(sum)) {
    throw backupError('BAD_KEY', `Invalid ${label} format`);
  }
  const rawBytes = Buffer.from(b64, 'base64url');
  if (rawBytes.length !== 32) {
    throw backupError('BAD_KEY', `Invalid ${label} length`);
  }
  const expectedSum = keyChecksum(prefix, rawBytes);
  if (!crypto.timingSafeEqual(Buffer.from(sum, 'ascii'), Buffer.from(expectedSum, 'ascii'))) {
    throw backupError('BAD_KEY', `Invalid ${label} checksum`);
  }
  return rawBytes;
}

function publicKeyObjFromRaw(rawPub) {
  try {
    return crypto.createPublicKey({
      key: Buffer.concat([X25519_SPKI_PREFIX, rawPub]),
      format: 'der',
      type: 'spki',
    });
  } catch {
    throw backupError('BAD_KEY', 'Invalid X25519 public key');
  }
}

function privateKeyObjFromRaw(rawPriv) {
  try {
    return crypto.createPrivateKey({
      key: Buffer.concat([X25519_PKCS8_PREFIX, rawPriv]),
      format: 'der',
      type: 'pkcs8',
    });
  } catch {
    throw backupError('BAD_KEY', 'Invalid X25519 recovery key');
  }
}

function deriveContentKey({ privateKey, ephemeralPubRaw, recipientPubRaw, peerPublicKey, saltBytes }) {
  let sharedSecret;
  try {
    sharedSecret = crypto.diffieHellman({ privateKey, publicKey: peerPublicKey });
  } catch {
    throw backupError('BAD_KEY', 'Key exchange failed');
  }
  if (sharedSecret.length !== 32 || sharedSecret.every((b) => b === 0)) {
    throw backupError('BAD_KEY', 'Invalid X25519 shared secret');
  }
  const info = Buffer.concat([HKDF_INFO_PREFIX, ephemeralPubRaw, recipientPubRaw]);
  return Buffer.from(crypto.hkdfSync('sha256', sharedSecret, saltBytes, info, 32));
}

function validateLogicalPath(filePath) {
  if (typeof filePath !== 'string' || !filePath) {
    throw backupError('BAD_CONTENT', 'Invalid file path in backup');
  }
  if (filePath.startsWith('/') || filePath.includes('..') || filePath.includes('\\')) {
    throw backupError('BAD_CONTENT', `Unsafe file path rejected: ${filePath}`);
  }
  if (!ALLOWED_PATHS.has(filePath)) {
    throw backupError('BAD_CONTENT', `Unknown backup file path rejected: ${filePath}`);
  }
}

export function generateRecoveryKey() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('x25519');
  const spki = publicKey.export({ format: 'der', type: 'spki' });
  const pkcs8 = privateKey.export({ format: 'der', type: 'pkcs8' });
  const pubRaw = spki.subarray(X25519_SPKI_PREFIX.length);
  const privRaw = pkcs8.subarray(X25519_PKCS8_PREFIX.length);
  return {
    recoveryKey: formatKey(RK_PREFIX, privRaw),
    publicKey: formatKey(PK_PREFIX, pubRaw),
  };
}

export function publicKeyFromRecoveryKey(recoveryKey) {
  const privRaw = parseFormattedKey(recoveryKey, RK_PREFIX, 'recovery key');
  const privObj = privateKeyObjFromRaw(privRaw);
  const pubRaw = crypto.createPublicKey(privObj)
    .export({ format: 'der', type: 'spki' })
    .subarray(X25519_SPKI_PREFIX.length);
  return formatKey(PK_PREFIX, pubRaw);
}

export function validatePublicKey(publicKey) {
  const pubRaw = parseFormattedKey(publicKey, PK_PREFIX, 'public key');
  publicKeyObjFromRaw(pubRaw);
  return true;
}

export function sealBackup({ files, publicKey, createdAt = new Date().toISOString() } = {}) {
  const recipientPubRaw = parseFormattedKey(publicKey, PK_PREFIX, 'public key');
  const recipientPubObj = publicKeyObjFromRaw(recipientPubRaw);

  if (!Array.isArray(files)) {
    throw backupError('BAD_CONTENT', 'files must be an array');
  }
  const isoCreatedAt = String(createdAt || new Date().toISOString());

  const seenPaths = new Set();
  let totalRawBytes = 0;
  const normalizedFiles = [];

  for (const entry of files) {
    if (!entry || typeof entry !== 'object') {
      throw backupError('BAD_CONTENT', 'Invalid file entry');
    }
    validateLogicalPath(entry.path);
    if (seenPaths.has(entry.path)) {
      throw backupError('BAD_CONTENT', `Duplicate backup path: ${entry.path}`);
    }
    seenPaths.add(entry.path);

    const dataBuf = Buffer.isBuffer(entry.data)
      ? entry.data
      : (entry.data instanceof Uint8Array
          ? Buffer.from(entry.data)
          : (typeof entry.dataB64 === 'string' ? Buffer.from(entry.dataB64, 'base64') : null));
    if (!dataBuf) {
      throw backupError('BAD_CONTENT', `Missing file data for ${entry.path}`);
    }
    if (dataBuf.length > MAX_SINGLE_FILE_BYTES) {
      throw backupError('TOO_LARGE', `File exceeds 8 MiB limit: ${entry.path}`);
    }
    totalRawBytes += dataBuf.length;
    if (totalRawBytes > MAX_RAW_TOTAL_BYTES) {
      throw backupError('TOO_LARGE', 'Total backup data exceeds 32 MiB limit');
    }

    const sha256 = crypto.createHash('sha256').update(dataBuf).digest('hex');
    normalizedFiles.push({
      path: entry.path,
      sha256,
      dataB64: dataBuf.toString('base64'),
    });
  }

  const payloadJson = Buffer.from(JSON.stringify({
    v: 1,
    createdAt: isoCreatedAt,
    files: normalizedFiles,
  }), 'utf8');
  const compressed = zlib.gzipSync(payloadJson);

  const eph = crypto.generateKeyPairSync('x25519');
  const ephPubRaw = eph.publicKey.export({ format: 'der', type: 'spki' }).subarray(X25519_SPKI_PREFIX.length);
  const salt = crypto.randomBytes(32);
  const nonce = crypto.randomBytes(12);

  const contentKey = deriveContentKey({
    privateKey: eph.privateKey,
    ephemeralPubRaw: ephPubRaw,
    recipientPubRaw,
    peerPublicKey: recipientPubObj,
    saltBytes: salt,
  });

  const headerObj = {
    v: 1,
    createdAt: isoCreatedAt,
    epk: ephPubRaw.toString('base64url'),
    salt: salt.toString('base64url'),
    nonce: nonce.toString('base64url'),
  };
  const headerBuf = Buffer.from(JSON.stringify(headerObj), 'utf8');
  if (headerBuf.length > MAX_HEADER_BYTES) {
    throw backupError('TOO_LARGE', 'Backup header exceeds 4 KiB limit');
  }
  const headerLenBuf = Buffer.alloc(4);
  headerLenBuf.writeUInt32BE(headerBuf.length, 0);
  const aad = Buffer.concat([MAGIC, headerLenBuf, headerBuf]);

  const cipher = crypto.createCipheriv('aes-256-gcm', contentKey, nonce);
  cipher.setAAD(aad);
  const ciphertext = Buffer.concat([cipher.update(compressed), cipher.final()]);
  const tag = cipher.getAuthTag();

  const buffer = Buffer.concat([aad, ciphertext, tag]);
  if (buffer.length > MAX_BACKUP_BYTES) {
    throw backupError('TOO_LARGE', 'Backup output exceeds 45 MiB limit');
  }

  return { buffer, contentKey };
}

function parseEnvelope(buffer) {
  if (!Buffer.isBuffer(buffer) && !(buffer instanceof Uint8Array)) {
    throw backupError('BAD_FORMAT', 'Backup input must be a Buffer');
  }
  const buf = Buffer.isBuffer(buffer) ? buffer : Buffer.from(buffer);
  if (buf.length > MAX_BACKUP_BYTES) {
    throw backupError('TOO_LARGE', 'Backup exceeds 45 MiB limit');
  }
  // Minimum size: 8 magic + 4 headerLen + 2 header + 16 GCM tag
  if (buf.length < 30) {
    throw backupError('BAD_FORMAT', 'Backup file is truncated');
  }
  if (!buf.subarray(0, 8).equals(MAGIC)) {
    throw backupError('BAD_FORMAT', 'Invalid backup magic header');
  }
  const headerLen = buf.readUInt32BE(8);
  if (headerLen === 0 || headerLen > MAX_HEADER_BYTES) {
    throw backupError(headerLen > MAX_HEADER_BYTES ? 'TOO_LARGE' : 'BAD_FORMAT', 'Invalid backup header length');
  }
  const headerEnd = 12 + headerLen;
  if (buf.length < headerEnd + 16) {
    throw backupError('BAD_FORMAT', 'Backup file is truncated');
  }
  const aad = buf.subarray(0, headerEnd);
  let header;
  try {
    header = JSON.parse(buf.subarray(12, headerEnd).toString('utf8'));
  } catch {
    throw backupError('BAD_FORMAT', 'Corrupt backup header JSON');
  }
  if (!header || typeof header !== 'object' || Array.isArray(header) || header.v !== 1) {
    throw backupError('BAD_FORMAT', 'Unsupported backup header version');
  }
  const epkBytes = typeof header.epk === 'string' ? Buffer.from(header.epk, 'base64url') : null;
  const saltBytes = typeof header.salt === 'string' ? Buffer.from(header.salt, 'base64url') : null;
  const nonceBytes = typeof header.nonce === 'string' ? Buffer.from(header.nonce, 'base64url') : null;
  if (!epkBytes || epkBytes.length !== 32 || !saltBytes || saltBytes.length !== 32 || !nonceBytes || nonceBytes.length !== 12) {
    throw backupError('BAD_FORMAT', 'Invalid backup header crypto fields');
  }
  const ciphertext = buf.subarray(headerEnd, buf.length - 16);
  const tag = buf.subarray(buf.length - 16);
  return { aad, header, epkBytes, saltBytes, nonceBytes, ciphertext, tag };
}

export function openWithContentKey(buffer, contentKey) {
  const { aad, epkBytes: _epk, saltBytes: _salt, nonceBytes, ciphertext, tag } = parseEnvelope(buffer);
  const keyBuf = Buffer.isBuffer(contentKey)
    ? contentKey
    : (contentKey instanceof Uint8Array ? Buffer.from(contentKey) : null);
  if (!keyBuf || keyBuf.length !== 32) {
    throw backupError('BAD_KEY', 'Invalid content key');
  }

  let compressed;
  try {
    const decipher = crypto.createDecipheriv('aes-256-gcm', keyBuf, nonceBytes);
    decipher.setAAD(aad);
    decipher.setAuthTag(tag);
    compressed = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  } catch {
    throw backupError('AUTH_FAILED', 'Backup authentication failed');
  }

  let payloadBuf;
  try {
    payloadBuf = zlib.gunzipSync(compressed, { maxOutputLength: MAX_BACKUP_BYTES });
  } catch (err) {
    if (err?.code === 'ERR_BUFFER_TOO_LARGE') {
      throw backupError('TOO_LARGE', 'Decompressed backup payload exceeds 45 MiB limit');
    }
    throw backupError('BAD_CONTENT', 'Decompression failed');
  }

  let payload;
  try {
    payload = JSON.parse(payloadBuf.toString('utf8'));
  } catch {
    throw backupError('BAD_CONTENT', 'Corrupt backup payload JSON');
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload) || payload.v !== 1 || !Array.isArray(payload.files)) {
    throw backupError('BAD_CONTENT', 'Invalid backup payload structure');
  }

  const seenPaths = new Set();
  let totalRawBytes = 0;
  const files = [];
  for (const item of payload.files) {
    if (!item || typeof item !== 'object') {
      throw backupError('BAD_CONTENT', 'Invalid file entry in payload');
    }
    validateLogicalPath(item.path);
    if (seenPaths.has(item.path)) {
      throw backupError('BAD_CONTENT', `Duplicate file path in payload: ${item.path}`);
    }
    seenPaths.add(item.path);

    if (typeof item.dataB64 !== 'string' || typeof item.sha256 !== 'string' || !/^[0-9a-f]{64}$/.test(item.sha256)) {
      throw backupError('BAD_CONTENT', `Invalid metadata for ${item.path}`);
    }
    const data = Buffer.from(item.dataB64, 'base64');
    if (data.length > MAX_SINGLE_FILE_BYTES) {
      throw backupError('TOO_LARGE', `File exceeds 8 MiB limit: ${item.path}`);
    }
    totalRawBytes += data.length;
    if (totalRawBytes > MAX_RAW_TOTAL_BYTES) {
      throw backupError('TOO_LARGE', 'Total backup data exceeds 32 MiB limit');
    }
    const actualHash = crypto.createHash('sha256').update(data).digest('hex');
    if (actualHash !== item.sha256) {
      throw backupError('BAD_CONTENT', `SHA-256 mismatch for ${item.path}`);
    }
    files.push({
      path: item.path,
      sha256: item.sha256,
      data,
    });
  }

  return {
    createdAt: String(payload.createdAt || ''),
    files,
  };
}

export function openBackup(buffer, { recoveryKey } = {}) {
  const privRaw = parseFormattedKey(recoveryKey, RK_PREFIX, 'recovery key');
  const privObj = privateKeyObjFromRaw(privRaw);
  const pubRaw = crypto.createPublicKey(privObj)
    .export({ format: 'der', type: 'spki' })
    .subarray(X25519_SPKI_PREFIX.length);
  const { epkBytes, saltBytes } = parseEnvelope(buffer);
  const ephPubObj = publicKeyObjFromRaw(epkBytes);
  const contentKey = deriveContentKey({
    privateKey: privObj,
    ephemeralPubRaw: epkBytes,
    recipientPubRaw: pubRaw,
    peerPublicKey: ephPubObj,
    saltBytes,
  });
  return openWithContentKey(buffer, contentKey);
}
