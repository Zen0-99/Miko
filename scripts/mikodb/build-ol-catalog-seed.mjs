#!/usr/bin/env node
// build-ol-catalog-seed.mjs — English-first OpenLibrary book chart → chunked D1 seed SQL
//
// Run:  node build-ol-catalog-seed.mjs [outDir]        (default seed-ol/)
//
// Harvests OpenLibrary search ranked by reading-log activity
// (`sort=readinglog`, same upstream signal the app's OpenLibraryTrending
// client reads) and emits <outDir>/seed-ol-001.sql … sized for
// `npx wrangler d1 execute miko-comments --remote --file=`:
//   UPDATE works_cache SET popularity=NULL — clears stale chart ranks on
//                                   previously seeded book rows (first
//                                   file only); dropped entries fall
//                                   behind every ranked row
//   INSERT OR IGNORE works_cache  — mk:ol:<workKey> rows, medium='books',
//                                   type='book'
//   UPDATE works_cache popularity — rank is reapplied per row because
//                                   INSERT OR IGNORE can't rewrite it
//   INSERT works_titles           — canonical title pick (guarded WHERE
//                                   NOT EXISTS — no unique constraint)
//   INSERT OR IGNORE external_ids — ('openlibrary', workKey) +
//                                   ('isbn', <normalized>) per doc
//
// Why: the books pill's Top-N chart must live in MikoDB so Discovery
// renders it whether or not any book extension is installed — the
// app's live OL path is a fallback, not the catalog.
//
// Chart composition (the old raw-trending seed surfaced self-help and
// non-English titles): `language:eng` scopes to works with an English
// edition; `subject:fiction` splits the harvest into a fiction-majority
// blend — FICTION_TAKE fiction rows interleaved with NONFICTION_TAKE
// nonfiction rows every BLEND stride. Works whose work-title is entirely
// non-Latin script get an English-edition title fetch — the chart should
// render titles English readers recognize.

import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const ROWS_PER_FILE = 500;
const TOP_N = 500;
const FICTION_TAKE = 400;
const NONFICTION_TAKE = TOP_N - FICTION_TAKE;
const PAGE_LIMIT = 100;
const BASE = 'https://openlibrary.org';
const COVER_BASE = 'https://covers.openlibrary.org/b/id';
const USER_AGENT = 'MikoDB-Seed/1.0 (catalog seed; contact: github)';
// English-edition title lookups only for titles with no Latin letters —
// Latin-script foreign originals ("O Alquimista") stay as-is.
const NON_LATIN_TITLE = /^[^\p{Script=Latin}]*\p{Script=Han}|^[^\p{Script=Latin}]*[\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Cyrillic}\p{Script=Greek}\p{Script=Hangul}]/u;

const isMain = process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
const [,, outDir = 'seed-ol'] = process.argv;

// ---- TitleNormalizer twin (keep in sync with TitleNormalizer.kt /
// worker/src/normalize.ts + build-mb-catalog-seed.mjs) ----
const NONWORD = /[^\p{L}\p{N}\s]/gu;
const SPACES = /\s+/g;
export function normalize(t) {
    if (!t) return '';
    return t.normalize('NFKC').toLowerCase().replace(NONWORD, ' ').replace(SPACES, ' ').trim();
}

const sql = (s) => `'${String(s).replace(/'/g, "''")}'`;
const sqlOrNull = (s) => (s == null || s === '' ? 'NULL' : sql(s));
const numOrNull = (n) => (n == null || !Number.isFinite(Number(n)) ? 'NULL' : String(Number(n)));

const WORK_KEY = /^\/works\/(OL\d+W)$/;
const normalizeIsbn = (s) => (s || '').replace(/[^0-9Xx]/g, '').toUpperCase();
const isValidIsbn = (s) => /^\d{10}$|^\d{13}$/.test(s) || /^[0-9]{9}[0-9X]$/.test(s);

const SEARCH_FIELDS = 'key,title,author_name,cover_i,first_publish_year,isbn,subject_facet';

async function searchPage(q, page) {
    const url = `${BASE}/search.json?q=${encodeURIComponent(q)}&sort=readinglog` +
        `&limit=${PAGE_LIMIT}&page=${page}&fields=${SEARCH_FIELDS}`;
    const res = await fetch(url, { headers: { 'User-Agent': USER_AGENT } });
    if (!res.ok) throw new Error(`search page ${page} (${q}): HTTP ${res.status}`);
    const body = await res.json();
    return Array.isArray(body.docs) ? body.docs : [];
}

/** Harvest up to `take` ranked docs for a query, deduped on work key. */
async function harvest(q, take, seen) {
    const out = [];
    for (let page = 1; out.length < take && page <= 12; page++) {
        const docs = await searchPage(q, page);
        if (docs.length === 0) break;
        for (const d of docs) {
            const key = typeof d.key === 'string' ? WORK_KEY.exec(d.key)?.[1] : null;
            if (key && d.title && !seen.has(key)) {
                seen.set(key, true);
                out.push(d);
                if (out.length >= take) break;
            }
        }
    }
    return out;
}

/** English-edition title for a work whose display title is non-Latin. */
async function englishEditionTitle(workKey) {
    try {
        const res = await fetch(
            `${BASE}/works/${workKey}/editions.json?limit=50`,
            { headers: { 'User-Agent': USER_AGENT } },
        );
        if (!res.ok) return null;
        const body = await res.json();
        const entries = Array.isArray(body.entries) ? body.entries : [];
        const eng = entries.find((e) =>
            Array.isArray(e.languages) &&
            e.languages.some((l) => l?.key === '/languages/eng') &&
            typeof e.title === 'string' && e.title.trim() !== '',
        );
        return eng?.title ?? null;
    } catch {
        return null;
    }
}

