import { identityFrom } from './auth';
import { liveWorkId } from './bindings';
import { parseChapter } from './chapterparse';
import type { Env } from './env';
import { normalize } from './normalize';
import type { BindingWritePlan } from './trust';
import {
    evaluateBindingRate,
    ingestTelemetry,
    planBindingWrite,
    recordBindingRate,
} from './trust';
import { err, now, ok } from './util';

const MAX_FEEDS = 20;
const MAX_CHAPTERS_PER_FEED = 5000;
const MAX_NAME = 500;
const DIVERGENCE_MIN_FEED = 10;
const DIVERGENCE_THRESHOLD = 0.5;
/** Human-confirmed bindings (Find Provider picks) never record below
 *  this confidence — a user's explicit pick outranks a matcher ACCEPT. */
const USER_PICKED_FLOOR = 0.9;

interface FeedChapter {
    name?: string;
    url?: string;
    /** Source-reported upload time (epoch ms); merged rows keep the
     *  earliest contributing date. */
    date_upload?: number;
    /** Structured fields from server-side feeds (MangaDex/crawler) —
     *  bypass parseChapter when present. number may be null for
     *  unnumbered extras whose kind the feed asserts directly. */
    number?: number | null;
    volume?: number | null;
    part?: number | null;
    kind?: string;
}

interface CanonizeFeed {
    source_key?: string;
    tier?: string;
    /** Series-matcher provenance (13-01/13-02): feeds that cleared the
     * floor but not the margin arrive as tentative — they merge but
     * also write an identity_review row. */
    verified?: boolean;
    score?: number;
    /** Provider entry ref (manga URL / id on the source) — persisted to
     *  external_ids so the work→provider binding is durable. */
    provider_ref?: string;
    /** Who produced this feed — 'device_feed' (default), 'user_picked'
     *  (Find Provider sheet confirmation, 17-01), 'crawler',
     *  'mangadex_seed'. Stamped onto the external_ids binding. */
    provenance?: string;
    chapters?: FeedChapter[];
}

interface CanonizeRequest {
    work_id?: string;
    feeds?: CanonizeFeed[];
    /** Bundled mint telemetry (Phase 20) — observational provider_stats
     *  counters, never an input to lifecycle math. */
    telemetry?: unknown;
}

interface Entry {
    number: number | null;
    volume: number | null;
    part: number | null;
    kind: string;
    label: string;
    src: string;
    url: string | null;
    date: number | null;
}

function mergeKey(e: Entry): string {
    // Unnumbered specials merge only on identical normalized label —
    // "Extra 2" parses to extra/2 (numbered merge); a bare "Omake"
    // merges only with another "omake".
    const num = e.number ?? `L:${e.label}`;
    return `${e.kind}|${num}|${e.part ?? ''}`;
}

function sortKey(e: { number: number | null; part: number | null; volume: number | null; kind: string }): number {
    const base = e.number ?? (e.kind === 'prologue' ? -1 : 1e6);
    return base * 1000 + (e.part ?? 0) * 10 + Math.min(e.volume ?? 0, 9);
}

async function review(env: Env, kind: string, payload: unknown) {
    const json = JSON.stringify(payload);
    // Re-merges re-evaluate the full stored corpus — an already-known
    // issue shouldn't enqueue another identical review row.
    const { results } = await env.COMMENTS_DB.prepare(
        'SELECT 1 AS x FROM identity_review WHERE kind = ? AND payload = ? LIMIT 1',
    ).bind(kind, json).all();
    if (results.length > 0) return;
    await env.COMMENTS_DB.prepare(
        'INSERT INTO identity_review (kind, payload, created_at) VALUES (?,?,?)',
    ).bind(kind, json, now()).run();
}

/**
 * POST /v1/chapters/canonize — rebuild a work's canonical chapter
 * sequence from golden-source feeds. Body:
 *   { work_id, feeds: [{source_key, tier?, chapters: [{name, url?}]}] }
 * Parse each name; merge by (kind, number|label, part); ≥2 sources
 * → verified. Divergent feeds and kind conflicts go to identity_review.
 */
