// splice.torad.ai/download — where splice's releases are downloaded from since Oct 31, 2026 (the download does not belong
// on GitHub, and Cloudflare suits it better; splice.torad.ai is splice's website, with the download at /download). A Cloudflare Worker in front of the
// splice-releases R2 bucket, which `bun tools/release` publishes into (src/lib/downloads.ts):
//
//   /download/v<version>/<file>  a published file; a version never changes once published, so it is cached for a year.
//                                One byte range of it is answered as a 206, so a dropped download goes on where it stopped
//   /download/latest/<file>      302 to <file> in the newest stable release: one pointer, so every client of a run
//                                lands on one version, the way GitHub's releases/latest/download did
//   /download/install.sh         the newest stable release's installer, served directly for `curl … | bash`
//   /download/releases.json      the published list the updater reads (ReleaseChannel.kt), newest first, never cached
//
// The rest of the host is splice's website (at splice.torad.ai, with downloads at /download): every other
// path is answered by the site's static files in ./site, and no site file ever answers for a /download path. Anything
// but GET and HEAD is 405. The worker reads the bucket and never writes it.

/** What the bucket says of an object: `etag` bare, as a condition names it, and `httpEtag` in quotes, as a header does. */
interface Stored {
  size: number;
  etag?: string;
  httpEtag?: string;
  httpMetadata?: { contentType?: string };
}

/** The part of an R2 bucket binding the worker uses. `get` answers without a body when the object isn't the one `onlyIf` names. */
export interface Bucket {
  get(key: string, options?: { range: { offset: number; length: number }; onlyIf: { etagMatches?: string } }): Promise<(Stored & { body?: ReadableStream }) | null>;
  head(key: string): Promise<Stored | null>;
}

/** The part of the static assets binding the worker uses: the website's files. */
export interface Site {
  fetch(request: Request): Promise<Response>;
}

interface Env {
  RELEASES: Bucket;
  ASSETS: Site;
}

const PREFIX = "/download";
const LIST = "releases.json";
const IMMUTABLE = "public, max-age=31536000, immutable";
const REVALIDATE = "no-cache";
const VERSION = /^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-[0-9A-Za-z.-]+)?(\+[0-9A-Za-z.-]+)?$/;
const FILE = /^[A-Za-z0-9][A-Za-z0-9._+-]*$/;
const HOME =
  "splice downloads\n\nInstall the newest release:\n\n  curl -fsSL https://splice.torad.ai/download/install.sh | bash\n\n" +
  "Every release lives under /download/v<version>/, the newest stable under /download/latest/, and the list in " +
  "/download/releases.json.\n";
const NO_STABLE =
  "no stable release is published yet. Pin one:\n\n" +
  "  curl -fsSL https://splice.torad.ai/download/v<version>/install.sh | SPLICE_VERSION=v<version> bash\n";

type Release = { tag_name?: unknown; prerelease?: unknown; draft?: unknown };

/** The highest stable version in the list, by X.Y.Z: drafts, prereleases and non-version tags never count, and build
 *  metadata never decides. Null when the list has no stable release. */
export function newestStable(releases: readonly Release[]): string | null {
  let best: { tag: string; key: readonly number[] } | null = null;
  for (const r of releases) {
    const tag = typeof r.tag_name === "string" ? r.tag_name : "";
    const m = VERSION.exec(tag);
    if (!m || r.draft === true || r.prerelease === true || m[4]) continue;
    const key = [Number(m[1]), Number(m[2]), Number(m[3])];
    if (!best || greater(key, best.key)) best = { tag, key };
  }
  return best?.tag ?? null;
}

function greater(a: readonly number[], b: readonly number[]): boolean {
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return a[i]! > b[i]!;
  return false;
}

async function list(env: Env): Promise<Release[]> {
  const object = await env.RELEASES.get(LIST);
  if (!object) return [];
  const parsed: unknown = JSON.parse(await new Response(object.body).text());
  return Array.isArray(parsed) ? parsed : [];
}

function text(status: number, body: string): Response {
  return new Response(body, { status, headers: { "content-type": "text/plain; charset=utf-8", "cache-control": REVALIDATE } });
}

const RANGE = /^bytes=(?:(\d+)-(\d*)|-(\d+))$/;

/** The one byte range [request] asks for, or null when it asks for the whole file: no range, several, or a HEAD. */
function rangeOf(request: Request): RegExpExecArray | null {
  return request.method === "GET" ? RANGE.exec(request.headers.get("range")?.trim() ?? "") : null;
}

/** Whether the bytes [etag] names are the ones [request] goes on from: a client whose If-Range names others starts over. */
function goesOn(request: Request, etag: string | null | undefined): boolean {
  const from = request.headers.get("if-range");
  return from === null || from === etag;
}

