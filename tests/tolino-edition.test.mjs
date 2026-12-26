import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { DerbundSessionStore } from '../brain/src/derbund-session-store.mjs';
import { NewspaperStore } from '../brain/src/newspaper-store.mjs';
import {
  TolinoEditionBuilder,
  computeArticleId,
  formatLocalDate,
  normalizeParagraphs,
} from '../brain/src/tolino-edition-builder.mjs';
import { loadConfig, redactConfig } from '../brain/src/config.mjs';

function makeTmpDir(prefix = 'paila-tolino-ed-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function makeHeaders(map = {}, setCookies = []) {
  return {
    get(name) {
      return map[String(name).toLowerCase()] ?? null;
    },
    getSetCookie() {
      return setCookies;
    },
  };
}

function makeArticleHtml(title, paragraphs, { paywalled = false } = {}) {
  const lead = `<p class="Article_lead__abc">${paragraphs[0] || ''}</p>`;
  const body = paragraphs
    .slice(1)
    .map((p) => `<p class="Article_articleParagraph__xyz">${p}</p>`)
    .join('\n');
  if (paywalled) {
    return `<html><script type="application/ld+json">{"isAccessibleForFree":false,"description":"Teaser text only"}</script><article><h1>${title}</h1>${lead}</article></html>`;
  }
  return `<html><article><h1>${title}</h1>${lead}\n${body}</article></html>`;
}

function makeSitemap(items) {
  return `<urlset>${items
    .map(
      (i) =>
        `<url><loc>${i.url}</loc><news:news><news:publication_date>${i.date || '2026-12-26T05:00:00Z'}</news:publication_date><news:title>${i.title}</news:title></news:news></url>`
    )
    .join('')}</urlset>`;
}

function makeRss(items) {
  return `<rss><channel>${items
    .map(
      (i) =>
        `<item><title>${i.title}</title><link>${i.url}</link><description>${i.summary || ''}</description><pubDate>${i.date || 'Sat, 26 Dec 2026 05:00:00 GMT'}</pubDate></item>`
    )
    .join('')}</channel></rss>`;
}

function make20MinHtml(paragraphs) {
  const content = paragraphs.map((text) => ({ type: 'text', text }));
  const nextData = { props: { pageProps: { data: { content } } } };
  return `<html><script id="__NEXT_DATA__" type="application/json">${JSON.stringify(nextData)}</script></html>`;
}

const LONG_P1 =
  'In Bern versammelten sich am frühen Morgen zahlreiche Menschen auf dem Bundesplatz, um über die neuen Verkehrspläne der Stadt zu diskutieren und gemeinsam Lösungsvorschläge zu erarbeiten. Dabei wurden viele konkrete Ideen für den öffentlichen Verkehr vorgestellt.';
const LONG_P2 =
  'Die Verantwortlichen erklärten anschliessend, dass die ersten Massnahmen bereits im kommenden Frühling umgesetzt werden sollen und weitere Rückmeldungen der Bevölkerung weiterhin willkommen sind. Auch die Quartiervereine begrüssten das offene Vorgehen sehr.';

