import { buildConciseSummary } from './agy-runner.mjs';
import { answerPaperQuestion, isPaperReadingRequest } from './newspaper-reader.mjs';

/** Step labels of answers read straight from Google. Their text comes from other people, but not from a newspaper. */
const PERSONAL_STEPS = { calendar: 'Looked up the calendar', mail: 'Looked up the mails' };
export const PAPER_STEP = 'Reading paper (isolated)';

const LOOKUP_TIMEOUT_MS = 6_000;
const NEWS_MAX_AGE_MS = 30 * 60_000;
const NEWS_RETRY_MS = 10 * 60_000;
const NEWS_HOURS = [6, 22];
const MAX_ITEMS = 3;
const MAIL_LIST_LIMIT = 10;
const GMAIL = 'https://gmail.googleapis.com/gmail/v1/users/me/messages';

const PATTERNS = [
  { kind: 'calendar', lang: 'de', re: /^(?:was|welche|wann)\b[^.!?]*\bn[äa]chste[nrs]?\s+termine?\s*\?$/i },
  { kind: 'calendar', lang: 'en', re: /^(?:what|when)\b[^.!?]*\b(?:next|upcoming)\s+(?:appointments?|events?)\s*\?$/i },
  { kind: 'mail', lang: 'de', re: /^(?:gibt es|habe ich)\s+neue\s+(?:e-?)?mails?\s*\?$/i },
  { kind: 'mail', lang: 'en', re: /^(?:are there|do i have)\s+(?:any\s+)?new\s+(?:e-?)?mails?\s*\?$/i },
];
const NEWS_OVERVIEW_RE = /(?:wichtigsten?|welche)\s+themen|schlagzeilen|überblick|headlines|overview/i;

const clean = (raw, max) => {
  const text = String(raw || '').replace(/[\p{Cc}\p{Cf}\s]+/gu, ' ').trim();
  return text.length > max ? `${text.slice(0, max - 1).trimEnd()}…` : text;
};

/** True while the last answer in the chat came from the calendar or the mails, so follow-ups are not about a newspaper. */
export function isPersonalAnswer(steps) {
  const personal = Object.values(PERSONAL_STEPS);
  const last = (steps || []).findLast((s) => s.label === PAPER_STEP || personal.includes(s.label));
  return personal.includes(last?.label);
}

export function formatEvents(events, { lang = 'de', timezone = 'Europe/Zurich', nowMs = Date.now() } = {}) {
  const de = lang === 'de';
  const dayKey = (ms) => new Date(ms).toLocaleDateString('sv-SE', { timeZone: timezone });
  const today = dayKey(nowMs);
  const dayAfter = (key) => new Date(Date.parse(`${key}T12:00:00Z`) + 86_400_000).toISOString().slice(0, 10);
  const lines = events.map((ev) => {
    const title = clean(ev.summary, 100);
    const startMs = Date.parse(ev.start);
    if (!ev.allDay && startMs <= nowMs) return `${de ? 'Jetzt gerade' : 'Right now'}: ${title}`;
    let day = ev.allDay ? ev.start.slice(0, 10) : dayKey(startMs);
    if (day < today) day = today; // an all-day event that started earlier and still runs
    const label = day === today
      ? (de ? 'Heute' : 'Today')
      : day === dayAfter(today)
        ? (de ? 'Morgen' : 'Tomorrow')
        : new Date(`${day}T12:00:00Z`).toLocaleDateString(de ? 'de-CH' : 'en-GB', { weekday: 'long', day: 'numeric', month: 'long', timeZone: 'UTC' });
    if (ev.allDay) return `${label}, ${de ? 'ganzer Tag' : 'all day'}: ${title}`;
    const time = new Date(startMs).toLocaleTimeString(de ? 'de-CH' : 'en-GB', { hour: '2-digit', minute: '2-digit', timeZone: timezone });
    return `${label} ${de ? `um ${time} Uhr` : `at ${time}`}: ${title}`;
  });
  const intro = lines.length === 1
    ? (de ? 'Dein nächster Termin:' : 'Your next appointment:')
    : (de ? 'Deine nächsten Termine:' : 'Your next appointments:');
  return [intro, ...lines].join('\n');
}

