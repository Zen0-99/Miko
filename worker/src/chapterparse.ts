// chapterparse.ts — robust chapter-name parser (Phase 12-04).
// Kotlin twin: app/.../data/mikodb/ChapterNumberParser.kt — keep logic
// identical; both consume worker/test/chapter_parser_golden.json.
//
// Handles: "Chapter 1", "Ch. 01", "142.5", "Vol. 2 Ch. 10",
// "Chapter Twenty-Three", "Ch. 30 Part 2", "30b", kind buckets
// (prologue/extra/afterword/notice), and garbage → kind 'unknown'
// (never force a number onto unparseable names).

export type ChapterKind =
    | 'chapter'
    | 'prologue'
    | 'epilogue'
    | 'afterword'
    | 'extra'
    | 'notice'
    | 'unknown';

export interface ParsedChapter {
    number: number | null;
    volume: number | null;
    part: number | null;
    kind: ChapterKind;
}

const ONES: Record<string, number> = {
    one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7,
    eight: 8, nine: 9, ten: 10, eleven: 11, twelve: 12, thirteen: 13,
    fourteen: 14, fifteen: 15, sixteen: 16, seventeen: 17,
    eighteen: 18, nineteen: 19,
};
const TENS: Record<string, number> = {
    twenty: 20, thirty: 30, forty: 40, fifty: 50, sixty: 60,
    seventy: 70, eighty: 80, ninety: 90,
};

const ROMAN: Record<string, number> = { i: 1, v: 5, x: 10, l: 50, c: 100, d: 500, m: 1000 };

export function romanToInt(s: string): number | null {
    if (!/^[ivxlcdm]+$/.test(s)) return null;
    let total = 0;
    for (let i = 0; i < s.length; i++) {
        const v = ROMAN[s[i]];
        const next = ROMAN[s[i + 1]] ?? 0;
        total += v < next ? -v : v;
    }
    return total > 0 ? total : null;
}

/** Consume leading number-words from tokens; returns value + count. */
export function wordToNumber(tokens: string[]): { value: number; consumed: number } | null {
    let i = 0;
    let total = 0;
    let any = false;
    if (tokens[i] === 'a' && tokens[i + 1] === 'hundred') i++; // "a hundred"
    if (tokens[i] !== undefined && ONES[tokens[i]] !== undefined && tokens[i + 1] === 'hundred') {
        total = ONES[tokens[i]] * 100;
        i += 2;
        any = true;
    } else if (tokens[i] === 'hundred') {
        total = 100;
        i++;
        any = true;
    }
    if (any && tokens[i] === 'and') i++;
    if (tokens[i] !== undefined && TENS[tokens[i]] !== undefined) {
        total += TENS[tokens[i]];
        i++;
        any = true;
        if (tokens[i] !== undefined && ONES[tokens[i]] !== undefined) {
            total += ONES[tokens[i]];
            i++;
        }
    } else if (tokens[i] !== undefined && ONES[tokens[i]] !== undefined) {
        total += ONES[tokens[i]];
        i++;
        any = true;
    }
    return any ? { value: total, consumed: i } : null;
}

const RE_KIND: Array<[RegExp, ChapterKind]> = [
    [/\b(prologue|foreword|preface)\b/, 'prologue'],
    [/\b(epilogue|epl)\b/, 'epilogue'],
    [/\bafterword\b/, 'afterword'],
    [/\b(omake|extra|extras|bonus|special|oneshot|one[ -]shot|side[ -]stor(?:y|ies)|interlude|intermission|appendix|gaiden|omitted|spin[ -]off)\b/, 'extra'],
    [/\b(notice|announcement|news|hiatus)\b/, 'notice'],
];

const RE_VOLUME = /\bvol(?:ume)?s?\.?\s*(\d+(?:\.\d+)?)/;
const RE_VOLUME_V = /\bv(\d+)\b/;
const RE_CHAPTER = /\b(?:chapter|chap|ch|episode|ep|no)\.?\s*([0-9]+(?:\.[0-9]+)?[a-z]?|[a-z]+(?:[ -][a-z]+)*)/;
const RE_CHAPTER_HASH = /#\s*(\d+(?:\.\d+)?)/;
// Web-novel compound coordinate: "CH.Book 7 14" / "Book 2 ex5" — the
// book ordinal folds into `number` as N*BOOK_SCALE + sub so a single
// double keeps per-book identity and cross-book ordering. `exN` is the
// book's own extra/interlude index.
const RE_BOOK = /\bbook\s*([0-9]+)(?:\s+ex\s*([0-9]+))?/;
const BOOK_SCALE = 10000.0;
const SUB_EXTRAS = 5000.0;
const SUB_NOTICE = 9995.0;
const SUB_AFTERWORD = 9997.0;
const SUB_EPILOGUE = 9999.0;
const RE_COMPACT = /\bv(\d+)\s*c(\d+(?:\.\d+)?)\b/;
const RE_NUMERIC_TOKEN = /^([0-9]+)(?:\.([0-9]+))?([a-z])?$/;
const RE_BARE = /^\s*\d+(?:\.\d+)?\s*$/;
const RE_PART = /\b(?:part|pt)\.?\s*(?:([0-9]+)|([ivxlcdm]+))\b/;
const RE_LOOSE_INT = /\b([0-9]+)\b/;

