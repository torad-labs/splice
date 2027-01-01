// Installed-client transitions that cannot be represented by a single value of a matrix axis.
import assert from "node:assert/strict";
import { existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, renameSync, rmdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { waitForDaemonHealth } from "../src/lib/private-daemon.ts";
import { installOwnedNohup, stopChild } from "../fixtures/owned-nohup.ts";
import { RIGS } from "../src/commands/conformance.ts";
import { consoleKey } from "../src/lib/console-key.ts";
import type { MatrixSharedBundle } from "../src/matrix/seeders.ts";
import { allocateFreePort, createEnvSandbox, runQuiet } from "./env-e2e-harness.ts";

const origin = (port: number) => `http://127.0.0.1:${port}`;
const chat = RIGS["openai-chat"]!;
const auth = (key: string) => ({ authorization: `Bearer ${key}`, "content-type": "application/json" });

interface DoctorRow { id: string; status: string; detail: string }

export function doctorReport(path: string, exit: number, port: number) {
  const { checks } = JSON.parse(readFileSync(path, "utf8")) as { checks: DoctorRow[] };
  assert.deepEqual(checks.filter((row) => row.status === "fail").map((row) => row.id), [], "doctor blockers");
  assert.equal(exit, 0, "doctor exit");
  function finding(id: string, status: string, pattern: RegExp) {
    const row = checks.find((r) => r.id === id);
    assert.equal(row?.status, status, id);
    assert.ok(row && pattern.test(row.detail), `unexpected doctor detail for ${id}`);
  }
  finding("daemon/daemon", "ok", new RegExp(`running .+ on :${port}$`));
  finding("daemon/mgmt-key", "ok", /mgmt-key/);
  return finding;
}

async function healthy(port: number) {
  const res = await fetch(origin(port) + "/health", { redirect: "error" });
  assert.equal(res.status, 200);
  const body = await res.json() as { pid: number; ok: boolean };
  assert.ok(body.ok && Number.isInteger(body.pid) && body.pid > 0, "missing healthy daemon PID");
  return body.pid;
}

// A real, separately bound endpoint. It reports a supervised generation and records any
// attempt to change it. A failed connection, unknown verb, or unrelated failure cannot pass.
function neighbor(port: number) {
  const seen: string[] = [];
  const server = Bun.serve({
    hostname: "127.0.0.1", port,
    fetch(req) {
      const path = new URL(req.url).pathname;
      seen.push(`${req.method} ${path}`);
      return path === "/health"
        ? Response.json({ ok: true, pid: process.pid, version: "0.6.4", launcher: "shim-26" })
        : new Response(null, { status: 403 });
    },
  });
  return { server, seen };
}

// Only used by the child entry point; its parent supplies the cell's clean environment.
function cleanGuestEnv(): Record<string, string> {
  return Object.fromEntries(Object.entries(process.env).filter((e): e is [string, string] => e[1] !== undefined));
}

async function foreignEndpoint(port: number) {
  const before = await healthy(port);
  const { server, seen } = neighbor(0);
  try {
    const env = { ...cleanGuestEnv(), SPLICE_CONTROL_PORT: String(server.port) };
    const restart = await runQuiet(["splice", "restart"], { cwd: process.cwd(), env });
    assert.equal(restart.code, 1, "foreign restart was not refused");
    assert.ok(restart.text.includes(`not stopping the daemon on :${server.port}`) &&
      restart.text.includes("launcher supervises"), "missing supervised-owner refusal");
    assert.ok(seen.includes("GET /health") && seen.every((req) => req.startsWith("GET ")),
      "foreign listener not probed or received a mutation");
    assert.equal(await healthy(server.port!), process.pid);
    assert.equal(await healthy(port), before);
  } finally {
    server.stop(true);
  }
}

function provider(name: string, upstream: string, port: number) {
  return `
[providers.${name}]
dialect = "openai-chat"
base_url = "${upstream}"
auth = { kind = "api-key", env = "E2E_PROFILE_KEY" }
[[providers.${name}.models]]
id = "mock-chat"
context_window = 128000

[heads.${name}]
provider = "${name}"
port = ${port}
discovery_prefix = "claude-${name}--"
pinned_model = "mock-chat"
`;
}

// Run inside the private namespace or on a disposable Mac, never on a portable host's :3096.
export async function combinedProfile(guest: Record<string, string>) {
  const home = guest.HOME!;
  const state = join(home, "work-state");
  const legacy = join(home, ".claude-codex/state");
  const modern = join(home, ".splice/state");
  const profile = join(home, ".xdg-cfg/splice");
  const other = join(home, ".config/splice");
  for (const dir of [profile, state, other, legacy, modern]) mkdirSync(dir, { recursive: true });
  const selectedKey = crypto.randomUUID();
  const identities = new Map<string, string>();
  const key = (dir: string, value: string) =>
    writeFileSync(join(dir, "keys.toml"), `E2E_PROFILE_KEY = "${value}"\n`, { mode: 0o600 });
  key(profile, selectedKey);
  key(other, crypto.randomUUID());
  for (const dir of [legacy, modern, state]) {
    const identity = crypto.randomUUID();
    identities.set(dir, identity);
    writeFileSync(join(dir, "mgmt-key"), identity, { mode: 0o600 });
    const controlPort = dir === state ? "4102" : dir === modern ? "4107" : "4108";
    writeFileSync(join(dir, "config.json"), JSON.stringify({ controlPort }));
  }
  writeFileSync(join(other, "splice.toml"), provider("personal", origin(3096), 4106));
  const snapshot = (winner: string) => [legacy, modern, other, state].filter(dir => dir !== winner)
    .flatMap(dir => readdirSync(dir, { recursive: true, encoding: "utf8" })
      .map(file => {
        const path = join(dir, file);
        return lstatSync(path).isFile() ? path + ":" + Bun.hash(readFileSync(path)) : path;
      }).sort());
  let marker = "";
  const accepted = new Set<string>();
  using upstream = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method !== "POST" || !new URL(req.url).pathname.endsWith(chat.suffix)) return new Response(null, { status: 404 });
      if (req.headers.get("authorization") !== `Bearer ${selectedKey}` || !(await req.text()).includes(marker)) {
        return new Response(null, { status: 401 });
      }
      accepted.add(marker);
      return new Response(chat.stream, { headers: { "content-type": "text/event-stream" } });
    },
  });
  const config = join(profile, "splice.toml");
  writeFileSync(config, `[daemon] # work
state_dir = "~/work-state"
control_port = 4101
auto_update = false
refresh_prices = false
${provider("mockchat", upstream.url.origin, 4105)}`);
  const { server, seen } = neighbor(3096);
  try {
    for (const [port, winner] of [
      [4103, state], [4104, state], [4102, state], [4101, state], [4107, modern], [4108, legacy],
    ] as const) {
      assertClosed(port);
      if (winner === modern) {
        writeFileSync(config, readFileSync(config, "utf8").replace('state_dir = "~/work-state"', ""));
      }
      const untouched = snapshot(winner);
      if (port === 4101) writeFileSync(join(state, "config.json"), "{}\n");
      const tools = mkdtempSync(join(home, "owner-"));
      const stop = installOwnedNohup(tools);
      const capture = join(tools, "wire.json");
      const env = {
        ...guest, PATH: `${tools}:${guest.PATH}`,
        SPLICE_CONFIG: "", XDG_CONFIG_HOME: join(home, ".xdg-cfg"),
        SPLICE_STATE_DIR: winner === legacy ? "" : modern, CLAUDEX_STATE_DIR: legacy,
        SPLICE_CONTROL_PORT: port === 4103 ? "4103" : "",
        CONTROL_PROXY_PORT: port === 4103 || port === 4104 ? "4104" : "",
        SPLICE_WIRE_CLAUDE_CAPTURE: capture,
      };
      try {
        if (winner !== state) {
          const cli = await runQuiet(["splice", "restart"], { cwd: home, env });
          assert.equal(cli.code, 0, `CLI cold launch on :${port}`);
          await healthy(port);
        }
        marker = crypto.randomUUID();
        const turn = await runQuiet(["claude-splice", "-p", marker], { cwd: home, env });
        assert.equal(turn.code, 0, `wrapper launch on :${port}`);
        const wire = JSON.parse(readFileSync(capture, "utf8"));
        assert.equal(wire.env.ANTHROPIC_BASE_URL, origin(port) + "/door");
        assert.equal(wire.replyText, "ok");
        assert.ok(accepted.has(marker), "selected login did not serve this turn");
        const view = await fetch(origin(port) + "/api/config", { headers: auth(identities.get(winner)!) });
        assert.equal(view.status, 200, "wrong state identity");
        const { paths } = await view.json() as { paths: { state: string; config: string } };
        assert.equal(paths.state, winner);
        assert.equal(paths.config, config);
        const report = join(tools, "report.json");
        const cli = await runQuiet(["splice", "doctor", "--json", "--out", report], { cwd: home, env });
        doctorReport(report, cli.code, port);
        if (port === 4103) {
          const console = await runQuiet(["splice", "console", "--no-browser"], { cwd: home, env });
          assert.equal(console.code, 0, "Console failed to issue a launch page");
          assert.ok(existsSync(join(winner, "console-open.html")), "Console page outside selected state");
        }
      } finally {
        await stop();
      }
      assertClosed(port);
      assert.ok(!existsSync(join(winner, "worker-artifacts")), "a worker archive was pinned in the selected state");
      assert.deepEqual(snapshot(winner), untouched, "losing profile changed");
      assert.ok(existsSync(join(winner, ".claude-head-wrap.json.lock")), "wrap guard did not lock the selected profile");
      assert.deepEqual(seen, [], "default listener contacted");
      assert.ok(!existsSync(join(home, "keys.toml")));
    }
    assert.equal(await healthy(3096), process.pid);
  } finally {
    server.stop(true);
  }
}

