export function ok(data: unknown, status = 200): Response {
    return Response.json(data, { status });
}

export function err(status: number, code: string, extra?: Record<string, unknown>): Response {
    return Response.json({ error: code, ...extra }, { status });
}

export function now(): number {
    return Date.now();
}

export async function sha256Hex(input: string): Promise<string> {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(input));
    return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

export function isHex64(s: unknown): s is string {
    return typeof s === 'string' && /^[0-9a-f]{64}$/.test(s);
}

const MANGABAKA_IMGPROXY = 'https://cdn.mangabaka.dev/imgproxy/plain/';

/**
 * MangaBaka seeds works_cache.cover_url with the x250 imgproxy
 * thumbnail — visibly soft on a high-DPI grid. The proxy payload is a
 * base64url-encoded copy of the upstream raw image URL, so full-res
 * art is reachable without a fetch or a data migration: decode and
 * serve that. Anything else (mangadex direct, webtoons, OL) passes
 * through untouched, as do payloads that don't decode to a URL.
 */
export function upgradeCoverUrl(url: string | null): string | null {
    if (url === null || !url.startsWith(MANGABAKA_IMGPROXY)) return url;
    const rest = url.slice(MANGABAKA_IMGPROXY.length);
    const slash = rest.indexOf('/');
    if (slash === -1) return url;
    const b64 = rest.slice(slash + 1).replace(/-/g, '+').replace(/_/g, '/');
    try {
        const decoded = atob(b64 + '='.repeat((4 - (b64.length % 4)) % 4));
        return decoded.startsWith('http://') || decoded.startsWith('https://') ? decoded : url;
    } catch {
        return url;
    }
}