export async function handleCanonize(req: Request, env: Env): Promise<Response> {
    let body: CanonizeRequest;
    try {
        body = await req.json<CanonizeRequest>();
    } catch {
        return err(400, 'bad_json');
    }
    if (typeof body.work_id !== 'string' || !body.work_id) return err(400, 'bad_request');
    // Dead-id canonize targets redirect onto the merged live work.
    const workId = await liveWorkId(env, body.work_id);
    // Optional Bearer — identified devices attribute mints to their
    // device hash; unauthenticated canonize still writes the feed but
    // its binding lands provisional with NULL minter (invisible until
    // identified devices confirm it — the safe degrade, SD-6).
    const identity = await identityFrom(req, env);
    if (!Array.isArray(body.feeds) || body.feeds.length === 0 || body.feeds.length > MAX_FEEDS) {
        return err(400, 'bad_request');
    }
    for (const f of body.feeds) {
        if (typeof f.source_key !== 'string' || !f.source_key) return err(400, 'bad_request');
        if (!Array.isArray(f.chapters) || f.chapters.length > MAX_CHAPTERS_PER_FEED) {
            return err(400, 'bad_request');
        }
        if (f.provider_ref !== undefined &&
            (typeof f.provider_ref !== 'string' || f.provider_ref.length > 500)) {
            return err(400, 'bad_request');
        }
        if (f.provenance !== undefined &&
            (typeof f.provenance !== 'string' || f.provenance.length > 40)) {
            return err(400, 'bad_request');
        }
        for (const c of f.chapters) {
            if (typeof c.name !== 'string' || c.name.length > MAX_NAME) return err(400, 'bad_request');
            if (c.date_upload !== undefined &&
                (typeof c.date_upload !== 'number' || !Number.isFinite(c.date_upload))) {
                return err(400, 'bad_request');
            }
            for (const k of ['number', 'volume', 'part'] as const) {
                const v = c[k];
                if (v !== undefined && v !== null &&
                    (typeof v !== 'number' || !Number.isFinite(v))) {
                    return err(400, 'bad_request');
                }
            }
        }
    }

    // Mint rate gate (SD-17): an identified canonize carrying
    // provider_refs is a device-attributed mint burst — D1
    // window-counted via binding_rate_log. Unauthenticated canonize
    // can't be device-capped; it dead-writes provisionally and the CF
    // dashboard rule is the cost ceiling.
    if (identity != null && body.feeds.some(
        (f) => typeof f.provider_ref === 'string' && f.provider_ref,
    )) {
        const rate = await evaluateBindingRate(env, identity, 'mint');
        if (!rate.ok) return err(429, rate.rule);
        await recordBindingRate(env, identity.device_hash, 'mint');
    }

    // Persist each feed (latest-wins per source_key) then remerge the
    // work's full stored corpus — feeds are durable inputs, and
    // canonical_chapters is their materialized view. A feed whose
    // provider_ref minted a non-confirmed binding persists pending=1 —
    // withheld from the shared merge until solidification (SD-1).
    const ts0 = now();
    const writes: D1PreparedStatement[] = [];
    const refConflicts: Array<{ provider: string; ref: string; existing: string }> = [];
    const bindingPlans: BindingWritePlan[] = [];
    for (const f of body.feeds) {
        const src = f.source_key as string;
        // The lifecycle decision precedes the feed write — the binding's
        // status decides whether this feed's content joins shared canon
        // now or stays pending (SD-10).
        let pending = 0;
        if (typeof f.provider_ref === 'string' && f.provider_ref) {
            // 'crawler' provenance is a privileged claim — it says
            // "a managed host vouches for this binding". Require the
            // shared key; unauthenticated claims degrade to
            // 'device_feed' rather than reject the feed itself.
            const wantsCrawler = f.provenance === 'crawler';
            const authed = !!env.CRAWLER_KEY &&
                req.headers.get('x-crawler-key') === env.CRAWLER_KEY;
            const provenance = wantsCrawler && !authed
                ? 'device_feed'
                : (f.provenance ?? 'device_feed');
            // 'user_picked' = a human confirmed this result IS the work
            // in the Find Provider sheet (17-01). The confirmation is
            // the signal, not the sender — no auth, but verified=true is
            // required and the floor outranks a bare matcher ACCEPT.
            const confidence = provenance === 'user_picked' && f.verified === true
                ? Math.max(typeof f.score === 'number' ? f.score : 0, USER_PICKED_FLOOR)
                : (typeof f.score === 'number' ? f.score : null);
            const plan = await planBindingWrite(env, {
                provider: src, ref: f.provider_ref, workId,
                confidence, provenance,
                deviceHash: identity?.device_hash ?? null, ts: ts0,
            });
            if (plan.conflict) {
                refConflicts.push({
                    provider: src, ref: f.provider_ref, existing: plan.conflict,
                });
            } else {
                writes.push(...plan.writes);
                bindingPlans.push(plan);
                pending = plan.pendingFeed ? 1 : 0;
            }
        }
        // An empty chapter list is a fetch artifact (the collector's
        // getChapterList threw → chapters=[]) — never let it REPLACE a
        // stored feed, or one transient extension failure wipes that
        // carrier's contribution to canon. The binding write above still
        // runs; only the feed row is skipped.
        if (Array.isArray(f.chapters) && f.chapters.length > 0) {
            writes.push(env.COMMENTS_DB.prepare(
                `REPLACE INTO canonical_feeds
                 (work_id, source_key, feed_json, verified, score, received_at,
                  pending, submitter_device_hash)
                 VALUES (?,?,?,?,?,?,?,?)`,
            ).bind(
                workId, src, JSON.stringify(f.chapters),
                f.verified === true ? 1 : 0, f.score ?? null, ts0,
                pending, identity?.device_hash ?? null,
            ));
        }
    }
    // D1 rejects an empty batch — a request of only empty, unbound feeds
    // has nothing to write.
    if (writes.length > 0) await env.COMMENTS_DB.batch(writes);
    // Post-batch lifecycle effects — the just-queued confirm rows are
    // now visible to the ledger (SD-10), and a solidify clears pending
    // so THIS request's remerge publishes the feed into canon.
    const solidified: string[] = [];
    for (const plan of bindingPlans) {
        for (const fx of plan.post) await fx();
        if (plan.solidified) solidified.push(plan.ref);
    }
    if (refConflicts.length > 0) {
        await review(env, 'provider_ref_conflict', {
            work_id: workId, conflicts: refConflicts,
        });
    }

    // Tentative feeds (SeriesMatcher floor-without-margin) merge into
    // the sequence but flag for review — an ambiguous identity should
    // never silently contribute structure.
    const tentative = body.feeds.filter((f) => f.verified === false);
    if (tentative.length > 0) {
        await review(env, 'chapter_feed_tentative', {
            work_id: workId,
            feeds: tentative.map((f) => ({ source_key: f.source_key, score: f.score })),
        });
    }

    // Bundled mint telemetry — observational counters only (locked:
    // zero new per-event requests); malformed/over-cap payloads clamp
    // out inside and can never fail the canonize.
    await ingestTelemetry(env, body.telemetry);

    const summary = await remergeChapters(env, workId);
    return ok({
        work_id: workId,
        ...summary,
        solidified,
    });
}

