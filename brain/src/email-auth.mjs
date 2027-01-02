// Sender authentication for inbound mail. A From header is free text: anyone
// can claim to be the owner or a trusted domain. Trust in a sender is granted
// only when our own mail server (authservId, mx.google.com by default) vouches
// for the From domain: DMARC pass for that header.from, or a DKIM signature by
// that exact same domain. Plain spf=pass / dkim=pass is not enough — a spoofer
// passes both for their own domain.

const DEFAULT_AUTHSERV_ID = 'mx.google.com';

const ATEXT_OR_DOT_RE = /^[A-Za-z0-9!#$%&'*+\-/=?^_`{|}~.]+$/;
const DOMAIN_CHAR_RE = /^[A-Za-z0-9._-]+$/;
const DISPLAY_FORBIDDEN_RE = /[<>@,;:\[\]\\]/;

function isAllowedTextChar(ch, pattern) {
  const code = ch.charCodeAt(0);
  if (code < 0x20 || code === 0x7f) return false;
  if (code >= 0x80) return !/\s/.test(ch);
  return pattern.test(ch);
}

function isValidDotAtom(str, pattern) {
  if (!str || str.startsWith('.') || str.endsWith('.') || str.includes('..')) return false;
  for (const ch of str) {
    if (!isAllowedTextChar(ch, pattern)) return false;
  }
  return true;
}

function normalizeValidAddrSpec(raw) {
  const s = String(raw ?? '').trim();
  if (!s || (/\s/.test(s) && !s.startsWith('"'))) return '';

  let idx = 0;
  if (s[0] === '"') {
    idx = 1;
    let escaped = false;
    let closed = false;
    while (idx < s.length) {
      const ch = s[idx++];
      if (escaped) {
        escaped = false;
        continue;
      }
      if (ch === '\\') {
        escaped = true;
        continue;
      }
      if (ch === '"') {
        closed = true;
        break;
      }
      const code = ch.charCodeAt(0);
      if (code < 0x20 && code !== 0x09) return '';
      if (code === 0x7f) return '';
    }
    if (!closed || idx >= s.length || s[idx] !== '@') return '';
  } else {
    const at = s.indexOf('@');
    if (at <= 0) return '';
    const local = s.slice(0, at);
    if (!isValidDotAtom(local, ATEXT_OR_DOT_RE)) return '';
    idx = at;
  }

  const domain = s.slice(idx + 1);
  if (!domain) return '';
  if (domain.startsWith('[') && domain.endsWith(']')) {
    const inner = domain.slice(1, -1);
    if (!inner || /[\s\[\]\\@\0\r\n]/.test(inner)) return '';
    for (const ch of inner) {
      const code = ch.charCodeAt(0);
      if (code < 0x20 || code === 0x7f) return '';
    }
  } else if (!isValidDotAtom(domain, DOMAIN_CHAR_RE)) {
    return '';
  }
  return s.toLowerCase();
}

/**
 * Extract the single lower-cased RFC 5322 addr-spec from a From header.
 * Rejects multi-mailbox headers, group syntax, malformed headers, and any
 * `<...>` embedded inside a quoted display name or comment.
 */
export function extractAddress(fromHeader = '') {
  if (fromHeader === null || fromHeader === undefined) return '';
  const unfolded = String(fromHeader).replace(/\r?\n([ \t]+)/g, ' ');
  if (/[\r\n\0]/.test(unfolded)) return '';
  const input = unfolded.trim();
  if (!input) return '';

  let inQuotes = false;
  let commentDepth = 0;
  let escaped = false;
  let inAngle = false;
  let inDomainLiteral = false;
  let angleCount = 0;
  let hasAngleClosed = false;
  let unquotedBeforeAngle = '';
  let angleContent = '';
  let bareContent = '';

  for (let i = 0; i < input.length; i++) {
    const ch = input[i];
    if (escaped) {
      escaped = false;
      if (commentDepth === 0) {
        if (inAngle) angleContent += ch;
        else if (angleCount === 0) bareContent += ch;
      }
      continue;
    }
    if (commentDepth > 0) {
      if (ch === '\\') {
        escaped = true;
      } else if (ch === '(') {
        commentDepth++;
      } else if (ch === ')') {
        commentDepth--;
        if (commentDepth === 0) {
          if (inAngle) angleContent += ' ';
          else if (angleCount === 0) bareContent += ' ';
        }
      }
      continue;
    }
    if (inQuotes) {
      if (ch === '\\') {
        escaped = true;
        if (inAngle) angleContent += ch;
        else if (angleCount === 0) bareContent += ch;
      } else if (ch === '"') {
        inQuotes = false;
        if (inAngle) angleContent += ch;
        else if (angleCount === 0) bareContent += ch;
      } else {
        if (inAngle) angleContent += ch;
        else if (angleCount === 0) bareContent += ch;
      }
      continue;
    }
    if (ch === '(') {
      commentDepth = 1;
      continue;
    }
    if (ch === ')') return '';
    if (ch === '"') {
      if (hasAngleClosed) return '';
      inQuotes = true;
      if (inAngle) angleContent += ch;
      else if (angleCount === 0) bareContent += ch;
      continue;
    }
    if (inAngle) {
      if (ch === '<') return '';
      if (ch === '>') {
        if (inDomainLiteral) return '';
        inAngle = false;
        hasAngleClosed = true;
        continue;
      }
      if (ch === '[') inDomainLiteral = true;
      else if (ch === ']') inDomainLiteral = false;
      else if (!inDomainLiteral && (ch === ',' || ch === ';')) return '';
      angleContent += ch;
      continue;
    }
    if (hasAngleClosed) {
      if (ch === ' ' || ch === '\t') continue;
      return '';
    }
    if (ch === '<') {
      angleCount++;
      if (angleCount > 1 || inDomainLiteral) return '';
      if (DISPLAY_FORBIDDEN_RE.test(unquotedBeforeAngle)) return '';
      inAngle = true;
      continue;
    }
    if (ch === '>') return '';
    if (ch === '[') inDomainLiteral = true;
    else if (ch === ']') inDomainLiteral = false;
    else if (!inDomainLiteral && (ch === ',' || ch === ';' || ch === ':')) return '';

    unquotedBeforeAngle += ch;
    bareContent += ch;
  }

  if (escaped || inQuotes || commentDepth !== 0 || inAngle || inDomainLiteral) return '';
  const candidate = angleCount === 1 ? angleContent : bareContent;
  return normalizeValidAddrSpec(candidate);
}

export function domainOf(address = '') {
  const clean = extractAddress(address);
  const at = clean.lastIndexOf('@');
  return at === -1 ? '' : clean.slice(at + 1).toLowerCase();
}

/**
 * The Authentication-Results header added by our own mail server. The receiving
 * server prepends it, so it is the topmost one; anything further down could
 * have been written by the sender (RFC 8601 §5), even with our authserv-id.
 * Only that topmost header is considered, and only if it carries our id.
 * @param {{name:string, value:string}[]} headers  Gmail API payload headers, in message order.
 */
export function selectTrustedAuthResults(headers = [], authservId = DEFAULT_AUTHSERV_ID) {
  if (!Array.isArray(headers)) return '';
  const id = String(authservId || '').trim().toLowerCase();
  if (!id) return '';
  const topmost = headers.find((h) => String(h?.name ?? '').toLowerCase() === 'authentication-results');
  const value = topmost ? String(topmost.value || '') : '';
  return value.trim().toLowerCase().startsWith(`${id};`) ? value : '';
}

function splitAuthClauses(value = '') {
  const raw = String(value ?? '');
  const clauses = [];
  let current = '';
  let inQuotes = false;
  let commentDepth = 0;
  let escaped = false;

  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (escaped) {
      escaped = false;
      if (commentDepth === 0) current += ch;
      continue;
    }
    if (commentDepth > 0) {
      if (ch === '\\') escaped = true;
      else if (ch === '(') commentDepth++;
      else if (ch === ')') {
        commentDepth--;
        if (commentDepth === 0) current += ' ';
      }
      continue;
    }
    if (inQuotes) {
      if (ch === '\\') escaped = true;
      else if (ch === '"') inQuotes = false;
      current += ch;
      continue;
    }
    if (ch === '(') {
      commentDepth = 1;
      continue;
    }
    if (ch === '"') {
      inQuotes = true;
      current += ch;
      continue;
    }
    if (ch === ';') {
      clauses.push(current);
      current = '';
      continue;
    }
    current += ch;
  }
  clauses.push(current);
  return clauses;
}