export function assertClosed(port: number) {
  // A successful bind, not an arbitrary HTTP error, proves the listener has gone.
  const probe = Bun.listen({ hostname: "127.0.0.1", port, socket: { data() {} } });
  probe.stop(true);
}

// H3a. Two providers, not two commands on one provider: a shared serving override
// intentionally follows every command on the same provider.
export async function liveOverrides(bundle: MatrixSharedBundle) {
  using upstream = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch(req) {
      if (req.method === "POST" && new URL(req.url).pathname.endsWith(chat.suffix)) {
        return new Response(chat.stream, { headers: { "content-type": "text/event-stream" } });
      }
      return new Response(null, { status: 404 });
    },
  });
  const box = await createEnvSandbox({ gatewayVersion: bundle.gatewayVersion, versionUrl: upstream.url.origin });
  const old = box.controlPort;
  const moved = await allocateFreePort();
  const sibling = await allocateFreePort();
  const saved = join(box.state, "config.json");
  const envCap = 4096;
  const liveCap = 2048;
  const routeCap = 1024;
  const boot = async (port: number, envCap?: number) => {
    const env = box.env({ E2E_PROFILE_KEY: crypto.randomUUID() });
    delete env.SPLICE_CONTROL_PORT;
    if (envCap) env.SPLICE_MAX_REQUEST_BYTES = String(envCap);
    const daemon = Bun.spawn([join(box.box.bin, "splice"), "daemon"], {
      env, cwd: box.box.work, stdin: "ignore", stdout: "ignore", stderr: "ignore",
    });
    try {
      await waitForDaemonHealth(daemon, port);
      return daemon;
    } catch (error) {
      await stopChild(daemon);
      throw error;
    }
  };
  try {
    box.seedInstalled(bundle.jarPath, bundle.shimFile);
    writeFileSync(box.configFile, `[daemon]
auto_update = false
refresh_prices = false
control_port = ${old}
${provider("mockchat", upstream.url.origin, box.headPort)}
${provider("sibling", upstream.url.origin, sibling)}`);
    let daemon = await boot(old, envCap);
    try {
      const management = readFileSync(join(box.state, "mgmt-key"), "utf8").trim();
      let url = origin(old);
      let key: string;
      async function config(head = "", patch?: Record<string, number | null>) {
        const response = await fetch(url + "/api/config" + (head && "?head=" + head), {
          method: patch ? "PATCH" : "GET", headers: auth(key), body: JSON.stringify(patch),
        });
        assert.equal(response.status, 200, `Console config: ${head || "global"}`);
        return await response.json() as {
          effective: { maxRequestBytes: number }; applied: { maxRequestBytes: number };
          restart_required: string[]; persisted: string | null; not_persisted?: string;
        };
      }
      async function probe(head: string, port: number, cap: number) {
        assert.equal(Number((await config(head)).effective.maxRequestBytes), cap, `${head} in reopened Console`);
        for (const size of [cap, cap + 1]) {
          const body = JSON.stringify({
            model: "mock-chat", max_tokens: 64, stream: false,
            messages: [{ role: "user", content: crypto.randomUUID() }],
          }).padEnd(size);
          const turn = await fetch(origin(port) + "/v1/messages", { method: "POST", headers: auth(management), body });
          assert.equal(turn.status, size > cap ? 413 : 200, `${head} ${size} bytes`);
          if (turn.ok) {
            const reply = await turn.json() as { content: { text?: string }[] };
            assert.ok(reply.content.some((block) => block.text === "ok"));
          } else await turn.body?.cancel();
        }
      }
      async function reopen(target: number, other: number) {
        key = await consoleKey(url, management);
        await probe("mockchat", box.headPort, target);
        await probe("sibling", sibling, other);
      }
      await reopen(envCap, envCap);
      const changed = await config("", { maxRequestBytes: liveCap, controlPort: moved });
      assert.equal(changed.persisted, "state/config.json");
      assert.deepEqual(changed.restart_required, ["controlPort"]);
      await reopen(liveCap, liveCap);
      await config("mockchat", { maxRequestBytes: routeCap });
      await reopen(routeCap, liveCap);
      assertClosed(moved);

      await stopChild(daemon);
      daemon = await boot(moved, envCap);
      url = origin(moved);
      assertClosed(old);
      await reopen(routeCap, envCap);
      await config("mockchat", { maxRequestBytes: null });
      await reopen(envCap, envCap);

      // A directory cannot be atomically replaced by a file, even for a privileged test user.
      renameSync(saved, saved + ".before");
      mkdirSync(saved);
      try {
        const unsaved = await config("", { maxRequestBytes: routeCap });
        assert.equal(unsaved.persisted, null);
        assert.ok(unsaved.not_persisted?.includes("could not be written"));
        assert.equal(Number(unsaved.applied.maxRequestBytes), routeCap);
        await reopen(routeCap, routeCap);
      } finally {
        rmdirSync(saved);
        renameSync(saved + ".before", saved);
      }
      await stopChild(daemon);
      daemon = await boot(moved);
      await reopen(liveCap, liveCap);
    } finally {
      await stopChild(daemon);
    }
  } finally {
    await box.cleanup();
  }
}

if (import.meta.main) {
  if (process.argv[2] === "foreign") await foreignEndpoint(Number(process.argv[3]));
  else if (process.argv[2] === "H2a" && process.env.HOME === "/home/tester") await combinedProfile(cleanGuestEnv());
  else if (process.argv[2] === "ready") {
    // A matching PID can answer before all heads are ready. A different PID must fail immediately.
    await waitForDaemonHealth({ pid: Number(process.argv[4]), exitCode: null, signalCode: null }, Number(process.argv[3]));
  } else throw new Error("expected H2a, ready or foreign");
}
