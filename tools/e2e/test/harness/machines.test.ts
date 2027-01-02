// `e2e machines` proves upgrades on virtual machines. A run costs minutes and a receipt is what a release is cut on,
// so the parts that decide what a machine is given must be right without a machine: what is refused before anything
// boots, which bytes are served as a release, which key reaches a provider, and what a stamped build says it is.
import { expect, test } from "bun:test";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { Providers } from "../../src/machines/providers.ts";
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

test("--list names each row and the release it upgrades from, and starts no machine", async () => {
  using scene = new Scene();
  scene.program("qemu-system-aarch64", EMULATOR);
  scene.program("qemu-system-x86_64", EMULATOR);
  scene.program("qemu-img", EMULATOR);
  const run = await scene.run(["machines", "--list"], { PATH: scene.bin });
  expect(run.code).toBe(0);
  expect(run.text).toMatch(/^linux-0\.9\.0-gateway-idle\tfrom v0\.9\.0$/m);
  expect(scene.read("started.log")).toBe("");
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
