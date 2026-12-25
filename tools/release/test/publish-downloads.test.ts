// Goal (Oct 31: the download does not belong on GitHub, and Cloudflare suits it better, at
// splice.torad.ai/download): publishing a built release puts it on splice.torad.ai/download, where the installer and `splice upgrade` find it.
//
//   - after a publish, splice.torad.ai serves every file of the release byte for byte from /download/v<version>/,
//     cached for good, lists the release in /download/releases.json (a beta as a prerelease), never cached, and
//     /download/latest follows only a stable release;
//   - a release whose files do not match its sha256sums.txt, or other files under a published version, is refused with
//     nothing uploaded and the list unchanged;
//   - publishing the release that is already up succeeds and writes nothing, so a run that failed after the upload
//     can be run again;
//   - two publishes at once both end up in the list;
//   - no client is ever pointed at a version before all of its files are there: the list is written last.
//
// The store is in memory; the site in front of it is the real worker.
import { afterAll, describe, expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import worker, { type Bucket } from "../downloads/worker.ts";
import { envAccess, publish, type Store } from "../src/lib/downloads.ts";

const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});
const sha = (bytes: string) => createHash("sha256").update(bytes).digest("hex");

/** A built release: its files and the sums that bind them. */
function dist(version: string, tamper?: string, jar = `jar ${version}`): string {
  const dir = mkdtempSync(join(tmpdir(), "publish-downloads-"));
  dirs.push(dir);
  const files: Record<string, string> = {
    "splice.jar": jar,
    "splice-launch": `launcher ${version}`,
    "install.sh": `installer ${version}`,
    "LICENSE": "MIT",
  };
  for (const [name, body] of Object.entries(files)) writeFileSync(join(dir, name), body);
  const sums = Object.entries(files).map(([name, body]) => `${sha(name === tamper ? "other" : body)}  ${name}`).join("\n");
  writeFileSync(join(dir, "sha256sums.txt"), `${sums}\n`);
  return dir;
}

type Kept = { bytes: Uint8Array; contentType: string };

/** The website in front of nothing: these tests read only /download. */
const noSite = { fetch: async () => new Response("site: not found", { status: 404 }) };

const etagOf = (bytes: Uint8Array) => `"${createHash("md5").update(bytes).digest("hex")}"`;

/** The bucket in memory: what publish writes, and the R2 view the worker reads. */
function memory() {
  const kept = new Map<string, Kept>();
  const writes: string[] = [];
  let incompleteAtList: string[] | null = null;
  const store: Store = {
    async get(key) {
      const bytes = kept.get(key)?.bytes;
      return bytes ? { bytes, etag: etagOf(bytes) } : null;
    },
    async replace(key, bytes, meta, etag) {
      const current = kept.get(key)?.bytes;
      if ((current ? etagOf(current) : null) !== etag) return false;
      await store.put(key, bytes, meta);
      return true;
    },
    async put(key, bytes, meta) {
      if (key === "releases.json") {
        // Every version the new list names must be whole when the list lands.
        const named = (JSON.parse(new TextDecoder().decode(bytes)) as { tag_name: string }[]).map((r) => r.tag_name);
        const sums = named.map((tag) => kept.get(`${tag}/sha256sums.txt`));
        incompleteAtList = named.filter((tag, i) => {
          const list = sums[i] ? new TextDecoder().decode(sums[i]!.bytes) : "";
          return !list || list.trim().split("\n").some((line) => !kept.has(`${tag}/${line.split(/\s+/)[1]}`));
        });
      }
      writes.push(key);
      kept.set(key, { bytes, ...meta });
    },
  };
  const bucket: Bucket = {
    async get(key) {
      const k = kept.get(key);
      return k ? { size: k.bytes.length, httpEtag: `"${key}"`, httpMetadata: { contentType: k.contentType }, body: new Response(k.bytes).body! } : null;
    },
    async head(key) {
      const k = kept.get(key);
      return k ? { size: k.bytes.length, httpEtag: `"${key}"`, httpMetadata: { contentType: k.contentType } } : null;
    },
  };
  const get = (path: string) =>
    worker.fetch(new Request(`https://splice.torad.ai${path}`, { redirect: "manual" }), { RELEASES: bucket, ASSETS: noSite });
  return { store, kept, writes, get, incomplete: () => incompleteAtList };
}

const now = () => new Date("2026-10-31T20:00:00Z");

