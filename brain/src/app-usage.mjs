import { UsageStore, parseCounters } from './usage-store.mjs';

export const APP_USAGE_FILE = 'app-usage.json';

const SCREENS = ['wizard', 'face', 'all_today', 'support', 'settings', 'developer', 'order_detail', 'live_chat', 'memory'];

/** The only names that are accepted. Keep in step with `AppUsage.kt` and its callers in `MainActivity.kt`. */
const KEYS = new Set([
  'visit', 'visit.empty', 'tap',
  'quirk.dead', 'quirk.repeat', 'quirk.disabled',
  ...SCREENS.flatMap((name) => [`screen.${name}`, `dead.${name}`]),
  'talk.start', 'talk.heard', 'talk.fallback', 'talk.about',
  'pin.1', 'pin.2', 'pin.3', 'replay', 'hello',
  'decide.yes', 'decide.no', 'order.stopped',
  'blocked.busy', 'blocked.brain', 'blocked.offline',
  'crash.app',
]);

const SLOW_ANSWER_MS = 30_000;
const AGAIN_MS = 120_000;

export const parseAppUsageUpload = (body) => parseCounters(body, KEYS);

export class AppUsageStore extends UsageStore {
  constructor(options) {
    super({ ...options, fileName: APP_USAGE_FILE });
  }
}

/**
 * How well questions went, per day, from the stored orders. Counts and seconds only.
 * Live conversations are saved as orders afterwards: they are counted apart, since they have no waiting time
 * and would look like a question repeated right after the order they handed over.
 */
export function countOrders(orders, { timezone = 'Europe/Zurich' } = {}) {
  const dayOf = (ts) => new Date(ts).toLocaleDateString('sv-SE', { timeZone: timezone });
  const days = {};
  const add = (ts, name, amount = 1) => {
    const counts = (days[dayOf(ts)] ??= {});
    counts[name] = (counts[name] || 0) + amount;
  };
  let lastAnsweredAt = null;
  for (const order of [...orders].sort((a, b) => a.createdAt - b.createdAt)) {
    const at = order.createdAt;
    if (order.steps?.some((step) => step.label === 'Live Chat')) {
      add(at, 'order.live');
      continue;
    }
    add(at, `order.${order.source}`);
    if (order.status === 'error' || order.status === 'cancelled' || order.status === 'interrupted') {
      add(at, `order.${order.status}`);
    }
    if (order.source === 'proposal') continue;

    const messages = order.messages || [];
    if (lastAnsweredAt !== null && at - lastAnsweredAt < AGAIN_MS) add(at, 'order.again');
    lastAnsweredAt = messages.at(-1)?.ts ?? at;
    const replies = messages.filter((m) => m.role === 'user').length - 1;
    if (replies > 0) add(at, 'order.followup', replies);
    messages.forEach((message, i) => {
      if (message.role !== 'assistant' || message.draft || messages[i - 1]?.role !== 'user') return;
      const waited = message.ts - messages[i - 1].ts;
      if (!(waited >= 0)) return;
      add(at, 'answer');
      add(at, 'answer.seconds', Math.round(waited / 1000));
      if (waited > SLOW_ANSWER_MS) add(at, 'answer.slow');
    });
  }
  return days;
}