/** The first and last byte [asked] names in a file of [size], or null when it starts past the end. */
function bytesOf(asked: RegExpExecArray, size: number): { first: number; last: number } | null {
  const [, from, to, suffix] = asked;
  const first = suffix ? Math.max(0, size - Number(suffix)) : Number(from);
  const last = to ? Math.min(Number(to), size - 1) : size - 1;
  return first > last ? null : { first, last };
}

/** [headers] for the bytes [first] to [last] of a file of [size]. */
function partHeaders(headers: Headers, { first, last }: { first: number; last: number }, size: number): Headers {
  headers.set("content-range", `bytes ${first}-${last}/${size}`);
  headers.set("content-length", String(last - first + 1));
  return headers;
}

function pastEnd(size: number): Response {
  return new Response(null, { status: 416, headers: { "content-range": `bytes */${size}` } });
}

/** One object from the bucket, with its cache policy. HEAD reads metadata only, and so does a request for a range first,
 *  since the object's size and etag decide what it gets. The range is then read only from that same object: when the list
 *  is replaced in between, the client gets the new one whole. */
async function object(request: Request, env: Env, key: string, cacheControl: string, contentType?: string): Promise<Response> {
  const headersOf = (stored: Stored) => {
    const headers = new Headers({
      "content-type": contentType ?? stored.httpMetadata?.contentType ?? "application/octet-stream",
      "content-length": String(stored.size),
      "cache-control": cacheControl,
      "accept-ranges": "bytes",
    });
    if (stored.httpEtag) headers.set("etag", stored.httpEtag);
    return headers;
  };
  const missing = () => text(404, `not found: ${PREFIX}/${key}\n`);
  const asked = rangeOf(request);
  if (asked || request.method === "HEAD") {
    const found = await env.RELEASES.head(key);
    if (!found) return missing();
    if (!asked) return new Response(null, { status: 200, headers: headersOf(found) });
    if (goesOn(request, found.httpEtag)) {
      const part = bytesOf(asked, found.size);
      if (!part) return pastEnd(found.size);
      const range = { offset: part.first, length: part.last - part.first + 1 };
      const read = await env.RELEASES.get(key, { range, onlyIf: { etagMatches: found.etag } });
      if (read?.body) return new Response(read.body, { status: 206, headers: partHeaders(headersOf(found), part, found.size) });
    }
  }
  const whole = await env.RELEASES.get(key);
  return whole ? new Response(whole.body, { status: 200, headers: headersOf(whole) }) : missing();
}

/** A file of the website. The assets binding answers the whole file, with no length the worker can read, and Safari
 *  plays a film only from a server that answers byte ranges (Apple's media guidance). So a request for one range reads
 *  the file, natively and once, and answers the bytes it names. A request without one streams the file as it is. */
async function siteFile(request: Request, env: Env): Promise<Response> {
  const reply = await env.ASSETS.fetch(request);
  if (reply.status !== 200 || !reply.body) return reply;
  const headers = new Headers(reply.headers);
  headers.set("accept-ranges", "bytes");
  const asked = rangeOf(request);
  if (!asked || !goesOn(request, reply.headers.get("etag"))) return new Response(reply.body, { status: 200, headers });
  const bytes = new Uint8Array(await reply.arrayBuffer());
  const part = bytesOf(asked, bytes.length);
  if (!part) return pastEnd(bytes.length);
  return new Response(bytes.subarray(part.first, part.last + 1), { status: 206, headers: partHeaders(headers, part, bytes.length) });
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("method not allowed\n", { status: 405, headers: { allow: "GET, HEAD" } });
    }
    const head = request.method === "HEAD";
    const url = new URL(request.url);
    if (url.pathname === PREFIX || url.pathname === `${PREFIX}/`) return text(200, HOME);
    if (!url.pathname.startsWith(`${PREFIX}/`)) return siteFile(request, env);
    const path = url.pathname.slice(PREFIX.length);
    const parts = path.split("/").slice(1);

    if (path === `/${LIST}`) {
      const found = await object(request, env, LIST, REVALIDATE, "application/json");
      return found.status === 404 ? new Response(head ? null : "[]", { headers: { "content-type": "application/json", "cache-control": REVALIDATE } }) : found;
    }
    if (path === "/install.sh" || (parts.length === 2 && parts[0] === "latest")) {
      const newest = newestStable(await list(env));
      if (!newest) return text(404, NO_STABLE);
      if (path === "/install.sh") return object(request, env, `${newest}/install.sh`, REVALIDATE, "text/x-shellscript; charset=utf-8");
      if (!FILE.test(parts[1]!)) return text(404, "not found\n");
      return new Response(null, { status: 302, headers: { location: `${url.origin}${PREFIX}/${newest}/${parts[1]}`, "cache-control": "no-store" } });
    }
    if (parts.length === 2 && VERSION.test(parts[0]!) && FILE.test(parts[1]!)) {
      return object(request, env, `${parts[0]}/${parts[1]}`, IMMUTABLE);
    }
    return text(404, "not found\n");
  },
};
