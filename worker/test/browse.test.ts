import { env, SELF } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';

// /v1/works/browse — ranked catalog slices over works_cache (Phase 15
// Discovery tab). Tests are storage-isolated; each seeds its own rows.
async function browse(qs: string): Promise<Response> {
    return SELF.fetch(`http://test/v1/works/browse${qs}`);
}

interface BrowseWork {
    miko_work_id: string;
    kind: string | null;
    title: string;
    author: string | null;
    cover_url: string | null;
    rating: number | null;
    popularity: number | null;
    year: number | null;
    nsfw: boolean;
    genres: string[];
}

async function seedWork(w: {
    id: string;
    type: string | null;
    medium: string;
    title: string;
    author?: string | null;
    rating?: number | null;
    popularity?: number | null;
    year?: number | null;
    nsfw?: number;
    cover_url?: string | null;
    genres?: string | null;
}) {
    await env.COMMENTS_DB.prepare(
        `INSERT INTO works_cache
         (miko_work_id, type, medium, nsfw, title, normalized_title, year,
          rating, popularity, cover_url, author, genres, provider_links, fetched_at)
         VALUES (?,?,?,?,?,?,?,?,?,?,?,?, '[]', 0)`,
    )
        .bind(
            w.id, w.type, w.medium, w.nsfw ?? 0, w.title,
            w.title.toLowerCase(), w.year ?? null, w.rating ?? null,
            w.popularity ?? null, w.cover_url ?? null,
            w.author ?? null, w.genres ?? null,
        )
        .run();
}

async function ids(res: Response): Promise<string[]> {
    const body = await res.json<{ works: BrowseWork[] }>();
    return body.works.map((w) => w.miko_work_id);
}

describe('works/browse — params', () => {
    it('rejects unknown or missing medium', async () => {
        for (const qs of ['?medium=bogus', '?medium=anime', '?medium=novel', '']) {
            const res = await browse(qs);
            expect(res.status, qs).toBe(400);
            expect(await res.json()).toMatchObject({ error: 'bad_medium' });
        }
    });

    it('rejects unknown sort', async () => {
        const res = await browse('?medium=manga&sort=bogus');
        expect(res.status).toBe(400);
        expect(await res.json()).toMatchObject({ error: 'bad_sort' });
    });

    it('an empty catalog returns an empty page, not an error', async () => {
        const res = await browse('?medium=shows');
        expect(res.status).toBe(200);
        const body = await res.json<{ works: unknown[]; page: number; has_more: boolean }>();
        expect(body).toEqual({ works: [], page: 1, has_more: false });
    });
});

describe('works/browse — sorting', () => {
    it('sort=rating orders DESC with NULLs last', async () => {
        await seedWork({ id: 'mk:mb:r2', type: 'manga', medium: 'manga', title: 'Mid', rating: 70 });
        await seedWork({ id: 'mk:mb:r3', type: 'manga', medium: 'manga', title: 'Unrated' });
        await seedWork({ id: 'mk:mb:r1', type: 'manga', medium: 'manga', title: 'Top', rating: 90 });
        const res = await browse('?medium=manga&sort=rating');
        expect(res.status).toBe(200);
        expect(await ids(res)).toEqual(['mk:mb:r1', 'mk:mb:r2', 'mk:mb:r3']);
    });

    it('sort=popularity orders rank ASC with NULLs last', async () => {
        await seedWork({ id: 'mk:mb:p2', type: 'manga', medium: 'manga', title: 'B', popularity: 40 });
        await seedWork({ id: 'mk:mb:p3', type: 'manga', medium: 'manga', title: 'Unranked' });
        await seedWork({ id: 'mk:mb:p1', type: 'manga', medium: 'manga', title: 'A', popularity: 3 });
        const res = await browse('?medium=manga&sort=popularity');
        expect(await ids(res)).toEqual(['mk:mb:p1', 'mk:mb:p2', 'mk:mb:p3']);
    });

    it('absent sort defaults to popularity', async () => {
        await seedWork({ id: 'mk:mb:d2', type: 'manga', medium: 'manga', title: 'B', popularity: 40, rating: 99 });
        await seedWork({ id: 'mk:mb:d1', type: 'manga', medium: 'manga', title: 'A', popularity: 3, rating: 10 });
        const res = await browse('?medium=manga');
        expect(await ids(res)).toEqual(['mk:mb:d1', 'mk:mb:d2']);
    });

    it('sort=newest orders year DESC with NULLs last', async () => {
        await seedWork({ id: 'mk:mb:y2', type: 'manga', medium: 'manga', title: 'Old', year: 1999 });
        await seedWork({ id: 'mk:mb:y3', type: 'manga', medium: 'manga', title: 'Undated' });
        await seedWork({ id: 'mk:mb:y1', type: 'manga', medium: 'manga', title: 'New', year: 2024 });
        const res = await browse('?medium=manga&sort=newest');
        expect(await ids(res)).toEqual(['mk:mb:y1', 'mk:mb:y2', 'mk:mb:y3']);
    });
});

