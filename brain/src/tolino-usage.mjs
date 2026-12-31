import { UsageStore, parseCounters } from './usage-store.mjs';

export const TOLINO_USAGE_FILE = 'tolino-usage.json';

/**
 * The only names that are accepted: counts, never titles, article IDs or times of day.
 * Keep in step with `UsageLog.kt` (reader) and `GameStats.kt` (Bergretter).
 */
const KEYS = new Set([
  'open.derbund', 'open.20min', 'open.linkedin', 'open.other',
  'finished.derbund', 'finished.20min', 'finished.linkedin', 'finished.other',
  'edition.morgen', 'edition.mittag', 'edition.abend',
  'read.seconds', 'read.aloud', 'turn.touch', 'turn.key',
  'font.change', 'font.size',
  'quirk.dead', 'quirk.repeat', 'quirk.bounce',
  'sync.ok', 'sync.fail', 'crash.reader', 'battery', 'version',
  'game.easy', 'game.medium', 'game.hard', 'game.won', 'game.lost',
  'game.seconds', 'game.wrong', 'game.joker', 'game.crash',
]);
/** Hardware buttons, whose codes are not documented: key and scan code. */
const BUTTON_RE = /^button\.\d{1,4}_\d{1,4}$/;
const MAX_BUTTONS = 12;

export const parseUsageUpload = (body) => parseCounters(body, KEYS, { extraRe: BUTTON_RE, maxExtra: MAX_BUTTONS });

export class TolinoUsageStore extends UsageStore {
  constructor(options) {
    super({ ...options, fileName: TOLINO_USAGE_FILE });
  }
}