/** Stored feed row → the shape the merge loop consumes. */
export interface StoredFeed {
    source_key: string;
    chapters: FeedChapter[];
}

/** A merged canonical row — what remergeChapters persists and the
 *  pending-feed overlay shapes into the GET DTO. */
interface MergedChapter {
    number: number | null;
    part: number | null;
    volume: number | null;
    kind: string;
    label: string;
    confidence: string;
    sources: string[];
    refs: Record<string, string>;
    dateUpload: number | null;
}

interface ChapterCorpus {
    merged: MergedChapter[];
    skipped: number;
    /** Same-number+part groups carrying >1 kind — the review count. */
    conflicts: number;
    /** Substantive feeds whose numbers are <50% corroborated. */
    divergent: string[];
    /** Feeds with ≥DIVERGENCE_MIN_FEED parsed numbers — the divergence
     *  review's `> 1` gate operand. */
    substantive: number;
}

/**
 * The pure merge core of remergeChapters — parse → group → flag →
 * order over an arbitrary feed set. No reads, no writes: the persist
 * wrapper owns reviews and the canonical_chapters rewrite; the pending
 * overlay reuses it to answer a minter's GET in memory (SD-2).
 */
export function mergeChapterCorpus(feeds: StoredFeed[]): ChapterCorpus {
    const entries: Entry[] = [];
    const feedNums = new Map<string, Set<number>>();
    let skipped = 0;
    for (const f of feeds) {
        const src = f.source_key;
        const nums = new Set<number>();
        for (const c of f.chapters ?? []) {
            const structured = c.number !== undefined;
            const p = structured
                ? {
                    number: c.number ?? null,
                    volume: c.volume ?? null,
                    part: c.part ?? null,
                    kind: c.kind ?? (c.number == null ? 'extra' : 'chapter'),
                }
                : parseChapter(c.name as string);
            if (p.kind === 'unknown' || p.kind === 'notice') {
                skipped++;
                continue;
            }
            if (p.number !== null) nums.add(p.number);
            entries.push({
                number: p.number,
                volume: p.volume,
                part: p.part,
                kind: p.kind,
                label: p.number === null ? normalize(c.name as string) : (c.name as string).trim(),
                src,
                url: typeof c.url === 'string' ? c.url : null,
                date: typeof c.date_upload === 'number' && c.date_upload > 0 ? c.date_upload : null,
            });
        }
        feedNums.set(src, nums);
    }

    const groups = new Map<string, Entry[]>();
    for (const e of entries) {
        const k = mergeKey(e);
        const g = groups.get(k);
        if (g) g.push(e);
        else groups.set(k, [e]);
    }

    // Kind conflict: same number+part under different kinds ("Ch. 30" vs
    // "Ch. 30 Omake") — keep both, flag for review.
    const byNum = new Map<string, Set<string>>();
    for (const [k, g] of groups) {
        const first = g[0];
        if (first.number === null) continue;
        const nk = `${first.number}|${first.part ?? ''}`;
        const kinds = byNum.get(nk) ?? new Set();
        kinds.add(first.kind);
        byNum.set(nk, kinds);
    }
    const conflicts = [...byNum.values()].filter((s) => s.size > 1).length;

    // Divergent feed: ≥10 parsed chapters with <50% corroboration.
    // Only substantive feeds (≥MIN themselves) count as corroborating
    // peers — an empty/licensed-removed feed (MangaDex) can't vouch for
    // anything and must not single-source-flag every real feed.
    const allNums = new Map<number, Set<string>>();
    const substantive = new Set<string>();
    for (const [src, nums] of feedNums) {
        if (nums.size < DIVERGENCE_MIN_FEED) continue;
        substantive.add(src);
        for (const n of nums) {
            const s = allNums.get(n) ?? new Set();
            s.add(src);
            allNums.set(n, s);
        }
    }
    const divergent: string[] = [];
    for (const src of substantive) {
        const nums = feedNums.get(src) as Set<number>;
        const corroborated = [...nums].filter((n) => (allNums.get(n)?.size ?? 0) > 1).length;
        if (corroborated / nums.size < DIVERGENCE_THRESHOLD) divergent.push(src);
    }

    const merged = [...groups.values()].map((g) => {
        const sources = [...new Set(g.map((e) => e.src))];
        const refs: Record<string, string> = {};
        for (const e of g) if (e.url) refs[e.src] = e.url;
        // Earliest contributing upload date — the true publication time;
        // never the canonization time.
        const dates = g.map((e) => e.date).filter((d): d is number => d !== null);
        const rep = g[0];
        return {
            number: rep.number,
            part: rep.part,
            volume: rep.volume,
            kind: rep.kind,
            label: rep.label,
            confidence: sources.length >= 2 ? 'verified' : 'single',
            sources,
            refs,
            dateUpload: dates.length ? Math.min(...dates) : null,
        };
    });
    merged.sort((a, b) => sortKey(a) - sortKey(b));

    return {
        merged,
        skipped,
        conflicts,
        divergent,
        substantive: substantive.size,
    };
}