describe('works/browse — filters', () => {
    it('comma-separated kind list narrows within the carrier', async () => {
        await seedWork({ id: 'mk:mb:k1', type: 'manga', medium: 'manga', title: 'M', popularity: 1 });
        await seedWork({ id: 'mk:mb:k2', type: 'manhwa', medium: 'manga', title: 'H', popularity: 2 });
        await seedWork({ id: 'mk:mb:k3', type: 'manhua', medium: 'manga', title: 'C', popularity: 3 });
        const res = await browse('?medium=manga&kind=manga,manhwa&sort=popularity');
        expect(await ids(res)).toEqual(['mk:mb:k1', 'mk:mb:k2']);
    });

    it('absent kind returns every kind under the carrier', async () => {
        await seedWork({ id: 'mk:mb:a1', type: 'manga', medium: 'manga', title: 'M', popularity: 1 });
        await seedWork({ id: 'mk:mb:a2', type: 'oel', medium: 'manga', title: 'O', popularity: 2 });
        await seedWork({ id: 'mk:mb:a3', type: 'webtoon', medium: 'manga', title: 'W', popularity: 3 });
        const res = await browse('?medium=manga&sort=popularity');
        expect((await ids(res)).sort()).toEqual(['mk:mb:a1', 'mk:mb:a2', 'mk:mb:a3']);
    });

    it('never crosses the carrier boundary', async () => {
        await seedWork({ id: 'mk:mb:x1', type: 'novel', medium: 'books', title: 'N', popularity: 1 });
        await seedWork({ id: 'mk:mb:x2', type: 'manga', medium: 'manga', title: 'M', popularity: 2 });
        const manga = await browse('?medium=manga&sort=popularity');
        expect(await ids(manga)).toEqual(['mk:mb:x2']);
        const books = await browse('?medium=books&sort=popularity');
        expect(await ids(books)).toEqual(['mk:mb:x1']);
    });

    it('a kind outside the carrier matches nothing (no cross-talk)', async () => {
        await seedWork({ id: 'mk:mb:c1', type: 'novel', medium: 'books', title: 'N', popularity: 1 });
        const res = await browse('?medium=manga&kind=novel');
        expect(await ids(res)).toEqual([]);
    });
});

describe('works/browse — pagination + shape', () => {
    it('pages with limit and has_more', async () => {
        for (let i = 1; i <= 3; i++) {
            await seedWork({
                id: `mk:mb:pg${i}`, type: 'manga', medium: 'manga',
                title: `P${i}`, popularity: i,
            });
        }
        const p1 = await browse('?medium=manga&sort=popularity&limit=2&page=1');
        const b1 = await p1.json<{ works: BrowseWork[]; page: number; has_more: boolean }>();
        expect(b1.works.map((w) => w.miko_work_id)).toEqual(['mk:mb:pg1', 'mk:mb:pg2']);
        expect(b1.page).toBe(1);
        expect(b1.has_more).toBe(true);

        const p2 = await browse('?medium=manga&sort=popularity&limit=2&page=2');
        const b2 = await p2.json<{ works: BrowseWork[]; page: number; has_more: boolean }>();
        expect(b2.works.map((w) => w.miko_work_id)).toEqual(['mk:mb:pg3']);
        expect(b2.page).toBe(2);
        expect(b2.has_more).toBe(false);
    });

    it('clamps limit to 100 and defaults page to 1', async () => {
        await seedWork({ id: 'mk:mb:cl1', type: 'manga', medium: 'manga', title: 'C', popularity: 1 });
        const res = await browse('?medium=manga&limit=9999&page=abc');
        const body = await res.json<{ works: BrowseWork[]; page: number }>();
        expect(body.page).toBe(1);
        expect(body.works).toHaveLength(1);
    });

    it('emits the card shape with kind + boolean nsfw + metadata', async () => {
        await seedWork({
            id: 'mk:mb:sh1', type: 'manhwa', medium: 'manga', title: 'Card',
            rating: 81.5, popularity: 7, year: 2019, nsfw: 1,
            cover_url: 'https://img.example/x250.webp',
            author: 'Soon Tae Kim',
            genres: '["Action","Romance"]',
        });
        const res = await browse('?medium=manga&sort=popularity&nsfw=1');
        const body = await res.json<{ works: BrowseWork[] }>();
        expect(body.works[0]).toEqual({
            miko_work_id: 'mk:mb:sh1',
            kind: 'manhwa',
            title: 'Card',
            author: 'Soon Tae Kim',
            cover_url: 'https://img.example/x250.webp',
            rating: 81.5,
            popularity: 7,
            year: 2019,
            nsfw: true,
            genres: ['Action', 'Romance'],
        });
    });

    it('malformed genres json yields an empty array', async () => {
        await seedWork({
            id: 'mk:mb:badg', type: 'manga', medium: 'manga', title: 'G',
            popularity: 1, genres: '{oops',
        });
        const res = await browse('?medium=manga&sort=popularity');
        const body = await res.json<{ works: BrowseWork[] }>();
        expect(body.works[0].genres).toEqual([]);
    });
});