export function parseChapter(raw: string): ParsedChapter {
    const text = ` ${raw.toLowerCase().trim()} `;
    let volume: number | null = null;
    let number: number | null = null;
    let part: number | null = null;
    let kind: ChapterKind = 'chapter';

    for (const [re, k] of RE_KIND) {
        if (re.test(text)) {
            kind = k;
            break;
        }
    }

    // "Book N" is consumed up-front and blanked so the chapter token
    // regexes only see the sub-chapter coordinate ("CH.Book 7 14" →
    // book 7 + chapter 14). Without this, RE_CHAPTER captures the
    // literal word "book" and the name collapses to number=null.
    let bookCoord: number | null = null;
    let bookExtraIdx: number | null = null;
    const bm = RE_BOOK.exec(text);
    let coordText = text;
    if (bm) {
        bookCoord = parseFloat(bm[1]);
        bookExtraIdx = bm[2] !== undefined ? parseFloat(bm[2]) : null;
        coordText = text.slice(0, bm.index) + ' '.repeat(bm[0].length) + text.slice(bm.index + bm[0].length);
    }

    const compact = RE_COMPACT.exec(coordText);
    const vol = RE_VOLUME.exec(coordText) ?? (compact ? null : RE_VOLUME_V.exec(coordText));
    if (vol) volume = parseFloat(vol[1]);
    if (compact) {
        volume = parseFloat(compact[1]);
        number = parseFloat(compact[2]);
    }

    if (number === null) {
        const m = RE_CHAPTER.exec(coordText) ?? RE_CHAPTER_HASH.exec(coordText);
        if (m) {
            const tok = m[1];
            const num = RE_NUMERIC_TOKEN.exec(tok);
            if (num) {
                number = parseFloat(num[2] ? `${num[1]}.${num[2]}` : num[1]);
                if (num[3]) part = num[3].charCodeAt(0) - 96; // "30b" → part 2
            } else {
                const w = wordToNumber(tok.split(/[\s-]+/));
                if (w) number = w.value;
            }
        }
    }

    // Explicit part marker.
    const pm = RE_PART.exec(coordText);
    if (pm) {
        part = pm[1] ? parseInt(pm[1], 10) : romanToInt(pm[2]);
    }

    // Bare "142.5" / "01"; bare letter-suffixed "30b" → part.
    if (number === null) {
        if (RE_BARE.test(raw)) {
            number = parseFloat(raw.trim());
        } else {
            const bs = /^\s*(\d+)([a-z])\s*$/.exec(raw);
            if (bs) {
                number = parseInt(bs[1], 10);
                part = part ?? bs[2].charCodeAt(0) - 96;
            }
        }
    }

    // Non-chapter kinds still get a lone trailing/standalone number so
    // "Extra 2" / "Side Story 3" merge across sources.
    if (number === null && kind !== 'chapter' && kind !== 'notice') {
        const loose = RE_LOOSE_INT.exec(coordText);
        if (loose) number = parseInt(loose[1], 10);
    }

    if (bookCoord !== null) {
        // Sub-coordinate spaces inside a book: mains [0,4999], extras
        // [5000,9899] — `CH.Book 7 ex5` must not share `chapter_number`
        // with `CH.Book 7 5` (threshold marks / next-unread picks would
        // ambiguate) — and end-matter pins to the tail.
        let sub: number;
        if (kind === 'epilogue') {
            sub = SUB_EPILOGUE + (number ?? 0);
        } else if (kind === 'afterword') {
            sub = SUB_AFTERWORD + (number ?? 0);
        } else if (kind === 'notice') {
            sub = SUB_NOTICE + (number ?? 0);
        } else {
            const extra = bookExtraIdx !== null || kind === 'extra';
            const idx = bookExtraIdx ?? number ?? 0;
            sub = extra ? SUB_EXTRAS + idx : idx;
        }
        number = bookCoord * BOOK_SCALE + sub;
        if (bookExtraIdx !== null && kind === 'chapter') kind = 'extra';
        if (volume === null) volume = bookCoord;
    }

    if (number === null && kind === 'chapter') kind = 'unknown';

    return { number, volume, part, kind };
}