async function build() {
    const seen = new Map(); // workKey -> true (cross-list dedupe)
    const fiction = await harvest('language:eng subject:fiction', FICTION_TAKE, seen);
    const nonfiction = await harvest('language:eng NOT subject:fiction', NONFICTION_TAKE, seen);
    console.log(`harvested: ${fiction.length} fiction, ${nonfiction.length} nonfiction`);

    // Blend: 4 fiction : 1 nonfiction — the chart reads English-first
    // fiction without shutting nonfiction out entirely.
    const merged = [];
    let fi = 0, ni = 0;
    while (merged.length < TOP_N && (fi < fiction.length || ni < nonfiction.length)) {
        for (let k = 0; k < 4 && fi < fiction.length && merged.length < TOP_N; k++) {
            merged.push(fiction[fi++]);
        }
        if (ni < nonfiction.length && merged.length < TOP_N) merged.push(nonfiction[ni++]);
        if (fi >= fiction.length && ni < nonfiction.length) {
            merged.push(nonfiction[ni++]);
        } else if (ni >= nonfiction.length && fi < fiction.length) {
            merged.push(fiction[fi++]);
        }
    }

    fs.mkdirSync(outDir, { recursive: true });
    const fetchedAt = Date.now();
    let works = 0, titles = 0, extIds = 0, fileNo = 0, inFile = 0, titleFixed = 0;
    let fh = null;
    const openFile = () => {
        fileNo += 1;
        fh = fs.createWriteStream(path.join(outDir, `seed-ol-${String(fileNo).padStart(3, '0')}.sql`));
        // No BEGIN/COMMIT — `wrangler d1 execute --remote --file=` rejects
        // raw transaction statements; every statement below is idempotent.
        if (fileNo === 1) {
            // Stale seeded ranks must clear before the new chart lands —
            // INSERT OR IGNORE can't rewrite them and NULLs sort last.
            fh.write("UPDATE works_cache SET popularity = NULL WHERE medium = 'books' AND type = 'book' AND popularity IS NOT NULL;\n");
        }
    };
    const closeFile = async () => {
        await new Promise((res, rej) => { fh.once('error', rej); fh.end(res); });
    };
    const w = (line) => { fh.write(line + '\n'); };

    let rank = 0;
    for (const d of merged) {
        const workKey = WORK_KEY.exec(d.key)?.[1];
        if (!workKey) continue;
        if (inFile === 0) openFile();
        rank += 1;
        const workId = `mk:ol:${workKey}`;
        let title = String(d.title);
        if (NON_LATIN_TITLE.test(title)) {
            const engTitle = await englishEditionTitle(workKey);
            if (engTitle) {
                title = engTitle;
                titleFixed++;
            }
        }
        const norm = normalize(title);
        const author = Array.isArray(d.author_name) && d.author_name.length ? String(d.author_name[0]) : null;
        const cover = Number.isFinite(d.cover_i) ? `${COVER_BASE}/${d.cover_i}-M.jpg` : null;
        const isbns = Array.isArray(d.isbn) ? d.isbn.map(normalizeIsbn).filter(isValidIsbn) : [];

        // popularity = chart rank (lower = more popular) so the
        // worker's `popularity IS NULL, popularity ASC` sort reproduces
        // chart order. rating stays NULL — search docs don't carry it.
        w(`INSERT OR IGNORE INTO works_cache (miko_work_id, type, title, romanized_title, native_title, normalized_title, year, total_chapters, author, provider_links, medium, nsfw, content_rating, rating, popularity, cover_url, genres, fetched_at) VALUES (${sql(workId)}, 'book', ${sql(title)}, NULL, NULL, ${sql(norm)}, ${numOrNull(d.first_publish_year)}, NULL, ${sqlOrNull(author)}, '[]', 'books', 0, NULL, NULL, ${rank}, ${sqlOrNull(cover)}, NULL, ${fetchedAt});`);
        w(`UPDATE works_cache SET popularity = ${rank} WHERE miko_work_id = ${sql(workId)};`);
        works++;
        if (norm) {
            w(`INSERT INTO works_titles (miko_work_id, title, lang, normalized) SELECT ${sql(workId)}, ${sql(title)}, NULL, ${sql(norm)} WHERE NOT EXISTS (SELECT 1 FROM works_titles t WHERE t.miko_work_id = ${sql(workId)} AND t.normalized = ${sql(norm)});`);
            titles++;
        }
        w(`INSERT OR IGNORE INTO external_ids (provider, external_id, miko_work_id) VALUES ('openlibrary', ${sql(workKey)}, ${sql(workId)});`);
        extIds++;
        // Same last-one-wins shape as resolve.ts persistBookWork — every
        // ISBN on the doc maps to this work.
        for (const isbn of isbns) {
            w(`INSERT OR IGNORE INTO external_ids (provider, external_id, miko_work_id) VALUES ('isbn', ${sql(isbn)}, ${sql(workId)});`);
            extIds++;
        }
        inFile++;
        if (inFile >= ROWS_PER_FILE) {
            await closeFile();
            inFile = 0;
        }
    }
    if (inFile > 0) await closeFile();
    console.log(JSON.stringify({ files: fileNo, works, titles, external_ids: extIds, eng_title_fixups: titleFixed }, null, 2));
}

if (isMain) build().catch((e) => { console.error(e); process.exit(1); });
