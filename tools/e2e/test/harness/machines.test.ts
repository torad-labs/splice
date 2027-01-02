// `e2e machines` proves upgrades on virtual machines. A run costs minutes and a receipt is what a release is cut on,
// so the parts that decide what a machine is given must be right without a machine: what is refused before anything
// boots, which bytes are served as a release, which key reaches a provider, and what a stamped build says it is.
import { expect, test } from "bun:test";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { CLAUDE_MODEL, ClaudeStandIn } from "../../src/machines/claude.ts";
import { Providers, type Seen } from "../../src/machines/providers.ts";
import { type Receipt, RECEIPT_KIND, RECEIPT_SCHEMA, writeReceipt } from "../../src/machines/receipt.ts";
import { type Assets, type Candidate, parseSums, ReleaseServer, sha256 } from "../../src/machines/releases.ts";
import { nextPatch, stamp } from "../../src/machines/stamp.ts";
import { Scene } from "./scene.ts";

/** A program that would be the emulator: it leaves a line if the command ever starts it. */
const EMULATOR = String.raw`
import { appendFileSync } from "node:fs";
import { join } from "node:path";
appendFileSync(join(import.meta.dir, "started.log"), process.argv.slice(2).join(" ") + "\n");
`;

test("with no emulator installed the command says what to install and boots nothing", async () => {
  using scene = new Scene();
  const run = await scene.run(["machines"], { PATH: scene.bin });
  expect(run.code).toBe(2);
  expect(run.text).toContain("qemu-img are needed");
  expect(run.text).toMatch(/brew install qemu|apt-get install/);
});

test("--list names each row, the release it upgrades from, when it runs and whether it can run yet, and starts no machine", async () => {
  using scene = new Scene();
  scene.program("qemu-system-aarch64", EMULATOR);
  scene.program("qemu-system-x86_64", EMULATOR);
  scene.program("qemu-img", EMULATOR);
  const run = await scene.run(["machines", "--list"], { PATH: scene.bin });
  expect(run.code).toBe(0);
  expect(run.text).toMatch(/^linux-0\.9\.0-gateway\tfrom v0\.9\.0\tpr\truns$/m);
  expect(run.text).toMatch(/^linux-0\.3\.2-heads\tfrom v0\.3\.2\tpr\tcannot be laid down yet$/m);
  expect(run.text).toMatch(/^macos-0\.9\.0-desktop-remote\tfrom v0\.9\.0\tnightly\t/m);
  expect(scene.read("started.log")).toBe("");
});

test("--show says in words what a row's install is, what the person must see and what must still work", async () => {
  using scene = new Scene();
  const run = await scene.run(["machines", "--show", "linux-0.9.0-share-client-remote"]);
  expect(run.code).toBe(0);
  // The shape was last made by 0.6.4, so the install the row upgrades began there.
  expect(run.text).toContain("upgrading from v0.6.4, then v0.9.0");
  expect(run.text).toContain("machines: client, host");
  expect(run.text).toContain("sees-joined: Told that it joined the gateway it had used and holds a device key, with nothing to type");
  expect(run.text).toContain("sees-resume-list: Every session that has to be resumed is listed");
  expect(run.text).toContain("tailnet-key-untyped:");
  expect(run.text).toContain("nothing-sent: No provider was sent a turn by the install, the upgrade or the rollback");
});

test("where Claude Code is signed in, a row claims that nobody is asked to sign in to Claude again and that Claude Code's own login still works", async () => {
  using scene = new Scene();
  const signedIn = await scene.run(["machines", "--show", "linux-0.9.0-gateway-login"]);
  expect(signedIn.code).toBe(0);
  expect(signedIn.text).toContain("claude: login");
  expect(signedIn.text).toContain("sees-no-claude-sign-in: Nothing the upgrade printed, and nothing a turn printed after it, asks the person to sign in to Claude");
  expect(signedIn.text).toContain("claude-on-machine-login: A turn on one of Claude's own models is answered through `claude-splice` on the Claude login the machine already had");
  expect(signedIn.text).toContain("claude-code-login-intact: Plain `claude`, outside Splice, still answers a turn on its own login");
  expect(signedIn.text).not.toContain("claude-accounts-pooled:");
  // An account added to Splice as well stays in the pool beside the machine's own login.
  const both = await scene.run(["machines", "--show", "linux-0.9.0-gateway-login-and-account"]);
  expect(both.text).toContain("claude-accounts-pooled: The Claude account added to Splice and the machine's own login are both in the pool");
  // A machine with no Claude login claims none of it, and every such row runs on pull requests beside the named shapes.
  const plain = await scene.run(["machines", "--show", "linux-0.9.0-gateway"]);
  expect(plain.text).toContain("claude: none");
  expect(plain.text).not.toContain("claude-on-machine-login:");
  const list = (await scene.run(["machines", "--list"])).text.split("\n").map((line) => line.split("\t"));
  for (const id of ["linux-0.7.3-gateway-login", "linux-0.9.0-gateway-login", "linux-main-gateway-login", "linux-0.3.2-heads-login", "linux-0.9.0-heads-login"]) {
    expect(list.find(([name]) => name === id)?.[2]).toBe("pr");
  }
});