test('DerbundSessionStore: rotation survives restart, new env wins, empty disables, mode 0600', () => {
  const dir = makeTmpDir();
  try {
    const store1 = new DerbundSessionStore({ stateDir: dir, seedToken: 'seed-aaa' });
    assert.equal(store1.load(), 'seed-aaa');
    assert.equal(store1.rotate('rotated-bbb'), true);

    const mode = fs.statSync(store1.filePath).mode & 0o777;
    assert.equal(mode, 0o600);

    // Same env seed after restart loads rotated token
    const store2 = new DerbundSessionStore({ stateDir: dir, seedToken: 'seed-aaa' });
    assert.equal(store2.load(), 'rotated-bbb');

    // New env seed overrides stored token
    const store3 = new DerbundSessionStore({ stateDir: dir, seedToken: 'seed-new' });
    assert.equal(store3.load(), 'seed-new');

    // Empty env token disables and ignores file
    const store4 = new DerbundSessionStore({ stateDir: dir, seedToken: '' });
    assert.equal(store4.load(), '');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('NewspaperStore: homepage fallback persists rotated token, ignores deleted cookies, serializes Der Bund fetches', async () => {
  const dir = makeTmpDir();
  try {
    const rotated = [];
    const seenCookies = [];
    let inFlight = 0;
    let maxInFlight = 0;

    const fetchFn = async (url, opts = {}) => {
      const u = String(url);
      if (u.endsWith('/news.xml')) {
        return {
          ok: true,
          status: 200,
          headers: makeHeaders(),
          async text() {
            return makeSitemap([
              { url: 'https://www.derbund.ch/artikel-100000000001', title: 'Erster Artikel aus Bern heute' },
            ]);
          },
        };
      }
      if (u === 'https://www.derbund.ch/') {
        seenCookies.push(opts.headers?.Cookie || '');
        return {
          ok: true,
          status: 200,
          headers: makeHeaders({}, [
            'refreshToken=home-rotated-token; Path=/; HttpOnly',
            'refreshToken=deleted; Path=/',
            'entitlementToken=; Max-Age=0',
          ]),
          async text() {
            return `<a href="/zweiter-artikel-100000000002"><h2>Zweiter Artikel aus dem Kanton Bern</h2></a>`;
          },
        };
      }
      if (u.includes('derbund.ch/art-')) {
        inFlight += 1;
        maxInFlight = Math.max(maxInFlight, inFlight);
        seenCookies.push(opts.headers?.Cookie || '');
        await new Promise((r) => setTimeout(r, 25));
        inFlight -= 1;
        return {
          ok: true,
          status: 200,
          headers: makeHeaders({}, [
            u.includes('art-1')
              ? 'refreshToken=art1-rotated-token; Path=/'
              : 'refreshToken=deleted; Max-Age=0',
          ]),
          async text() {
            return makeArticleHtml('Test', [LONG_P1, LONG_P2]);
          },
        };
      }
      throw new Error(`Unexpected URL: ${u}`);
    };

    const store = new NewspaperStore({
      stateDir: dir,
      fetchFn,
      derbundRefreshToken: 'initial-seed',
      onDerbundTokenRotated: (tok) => rotated.push(tok),
    });

    // Homepage fallback should rotate token and ignore deleted/Max-Age=0
    const items = await store.fetchFeedItems('derbund', { limit: 5 });
    assert.equal(items.length, 2);
    assert.deepEqual(rotated, ['home-rotated-token']);

    // Concurrent article fetches must be serialized and see updated token
    await Promise.all([
      store.fetchArticleText('https://www.derbund.ch/art-1'),
      store.fetchArticleText('https://www.derbund.ch/art-2'),
    ]);
    assert.equal(maxInFlight, 1);
    assert.deepEqual(rotated, ['home-rotated-token', 'art1-rotated-token']);
    assert.ok(seenCookies[1].includes('refreshToken=home-rotated-token'));
    assert.ok(seenCookies[2].includes('refreshToken=art1-rotated-token'));

    // fetchFeedItems does not persist to papers dir
    assert.equal(store.getPaper('derbund'), null);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('TolinoEditionBuilder: filters, caps at 10, stable editionId, no rewrite, Zurich midnight date, carry forward', async () => {
  const dir = makeTmpDir();
  try {
    // 2026-12-26T23:30:00Z is 2026-12-27 in Europe/Zurich (CET = UTC+1)
    let nowMs = Date.parse('2026-12-26T23:30:00.000Z');
    assert.equal(formatLocalDate(nowMs, 'Europe/Zurich'), '2026-12-27');

    const bundItems = Array.from({ length: 14 }, (_, i) => ({
      index: i + 1,
      source: 'derbund',
      title: `Bund Artikel ${i + 1}`,
      url: `https://www.derbund.ch/bund-${i + 1}?utm_source=rss#top`,
      publishedAt: '2026-12-26T22:00:00Z',
    }));
    const minItems = [
      { index: 1, source: '20min', title: 'Short Article', url: 'https://www.20min.ch/short' },
      { index: 2, source: '20min', title: 'Good 1', url: 'https://www.20min.ch/good-1' },
      { index: 3, source: '20min', title: 'Good 2', url: 'https://www.20min.ch/good-2' },
      { index: 4, source: '20min', title: 'Good 3', url: 'https://www.20min.ch/good-3' },
    ];

    let failAllMin = false;
    const fakeStore = {
      async fetchFeedItems(source) {
        if (source === 'derbund') return bundItems;
        if (source === '20min') {
          if (failAllMin) throw new Error('feed down');
          return minItems;
        }
        return [];
      },
      async fetchArticleText(url) {
        if (url.includes('bund-1?')) return { paywalled: true, text: 'teaser' };
        if (url.includes('bund-2?')) throw new Error('network');
        if (url.includes('20min.ch/short')) return { paywalled: false, text: 'Too short.' };
        return { paywalled: false, text: `${LONG_P1}\n\n${LONG_P2}` };
      },
    };

    const published = [];
    const builder = new TolinoEditionBuilder({
      stateDir: dir,
      newspaperStore: fakeStore,
      timezone: 'Europe/Zurich',
      editionTime: '06:15',
      now: () => nowMs,
      onPublished: (ed) => published.push(ed.editionId),
    });

    // Single-flight: concurrent builds share one promise
    const [r1, r2] = await Promise.all([builder.build({ reason: 'test' }), builder.build({ reason: 'test' })]);
    assert.equal(r1.ok, true);
    assert.equal(r1.editionId, r2.editionId);
    assert.equal(published.length, 1);

    const ed = builder.getEdition();
    assert.equal(ed.date, '2026-12-27');
    assert.equal(ed.papers[0].id, 'derbund');
    assert.equal(ed.papers[0].articles.length, 10);
    assert.equal(ed.papers[1].id, '20min');
    assert.equal(ed.papers[1].articles.length, 3);

    // Article ID ignores query and fragment
    assert.equal(
      ed.papers[0].articles[0].id,
      computeArticleId('derbund', 'https://www.derbund.ch/bund-3')
    );
    // No URLs in edition JSON
    assert.equal(JSON.stringify(ed).includes('https://'), false);

    // Unchanged edition is not rewritten
    const mtimeBefore = fs.statSync(builder.editionPath).mtimeMs;
    const r3 = await builder.build({ reason: 'repeat' });
    assert.equal(r3.unchanged, true);
    assert.equal(fs.statSync(builder.editionPath).mtimeMs, mtimeBefore);

    // Next day, 20min fails -> carry forward previous 20min with OLD date
    nowMs = Date.parse('2026-12-28T07:00:00.000Z');
    failAllMin = true;
    const r4 = await builder.build({ reason: 'next-day' });
    assert.equal(r4.ok, true);
    assert.equal(r4.incomplete, true);
    const ed2 = builder.getEdition();
    assert.equal(ed2.date, '2026-12-28');
    assert.equal(ed2.papers[0].date, '2026-12-28');
    assert.equal(ed2.papers[1].date, '2026-12-27');
    assert.equal(ed2.papers[1].articles.length, 3);

    // Scheduler retry backoff: should NOT build immediately after incomplete build
    assert.equal(builder.shouldBuildNow(nowMs + 5 * 60_000), false);
    assert.equal(builder.shouldBuildNow(nowMs + 25 * 60_000), true);

    // Status never includes titles or text
    const statusJson = JSON.stringify(builder.getStatus());
    assert.equal(statusJson.includes('Bund Artikel'), false);
    assert.equal(statusJson.includes('Bundesplatz'), false);
    assert.equal(builder.getStatus().papers[1].carriedForward, true);

    // File permissions 0600
    assert.equal(fs.statSync(builder.editionPath).mode & 0o777, 0o600);
    assert.equal(fs.statSync(builder.prevPath).mode & 0o777, 0o600);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('TolinoEditionBuilder: keeps feed order with parallel fetches and retries a sparse first edition', async () => {
  const dir = makeTmpDir();
  try {
    let nowMs = Date.parse('2026-12-26T07:00:00.000Z');
    let bundDown = true;
    const items = (host) => Array.from({ length: 4 }, (_, i) => ({ title: `Artikel ${i + 1}`, url: `https://${host}/a-${i + 1}` }));
    const builder = new TolinoEditionBuilder({
      stateDir: dir,
      now: () => nowMs,
      newspaperStore: {
        async fetchFeedItems(source) {
          if (source === '20min') return items('www.20min.ch');
          if (bundDown) throw new Error('feed down');
          return items('www.derbund.ch');
        },
        async fetchArticleText(url) {
          // The first article is the slowest, so completion order differs from feed order.
          await new Promise((r) => setTimeout(r, url.endsWith('a-1') ? 40 : 1));
          return { paywalled: false, text: `${LONG_P1}\n\n${LONG_P2}` };
        },
      },
    });

    const first = await builder.build({ reason: 'test' });
    assert.equal(first.incomplete, true);
    assert.deepEqual(
      builder.getEdition().papers[1].articles.map((a) => a.title),
      ['Artikel 1', 'Artikel 2', 'Artikel 3', 'Artikel 4']
    );

    // Der Bund is empty but dated today: still retried after the backoff
    assert.equal(builder.shouldBuildNow(nowMs + 5 * 60_000), false);
    nowMs += 11 * 60_000;
    assert.equal(builder.shouldBuildNow(), true);
    bundDown = false;
    const second = await builder.build({ reason: 'schedule' });
    assert.equal(second.incomplete, false);
    assert.equal(builder.shouldBuildNow(nowMs + 60 * 60_000), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('normalizeParagraphs strips title duplicate, control/bidi chars, splits >1200 chars', () => {
  const longPara = Array.from({ length: 12 }, (_, i) => `Satz Nummer ${i + 1} enthält genau genug Wörter für einen realistischen Absatz.`).join(' ');
  assert.ok(longPara.length < 1200);
  const veryLong = `${longPara} ${longPara}`;
  assert.ok(veryLong.length > 1200);

  const out = normalizeParagraphs(`Mein Titel\n\n\u202eHallo   Welt\u0007.\n\n${veryLong}`, 'Mein Titel');
  assert.equal(out[0], 'Hallo Welt.');
  assert.ok(out.length >= 3);
  for (const p of out.slice(1)) {
    assert.ok(p.length <= 950);
  }
});

test('config: invalid Tolino values disable without throwing and redact readerToken', () => {
  const validToken = 'a'.repeat(40);
  const baseEnv = { PAILA_BRIDGE_TOKEN: 'b'.repeat(40), PAILA_COMPANION_PORT: '8780' };

  const cfgOk = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8782', TOLINO_READER_TOKEN: validToken },
  });
  assert.equal(cfgOk.tolino.enabled, true);
  assert.equal(cfgOk.tolino.port, 8782);
  assert.equal(redactConfig(cfgOk).tolino.readerToken, '<REDACTED>');

  // Same as bridge token -> disabled, no throw, no secret in error
  const cfgSame = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8782', TOLINO_READER_TOKEN: baseEnv.PAILA_BRIDGE_TOKEN },
  });
  assert.equal(cfgSame.tolino.enabled, false);
  assert.ok(cfgSame.tolino.configError);
  assert.equal(cfgSame.tolino.configError.includes(baseEnv.PAILA_BRIDGE_TOKEN), false);

  // Reserved port -> disabled
  const cfgPort = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8765', TOLINO_READER_TOKEN: validToken },
  });
  assert.equal(cfgPort.tolino.enabled, false);
  assert.ok(cfgPort.tolino.configError);

  // Short token -> disabled
  const cfgShort = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8782', TOLINO_READER_TOKEN: 'short' },
  });
  assert.equal(cfgShort.tolino.enabled, false);
  assert.equal(cfgShort.tolino.configError.includes('short'), false);

  // Invalid timezone & edition time -> disabled
  const cfgTz = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8782', TOLINO_READER_TOKEN: validToken, TOLINO_TIMEZONE: 'Not/A_Zone' },
  });
  assert.equal(cfgTz.tolino.enabled, false);
  const cfgTime = loadConfig({
    env: { ...baseEnv, TOLINO_LAN_PORT: '8782', TOLINO_READER_TOKEN: validToken, TOLINO_EDITION_TIME: '25:99' },
  });
  assert.equal(cfgTime.tolino.enabled, false);
});

test('makeRss & make20MinHtml smoke check for feed parsing', async () => {
  const dir = makeTmpDir();
  try {
    const store = new NewspaperStore({
      stateDir: dir,
      fetchFn: async (url) => ({
        ok: true,
        status: 200,
        headers: makeHeaders(),
        async text() {
          if (String(url).includes('rss')) {
            return makeRss([{ title: '20Min Test', url: 'https://www.20min.ch/story/test-123' }]);
          }
          return make20MinHtml([LONG_P1, LONG_P2]);
        },
      }),
    });
    const items = await store.fetchFeedItems('20min', { limit: 5 });
    assert.equal(items.length, 1);
    const art = await store.fetchArticleText(items[0].url);
    assert.equal(art.paywalled, false);
    assert.ok(art.text.includes('Bundesplatz'));
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
