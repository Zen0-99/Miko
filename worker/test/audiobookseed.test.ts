import { env, SELF } from 'cloudflare:test';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { seedAudiobookChart } from '../src/audiobookseed';

// Audiobook top-500 seed (22-02): IA's librivoxaudio collection by
// all-time downloads → `mk:audio:ia:` works_cache rows ranked by
// popularity, so the Audiobooks discovery pill has the same shape as
// the other subtypes. M4B meta-collections never mint.
const realFetch = globalThis.fetch;
let docs: unknown[] = [];

function stubIa() {
    vi.stubGlobal('fetch', async (url: RequestInfo | URL, init?: RequestInit) => {
        const u = String(url);
        if (u.includes('archive.org/advancedsearch.php')) {
            return new Response(
                JSON.stringify({ response: { docs } }),
                { headers: { 'content-type': 'application/json' } },
            );
        }
        return realFetch(url, init);
    });
}

function doc(o: Partial<{
    identifier: string; title: string | string[]; creator: string | string[];
    year: number; downloads: number; subject: string[];
}>) {
    return {
        identifier: o.identifier ?? 'x_librivox',
        title: o.title ?? 'X',
        creator: o.creator ?? 'Someone',
        year: o.year ?? 2000,
        downloads: o.downloads ?? 1,
        subject: o.subject ?? ['librivox', 'audiobook', 'fiction'],
    };
}

describe('audiobook seed — IA librivoxaudio chart', () => {
    afterEach(() => vi.unstubAllGlobals());

    it('mints mk:audio:ia: rows ranked by downloads order', async () => {
        docs = [
            doc({ identifier: 'war_librivox', title: 'The Art of War', creator: 'Sun Tzu' }),
            doc({ identifier: 'alice_librivox', title: 'Alice', creator: ['Carroll', 'X'] }),
        ];
        stubIa();
        const stats = await seedAudiobookChart(env);
        expect(stats.fetched).toBe(2);
        expect(stats.minted).toBe(2);

        const { results } = await env.COMMENTS_DB.prepare(
            `SELECT miko_work_id, type, medium, title, author, popularity, cover_url
             FROM works_cache ORDER BY popularity`,
        ).all<{
            miko_work_id: string; type: string; medium: string; title: string;
            author: string | null; popularity: number; cover_url: string;
        }>();
        expect(results.map((r) => r.miko_work_id)).toEqual([
            'mk:audio:ia:war_librivox', 'mk:audio:ia:alice_librivox',
        ]);
        expect(results[0].type).toBe('audiobook');
        expect(results[0].medium).toBe('books');
        expect(results[0].author).toBe('Sun Tzu');
        expect(results[0].cover_url).toContain('archive.org/services/img/war_librivox');
    });

    it('writes ia external_ids + provider_links provenance', async () => {
        docs = [doc({ identifier: 'war_librivox', title: 'The Art of War' })];
        stubIa();
        await seedAudiobookChart(env);

        const ext = await env.COMMENTS_DB.prepare(
            `SELECT external_id, provenance FROM external_ids WHERE provider='ia'`,
        ).all<{ external_id: string; provenance: string }>();
        expect(ext.results).toEqual([
            { external_id: 'war_librivox', provenance: 'ia_chart' },
        ]);

        const links = await env.COMMENTS_DB.prepare(
            `SELECT provider_links FROM works_cache WHERE miko_work_id='mk:audio:ia:war_librivox'`,
        ).first<{ provider_links: string }>();
        expect(links!.provider_links).toContain('"ia"');
        expect(links!.provider_links).toContain('archive.org/details/war_librivox');
    });

    it('skips M4B meta-collections and meta subjects', async () => {
        docs = [
            doc({ identifier: 'LibrivoxM4bCollectionAudiobooksMain', title: 'M4B Main' }),
            doc({ identifier: 'real_librivox', title: 'Real Book', subject: ['librivox', 'M4B', 'mystery'] }),
        ];
        stubIa();
        await seedAudiobookChart(env);

        const { results } = await env.COMMENTS_DB.prepare(
            `SELECT miko_work_id, genres FROM works_cache`,
        ).all<{ miko_work_id: string; genres: string | null }>();
        expect(results).toHaveLength(1);
        expect(results[0].miko_work_id).toBe('mk:audio:ia:real_librivox');
        // 'librivox'/'M4B' platform tags stripped; real subjects kept.
        expect(results[0].genres).toBe('["mystery"]');
    });

    it('a total outage writes nothing (never drains the chart)', async () => {
        docs = [];
        stubIa();
        const stats = await seedAudiobookChart(env);
        expect(stats.fetched).toBe(0);
        const { results } = await env.COMMENTS_DB.prepare(
            `SELECT * FROM works_cache WHERE type='audiobook'`,
        ).all();
        expect(results).toHaveLength(0);
    });

    it('seeded rows serve browse sort=popularity under books/audiobook', async () => {
        docs = [
            doc({ identifier: 'b_librivox', title: 'B Book' }),
            doc({ identifier: 'a_librivox', title: 'A Book' }),
        ];
        stubIa();
        await seedAudiobookChart(env);

        const res = await SELF.fetch(
            'http://test/v1/works/browse?medium=books&kind=audiobook&sort=popularity',
        );
        const body = await res.json<{ works: Array<{ miko_work_id: string; kind: string }> }>();
        expect(body.works.map((w) => w.miko_work_id)).toEqual([
            'mk:audio:ia:b_librivox', 'mk:audio:ia:a_librivox',
        ]);
        expect(body.works[0].kind).toBe('audiobook');
    });

    it('refresh route is crawler-key gated', async () => {
        const unauth = await SELF.fetch('http://test/v1/charts/audiobook/refresh', { method: 'POST' });
        expect(unauth.status).toBe(403);
    });
});