describe("release publish to splice.torad.ai", () => {
  test("a published stable release is served file for file, listed, and followed by /latest", async () => {
    const site = memory();
    const built = dist("0.4.0");
    expect(await publish(site.store, { version: "0.4.0", dist: built, now })).toBeUndefined();
    for (const name of ["splice.jar", "splice-launch", "install.sh", "LICENSE", "sha256sums.txt"]) {
      const reply = await site.get(`/download/v0.4.0/${name}`);
      expect(reply.status).toBe(200);
      expect(await reply.text()).toBe(await Bun.file(join(built, name)).text());
    }
    const list = JSON.parse(await (await site.get("/download/releases.json")).text());
    expect(list).toEqual([{ tag_name: "v0.4.0", prerelease: false, draft: false, published_at: "2026-10-31T20:00:00.000Z" }]);
    expect((await site.get("/download/latest/splice.jar")).headers.get("location")).toBe("https://splice.torad.ai/download/v0.4.0/splice.jar");
    expect(await (await site.get("/download/install.sh")).text()).toBe("installer 0.4.0");
    expect(site.incomplete()).toEqual([]);
  });

  test("a beta is listed first as a prerelease and /latest stays on the stable release", async () => {
    const site = memory();
    await publish(site.store, { version: "0.4.0", dist: dist("0.4.0"), now });
    expect(await publish(site.store, { version: "0.4.1-beta.1", dist: dist("0.4.1-beta.1"), now })).toBeUndefined();
    const list = JSON.parse(await (await site.get("/download/releases.json")).text());
    expect(list.map((r: { tag_name: string; prerelease: boolean }) => [r.tag_name, r.prerelease])).toEqual([["v0.4.1-beta.1", true], ["v0.4.0", false]]);
    expect(await (await site.get("/download/v0.4.1-beta.1/splice.jar")).text()).toBe("jar 0.4.1-beta.1");
    expect((await site.get("/download/latest/splice.jar")).headers.get("location")).toBe("https://splice.torad.ai/download/v0.4.0/splice.jar");
    expect(site.incomplete()).toEqual([]);
  });

  test("other files under a published version are refused and nothing is written", async () => {
    const site = memory();
    await publish(site.store, { version: "0.4.0", dist: dist("0.4.0"), now });
    const before = [...site.writes];
    const again = await publish(site.store, { version: "0.4.0", dist: dist("0.4.0", undefined, "another jar"), now });
    expect(again).toBeInstanceOf(Error);
    expect(String(again)).toContain("v0.4.0 is already published");
    expect(site.writes).toEqual(before);
  });

  test("publishing the release that is already up succeeds and writes nothing", async () => {
    const site = memory();
    await publish(site.store, { version: "0.4.0", dist: dist("0.4.0"), now });
    const before = [...site.writes];
    expect(await publish(site.store, { version: "0.4.0", dist: dist("0.4.0"), now })).toBeUndefined();
    expect(site.writes).toEqual(before);
  });

  test("a release published during another's upload, or between its read and write of the list, stays listed", async () => {
    const tags = async (site: ReturnType<typeof memory>) =>
      (JSON.parse(await (await site.get("/download/releases.json")).text()) as { tag_name: string }[]).map((r) => r.tag_name);
    for (const step of ["put", "replace"] as const) {
      const site = memory();
      await publish(site.store, { version: "0.3.0", dist: dist("0.3.0"), now });
      let raced = false;
      const beaten = async () => {
        if (raced) return;
        raced = true;
        expect(await publish(site.store, { version: "0.4.1-beta.1", dist: dist("0.4.1-beta.1"), now })).toBeUndefined();
      };
      const slow: Store = {
        ...site.store,
        async put(...args) {
          if (step === "put") await beaten();
          await site.store.put(...args);
        },
        async replace(...args) {
          if (step === "replace") await beaten();
          return site.store.replace(...args);
        },
      };
      expect(await publish(slow, { version: "0.4.0", dist: dist("0.4.0"), now })).toBeUndefined();
      expect(await tags(site), step).toEqual(["v0.4.0", "v0.4.1-beta.1", "v0.3.0"]);
    }
  });

  test("a file that does not match sha256sums.txt, or one the sums name that is missing, refuses before any upload", async () => {
    const site = memory();
    const tampered = await publish(site.store, { version: "0.4.0", dist: dist("0.4.0", "splice.jar"), now });
    expect(String(tampered)).toContain("splice.jar does not match sha256sums.txt");
    const missing = dist("0.4.0");
    rmSync(join(missing, "LICENSE"));
    const absent = await publish(site.store, { version: "0.4.0", dist: missing, now });
    expect(String(absent)).toContain("LICENSE");
    expect(site.writes).toEqual([]);
  });

  test("a published file is served cached for good, and the list as JSON never cached", async () => {
    const site = memory();
    await publish(site.store, { version: "0.4.0", dist: dist("0.4.0"), now });
    const jar = await site.get("/download/v0.4.0/splice.jar");
    expect(jar.headers.get("cache-control")).toBe("public, max-age=31536000, immutable");
    expect(jar.headers.get("content-type")).toBe("application/java-archive");
    const list = await site.get("/download/releases.json");
    expect(list.headers.get("cache-control")).toBe("no-cache");
    expect(list.headers.get("content-type")).toBe("application/json");
  });

  test("envAccess reads complete R2 credentials from env, refuses partial sets, and returns null when unset", () => {
    expect(envAccess({})).toBeNull();
    expect(
      envAccess({
        R2_ENDPOINT: "https://acct.r2.cloudflarestorage.com",
        R2_ACCESS_KEY_ID: "key-id",
        R2_SECRET_ACCESS_KEY: "secret-val",
      }),
    ).toEqual({
      endpoint: "https://acct.r2.cloudflarestorage.com",
      accessKeyId: "key-id",
      secretAccessKey: "secret-val",
    });
    const partial = envAccess({ R2_ENDPOINT: "https://acct.r2.cloudflarestorage.com", R2_ACCESS_KEY_ID: "key-id" });
    expect(partial).toBeInstanceOf(Error);
    expect(String(partial)).toContain("R2_SECRET_ACCESS_KEY");
    expect(String(partial)).not.toContain("key-id");
  });
});
