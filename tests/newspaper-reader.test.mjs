import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  NewspaperStore,
  detectPaperMeta,
  extractSectionsFromPdfText,
  parseRssItems,
  parseNewsSitemapItems,
  extract20MinArticleText,
  extractDerBundArticleText,
} from '../brain/src/newspaper-store.mjs';
import { UiProfileStore } from '../brain/src/ui-profile-store.mjs';
import {
  LiveVoiceProxy,
  buildLiveSystemInstruction,
  buildGeminiBidiSetupMessage,
} from '../brain/src/live-voice-proxy.mjs';
import { TelegramChannel } from '../brain/src/telegram-channel.mjs';
import { CompanionApiServer } from '../brain/src/companion-api.mjs';

function makeTmpDir(prefix = 'paila-newspaper-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('detectPaperMeta recognizes NZZ, Der Bund, 20 Minuten, and generic PDFs', () => {
  const nzz = detectPaperMeta('Gesamtausgabe_Neue_Zürcher_Zeitung_2026-12-24.pdf');
  assert.equal(nzz.id, 'nzz');
  assert.equal(nzz.label, 'NZZ');
  assert.equal(nzz.pillLabel, '📰 NZZ bereit');
  assert.equal(nzz.date, '2026-12-24');

  const bund = detectPaperMeta('Der_Bund_2026-12-26.pdf');
  assert.equal(bund.id, 'derbund');
  assert.equal(bund.pillLabel, '📰 Bund bereit');
  assert.equal(bund.date, '2026-12-26');

  const min20 = detectPaperMeta('20_Minuten_2026-12-26.pdf');
  assert.equal(min20.id, '20min');
  assert.equal(min20.pillLabel, '📰 20 Min bereit');

  const generic = detectPaperMeta('Gemeindeblatt_2026-12-20.pdf');
  assert.equal(generic.id, 'gemeindeblatt');
  assert.ok(generic.pillLabel.startsWith('📰 '));
  assert.ok(generic.pillLabel.endsWith('bereit'));
});

test('extractSectionsFromPdfText splits form-feed pages into headline sections', () => {
  const sample = [
    'Seite 1\nNeue Zürcher Zeitung\nBundesrat beschliesst neue Energiepolitik für den Winter\nDer Bundesrat hat am Donnerstag ein neues Massnahmenpaket verabschiedet, das Haushalte entlastet und die Versorgungssicherheit stärkt.',
    'Seite 2\nBerner Kulturleben startet mit neuem Festival ins Jahr\nIm Zentrum Paul Klee und im Stadttheater Bern stehen im Januar zahlreiche Konzerte und Lesungen auf dem Programm.',
  ].join('\f');

  const sections = extractSectionsFromPdfText(sample);
  assert.equal(sections.length, 2);
  assert.equal(sections[0].title, 'Bundesrat beschliesst neue Energiepolitik für den Winter');
  assert.equal(sections[1].title, 'Berner Kulturleben startet mit neuem Festival ins Jahr');
  assert.equal(sections[0].page, 1);
  assert.equal(sections[1].page, 2);
});

test('parseRssItems (20min) and parseNewsSitemapItems (Der Bund) parse feeds cleanly', () => {
  const rss = `<?xml version="1.0"?><rss><channel>
    <item>
      <title><![CDATA[Keine Kinder beim RAV-Termin?]]></title>
      <link>https://www.20min.ch/story/rav-123</link>
      <description><![CDATA[Kritik an strenger Praxis in der Schweiz.]]></description>
      <pubDate>Sat, 26 Dec 2026 07:00:00 +0100</pubDate>
    </item>
  </channel></rss>`;
  const items20 = parseRssItems(rss);
  assert.equal(items20.length, 1);
  assert.equal(items20[0].title, 'Keine Kinder beim RAV-Termin?');
  assert.equal(items20[0].url, 'https://www.20min.ch/story/rav-123');

  const sitemap = `<?xml version="1.0"?><urlset xmlns:news="http://www.google.com/schemas/sitemap-news/0.9">
    <url>
      <loc>https://www.derbund.ch/bundesplatz-bern-123</loc>
      <news:news>
        <news:publication_date>2026-12-25T08:39:10Z</news:publication_date>
        <news:title>Bundesplatz Bern: Gemeinderat lehnt Beschattung ab</news:title>
      </news:news>
    </url>
  </urlset>`;
  const itemsBund = parseNewsSitemapItems(sitemap);
  assert.equal(itemsBund.length, 1);
  assert.equal(itemsBund[0].title, 'Bundesplatz Bern: Gemeinderat lehnt Beschattung ab');
});