/**
 * Rebuild a work's canonical chapter sequence from its ENTIRE stored
 * feed corpus (canonical_feeds) — pending feeds stay withheld until
 * their binding solidifies (SD-1). Entries merge by (kind, number|label,
 * part); ≥2 sources → verified. Divergent feeds and kind conflicts go
 * to identity_review (deduped on identical payloads so re-merges don't
 * spam the queue).
 */
export async function remergeChapters(env: Env, workId: string): Promise<{
    count: number;
    verified: number;
    skipped: number;
    conflicts: number;
    divergent: string[];
}> {
    const { results: rows } = await env.COMMENTS_DB.prepare(
        `SELECT source_key, feed_json FROM canonical_feeds
         WHERE work_id = ? AND pending = 0`,
    ).bind(workId).all<{ source_key: string; feed_json: string }>();

    const feeds: StoredFeed[] = [];
    for (const r of rows) {
        try {
            feeds.push({ source_key: r.source_key, chapters: JSON.parse(r.feed_json) });
        } catch { /* corrupt feed row — skip, next canonize repairs */ }
    }

    const corpus = mergeChapterCorpus(feeds);
    if (corpus.conflicts > 0) {
        await review(env, 'chapter_kind_conflict', { work_id: workId, conflicts: corpus.conflicts });
    }
    if (corpus.divergent.length > 0 && corpus.substantive > 1) {
        await review(env, 'chapter_feed_divergent', { work_id: workId, divergent: corpus.divergent });
    }

    // Feeds exist but ALL parsed to nothing (unnumbered titles, every
    // chapter 'unknown'/'notice') — rewriting canon to empty would
    // destroy a previously-working sequence. Stale canon beats no
    // canon; the next parseable feed rewrites normally.
    if (corpus.merged.length === 0 && feeds.length > 0) {
        const existing = await env.COMMENTS_DB.prepare(
            'SELECT COUNT(*) AS n FROM canonical_chapters WHERE work_id = ?',
        ).bind(workId).first<{ n: number }>();
        if ((existing?.n ?? 0) > 0) {
            return {
                count: existing!.n,
                verified: 0,
                skipped: corpus.skipped,
                conflicts: corpus.conflicts,
                divergent: corpus.divergent,
            };
        }
    }

    const ts = now();
    const stmts = [
        env.COMMENTS_DB.prepare('DELETE FROM canonical_chapters WHERE work_id = ?').bind(workId),
        ...corpus.merged.map((m, i) =>
            env.COMMENTS_DB.prepare(
                `INSERT INTO canonical_chapters
                 (work_id, seq, number, part, volume, kind, label, confidence, sources_json, refs_json, date_upload, updated_at)
                 VALUES (?,?,?,?,?,?,?,?,?,?,?,?)`,
            ).bind(
                workId, i, m.number, m.part, m.volume, m.kind, m.label,
                m.confidence, JSON.stringify(m.sources), JSON.stringify(m.refs),
                m.dateUpload, ts,
            ),
        ),
    ];
    await env.COMMENTS_DB.batch(stmts);

    return {
        count: corpus.merged.length,
        verified: corpus.merged.filter((m) => m.confidence === 'verified').length,
        skipped: corpus.skipped,
        conflicts: corpus.conflicts,
        divergent: corpus.divergent,
    };
}

