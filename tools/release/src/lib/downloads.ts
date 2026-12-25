// Publishing a built release to splice.torad.ai/download (Oct 31, 2026: the download does not belong on
// GitHub, and Cloudflare suits it better). The release's files go into the splice-releases R2 bucket under
// v<version>/, and the bucket's releases.json lists the release; the worker in tools/release/downloads/worker.ts serves
// both. The order is what keeps a client from ever seeing half a release:
//
//   1. every file the release's sha256sums.txt names is read from dist/ and checked against its sum, so a release
//      that does not match its sums is refused before anything is written;
//   2. a version the list already names is refused: a published version never changes, which is why its files are
//      cached for a year. The very release that is up is no change, so publishing it again writes nothing and succeeds:
//      that is how a run that failed after the upload is finished;
//   3. the files go up, then sha256sums.txt, then the list with the release at its head. Until the list lands no
//      client is pointed at the version, so an upload that dies halfway leaves only files nobody asks for. The list is
//      read again after the upload and replaced only while it is still the one read, so a release someone else published
//      meanwhile, a beta from a maintainer's machine beside release.yml, stays in it.
//
// The store is the bucket seen through R2's S3 API, or memory in the tests. Not wrangler: `wrangler r2 object put`
// refuses an object over 300 MiB, and the jar with every platform is about 450 MB, so the S3 store sends it in parts.
// Its credentials are a token scoped to this one bucket, kept in this machine's keyring and read in-process, never
// set in the shell. The worker sets every cache policy itself, so an object carries only its content type.
import { existsSync, readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { join } from "node:path";

export const BUCKET = "splice-releases";
export const SITE = "https://splice.torad.ai/download";
const LIST = "releases.json";
const SUMS = "sha256sums.txt";
const VERSION = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-[0-9A-Za-z.-]+)?$/;
const FILE = /^[A-Za-z0-9][A-Za-z0-9._+-]*$/;

/** The bucket as publish needs it: read one object, or write one with its content type. */
export interface Store {
  get(key: string): Promise<{ bytes: Uint8Array; etag: string } | null>;
  put(key: string, bytes: Uint8Array, meta: { contentType: string }): Promise<void>;
  /** Write [key] only while it is still the object [etag] names, or still missing when [etag] is null; false when it is not. */
  replace(key: string, bytes: Uint8Array, meta: { contentType: string }, etag: string | null): Promise<boolean>;
}

/** Where the bucket's S3 API answers and the key pair that signs for it. */
export type S3Access = { endpoint: string; accessKeyId: string; secretAccessKey: string };

/** One entry of releases.json, in the shape of GitHub's releases list, which the updater already reads. */
export type Listed = { tag_name: string; prerelease: boolean; draft: false; published_at: string };

function contentType(name: string): string {
  if (name.endsWith(".jar")) return "application/java-archive";
  if (name.endsWith(".sh")) return "text/x-shellscript; charset=utf-8";
  if (name.endsWith(".json")) return "application/json";
  if (name.endsWith(".txt") || name.endsWith(".md") || name === "LICENSE") return "text/plain; charset=utf-8";
  return "application/octet-stream";
}

/** The files sha256sums.txt binds, each read and checked; an Error names the first one that is missing or wrong. */
function boundFiles(dist: string): Map<string, Uint8Array> | Error {
  const sumsPath = join(dist, SUMS);
  if (!existsSync(sumsPath)) return new Error(`${SUMS} is missing from ${dist}`);
  const files = new Map<string, Uint8Array>();
  for (const line of readFileSync(sumsPath, "utf8").split("\n").filter((l) => l.trim())) {
    const [hash, name, extra] = line.trim().split(/\s+/);
    const file = name?.replace(/^\*/, "");
    if (!hash || !file || extra !== undefined || !/^[0-9a-f]{64}$/.test(hash) || !FILE.test(file) || file === SUMS) {
      return new Error(`${SUMS} has a line that is not "<sha256>  <file>": ${line}`);
    }
    const path = join(dist, file);
    if (!existsSync(path)) return new Error(`${file} is named in ${SUMS} but missing from ${dist}`);
    const bytes = new Uint8Array(readFileSync(path));
    if (createHash("sha256").update(bytes).digest("hex") !== hash) return new Error(`${file} does not match ${SUMS}`);
    files.set(file, bytes);
  }
  if (files.size === 0) return new Error(`${SUMS} names no file`);
  return files;
}

