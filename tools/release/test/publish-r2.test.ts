// `release publish <version> --dist <dir>` against a bucket that answers over HTTP the way R2 does: what is up is whole
// and is one build's, whoever else publishes at that moment, and what the command says afterwards is true.
import { afterAll, afterEach, describe, expect, setDefaultTimeout, test } from "bun:test";
import { chmodSync, closeSync, constants, mkdtempSync, openSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";

setDefaultTimeout(60_000);

const REPO = join(import.meta.dir, "..", "..", "..");
const SUMS = "v1.2.3/sha256sums.txt";
const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});
function folder(): string {
  const dir = mkdtempSync(join(tmpdir(), "publish-r2-"));
  dirs.push(dir);
  return dir;
}
const sha = (bytes: string | Uint8Array): string => createHash("sha256").update(bytes).digest("hex");
const text = (bytes: Uint8Array | undefined): string => new TextDecoder().decode(bytes);

/** A built release of [version]; [label] tells two builds of one version apart, and [bound] is what its sums name. */
function built(label: string, version = "1.2.3", bound = ["splice.jar", "splice-launch", "install.sh", "LICENSE"]): string {
  const dir = folder();
  const files: Record<string, string> = {
    "splice.jar": `jar ${label}`,
    "splice-launch": `#!/bin/sh\nSPLICE_GATEWAY_VERSION="${version}"\n# ${label}\n`,
    "install.sh": `installer ${label}`,
    LICENSE: "MIT",
  };
  for (const [name, body] of Object.entries(files)) writeFileSync(join(dir, name), body);
  writeFileSync(join(dir, "sha256sums.txt"), bound.map((name) => `${sha(files[name]!)}  ${name}\n`).join(""));
  return dir;
}

interface Asked {
  readonly method: string;
  readonly key: string;
  /** the access key the request was signed with, which tells two publishers apart */
  readonly by: string;
}

const servers: { stop(closeActive?: boolean): unknown }[] = [];
afterEach(() => {
  for (const server of servers.splice(0)) server.stop(true);
});

/** The bucket. [on] runs before a request is handled, and an answer it gives stands in for the bucket's; a write for
 *  which [loses] is true is kept and then answered with an error, as when the reply is lost on the way back. */
function bucket() {
  const kept = new Map<string, Uint8Array>();
  const r2 = {
    kept,
    on: async (_asked: Asked): Promise<Response | undefined> => undefined,
    loses: (_asked: Asked): boolean => false,
    endpoint: "",
    list: (): string[] => (JSON.parse(text(kept.get("releases.json")) || "[]") as { tag_name: string }[]).map((entry) => entry.tag_name),
  };
  const etag = (key: string): string | null => (kept.has(key) ? `"${sha(kept.get(key)!)}"` : null);
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    idleTimeout: 60,
    async fetch(request) {
      const url = new URL(request.url);
      const body = new Uint8Array(await request.arrayBuffer());
      const signature = `${request.headers.get("authorization") ?? ""} ${url.searchParams.get("X-Amz-Credential") ?? ""}`;
      const asked: Asked = {
        method: request.method,
        key: decodeURIComponent(url.pathname.replace("/splice-releases/", "")),
        by: /(build-[ab])\//.exec(signature)?.[1] ?? "nobody",
      };
      const instead = await r2.on(asked);
      if (instead) return instead;
      const current = etag(asked.key);
      if (request.method === "PUT") {
        const match = request.headers.get("if-match");
        if ((match !== null && match !== current) || (request.headers.get("if-none-match") === "*" && current !== null)) {
          return new Response("<Error><Code>PreconditionFailed</Code></Error>", { status: 412 });
        }
        kept.set(asked.key, body);
        if (r2.loses(asked)) return new Response("<Error><Code>InternalError</Code></Error>", { status: 500 });
        return new Response(null, { headers: { etag: etag(asked.key)! } });
      }
      return current === null
        ? new Response("<Error><Code>NoSuchKey</Code></Error>", { status: 404 })
        : new Response(kept.get(asked.key)!, { headers: { etag: current } });
    },
  });
  servers.push(server);
  r2.endpoint = `http://127.0.0.1:${server.port}`;
  return r2;
}