function parseAuthProps(rest = '') {
  const props = {};
  let i = 0;
  const len = rest.length;

  while (i < len) {
    while (i < len && /\s/.test(rest[i])) i++;
    if (i >= len) break;

    if (rest[i] === '"') {
      i++;
      let escaped = false;
      while (i < len) {
        const ch = rest[i++];
        if (escaped) {
          escaped = false;
          continue;
        }
        if (ch === '\\') {
          escaped = true;
          continue;
        }
        if (ch === '"') break;
      }
      continue;
    }

    const keyStart = i;
    while (i < len && !/\s/.test(rest[i]) && rest[i] !== '=' && rest[i] !== '"') i++;
    const rawKey = rest.slice(keyStart, i).toLowerCase();
    if (i >= len || rest[i] !== '=') continue;
    i++; // consume '='

    let rawVal = '';
    if (i < len && rest[i] === '"') {
      i++;
      let escaped = false;
      while (i < len) {
        const ch = rest[i++];
        if (escaped) {
          rawVal += ch;
          escaped = false;
          continue;
        }
        if (ch === '\\') {
          escaped = true;
          continue;
        }
        if (ch === '"') break;
        rawVal += ch;
      }
    } else {
      const valStart = i;
      while (i < len && !/\s/.test(rest[i])) i++;
      rawVal = rest.slice(valStart, i);
    }

    if (/^[a-z]+\.[a-z]+$/.test(rawKey) && rawVal) {
      props[rawKey] = rawVal.toLowerCase();
    }
  }

  return props;
}