async function listed(store: Store): Promise<{ list: Listed[]; etag: string | null } | Error> {
  const found = await store.get(LIST);
  if (!found) return { list: [], etag: null };
  try {
    const parsed: unknown = JSON.parse(new TextDecoder().decode(found.bytes));
    if (!Array.isArray(parsed)) return new Error(`${LIST} in ${BUCKET} is not a list`);
    return { list: parsed as Listed[], etag: found.etag };
  } catch (error) {
    return new Error(`${LIST} in ${BUCKET} is not JSON: ${(error as Error).message}`);
  }
}

/** How often publish reads the list again when another publish replaced it first. */
const LIST_TRIES = 5;

/** Put the release built in [dist] on splice.torad.ai/download as v[version]; undefined when it is there, an Error when not. */
export async function publish(store: Store, release: { version: string; dist: string; now: () => Date }): Promise<Error | undefined> {
  const { version, dist, now } = release;
  if (!VERSION.test(version)) return new Error(`"${version}" is not a release version (X.Y.Z or X.Y.Z-pre)`);
  const tag = `v${version}`;
  const files = boundFiles(dist);
  if (files instanceof Error) return files;
  const sums = new Uint8Array(readFileSync(join(dist, SUMS)));
  const names = (list: readonly Listed[]) => list.some((r) => r.tag_name === tag);
  const refused = new Error(`${tag} is already published; a published version never changes`);
  const before = await listed(store);
  if (before instanceof Error) return before;
  if (names(before.list)) {
    const published = await store.get(`${tag}/${SUMS}`);
    return published && Buffer.from(published.bytes).equals(sums) ? undefined : refused;
  }

  for (const [name, bytes] of files) await store.put(`${tag}/${name}`, bytes, { contentType: contentType(name) });
  await store.put(`${tag}/${SUMS}`, sums, { contentType: contentType(SUMS) });
  const entry: Listed = { tag_name: tag, prerelease: version.includes("-"), draft: false, published_at: now().toISOString() };
  for (let tries = 0; tries < LIST_TRIES; tries++) {
    const current = await listed(store);
    if (current instanceof Error) return current;
    if (names(current.list)) return refused;
    const next = new TextEncoder().encode(`${JSON.stringify([entry, ...current.list], null, 2)}\n`);
    if (await store.replace(LIST, next, { contentType: "application/json" }, current.etag)) return undefined;
  }
  return new Error(`${LIST} was replaced by another publish ${LIST_TRIES} times in a row; publish ${tag} again`);
}

/** The keyring entry holding the S3 access of a token scoped to the splice-releases bucket. */
export const KEYRING = ["service", "cloudflare-torad-r2", "key", "splice-releases-s3"] as const;

/** Bucket-scoped S3 access from CI environment variables (`prod` GitHub environment), or null when none are set. */
export function envAccess(env: Record<string, string | undefined> = process.env): S3Access | Error | null {
  const endpoint = env.R2_ENDPOINT?.trim() ?? "";
  const accessKeyId = env.R2_ACCESS_KEY_ID?.trim() ?? "";
  const secretAccessKey = env.R2_SECRET_ACCESS_KEY?.trim() ?? "";
  if (!endpoint && !accessKeyId && !secretAccessKey) return null;
  const missing = [
    !endpoint && "R2_ENDPOINT",
    !accessKeyId && "R2_ACCESS_KEY_ID",
    !secretAccessKey && "R2_SECRET_ACCESS_KEY",
  ].filter((name): name is string => typeof name === "string");
  if (missing.length > 0) {
    return new Error(`incomplete R2 environment credentials for ${BUCKET}: missing ${missing.join(", ")}`);
  }
  return { endpoint, accessKeyId, secretAccessKey };
}