async function publish(dist: string, env: Record<string, string | undefined>, version = "1.2.3") {
  const run = Bun.spawn([process.execPath, "tools/release", "publish", version, "--dist", dist], {
    cwd: REPO,
    env: { ...process.env, ...env },
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr, code] = await Promise.all([run.stdout.text(), run.stderr.text(), run.exited]);
  return { code, output: `${stdout}${stderr}` };
}
const access = (r2: { endpoint: string }, by = "build-a") => ({ R2_ENDPOINT: r2.endpoint, R2_ACCESS_KEY_ID: by, R2_SECRET_ACCESS_KEY: "secret" });

/** The release in the bucket is [dist]'s, sums and files alike. */
function expectWhole(kept: ReadonlyMap<string, Uint8Array>, dist: string): void {
  expect(text(kept.get(SUMS))).toBe(readFileSync(join(dist, "sha256sums.txt"), "utf8"));
  for (const name of ["splice.jar", "splice-launch", "install.sh", "LICENSE"]) {
    expect(text(kept.get(`v1.2.3/${name}`)), name).toBe(readFileSync(join(dist, name), "utf8"));
  }
}

describe("a release that is not whole", () => {
  test("is refused when its sums leave out a file every install downloads", async () => {
    const all = ["splice.jar", "splice-launch", "install.sh", "LICENSE"];
    for (const absent of ["splice.jar", "splice-launch", "install.sh"]) {
      const r2 = bucket();
      const run = await publish(built("a", "1.2.3", all.filter((name) => name !== absent)), access(r2));
      expect(run.output).toContain(`sha256sums.txt does not name ${absent}, which every install downloads`);
      expect(run.code).toBe(1);
      expect([...r2.kept.keys()]).toEqual([]);
    }
  });

  test("is refused when its launcher's version line goes on after the version", async () => {
    const r2 = bucket();
    const dist = built("a");
    const launcher = 'SPLICE_GATEWAY_VERSION="1.2.3" # not a marker\n';
    writeFileSync(join(dist, "splice-launch"), launcher);
    const sums = readFileSync(join(dist, "sha256sums.txt"), "utf8");
    writeFileSync(join(dist, "sha256sums.txt"), sums.replace(/^.*  splice-launch$/m, `${sha(launcher)}  splice-launch`));
    const run = await publish(dist, access(r2));
    expect(run.output).toContain("splice-launch names no version, not 1.2.3");
    expect(run.code).toBe(1);
    expect([...r2.kept.keys()]).toEqual([]);
  });

  test("is not made by staging again: the sums that go up are the ones the files were checked against", async () => {
    const r2 = bucket();
    const dist = built("a");
    const sums = join(dist, "sha256sums.txt");
    const checked = readFileSync(sums, "utf8");
    rmSync(sums);
    // A pipe gives its first reader these sums and a second one another build's.
    writeFileSync(join(dist, "first"), checked);
    writeFileSync(join(dist, "second"), readFileSync(join(built("b"), "sha256sums.txt")));
    const stager = Bun.spawn(["sh", "-ec", 'mkfifo "$1"; cat first > "$1"; sleep 1; cat second > "$1"', "sh", sums], { cwd: dist });
    while (!(await Bun.file(sums).stat().then(() => true, () => false))) await Bun.sleep(5);
    try {
      const run = await publish(dist, access(r2));
      expect(run.output).toContain("release publish: v1.2.3 is live");
      expect(run.code).toBe(0);
      expect(text(r2.kept.get(SUMS))).toBe(checked);
    } finally {
      // A reader that stays lets the stager write its second sums and end, whoever read the first.
      const reader = openSync(sums, constants.O_RDONLY | constants.O_NONBLOCK);
      await stager.exited;
      closeSync(reader);
    }
  });
});

describe("two publishes at once", () => {
  test("of different builds under one version leave the first one's files as they are", async () => {
    const r2 = bucket();
    const [first, second] = [built("a"), built("b")];
    let winner: Awaited<ReturnType<typeof publish>> | undefined;
    r2.on = async ({ method, by }) => {
      if (by === "build-b" && method === "PUT" && winner === undefined) winner = await publish(first, access(r2));
      return undefined;
    };
    const loser = await publish(second, access(r2, "build-b"));
    expect(winner?.output).toContain("release publish: v1.2.3 is live");
    expect(loser.output).toContain("v1.2.3 is reserved for another build");
    expect(loser.code).toBe(1);
    expectWhole(r2.kept, first);
    expect(r2.list()).toEqual(["v1.2.3"]);
  });

  test("of two versions are both listed when one lands between the other's read and write of the list", async () => {
    const r2 = bucket();
    let other: Awaited<ReturnType<typeof publish>> | undefined;
    r2.on = async ({ method, key, by }) => {
      if (by === "build-a" && method === "PUT" && key === "releases.json" && other === undefined) {
        other = await publish(built("b", "1.2.4-beta.1"), access(r2, "build-b"), "1.2.4-beta.1");
      }
      return undefined;
    };
    const run = await publish(built("a"), access(r2));
    expect(run.output).toContain("release publish: v1.2.3 is live");
    expect(other?.code).toBe(0);
    expect(r2.list()).toEqual(["v1.2.3", "v1.2.4-beta.1"]);
  });
});

test("an upload that stopped halfway is finished by the same build, and by no other", async () => {
  const r2 = bucket();
  const dist = built("a");
  r2.on = async ({ method, key }) => (method === "PUT" && key.endsWith("/install.sh") ? new Response("denied", { status: 403 }) : undefined);
  const stopped = await publish(dist, access(r2));
  expect(stopped.output).toContain("(releases.json was not changed)");
  expect(stopped.code).toBe(1);
  expect(r2.list()).toEqual([]);

  r2.on = async () => undefined;
  const other = await publish(built("b"), access(r2));
  expect(other.output).toContain("v1.2.3 is reserved for another build");
  expect(other.code).toBe(1);
  expect(r2.list()).toEqual([]);

  const again = await publish(dist, access(r2));
  expect(again.output).toContain("release publish: v1.2.3 is live");
  expect(again.code).toBe(0);
  expectWhole(r2.kept, dist);
  expect(r2.list()).toEqual(["v1.2.3"]);
});

describe("when the list's write gets no good answer", () => {
  const isList = ({ method, key }: Asked): boolean => method === "PUT" && key === "releases.json";

  test("a release that is listed all the same is reported live", async () => {
    const r2 = bucket();
    r2.loses = isList;
    const run = await publish(built("a"), access(r2));
    expect(r2.list()).toEqual(["v1.2.3"]);
    expect(run.output).toContain("release publish: v1.2.3 is live");
    expect(run.code).toBe(0);
  });

  test("a list that cannot be read afterwards leaves the outcome open, with the write's failure", async () => {
    const r2 = bucket();
    let written = false;
    r2.loses = (asked) => (written ||= isList(asked));
    r2.on = async () => (written ? new Response("down", { status: 503 }) : undefined);
    const run = await publish(built("a"), access(r2));
    expect(run.output).toContain("writing splice-releases/releases.json failed: HTTP 500");
    expect(run.output).toContain("v1.2.3 may be listed or not");
    expect(run.output).not.toContain("was not changed");
    expect(run.code).toBe(1);
  });

  test("a write that did not land is reported as not listed", async () => {
    const r2 = bucket();
    r2.on = async (asked) => (isList(asked) ? new Response("down", { status: 503 }) : undefined);
    const run = await publish(built("a"), access(r2));
    expect(run.output).toContain("writing splice-releases/releases.json failed: HTTP 503 (releases.json does not list v1.2.3)");
    expect(run.code).toBe(1);
    expect(r2.list()).toEqual([]);
  });
});

test("a keyring entry that is not three filled-in fields is named without showing what it holds", async () => {
  const entries = [null, "text", { endpoint: "", accessKeyId: "", secretAccessKey: "" }, { endpoint: "https://r2.invalid", accessKeyId: "the-key-id", secretAccessKey: "  " }];
  for (const entry of entries) {
    const bin = folder();
    writeFileSync(join(bin, "secret-tool"), `#!/bin/sh\nprintf '%s' '${JSON.stringify(entry)}'\n`);
    chmodSync(join(bin, "secret-tool"), 0o755);
    const run = await publish(built("a"), {
      R2_ENDPOINT: undefined, R2_ACCESS_KEY_ID: undefined, R2_SECRET_ACCESS_KEY: undefined, PATH: `${bin}:${process.env.PATH}`,
    });
    expect(run.output).toContain("splice-releases-s3 is not {endpoint, accessKeyId, secretAccessKey}");
    expect(run.output).not.toContain("the-key-id");
    expect(run.output).not.toContain("TypeError");
    expect(run.code).toBe(1);
  }
});
