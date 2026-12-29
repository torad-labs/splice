// bun tools/e2e/local-models/e2e.ts against a stand-in runtime and a stand-in `java`: what it reads, where it keeps its
// daemon's state, and what it refuses to write a receipt for. The live run needs Ollama or LM Studio.
import { afterEach, beforeEach, expect, test } from "bun:test";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { freePort } from "../../lib/testing/ports.ts";

const script = join(import.meta.dir, "../local-models/e2e.ts");
let root: string;
let home: string;
let warmUpStatus: number;
let runtime: ReturnType<typeof Bun.serve>;

beforeEach(() => {
  root = realpathSync(mkdtempSync(join(tmpdir(), "local-models-")));
  home = join(root, "home");
  for (const dir of ["home", "bin", "host-state"]) mkdirSync(join(root, dir));
  writeFileSync(join(root, "app-all.jar"), "stand-in");
  writeFileSync(join(root, "bin/java"),
    `#!/bin/sh\nexec "${process.execPath}" "${join(import.meta.dir, "fixtures/local-models-java.ts")}" "$@"\n`, { mode: 0o755 });
  warmUpStatus = 200;
  // The model is already loaded, so a failed warm-up still finds a served window.
  runtime = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch(req) {
      switch (new URL(req.url).pathname) {
        case "/api/version": return Response.json({ version: "1.2.3" });
        case "/api/tags": return Response.json({ models: [{ name: "model-b", digest: "sha256:b" }] });
        case "/api/show": return Response.json({ model_info: { "x.context_length": 8192 }, capabilities: ["tools"] });
        case "/api/generate": return Response.json(warmUpStatus === 200 ? { response: "hi" } : { error: "out of memory" }, { status: warmUpStatus });
        case "/api/ps": return Response.json({ models: [{ name: "model-b", context_length: 4096 }] });
        default: return new Response("not found", { status: 404 });
      }
    },
  });
});

afterEach(() => {
  runtime.stop(true);
  rmSync(root, { recursive: true, force: true });
});

async function run(stateDir?: string, ...more: string[]) {
  const port = await freePort();
  // The good head is not named for its provider, pins the second model by a suffixed id and sets its own window.
  writeFileSync(join(root, "splice.toml"), `
[daemon]
control_port = ${port}
${stateDir ? `state_dir = "${stateDir}"` : ""}
[providers.served]
base_url = "${runtime.url.origin}/v1"
[[providers.served.models]]
id = "model-a"
context_window = 1
[[providers.served.models]]
id = "model-b[64k]"
context_window = 65536
[providers.unlisted]
[[providers.unlisted.models]]
id = "ghost"
context_window = 1
[heads.main]
provider = "served"
pinned_model = "model-b[64k]"
context_window = 4096
[heads.ghosted]
provider = "unlisted"
pinned_model = "ghost"
`);
  const child = Bun.spawn([process.execPath, script, "--jar", join(root, "app-all.jar"), "--config", join(root, "splice.toml"),
    "--home", home, "--control-port", String(port), "--runtime-url", runtime.url.origin, "--good-head", "main",
    "--bad-heads", "ghosted", "--out", join(root, "receipt.json"), ...more], {
    cwd: root, stdout: "pipe", stderr: "pipe",
    env: { PATH: join(root, "bin"), HOME: root, SPLICE_STATE_DIR: join(root, "host-state"), CLAUDEX_STATE_DIR: join(root, "host-state") },
  });
  const [code, stderr] = await Promise.all([child.exited, new Response(child.stderr).text(), new Response(child.stdout).text()]);
  return { code, stderr };
}

for (const [declared, state] of [[undefined, ".splice/state"], ["~/declared", "declared"]] as const) {
  test(`every check passes on the head's own model, with state in ${state} of the isolated home`, async () => {
    const lock = join(home, state, "daemon.lock");
    mkdirSync(join(home, state), { recursive: true });
    writeFileSync(lock, "");
    const { ino } = statSync(lock);
    const { code, stderr } = await run(declared);
    expect(code, stderr).toBe(0);
    const receipt = JSON.parse(readFileSync(join(root, "receipt.json"), "utf8"));
    expect(receipt.runtime.model).toBe("model-b");
    expect(receipt.context_limit).toEqual({ declared: 4096, served: 4096, card: 8192 });
    expect(receipt.tool_continuity).toMatchObject({ tool_use_id: "t1", input: { city: "Évora" } });
    expect(receipt.cancellation.head_outcome).toEqual(["client_abort"]);
    expect(receipt.cancellation.next_turn_s).toBeLessThan(1.5);
    expect(Object.keys(receipt.doctor)).toEqual(["local:served", "local:served/model-b", "local:unlisted/ghost"]);
    // The lock is the daemon's: the harness neither removes nor replaces it. The host's state is not touched.
    expect(statSync(lock).ino).toBe(ino);
    expect(readdirSync(join(root, "host-state"))).toEqual([]);
  }, 40_000);
}

test("a warm-up the runtime refuses fails the run, though the model was already loaded", async () => {
  warmUpStatus = 500;
  const { code, stderr } = await run();
  expect(code).toBe(1);
  expect(stderr).toContain("/api/generate with HTTP 500");
  expect(existsSync(join(root, "receipt.json"))).toBe(false);
}, 20_000);

test("a daemon killed before it is up ends the run at once and names the signal", async () => {
  writeFileSync(join(home, "kill-daemon"), "");
  const { code, stderr } = await run();
  expect(code).toBe(1);
  expect(stderr).toContain("daemon exited SIGKILL");
}, 20_000);

test("an inherited property name is not a runtime", async () => {
  const { code, stderr } = await run(undefined, "--runtime", "constructor");
  expect(code).toBe(2);
  expect(stderr).toContain("--runtime is ollama or lmstudio");
}, 20_000);