/** GET /v1/works/:id/chapters — the canonical sequence, empty list if
 *  never canonized. A Bearer whose pending feeds are withheld from
 *  canon (own submissions, or feeds on source_keys carrying the
 *  caller's provisional binding) gets the in-memory overlay merge —
 *  shared feeds ∪ caller-visible pending feeds, never persisted (SD-2). */
export async function handleGetChapters(
    req: Request,
    params: Record<string, string>,
    _url: URL,
    env: Env,
): Promise<Response> {
    const workId = await liveWorkId(env, params.id);
    const me = await identityFrom(req, env);
    if (me) {
        const { results: pending } = await env.COMMENTS_DB.prepare(
            `SELECT source_key, feed_json FROM canonical_feeds
             WHERE work_id = ? AND pending = 1
               AND (submitter_device_hash = ?
                    OR source_key IN (
                        SELECT provider FROM external_ids
                        WHERE miko_work_id = ? AND minter_device_hash = ?
                          AND status = 'provisional'))`,
        ).bind(workId, me.device_hash, workId, me.device_hash)
            .all<{ source_key: string; feed_json: string }>();
        if (pending.length > 0) {
            const { results: shared } = await env.COMMENTS_DB.prepare(
                `SELECT source_key, feed_json FROM canonical_feeds
                 WHERE work_id = ? AND pending = 0`,
            ).bind(workId).all<{ source_key: string; feed_json: string }>();
            const feeds: StoredFeed[] = [];
            for (const r of [...shared, ...pending]) {
                try {
                    feeds.push({ source_key: r.source_key, chapters: JSON.parse(r.feed_json) });
                } catch { /* corrupt feed row — skip */ }
            }
            const corpus = mergeChapterCorpus(feeds);
            return ok({
                work_id: workId,
                chapters: corpus.merged.map((m, i) => ({
                    seq: i,
                    number: m.number,
                    part: m.part,
                    volume: m.volume,
                    kind: m.kind,
                    label: m.label,
                    confidence: m.confidence,
                    sources: m.sources,
                    refs: m.refs,
                    date_upload: m.dateUpload,
                })),
            });
        }
    }
    const { results } = await env.COMMENTS_DB.prepare(
        `SELECT seq, number, part, volume, kind, label, confidence, sources_json, refs_json, date_upload
         FROM canonical_chapters WHERE work_id = ? ORDER BY seq`,
    ).bind(workId).all<{
        seq: number; number: number | null; part: number | null; volume: number | null;
        kind: string; label: string; confidence: string; sources_json: string; refs_json: string;
        date_upload: number | null;
    }>();
    return ok({
        work_id: workId,
        chapters: results.map((r) => ({
            seq: r.seq,
            number: r.number,
            part: r.part,
            volume: r.volume,
            kind: r.kind,
            label: r.label,
            confidence: r.confidence,
            sources: JSON.parse(r.sources_json) as string[],
            refs: JSON.parse(r.refs_json) as Record<string, string>,
            date_upload: r.date_upload,
        })),
    });
}