export function formatMails(mails, count, { lang = 'de' } = {}) {
  const de = lang === 'de';
  if (count === 0) return de ? 'Nein, es gibt keine ungelesenen E-Mails.' : 'No, there are no unread emails.';
  const many = count >= MAIL_LIST_LIMIT;
  const intro = count === 1
    ? (de ? 'Ja, es gibt eine ungelesene E-Mail:' : 'Yes, there is one unread email:')
    : de
      ? `Ja, es gibt ${many ? `mindestens ${count}` : count} ungelesene E-Mails${count > mails.length ? '. Die neuesten' : ''}:`
      : `Yes, there are ${many ? `at least ${count}` : count} unread emails${count > mails.length ? '. The newest' : ''}:`;
  const lines = mails.map(({ from, subject }) => {
    const name = clean(String(from).replace(/<[^<>]*>\s*$/, '').replace(/"/g, '') || String(from).replace(/[<>]/g, ''), 60);
    return `${de ? 'Von' : 'From'} ${name || (de ? 'unbekannt' : 'unknown')}: ${clean(subject, 100) || (de ? '(ohne Betreff)' : '(no subject)')}`;
  });
  return [intro, ...lines].join('\n');
}

/**
 * Fast answers for the quick buttons, which took up to a minute through `agy`. Calendar and mails are read
 * straight from Google at the tap, so they are never out of date; the news overview needs the LLM and is
 * written ahead while the app is in use. Only the exact text of a quick button counts: anything a person
 * phrases themselves takes the normal way. `answer()` returns null whenever it is not sure.
 */
export class PreparedAnswers {
  #google;
  #papers;
  #http;
  #profile;
  #timezone;
  #language;
  #now;
  #news = null;
  #pending = null;
  #retryAt = 0;

  constructor({ googleAccount, newspaperStore, httpRunner, uiProfileStore, timezone = 'Europe/Zurich', language = 'de', nowFn = Date.now } = {}) {
    this.#google = googleAccount;
    this.#papers = newspaperStore;
    this.#http = httpRunner;
    this.#profile = uiProfileStore;
    this.#timezone = timezone;
    this.#language = language;
    this.#now = nowFn;
  }

  async answer(prompt) {
    const text = String(prompt || '').trim();
    if (!this.#buttons().includes(text)) return null;
    const match = PATTERNS.find((p) => p.re.test(text));
    if (!match) return this.#isNews(text) ? this.#takeNews(text) : null;
    let timer;
    try {
      const lookup = match.kind === 'calendar' ? this.#events(match.lang) : this.#mails(match.lang);
      const reply = await Promise.race([
        lookup,
        new Promise((resolve) => { timer = setTimeout(resolve, LOOKUP_TIMEOUT_MS, null); }),
      ]);
      return reply ? { ok: true, step: PERSONAL_STEPS[match.kind], text: reply, summary: buildConciseSummary(reply) || reply } : null;
    } catch {
      return null;
    } finally {
      clearTimeout(timer);
    }
  }

  /** Called whenever the app asks for its orders, which it does every few seconds while someone can see it. */
  appActive() {
    const hour = Number(new Date(this.#now()).toLocaleString('en-GB', { hour: '2-digit', hourCycle: 'h23', timeZone: this.#timezone }));
    if (this.#pending || this.#now() < this.#retryAt || hour < NEWS_HOURS[0] || hour >= NEWS_HOURS[1]) return this.#pending?.done;
    const prompt = this.#buttons().find((p) => this.#isNews(p));
    if (!prompt || !this.#http?.isConfigured?.() || this.#isFresh(prompt)) return undefined;
    this.#pending = { prompt, done: this.#writeNews(prompt).finally(() => { this.#pending = null; }) };
    return this.#pending.done;
  }

  #buttons() {
    return (this.#profile?.getProfile?.()?.pinnedActions || []).map((a) => String(a.prompt || '').trim());
  }

  #isNews(prompt) {
    return NEWS_OVERVIEW_RE.test(prompt) && !/tolino/i.test(prompt) && isPaperReadingRequest(prompt, this.#papers);
  }

  async #events(lang) {
    const events = await this.#google.listUpcomingEvents({ maxResults: MAX_ITEMS });
    // An unreachable calendar also comes back empty, so never claim that nothing is planned.
    return events.length > 0 ? formatEvents(events, { lang, timezone: this.#timezone, nowMs: this.#now() }) : null;
  }

  async #mails(lang) {
    const list = await this.#google.callGoogleApi({ url: `${GMAIL}?q=${encodeURIComponent('in:inbox is:unread')}&maxResults=${MAIL_LIST_LIMIT}` });
    if (!list?.ok || !list.data || typeof list.data !== 'object') return null;
    const ids = (list.data.messages || []).map((m) => m.id);
    const mails = await Promise.all(ids.slice(0, MAX_ITEMS).map(async (id) => {
      const res = await this.#google.callGoogleApi({
        url: `${GMAIL}/${encodeURIComponent(id)}?format=metadata&metadataHeaders=From&metadataHeaders=Subject`,
      });
      if (!res?.ok) throw new Error('mail unavailable');
      const header = (name) => res.data?.payload?.headers?.find((h) => h.name?.toLowerCase() === name)?.value || '';
      return { from: header('from'), subject: header('subject') };
    }));
    return formatMails(mails, ids.length, { lang });
  }

  #paperState() {
    return (this.#papers?.listPapers?.() || []).map((p) => `${p.id}:${p.ingestedAt}`).sort().join('|');
  }

  #style() {
    return this.#profile?.getProfile?.()?.profile || 'standard';
  }

  #isFresh(prompt) {
    const n = this.#news;
    return n !== null && n.prompt === prompt && n.style === this.#style() && n.papers === this.#paperState()
      && this.#now() - n.at < NEWS_MAX_AGE_MS;
  }

  async #writeNews(prompt) {
    const style = this.#style();
    const res = await answerPaperQuestion({
      prompt, newspaperStore: this.#papers, httpRunner: this.#http, uiProfile: style, language: this.#language, saveBookmark: false,
    }).catch(() => null);
    if (!res?.ok || res.fallback || !res.overview || !String(res.text || '').trim()) {
      this.#retryAt = this.#now() + NEWS_RETRY_MS;
      return;
    }
    this.#news = { prompt, style, papers: this.#paperState(), at: this.#now(), text: res.text, summary: res.summary, paperId: res.paperId };
  }

  async #takeNews(prompt) {
    if (this.#pending?.prompt === prompt) await this.#pending.done;
    if (!this.#isFresh(prompt)) return null;
    const { text, summary, paperId } = this.#news;
    // Follow-ups ("Artikel 3") must refer to this overview; a position in the same paper is kept.
    if (this.#papers.getReadingState()?.paperId !== paperId) {
      this.#papers.setReadingState({ paperId, articleIndex: 1, chunkIndex: 0, overview: true });
    }
    return { ok: true, step: PAPER_STEP, text, summary };
  }
}