describe('works/browse — nsfw gate', () => {
    it('excludes nsfw rows by default and on nsfw=0', async () => {
        await seedWork({ id: 'mk:mb:n1', type: 'manga', medium: 'manga', title: 'SFW', popularity: 1 });
        await seedWork({ id: 'mk:mb:n2', type: 'manga', medium: 'manga', title: 'Adult', popularity: 2, nsfw: 1 });
        for (const qs of ['?medium=manga&sort=popularity', '?medium=manga&sort=popularity&nsfw=0']) {
            expect(await ids(await browse(qs)), qs).toEqual(['mk:mb:n1']);
        }
    });

    it('nsfw=1 includes adult rows in ranking order', async () => {
        await seedWork({ id: 'mk:mb:n1', type: 'manga', medium: 'manga', title: 'SFW', popularity: 1 });
        await seedWork({ id: 'mk:mb:n2', type: 'manga', medium: 'manga', title: 'Adult', popularity: 2, nsfw: 1 });
        const res = await browse('?medium=manga&sort=popularity&nsfw=1');
        expect(await ids(res)).toEqual(['mk:mb:n1', 'mk:mb:n2']);
    });
});

describe('works/browse — cover upgrade', () => {
    // MangaBaka seeds the x250 imgproxy thumbnail; the payload is a
    // base64url-encoded raw images.mangabaka.dev URL (verified against
    // prod) — serve the raw art, not the soft thumbnail.
    const RAW = 'https://images.mangabaka.dev/1/e/a/4/a/f/f/6/cf92/4f68/95d2/5bac3b943df7';
    const PROXIED =
        'https://cdn.mangabaka.dev/imgproxy/plain/x250@1/' +
        'aHR0cHM6Ly9pbWFnZXMubWFuZ2FiYWthLmRldi8xL2UvYS80L2EvZi9mLzYvY2Y5Mi80ZjY4Lzk1ZDIvNWJhYzNiOTQzZGY3';

    it('imgproxy covers decode to the embedded raw image URL', async () => {
        await seedWork({
            id: 'mk:mb:cv1', type: 'manga', medium: 'manga',
            title: 'Proxied', popularity: 1, cover_url: PROXIED,
        });
        const res = await browse('?medium=manga&sort=popularity');
        const body = await res.json<{ works: BrowseWork[] }>();
        expect(body.works.find((w) => w.miko_work_id === 'mk:mb:cv1')?.cover_url).toBe(RAW);
    });

    it('non-mangabaka covers pass through untouched', async () => {
        await seedWork({
            id: 'mk:mb:cv2', type: 'manga', medium: 'manga',
            title: 'Direct', popularity: 1, cover_url: 'https://uploads.mangadex.org/covers/x/y.jpg',
        });
        const res = await browse('?medium=manga&sort=popularity');
        const body = await res.json<{ works: BrowseWork[] }>();
        expect(body.works.find((w) => w.miko_work_id === 'mk:mb:cv2')?.cover_url)
            .toBe('https://uploads.mangadex.org/covers/x/y.jpg');
    });

    it('an undecodable proxy payload falls back to the stored url', async () => {
        const junk = 'https://cdn.mangabaka.dev/imgproxy/plain/x250@1/!!!notb64!!!';
        await seedWork({
            id: 'mk:mb:cv3', type: 'manga', medium: 'manga',
            title: 'Junk', popularity: 1, cover_url: junk,
        });
        const res = await browse('?medium=manga&sort=popularity');
        const body = await res.json<{ works: BrowseWork[] }>();
        expect(body.works.find((w) => w.miko_work_id === 'mk:mb:cv3')?.cover_url).toBe(junk);
    });
});