test('extract20MinArticleText and extractDerBundArticleText handle free and paywalled HTML', () => {
  const html20 = `<script id="__NEXT_DATA__" type="application/json">${JSON.stringify({
    props: {
      pageProps: {
        data: {
          content: [
            { type: 'text', text: 'Erster Absatz über die aktuelle Debatte in Bern und der Schweiz.' },
            { type: 'text', text: 'Zweiter Absatz mit weiteren Stimmen aus dem Parlament.' },
          ],
        },
      },
    },
  })}</script>`;
  const text20 = extract20MinArticleText(html20);
  assert.match(text20, /Erster Absatz/);
  assert.match(text20, /Zweiter Absatz/);

  const htmlBundFree = `<script type="application/ld+json">${JSON.stringify({
    isAccessibleForFree: true,
    articleBody: 'Der Gemeinderat der Stadt Bern hält an der freien Sicht auf dem Bundesplatz fest.',
  })}</script>`;
  const bundFree = extractDerBundArticleText(htmlBundFree);
  assert.equal(bundFree.paywalled, false);
  assert.match(bundFree.text, /Gemeinderat/);

  const htmlBundPaid = `<script type="application/ld+json">${JSON.stringify({
    isAccessibleForFree: false,
    description: 'Kurzfassung des Abo-Artikels aus Bern.',
  })}</script>`;
  const bundPaid = extractDerBundArticleText(htmlBundPaid);
  assert.equal(bundPaid.paywalled, true);
  assert.match(bundPaid.text, /Kurzfassung/);
});

test('NewspaperStore ingests PDF, syncs quiet Simple-Face pill, refreshes news, and clears pill', async () => {
  const stateDir = makeTmpDir();
  const pdfPath = path.join(stateDir, 'Gesamtausgabe_Neue_Zürcher_Zeitung_2026-12-24.pdf');
  fs.writeFileSync(pdfPath, '%PDF-1.4 dummy');

  const uiStore = new UiProfileStore({ stateDir }).load();
  uiStore.update({
    profile: 'simple',
    pinnedActions: [
      { label: '📅 Nächste Termine', prompt: 'Was sind meine nächsten Termine?' },
      { label: '📧 Mails', prompt: 'Gibt es neue E-Mails?' },
    ],
  });

  const fakeFetch = async (url) => {
    if (String(url).includes('20min')) {
      return {
        ok: true,
        status: 200,
        text: async () => `<rss><channel><item><title>20min Testmeldung</title><link>https://www.20min.ch/story/1</link><description>Kurztext</description></item></channel></rss>`,
      };
    }
    return {
      ok: true,
      status: 200,
      text: async () => `<urlset xmlns:news="http://www.google.com/schemas/sitemap-news/0.9"><url><loc>https://www.derbund.ch/bern-1</loc><news:news><news:title>Berner Nachricht</news:title></news:news></url></urlset>`,
    };
  };

  const store = new NewspaperStore({
    stateDir,
    fetchFn: fakeFetch,
    extractPdfFn: async () => 'Seite 1\nSchweizer Wirtschaft schliesst das Jahr stabil ab\nDie Konjunktur zeigt sich trotz globaler Unsicherheiten robust und die Inflation bleibt tief.',
  }).load();

  const paper = await store.ingestPdf({ filePath: pdfPath });
  assert.equal(paper.id, 'nzz');
  assert.equal(paper.pillLabel, '📰 NZZ bereit');
  assert.ok(fs.existsSync(paper.textPath));

  const updatedProfile = store.syncPaperPill(uiStore);
  assert.equal(updatedProfile.pinnedActions.length, 3);
  assert.equal(updatedProfile.pinnedActions[2].label, '📰 NZZ bereit');

  // Refresh 20min + Der Bund alongside NZZ without overwriting the NZZ pill
  const newsRes = await store.refreshNewsSources();
  assert.equal(newsRes['20min'].ok, true);
  assert.equal(newsRes.derbund.ok, true);

  const digest = store.buildLiveDigest();
  assert.match(digest, /NZZ vom 2026-12-24/);
  assert.match(digest, /Schweizer Wirtschaft/);
  assert.match(digest, /20 Minuten/);
  assert.match(digest, /Der Bund/);

  // Bookmark persists
  store.setReadingState({ paperId: 'nzz', articleIndex: 1, chunkIndex: 2 });
  assert.match(store.buildLiveDigest(), /Lesezeichen: nzz, Artikel 1, Abschnitt 3/);

  // Clearing NZZ removes the quiet pill while keeping the 2 caregiver pills
  store.clearPaper('nzz');
  const clearedProfile = store.syncPaperPill(uiStore);
  assert.equal(clearedProfile.pinnedActions.length, 2);
  assert.ok(clearedProfile.pinnedActions.every((a) => !a.label.startsWith('📰')));
});

test('LiveVoiceProxy injects readingContext into systemInstruction for voice mode only', () => {
  const instr = buildLiveSystemInstruction({
    uiProfile: 'simple',
    language: 'de',
    mode: 'voice',
    enableBrainHandoff: true,
    readingContext: 'Bereitliegende Zeitung: NZZ vom 2026-12-24\n- [1] Testartikel',
  });
  assert.match(instr, /Zeitungs-Vorlesemodus/);
  assert.match(instr, /NZZ vom 2026-12-24/);
  assert.match(instr, /abschnittweise/);

  const setupTranscribe = buildGeminiBidiSetupMessage({
    mode: 'transcribe',
    readingContext: 'Should not appear in transcribe',
  });
  assert.doesNotMatch(setupTranscribe.setup.systemInstruction.parts[0].text, /Should not appear/);
});