/** Parse "authserv; spf=pass smtp.mailfrom=…; dkim=pass header.i=@…" into results. */
export function parseAuthResults(value = '') {
  const results = [];
  for (const clause of splitAuthClauses(value).slice(1)) {
    const m = clause.trim().match(/^(spf|dkim|dmarc)=([a-z]+)\b(.*)$/is);
    if (!m) continue;
    const props = parseAuthProps(m[3]);
    results.push({ method: m[1].toLowerCase(), result: m[2].toLowerCase(), props });
  }
  return results;
}

/** Does our mail server vouch that the From address's domain really sent this? */
export function isSenderDomainAuthenticated(address, authResultsValue) {
  const clean = extractAddress(address);
  const domain = domainOf(clean);
  if (!domain) return false;
  const results = parseAuthResults(authResultsValue);
  if (
    results.some(
      (r) =>
        r.method === 'dmarc' &&
        ['fail', 'permerror', 'temperror'].includes(r.result) &&
        (!r.props['header.from'] || r.props['header.from'] === domain)
    )
  ) {
    return false;
  }
  return results.some((r) => {
    if (r.result !== 'pass') return false;
    if (r.method === 'dmarc') return r.props['header.from'] === domain;
    if (r.method === 'dkim') {
      const i = r.props['header.i'] || '';
      const iAt = i.lastIndexOf('@');
      const iDomain = iAt !== -1 ? i.slice(iAt + 1) : '';
      return iDomain === domain || r.props['header.d'] === domain;
    }
    return false;
  });
}