test("a row whose right outcome is that the upgrade does not happen claims the old version still works, and nothing of the move", async () => {
  using scene = new Scene();
  const list = await scene.run(["machines", "--list"]);
  const readOnly = list.text.split("\n").map((line) => line.split("\t")[0]!).find((name) => name.endsWith("-read-only"));
  expect(readOnly).toBeDefined();
  const run = await scene.run(["machines", "--show", readOnly!]);
  expect(run.text).toContain("sees-read-only: Told that splice.toml cannot be written and that nothing was changed");
  expect(run.text).toContain("stays-old: The machine goes on running the version it had");
  expect(run.text).toContain("sessions-kept-bytes:");
  expect(run.text).not.toContain("upgraded:");
  expect(run.text).not.toContain("rollback-exact:");
});

test("the table has no row that cannot exist, no two rows with one name, and no pair of values without a row", async () => {
  using scene = new Scene();
  const run = await scene.run(["machines", "--coverage"]);
  expect(run.text).toMatch(/^\d+ rows, 30 of them named shapes; every pair of values an install can have together is in a row$/m);
  expect(run.code).toBe(0);
});

test("a row the harness cannot lay down yet is not skipped: its receipt fails every claim and names what is missing", async () => {
  using scene = new Scene();
  const jar = scene.write("app.jar", "not a jar: this row starts nothing that would open it");
  const shim = join(import.meta.dir, "../../../../app/src/main/dist/bin/splice-launch");
  const out = scene.path("receipts");
  // No emulator is on PATH: a row that starts no machine needs none.
  const run = await scene.run(["machines", "--row", "linux-0.9.0-heads", "--jar", jar, "--shim", shim, "--out", out]);
  expect(run.text).toContain("0 of 1 row(s) passed");
  expect(run.code).toBe(1);
  const receipt = JSON.parse(readFileSync(join(out, "linux-0.9.0-heads", "receipt.json"), "utf8")) as Receipt;
  expect(receipt.verdict).toBe("fail");
  expect(receipt.aborted).toContain('not run: the harness cannot lay down shape "heads"');
  expect(receipt.build.jarSha256).toBe(sha256(readFileSync(jar)));
  expect(receipt.scenario.shape).toContain("Heads only");
  const verdicts = new Map(receipt.assertions.map((assertion) => [assertion.id, `${assertion.about} ${assertion.verdict} ${assertion.detail}`]));
  expect(verdicts.get("sees-head-commands")).toBe("sees fail not run");
  expect(verdicts.get("old-names-resolve")).toBe("works fail not run");
  expect(verdicts.get("rollback-exact")).toBe("works fail not run");
  expect([...verdicts.values()].every((verdict) => verdict.endsWith("fail not run"))).toBe(true);
});

test("a row nobody defined is refused before an image is fetched or a machine started", async () => {
  using scene = new Scene();
  scene.program("qemu-system-aarch64", EMULATOR);
  scene.program("qemu-system-x86_64", EMULATOR);
  scene.program("qemu-img", EMULATOR);
  const run = await scene.run(["machines", "--row", "windows-95"], { PATH: scene.bin, SPLICE_MACHINES_CACHE: scene.path("cache") });
  expect(run.code).toBe(2);
  expect(run.text).toContain("no such row: windows-95");
  expect(scene.read("started.log")).toBe("");
  expect(existsSync(scene.path("cache"))).toBe(false);
});

