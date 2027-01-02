/**
 * Classifies incoming Telegram messages that carry forwarded, quoted, external-reply,
 * or `/fwd`-marked third-party content so it can be routed to the tool-less quarantine runner.
 */

function hasForwardMarker(msg) {
  if (!msg || typeof msg !== 'object') return false;
  return Boolean(
    msg.forward_origin
    || msg.forward_from
    || msg.forward_from_chat
    || msg.forward_sender_name
    || msg.forward_date
  );
}

function extractBlockquotes(rawText, entities) {
  const text = String(rawText ?? '');
  if (!text || !Array.isArray(entities) || entities.length === 0) {
    return { quoteSpans: [], ownerRemaining: text.trim() };
  }
  const intervals = [];
  for (const e of entities) {
    if (!e || (e.type !== 'blockquote' && e.type !== 'expandable_blockquote')) continue;
    const start = Number(e.offset);
    const len = Number(e.length);
    if (!Number.isInteger(start) || !Number.isInteger(len) || start < 0 || len <= 0 || start >= text.length) {
      continue;
    }
    const end = Math.min(text.length, start + len);
    if (end > start) {
      intervals.push([start, end]);
    }
  }
  if (intervals.length === 0) {
    return { quoteSpans: [], ownerRemaining: text.trim() };
  }
  intervals.sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  const merged = [];
  for (const [start, end] of intervals) {
    const prev = merged[merged.length - 1];
    if (prev && start <= prev[1]) {
      prev[1] = Math.max(prev[1], end);
    } else {
      merged.push([start, end]);
    }
  }
  const quoteSpans = [];
  const ownerParts = [];
  let cursor = 0;
  for (const [start, end] of merged) {
    if (start > cursor) {
      ownerParts.push(text.slice(cursor, start));
    }
    const span = text.slice(start, end).trim();
    if (span) {
      quoteSpans.push(span);
    }
    cursor = end;
  }
  if (cursor < text.length) {
    ownerParts.push(text.slice(cursor));
  }
  const ownerRemaining = ownerParts
    .join('')
    .replace(/[ \t]{2,}/g, ' ')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
  return { quoteSpans, ownerRemaining };
}

/**
 * Inspects a Telegram `Message` and returns `{ kind, foreignText, ownerText }`
 * when third-party / forwarded / quoted content is present, or `null` otherwise.
 */
export function classifyForeign(msg, { ownerChatId = '', botId = '' } = {}) {
  if (!msg || typeof msg !== 'object') return null;

  // 1. Any forward marker treats the entire message text/caption as foreign, even if forwarded from self.
  if (hasForwardMarker(msg)) {
    const foreignText = String(msg.text ?? msg.caption ?? '').trim();
    return { kind: 'forward', foreignText, ownerText: '' };
  }

  const rawText = String(msg.text ?? msg.caption ?? '');
  const entities = msg.text != null ? msg.entities : msg.caption_entities;

  // 2. Explicit `/fwd <text>` command marks everything after `/fwd` as foreign.
  const fwdMatch = rawText.trim().match(/^\/fwd(?:@\S+)?(?:\s+([\s\S]+))$/i);
  if (fwdMatch) {
    const foreignText = fwdMatch[1].trim();
    if (foreignText) {
      return { kind: 'fwd_command', foreignText, ownerText: '' };
    }
  }

  const { quoteSpans, ownerRemaining } = extractBlockquotes(rawText, entities);

  // 3. External reply (with or without TextQuote): quote.text is foreign; msg.text is the owner's.
  if (msg.external_reply && typeof msg.external_reply === 'object') {
    const extQuote = String(msg.quote?.text ?? msg.external_reply?.quote?.text ?? '').trim();
    const foreignText = [extQuote, ...quoteSpans].filter(Boolean).join('\n\n');
    return { kind: 'quote', foreignText, ownerText: ownerRemaining };
  }

  // 4. Reply to another message: foreign unless it is an unforwarded message from the owner or PAILA itself.
  if (msg.reply_to_message && typeof msg.reply_to_message === 'object') {
    const reply = msg.reply_to_message;
    const replyFromId = reply.from?.id != null ? String(reply.from.id).trim() : '';
    const ownerId = ownerChatId != null ? String(ownerChatId).trim() : '';
    const cleanBotId = botId != null ? String(botId).trim() : '';
    const isOwnOrBotReply = !hasForwardMarker(reply)
      && Boolean(replyFromId)
      && ((ownerId && replyFromId === ownerId) || (cleanBotId && replyFromId === cleanBotId));

    if (!isOwnOrBotReply) {
      const replyQuote = String(msg.quote?.text ?? '').trim();
      const replyBody = String(reply.text ?? reply.caption ?? '').trim();
      const replyForeign = replyQuote || replyBody;
      const foreignText = [replyForeign, ...quoteSpans].filter(Boolean).join('\n\n');
      return { kind: 'quote', foreignText, ownerText: ownerRemaining };
    }
  }

  // 5. Blockquote / expandable_blockquote entities inside the message itself.
  if (quoteSpans.length > 0) {
    return { kind: 'quote', foreignText: quoteSpans.join('\n\n'), ownerText: ownerRemaining };
  }

  return null;
}