/** The bucket's S3 access from this machine's keyring; an Error says what is missing, never what the entry holds. */
export function keyringAccess(): S3Access | Error {
  const where = `the keyring entry ${KEYRING.join(" ")}`;
  let raw = "";
  try {
    const found = Bun.spawnSync(["secret-tool", "lookup", ...KEYRING], { stdin: "ignore", stdout: "pipe", stderr: "pipe" });
    if (found.exitCode !== 0 || found.stdout.length === 0) {
      return new Error(`${where} is missing: it holds the S3 access of a token scoped to ${BUCKET}`);
    }
    raw = found.stdout.toString();
  } catch (err) {
    return new Error(`secret-tool is unavailable to read ${where}: ${err instanceof Error ? err.message : String(err)}`);
  }
  try {
    const access = JSON.parse(raw) as Partial<S3Access>;
    if (typeof access.endpoint === "string" && typeof access.accessKeyId === "string" && typeof access.secretAccessKey === "string") {
      return { endpoint: access.endpoint, accessKeyId: access.accessKeyId, secretAccessKey: access.secretAccessKey };
    }
  } catch (err) {
    // reported below, without the entry's contents
    if (!(err instanceof SyntaxError)) throw err;
  }
  return new Error(`${where} is not {endpoint, accessKeyId, secretAccessKey}`);
}

/** Resolve R2 S3 access: prefer CI environment variables when present, otherwise fall back to the local keyring. */
export function resolveAccess(env: Record<string, string | undefined> = process.env): S3Access | Error {
  return envAccess(env) ?? keyringAccess();
}

const PART = 64 * 1024 * 1024;
const SIGNED_SECONDS = 300;

/** The splice-releases bucket through R2's S3 API. A file goes up in parts of 64 MiB, four at a time. Bun's client neither
 *  reads an object together with its etag nor writes on a condition, so those two are plain requests to a signed URL. */
export function s3Store(access: S3Access): Store {
  const client = new Bun.S3Client({ ...access, bucket: BUCKET, region: "auto" });
  return {
    async get(key) {
      // identity: a reply compressed on the way carries a weak etag, which no If-Match accepts.
      const reply = await fetch(client.presign(key, { method: "GET", expiresIn: SIGNED_SECONDS }), { headers: { "accept-encoding": "identity" } });
      if (reply.status === 404) return null;
      const etag = reply.headers.get("etag");
      if (!reply.ok || !etag) throw new Error(`reading ${BUCKET}/${key} failed: HTTP ${reply.status}`);
      return { bytes: await reply.bytes(), etag };
    },
    async replace(key, bytes, meta, etag) {
      const reply = await fetch(client.presign(key, { method: "PUT", expiresIn: SIGNED_SECONDS }), {
        method: "PUT",
        body: bytes,
        headers: { "content-type": meta.contentType, ...(etag === null ? { "if-none-match": "*" } : { "if-match": etag }) },
      });
      if (reply.status === 412) return false;
      if (!reply.ok) throw new Error(`writing ${BUCKET}/${key} failed: HTTP ${reply.status}`);
      return true;
    },
    async put(key, bytes, meta) {
      const writer = client.file(key).writer({ type: meta.contentType, partSize: PART, queueSize: 4, retry: 3 });
      try {
        writer.write(bytes);
        await writer.end();
      } catch (failed) {
        throw new Error(`writing ${BUCKET}/${key} failed: ${failed instanceof Error ? failed.message : String(failed)}`);
      }
    },
  };
}