/** A download site that serves `files`, and a release whose manifest lists `listed` with those checksums. */
function release(scene: Scene, listed: Record<string, string>, files: Record<string, string>) {
  const origin = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: (request) => {
      const body = files[new URL(request.url).pathname.slice(1)];
      return body === undefined ? new Response("", { status: 404 }) : new Response(body);
    },
  });
  const dir = scene.path("release");
  mkdirSync(dir, { recursive: true });
  const sums = new Map(Object.entries(listed).map(([name, body]) => [name, sha256(body)]));
  const assets: Assets = { dir, version: "0.0.1", sums, origin: `http://127.0.0.1:${origin.port}` };
  const releases = new ReleaseServer();
  releases.mount("v0.0.1", assets);
  return { origin, releases, dir, at: (name: string) => fetch(`http://127.0.0.1:${releases.port}/v0.0.1/${name}`) };
}

test("a file whose bytes are not the ones its release lists is neither served nor kept", async () => {
  using scene = new Scene();
  const site = release(scene, { "install.sh": "echo published" }, { "install.sh": "echo tampered" });
  try {
    const answer = await site.at("install.sh");
    expect(answer.status).toBe(404);
    expect(await answer.text()).toContain("does not match the checksum its release lists");
    expect(existsSync(join(site.dir, "install.sh"))).toBe(false);
    expect(site.releases.served.map((line) => `${line.status} ${line.path}`)).toEqual(["404 /v0.0.1/install.sh"]);
  } finally {
    site.releases.stop();
    site.origin.stop(true);
  }
});

test("a listed file is verified once and then served from the machine's own cache, and an unlisted one never", async () => {
  using scene = new Scene();
  const site = release(scene, { "splice-launch": "#!/bin/sh\n" }, { "splice-launch": "#!/bin/sh\n", "extra.sh": "echo extra" });
  try {
    expect(await (await site.at("splice-launch")).text()).toBe("#!/bin/sh\n");
    await site.origin.stop(true);
    const again = await site.at("splice-launch");
    expect(again.status).toBe(200);
    expect(await again.text()).toBe("#!/bin/sh\n");
    expect((await site.at("extra.sh")).status).toBe(404);
    expect((await site.at("../release/splice-launch")).status).toBe(404);
  } finally {
    site.releases.stop();
    site.origin.stop(true);
  }
});

test("a turn reaches the provider only with the key seeded on the machine, and each one is recorded", async () => {
  const seeded = `canary-${crypto.randomUUID()}`;
  const providers = await Providers.start(seeded);
  try {
    const turn = (key: string) => fetch(`http://127.0.0.1:${providers.ports.chat}/chat/completions`, {
      method: "POST",
      headers: { authorization: `Bearer ${key}`, "content-type": "application/json" },
      body: JSON.stringify({ model: "mock-chat", stream: false, messages: [{ role: "user", content: "hello" }] }),
    });
    const answered = await turn(seeded);
    expect(answered.status).toBe(200);
    expect(JSON.stringify(await answered.json())).toContain("END");
    expect((await turn("mock-chat-key")).status).toBe(401);
    expect(providers.turns().map((seen) => `${seen.provider} ${seen.model} ${seen.status}`)).toEqual(["chat mock-chat 200", "chat mock-chat 401"]);
  } finally {
    providers.stop();
  }
});

test("the Claude stand-in answers only the row's login, under Claude's own name, and a renewal ends the tokens it replaces", async () => {
  const login = ClaudeStandIn.login();
  const seen: Seen[] = [];
  const standIn = ClaudeStandIn.start(login, (request) => seen.push(request));
  // A client that is told Claude's name is this computer, and trusts the authority the row made: what a row's machine is.
  const ask = (path: string, token?: string, body?: unknown, trusted = true) => fetch(`https://127.0.0.1:${standIn.port}${path}`, {
    method: body ? "POST" : "GET", headers: token ? { authorization: `Bearer ${token}` } : {}, ...(body ? { body: JSON.stringify(body) } : {}),
    tls: { serverName: "api.anthropic.com", ...(trusted ? { ca: standIn.ca } : {}) },
  } as RequestInit);
  const turn = { model: CLAUDE_MODEL, stream: false, messages: [{ role: "user", content: "Count." }] };
  try {
    expect((await ask("/v1/messages", undefined, turn)).status).toBe(401);
    expect((await ask("/v1/messages", "a-token-from-somewhere-else", turn)).status).toBe(401);
    const answered = await ask("/v1/messages", login.access, turn);
    expect(answered.status).toBe(200);
    expect(await answered.text()).toContain("END");
    expect(await (await ask("/v1/messages", login.access, { ...turn, stream: true })).text()).toContain("event: message_stop");
    // Nothing that does not trust the row's own authority takes the stand-in for Claude.
    expect(ask("/v1/models", login.access, undefined, false)).rejects.toThrow();

    // The login's hour is up. Its refresh token renews it once, and both old tokens are dead from then on.
    standIn.expire();
    expect((await ask("/v1/messages", login.access, turn)).status).toBe(401);
    const renewed = await ask("/v1/oauth/token", undefined, { grant_type: "refresh_token", refresh_token: login.refresh });
    expect(renewed.status).toBe(200);
    const tokens = await renewed.json() as { access_token: string; refresh_token: string };
    expect((await ask("/v1/messages", tokens.access_token, turn)).status).toBe(200);
    expect((await ask("/v1/messages", login.access, turn)).status).toBe(401);
    expect((await ask("/v1/oauth/token", undefined, { grant_type: "refresh_token", refresh_token: login.refresh })).status).toBe(400);
    expect(standIn.renewals.length).toBe(1);

    // The record says what each turn was signed with, and holds no token.
    expect(seen.filter((request) => request.path === "/v1/messages").map((request) => `${request.status} ${request.auth}`)).toEqual([
      "401 none", "401 other", "200 login", "200 login", "401 stale", "200 login", "401 stale",
    ]);
    for (const secret of standIn.secrets) expect(JSON.stringify(seen)).not.toContain(secret);
    expect(standIn.secrets).toContain(tokens.refresh_token);
  } finally {
    standIn.stop();
  }
});

