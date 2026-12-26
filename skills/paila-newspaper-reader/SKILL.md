---
name: paila-newspaper-reader
description: Read and discuss ingested newspapers (NZZ, Der Bund PDFs) alongside live 20 Minuten and Der Bund (free) news in calm, voice-guided chunks.
---
# PAILA Newspaper Reader

1. **Check available papers**: Read `~/.paila/state/reading-context.md` and list `~/.paila/state/papers/*.json` (or call `GET http://127.0.0.1:8780/papers`).
   - Full extracted text of PDF issues (e.g. NZZ, Der Bund) lives in `~/.paila/state/papers/<id>.txt`.
   - Online headlines for **20 Minuten** and **Der Bund (free)** live in `20min.json` and `derbund.json`; refresh them on demand with `POST http://127.0.0.1:8780/papers/refresh-news`.
2. **Overview first**: When asked what is in the paper, give a calm, plain-language overview of 4–6 main topics grouped by interest (e.g. Schweiz/Bern, Ausland, Kultur/Wirtschaft) and ask which article the user wants to hear.
3. **Chunked reading (Voice UX)**:
   - Never dump a whole newspaper article at once. Read **2 to 3 short paragraphs** at a time in clear, warm German without jargon.
   - After each chunk, gently pause and ask: *"Soll ich weiterlesen, etwas erklären oder zum nächsten Artikel wechseln?"*
   - Save progress after each chunk via `POST http://127.0.0.1:8780/papers/reading-state` (`{ paperId, articleIndex, chunkIndex }`) so *"Weiterlesen"*, *"Nächster Artikel"*, and *"Zurück"* work seamlessly.
4. **20 Minuten & Der Bund alongside**:
   - For **20 Minuten**, fetch the article URL directly if the user wants full text (free, no paywall).
   - For **Der Bund**, fetch free articles directly; if an article is marked `Abo+` / paywalled and no Der Bund PDF is loaded, calmly mention it is an Abo article and offer the free Bern summary or another article.
5. **Quiet readiness**: Never auto-speak or interrupt when a new paper arrives; only the quiet Simple-Face pill (`📰 NZZ bereit`) indicates availability.
