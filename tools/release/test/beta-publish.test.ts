// `release beta <version>` publishes and then tags. It never publishes a version it could not tag, a run that ends
// between the two is finished by the next one, and one build never takes another's tree away.
//
// Building and accepting are stand-ins in a checkout of its own; splice.torad.ai and its bucket are one local server.
import { afterAll, afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { join } from "node:path";
import { checkout, ended, removeCheckouts, VERSION } from "./build-fixture.ts";

setDefaultTimeout(60_000);

const TAG = `v${VERSION}`;
const trees: string[] = [];
afterAll(() => removeCheckouts(trees));
const servers: { stop(closeActive?: boolean): unknown }[] = [];
afterEach(() => {
  for (const server of servers.splice(0)) server.stop(true);
});

/** Stages dist/ as :app:stageRelease does, and writes the commit it built in BUILT. */
const STAGE = `
import { createHash } from "node:crypto";
import { appendFileSync, copyFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
const commit = Bun.spawnSync(["git", "rev-parse", "HEAD"]).stdout.toString().trim();
appendFileSync(process.env.BUILT, commit + "\\n");
mkdirSync("dist");
writeFileSync("dist/splice.jar", "jar of " + commit);
copyFileSync("app/src/main/dist/bin/splice-launch", "dist/splice-launch");
copyFileSync("install.sh", "dist/install.sh");
copyFileSync("docs/PROVENANCE.md", "dist/PROVENANCE.md");
for (const b of ["holder", "front"]) {
  copyFileSync("integrations/mcp-hub/build/bin/linuxX64/" + b + "ReleaseExecutable/splice-mcp-" + b + ".kexe", "dist/splice-mcp-" + b);
}
const names = ["splice.jar", "splice-launch", "install.sh", "PROVENANCE.md", "splice-mcp-holder", "splice-mcp-front"];
const sums = names.map((name) => createHash("sha256").update(readFileSync("dist/" + name)).digest("hex") + "  " + name + "\\n");
writeFileSync("dist/sha256sums.txt", sums.join(""));
`;
const ACCEPT = 'if (process.argv[2] === "accept" && process.env.REFUSE_BUNDLE) process.exit(1);\n';

/** The bucket behind R2's S3 API, and the same objects served under /download as the site does. */
function site() {
  const kept = new Map<string, Uint8Array>();
  const etag = (key: string): string | null => (kept.has(key) ? `"${createHash("sha256").update(kept.get(key)!).digest("hex")}"` : null);
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(request) {
      const key = decodeURIComponent(new URL(request.url).pathname).replace(/^\/(?:splice-releases|download)\//, "");
      const body = new Uint8Array(await request.arrayBuffer());
      const current = etag(key);
      if (request.method === "PUT") {
        const match = request.headers.get("if-match");
        if ((match !== null && match !== current) || (request.headers.get("if-none-match") === "*" && current !== null)) {
          return new Response(null, { status: 412 });
        }
        kept.set(key, body);
        return new Response(null, { headers: { etag: etag(key)! } });
      }
      return current === null ? new Response(null, { status: 404 }) : new Response(kept.get(key)!, { headers: { etag: current } });
    },
  });
  servers.push(server);
  const origin = `http://127.0.0.1:${server.port}`;
  const text = (key: string): string => new TextDecoder().decode(kept.get(key));
  return {
    kept, origin, text,
    listed: (): string[] => (JSON.parse(text("releases.json") || "[]") as { tag_name: string }[]).map((entry) => entry.tag_name),
  };
}

function fixture() {
  const repo = checkout({ gate: STAGE, release: ACCEPT });
  repo.keepHub();
  const live = site();
  const built = join(repo.dir, "built");
  return {
    ...repo,
    live,
    builds: (): string[] => (existsSync(built) ? readFileSync(built, "utf8").trim().split("\n") : []),
    originTag: (): string => repo.git("ls-remote", "origin", `refs/tags/${TAG}`).split("\t")[0]!,
    async beta(env: Record<string, string> = {}) {
      const run = await ended(repo.start("beta", VERSION, {
        BUILT: built, R2_ENDPOINT: live.origin, R2_ACCESS_KEY_ID: "key", R2_SECRET_ACCESS_KEY: "secret", ...env,
      }, live.origin));
      const tree = /the build tree is kept at (\S+) for a look/.exec(run.output)?.[1];
      if (tree) trees.push(tree);
      return { ...run, tree };
    },
  };
}

test("a beta is published and tagged at the commit it was built from", async () => {
  const f = fixture();
  const run = await f.beta();
  expect(run.output).toContain(`release beta: ${TAG} is live on`);
  expect(run.code).toBe(0);
  expect(f.live.listed()).toEqual([TAG]);
  expect(f.live.text(`${TAG}/splice.jar`)).toBe(`jar of ${f.first}`);
  expect(f.originTag()).toBe(f.first);
  expect(f.git("worktree", "list").split("\n").length).toBe(1);
});

test("a beta whose tag origin refused is finished by the next run: the published commit is tagged, nothing is rebuilt", async () => {
  const f = fixture();
  const hook = join(f.origin, "hooks/pre-receive");
  writeFileSync(hook, "#!/bin/sh\necho 'no pushes now' >&2\nexit 1\n", { mode: 0o755 });
  const stopped = await f.beta();
  expect(stopped.output).toContain("no pushes now");
  expect(stopped.code).toBe(1);
  expect(f.live.listed()).toEqual([TAG]);
  expect(f.originTag()).toBe("");

  rmSync(hook);
  f.commit("main goes on");
  const published = f.live.text(`${TAG}/sha256sums.txt`);
  const finished = await f.beta();
  expect(finished.output).toContain(`origin now has it at ${f.first}`);
  expect(finished.code).toBe(0);
  expect(f.originTag()).toBe(f.first);
  expect(f.builds()).toEqual([f.first]);
  expect(f.live.text(`${TAG}/sha256sums.txt`)).toBe(published);

  const again = await f.beta();
  expect(again.output).toContain(`${TAG} is already published`);
  expect(again.code).toBe(1);
});

test("a local tag at another commit stops the beta before anything is built or published", async () => {
  const f = fixture();
  f.git("tag", TAG);
  const main = f.commit("the beta's commit");
  const run = await f.beta();
  expect(run.output).toContain(`this checkout's own tag ${TAG} is at ${f.first}, not at ${main}`);
  expect(run.code).toBe(1);
  expect(f.builds()).toEqual([]);
  expect([...f.live.kept.keys()]).toEqual([]);
});

test("an origin that does not answer for the tag stops the beta before anything is published", async () => {
  const f = fixture();
  f.git("push", "-q", "origin", `${f.first}:refs/tags/${TAG}`);
  f.refuse("ls-remote*");
  const run = await f.beta();
  expect(run.output).toContain(`origin did not say whether it has the tag ${TAG}`);
  expect(run.output).toContain("fatal: unable to access origin");
  expect(run.code).toBe(1);
  expect([...f.live.kept.keys()]).toEqual([]);
});

test("the tree of a build that was refused stays for a look while the next build has its own", async () => {
  const f = fixture();
  const refused = await f.beta({ REFUSE_BUNDLE: "1" });
  expect(refused.code).toBe(1);
  expect(refused.tree).toBeDefined();
  expect(readFileSync(join(refused.tree!, "dist/splice.jar"), "utf8")).toBe(`jar of ${f.first}`);

  const next = await f.beta();
  expect(next.output).toContain(`release beta: ${TAG} is live on`);
  expect(next.code).toBe(0);
  expect(existsSync(join(refused.tree!, "dist/splice.jar"))).toBe(true);
});