test("a stamped build says the next patch version in its classes, its launcher and its manifest, and nowhere else", () => {
  using scene = new Scene();
  const dir = scene.path("staged");
  const classes = scene.path("classes");
  mkdirSync(join(classes, "splice/core"), { recursive: true });
  mkdirSync(join(classes, "other"), { recursive: true });
  mkdirSync(dir);
  writeFileSync(join(classes, "splice/core/Versions.class"), Buffer.from("\u0001\u0000\u00050.9.0 and again 0.9.0", "latin1"));
  writeFileSync(join(classes, "other/Library.class"), "a library that mentions 0.9.0");
  const jar = Bun.spawnSync(["jar", "--create", "--file", join(dir, "splice.jar"), "-C", classes, "."], { stderr: "pipe" });
  expect(jar.stderr.toString()).toBe("");
  writeFileSync(join(dir, "splice-launch"), '#!/bin/sh\nSPLICE_SHIM_VERSION="shim-45"\nSPLICE_GATEWAY_VERSION="0.9.0"\necho "since 0.9.0"\n');
  writeFileSync(join(dir, "install.sh"), "echo install\n");
  const staged: Candidate = {
    dir, version: "0.9.0", sums: new Map([["install.sh", sha256("echo install\n")]]),
    commit: "c", tree: "t", dirty: [], jarSha256: "j",
  };
  const stamped = stamp(staged, nextPatch("0.9.0"));
  const member = (name: string) => Bun.spawnSync(["unzip", "-p", join(dir, "splice.jar"), name]).stdout.toString("latin1");
  expect(stamped.version).toBe("0.9.1");
  expect(stamped.stampedFrom).toBe("0.9.0");
  expect(member("splice/core/Versions.class")).toBe("\u0001\u0000\u00050.9.1 and again 0.9.1");
  expect(member("other/Library.class")).toBe("a library that mentions 0.9.0");
  expect(readFileSync(join(dir, "splice-launch"), "utf8")).toBe('#!/bin/sh\nSPLICE_SHIM_VERSION="shim-45"\nSPLICE_GATEWAY_VERSION="0.9.1"\necho "since 0.9.0"\n');
  const manifest = parseSums(readFileSync(join(dir, "sha256sums.txt"), "utf8"));
  for (const name of ["splice.jar", "splice-launch", "install.sh"]) expect(manifest.get(name)).toBe(sha256(readFileSync(join(dir, name))));
});

