import type { Env } from './env';
import { normalize } from './normalize';
import { now } from './util';

// Audiobook top-chart seed — the Internet Archive's `librivoxaudio`
// collection ranked by all-time downloads, minted as
// `mk:audio:ia:{identifier}` works_cache rows (type='audiobook',
// medium='books') so the Audiobooks discovery pill has a ranked top-500
// like the other subtypes. IA identifiers are the app's `ia` provider
// vocabulary, so a seeded work id matches the mint a user-produced IA
// binding would resolve to — the binding is durable across devices.
//
// Rank lands in works_cache.popularity directly (no works_charts row):
// the popularity sort already orders `popularity ASC` below any chart
// join, and books has no platform chart to compete with.
//
// https://archive.org/developers/advancedsearch.php
const IA_SEARCH = 'https://archive.org/advancedsearch.php';
const CHART_SIZE = 500;
const BIND_CHUNK = 80;

/** Meta-collection identifiers — the giant single-file repacks that
 *  outrank every actual book on downloads. */
const M4B_META = /m4b/i;

/** Subject tags that describe the platform, not the work — stripped
 *  before the rest land in works_cache.genres. */
const META_SUBJECTS = new Set([
    'librivox', 'audiobook', 'audiobooks', 'm4b', 'ipods',
    'librivox volunteers', 'audio books', 'free audiobooks',
]);

/** IA `fl[]` fields come back scalar-or-array depending on the doc. */
function iaText(v: string | string[] | undefined): string | null {
    if (v == null) return null;
    const s = Array.isArray(v) ? v[0] : v;
    const t = s?.trim();
    return t ? t : null;
}

function iaTextAll(v: string | string[] | undefined): string[] {
    if (v == null) return [];
    return (Array.isArray(v) ? v : [v]).map((s) => s.trim()).filter(Boolean);
}

interface IaDoc {
    identifier: string;
    title?: string | string[];
    creator?: string | string[];
    year?: number | string;
    downloads?: number;
    subject?: string | string[];
}

export interface AudioSeedStats {
    fetched: number;
    minted: number;
    updated: number;
}

/**
 * Pull the IA top-downloads board and upsert `mk:audio:ia:` rows.
 * Refuses to shrink on a fetch outage — an empty/zero-doc response
 * writes nothing rather than draining the chart.
 */
export async function seedAudiobookChart(env: Env): Promise<AudioSeedStats> {
    const q = encodeURIComponent('collection:librivoxaudio');
    const url = `${IA_SEARCH}?q=${q}` +
        '&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=year&fl[]=downloads&fl[]=subject' +
        `&sort[]=downloads+desc&rows=${CHART_SIZE}&page=1&output=json`;
    const res = await fetch(url, {
        headers: { 'User-Agent': 'miko-comments/1.0 (+https://miko.dev)' },
    });
    if (!res.ok) throw new Error(`ia search ${res.status}`);
    const body = await res.json<{ response?: { docs?: IaDoc[] } }>();
    const docs = body.response?.docs ?? [];
    if (docs.length === 0) return { fetched: 0, minted: 0, updated: 0 };

    const ts = now();
    const stmts: D1PreparedStatement[] = [];
    let minted = 0;
    let updated = 0;
    docs.forEach((d, i) => {
        const title = iaText(d.title);
        // M4B mega-items are repackaged whole-collection metadata rows
        // (e.g. 'LibrivoxM4bCollectionAudiobooksMain'), not books —
        // they'd top the downloads board on size alone.
        if (!d.identifier || !title || M4B_META.test(d.identifier)) return;
        const workId = `mk:audio:ia:${d.identifier}`;
        const author = iaTextAll(d.creator).join(', ') || null;
        const year = typeof d.year === 'number' ? d.year
            : Number.parseInt(String(d.year ?? ''), 10) || null;
        const subjects = iaTextAll(d.subject)
            .filter((s) => !META_SUBJECTS.has(s.toLowerCase()))
            .slice(0, 12);
        const cover = `https://archive.org/services/img/${d.identifier}`;
        const itemUrl = `https://archive.org/details/${d.identifier}`;
        const rank = i + 1;
        minted++;

        stmts.push(
            env.COMMENTS_DB.prepare(
                `INSERT INTO works_cache
                 (miko_work_id, type, title, romanized_title, native_title,
                  normalized_title, year, total_chapters, author, provider_links,
                  medium, nsfw, content_rating, cover_url, popularity, genres,
                  fetched_at)
                 VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                 ON CONFLICT(miko_work_id) DO UPDATE SET
                   fetched_at = excluded.fetched_at,
                   popularity = excluded.popularity,
                   cover_url = COALESCE(works_cache.cover_url, excluded.cover_url),
                   author = COALESCE(works_cache.author, excluded.author),
                   year = COALESCE(works_cache.year, excluded.year),
                   genres = COALESCE(works_cache.genres, excluded.genres)`,
            ).bind(
                workId, 'audiobook', title, null, null, normalize(title),
                year, null, author, '[]',
                'books', 0, null, cover, rank,
                subjects.length ? JSON.stringify(subjects) : null,
                ts,
            ),
            env.COMMENTS_DB.prepare(
                'INSERT OR IGNORE INTO works_titles (miko_work_id, title, lang, normalized) VALUES (?,?,?,?)',
            ).bind(workId, title, null, normalize(title)),
            env.COMMENTS_DB.prepare(
                `INSERT INTO external_ids
                 (provider, external_id, miko_work_id, confidence, provenance, last_seen_at)
                 VALUES ('ia', ?, ?, 1.0, 'ia_chart', ?)
                 ON CONFLICT(provider, external_id) DO UPDATE SET
                    miko_work_id = excluded.miko_work_id,
                    last_seen_at = excluded.last_seen_at`,
            ).bind(d.identifier, workId, ts),
            env.COMMENTS_DB.prepare(
                `UPDATE works_cache SET provider_links = json_insert(
                     provider_links, '$[#]',
                     json_object('provider', 'ia', 'external_id', ?, 'url', ?))
                 WHERE miko_work_id = ? AND provider_links NOT LIKE '%"ia"%'`,
            ).bind(d.identifier, itemUrl, workId),
        );
        updated++;
    });
    for (let i = 0; i < stmts.length; i += BIND_CHUNK) {
        await env.COMMENTS_DB.batch(stmts.slice(i, i + BIND_CHUNK));
    }
    return { fetched: docs.length, minted, updated };
}