describe('works/browse — facet filters (22-01)', () => {
    it('genre= filters to rows carrying any listed genre', async () => {
        await seedWork({
            id: 'mk:mb:g1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, genres: '["Action","Comedy"]',
        });
        await seedWork({
            id: 'mk:mb:g2', type: 'manga', medium: 'manga', title: 'B',
            popularity: 2, genres: '["Romance"]',
        });
        await seedWork({
            id: 'mk:mb:g3', type: 'manga', medium: 'manga', title: 'C',
            popularity: 3, genres: null,
        });
        expect(await ids(await browse('?medium=manga&genre=Action')))
            .toEqual(['mk:mb:g1']);
        expect(await ids(await browse('?medium=manga&genre=Romance,Horror')))
            .toEqual(['mk:mb:g2']);
    });

    it('exclude_genre= vetoes rows carrying any listed genre', async () => {
        await seedWork({
            id: 'mk:mb:x1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, genres: '["Action","Ecchi"]',
        });
        await seedWork({
            id: 'mk:mb:x2', type: 'manga', medium: 'manga', title: 'B',
            popularity: 2, genres: '["Action"]',
        });
        expect(await ids(await browse('?medium=manga&genre=Action&exclude_genre=Ecchi')))
            .toEqual(['mk:mb:x2']);
    });

    it('year_from/year_to bound the year column; NULL years drop out', async () => {
        await seedWork({
            id: 'mk:mb:y1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, year: 2005,
        });
        await seedWork({
            id: 'mk:mb:y2', type: 'manga', medium: 'manga', title: 'B',
            popularity: 2, year: 2015,
        });
        await seedWork({
            id: 'mk:mb:y3', type: 'manga', medium: 'manga', title: 'C',
            popularity: 3, year: null,
        });
        expect(await ids(await browse('?medium=manga&year_from=2010')))
            .toEqual(['mk:mb:y2']);
        expect(await ids(await browse('?medium=manga&year_to=2010')))
            .toEqual(['mk:mb:y1']);
        expect(await ids(await browse('?medium=manga&year_from=2000&year_to=2020')))
            .toEqual(['mk:mb:y1', 'mk:mb:y2']);
    });

    it('min_rating floors the rating column', async () => {
        await seedWork({
            id: 'mk:mb:r1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, rating: 91,
        });
        await seedWork({
            id: 'mk:mb:r2', type: 'manga', medium: 'manga', title: 'B',
            popularity: 2, rating: 55,
        });
        expect(await ids(await browse('?medium=manga&min_rating=80')))
            .toEqual(['mk:mb:r1']);
    });
});

describe('works/genres — vocabulary endpoint (22-01)', () => {
    it('returns the distinct genre list for a medium', async () => {
        await seedWork({
            id: 'mk:mb:v1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, genres: '["Comedy","Action"]',
        });
        await seedWork({
            id: 'mk:mb:v2', type: 'manga', medium: 'manga', title: 'B',
            popularity: 2, genres: '["Action","Drama"]',
        });
        await seedWork({
            id: 'mk:ol:v3', type: 'book', medium: 'books', title: 'C',
            popularity: 1, genres: '["Fiction"]',
        });
        const res = await SELF.fetch('http://test/v1/genres?medium=manga');
        const body = await res.json<{ genres: string[] }>();
        expect(body.genres).toEqual(['Action', 'Comedy', 'Drama']);
    });

    it('kind= narrows the vocabulary to that slice', async () => {
        await seedWork({
            id: 'mk:mb:k1', type: 'manga', medium: 'manga', title: 'A',
            popularity: 1, genres: '["Action"]',
        });
        await seedWork({
            id: 'mk:mb:k2', type: 'webtoon', medium: 'manga', title: 'B',
            popularity: 2, genres: '["Slice of Life"]',
        });
        const res = await SELF.fetch('http://test/v1/genres?medium=manga&kind=webtoon');
        const body = await res.json<{ genres: string[] }>();
        expect(body.genres).toEqual(['Slice of Life']);
    });

    it('rejects an unknown medium', async () => {
        const res = await SELF.fetch('http://test/v1/genres?medium=bogus');
        expect(res.status).toBe(400);
    });
});