test("a run leaves a page with the whole matrix against its receipts: the row it ran, and every row that has none", async () => {
  using scene = new Scene();
  const jar = scene.write("app.jar", "not a jar: this row starts nothing that would open it");
  const shim = join(import.meta.dir, "../../../../app/src/main/dist/bin/splice-launch");
  const out = scene.path("receipts");
  await scene.run(["machines", "--row", "linux-0.9.0-heads", "--jar", jar, "--shim", shim, "--out", out]);
  const page = readFileSync(join(out, "summary.md"), "utf8");
  expect(page).toContain(`jar \`${sha256(readFileSync(jar)).slice(0, 12)}\``);
  expect(page).toMatch(/\*\*0 of (\d+) rows pass\.\*\* 1 fail and \d+ have no receipt for this build\./);
  expect(page).toContain("This build is not proven: a release needs a passing receipt for every row.");
  expect(page).toMatch(/^\| `linux-0\.9\.0-heads` \| v0\.9\.0 \| Heads only .* \| \*\*fail\*\*, not run \| not run: the harness cannot lay down shape "heads"/m);
  expect(page).toMatch(/^\| `linux-0\.9\.0-gateway` \| v0\.9\.0 \| A gateway already, with no heads \| \*\*no receipt\*\* \| \|$/m);
  // A row that began on an older release says the way it came.
  expect(page).toMatch(/^\| `linux-0\.9\.0-share-client-remote` \| v0\.6\.4 → v0\.9\.0 \|/m);
  const again = await scene.run(["machines", "--summary", "--out", out]);
  expect(again.text).toContain(page.trim());
  expect(again.code).toBe(1);
});

test("only receipts for the one build count: every row passing on it is proven, and a row proven on another build is not", async () => {
  using scene = new Scene();
  const out = scene.path("receipts");
  const rows = (await scene.run(["machines", "--list"])).text.trim().split("\n").map((line) => line.split("\t")[0]!);
  const receipt = (row: string, build: { tree: string; jarSha256: string; dirty?: string[] }, at: string): Receipt => ({
    kind: RECEIPT_KIND, schema: RECEIPT_SCHEMA, row, scenario: {}, at, seconds: 1,
    build: { commit: "c0ffee", version: "1.0.0", dirty: [], ...build },
    from: { release: "v0.9.0", origin: "" }, before: {}, after: {}, shown: [], providerTurns: [],
    assertions: [{ id: "upgraded", about: "works", claim: "The upgrade finishes", verdict: "pass", detail: "" }], verdict: "pass",
  });
  const release = { tree: "aaaa1111", jarSha256: "bbbb2222" };
  for (const row of rows) writeReceipt(join(out, row, "receipt.json"), receipt(row, release, "2027-01-02T10:00:00.000Z"));
  const proven = await scene.run(["machines", "--summary", "--out", out]);
  expect(proven.text).toContain(`**${rows.length} of ${rows.length} rows pass.**`);
  expect(proven.text).toContain("Every row of the matrix is proven on this build.");
  expect(proven.code).toBe(0);

  // One row is run again on a later build. Asked about the release build, its older receipt still counts for it.
  writeReceipt(join(out, "later", rows[0]!, "receipt.json"), receipt(rows[0]!, { tree: "cccc3333", jarSha256: "dddd4444" }, "2027-01-02T11:00:00.000Z"));
  const newest = await scene.run(["machines", "--summary", "--out", out]);
  expect(newest.text).toContain(`**1 of ${rows.length} rows pass.** 0 fail and ${rows.length - 1} have no receipt for this build.`);
  expect(newest.text).toContain(`${rows.length} receipt(s) here are for other builds and are left out.`);
  expect(newest.code).toBe(1);
  const named = await scene.run(["machines", "--summary", "--build", "bbbb", "--out", out]);
  expect(named.text).toContain("Every row of the matrix is proven on this build.");
  expect(named.code).toBe(0);

  // A build with uncommitted files proves nothing for a release, whatever its rows say.
  const edited = scene.path("edited");
  for (const row of rows) writeReceipt(join(edited, row, "receipt.json"), receipt(row, { ...release, dirty: [" M install.sh"] }, "2027-01-02T10:00:00.000Z"));
  const dirty = await scene.run(["machines", "--summary", "--out", edited]);
  expect(dirty.text).toContain("The build had 1 uncommitted file(s) when it was staged, so these receipts do not count for a release.");
  expect(dirty.code).toBe(1);

  // A file that is named like a receipt and is not one is said, and proves nothing.
  writeFileSync(join(out, rows[1]!, "receipt.json"), JSON.stringify({ ...receipt(rows[1]!, release, "2027-01-02T12:00:00.000Z"), verdict: "pass", assertions: [] }));
  const forged = await scene.run(["machines", "--summary", "--build", "bbbb", "--out", out]);
  expect(forged.text).toContain("the verdict does not follow from the assertions");
  expect(forged.text).toMatch(new RegExp(`^\\| \`${rows[1]!.replaceAll(".", "\\.")}\` .* \\*\\*no receipt\\*\\* \\| \\|$`, "m"));
  expect(forged.code).toBe(1);
});