test('TelegramChannel downloads owner PDF documents and rejects non-owner or non-PDF', async () => {
  const rootDir = makeTmpDir();
  const stateDir = path.join(rootDir, 'state');
  fs.mkdirSync(stateDir, { recursive: true });
  const sentMessages = [];
  let receivedDoc = null;

  const fakeFetch = async (url, opts) => {
    const u = String(url);
    if (u.includes('/getFile')) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ ok: true, result: { file_path: 'documents/nzz.pdf' } }),
      };
    }
    if (u.includes('/file/bot')) {
      return {
        ok: true,
        status: 200,
        arrayBuffer: async () => Buffer.from('%PDF-1.4 sample content'),
      };
    }
    if (u.includes('/sendMessage')) {
      const body = JSON.parse(opts.body);
      sentMessages.push(body);
      return { ok: true, status: 200, json: async () => ({ ok: true }) };
    }
    throw new Error(`Unexpected fetch: ${u}`);
  };

  const tg = new TelegramChannel({
    botToken: '123:ABC',
    ownerChatId: '424242',
    stateDir,
    fetchFn: fakeFetch,
    onDocument: async (doc) => {
      receivedDoc = doc;
      return { ok: true, paper: { id: 'nzz' }, reply: '📰 NZZ bereit.' };
    },
  });

  // Non-owner rejected
  const badRes = await tg.handleUpdate({
    update_id: 1,
    message: {
      chat: { id: 999999 },
      document: { file_id: 'f1', file_name: 'nzz.pdf', mime_type: 'application/pdf', file_size: 100 },
    },
  });
  assert.equal(badRes.accepted, false);
  assert.equal(badRes.reason, 'unauthorized_document');

  // Owner PDF accepted
  const okRes = await tg.handleUpdate({
    update_id: 2,
    message: {
      chat: { id: 424242 },
      caption: 'NZZ heute',
      document: { file_id: 'f2', file_name: 'Gesamtausgabe_Neue_Zürcher_Zeitung_2026-12-24.pdf', mime_type: 'application/pdf', file_size: 100 },
    },
  });
  assert.equal(okRes.accepted, true);
  assert.equal(okRes.paperId, 'nzz');
  assert.ok(receivedDoc && fs.existsSync(receivedDoc.filePath));
  assert.equal(sentMessages.at(-1).text, '📰 NZZ bereit.');
});

test('CompanionApiServer exposes /papers endpoints and syncs Simple-Face pill', async () => {
  const stateDir = makeTmpDir();
  const pdfPath = path.join(stateDir, 'Gesamtausgabe_Neue_Zürcher_Zeitung_2026-12-24.pdf');
  fs.writeFileSync(pdfPath, '%PDF-1.4 dummy');

  const uiProfileStore = new UiProfileStore({ stateDir }).load();
  const newspaperStore = new NewspaperStore({
    stateDir,
    extractPdfFn: async () => 'Seite 1\nTitelgeschichte aus Zürich\nAusführlicher Artikeltext über die aktuellen Entwicklungen in der Schweiz und Europa.',
  }).load();

  const liveVoiceProxy = new LiveVoiceProxy({
    stateDir,
    bridgeToken: 'tok-test',
    uiProfileStore,
    newspaperStore,
  });

  const api = new CompanionApiServer({
    host: '127.0.0.1',
    port: 0,
    bridgeToken: 'tok-test',
    uiProfileStore,
    newspaperStore,
    liveVoiceProxy,
  });

  const { port } = await api.start();
  const headers = { Authorization: 'Bearer tok-test', 'Content-Type': 'application/json' };
  try {
    const ingestRes = await fetch(`http://127.0.0.1:${port}/papers/ingest`, {
      method: 'POST',
      headers,
      body: JSON.stringify({ path: pdfPath }),
    });
    assert.equal(ingestRes.status, 200);
    const ingestData = await ingestRes.json();
    assert.equal(ingestData.paper.id, 'nzz');
    assert.equal(ingestData.uiProfile.pinnedActions[0].label, '📰 NZZ bereit');

    const listRes = await fetch(`http://127.0.0.1:${port}/papers`, { headers });
    const listData = await listRes.json();
    assert.equal(listData.papers.length, 1);
    assert.match(listData.digest, /Titelgeschichte aus Zürich/);

    const delRes = await fetch(`http://127.0.0.1:${port}/papers/nzz`, { method: 'DELETE', headers });
    const delData = await delRes.json();
    assert.equal(delData.removed, true);
    assert.equal(delData.uiProfile.pinnedActions.length, 0);
  } finally {
    await api.stop();
  }
});
