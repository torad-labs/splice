// `e2e oracle` grades the gateway against recordings nobody can take again, on two fixed ports. The corpus must be
// exactly what was captured, a replay must have the ports to itself, and it may stop only a daemon a replay started.
//
// These runs use the machine's own temporary directory, not the scene's: the run lock lives there, and it is what keeps
// a real replay on this machine off the same ports.
import { expect, test } from "bun:test";
import { copyFileSync, cpSync, existsSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { oracle, ORACLE_DIR, ORACLE_PORTS } from "../../src/commands/oracle.ts";
import { Scene } from "./scene.ts";

const SCENARIO = "nonstream_tool"; // its recorded answer holds a character of more than one byte

/** A copy of the frozen corpus that the test may damage. */
function corpus(scene: Scene): string {
  cpSync(ORACLE_DIR, scene.path("corpus"), { recursive: true });
  return scene.path("corpus");
}

const replay = (scene: Scene, dir: string) => [
  "oracle", "--fixtures", dir, "--artifact", scene.write("app-all.jar", ""), "--scenario", SCENARIO,
];
const HERE = { TMPDIR: tmpdir() };

// ── the corpus ───────────────────────────────────────────────────────────────
test("a corpus that differs from its records is refused before anything is graded", async () => {
  const damage: [string, (dir: string, ledger: string) => string][] = [
    ["FATAL fixture never captured: extra", (dir, ledger) => {
      copyFileSync(join(dir, "basic.json"), join(dir, "extra.json"));
      return `${ledger}\n[[scenario]]\nname = "extra"\nstatus = "passing"\nproof = "none"\n`;
    }],
    ["records basic, which is not on disk", (dir, ledger) => {
      rmSync(join(dir, "basic.json"));
      return ledger;
    }],
    ["DUPLICATE    basic", (_dir, ledger) => `${ledger}\n[[scenario]]\nname = "basic"\nstatus = "passing"\nproof = "none"\n`],
    // The last scenario row loses its authority, and the divergence rows below it still have theirs.
    ["UNCITED      compactish", (_dir, ledger) => {
      const last = ledger.lastIndexOf("\n[[scenario]]\n");
      return ledger.slice(0, last) + ledger.slice(last).replace(/^authority = .*\n/m, "");
    }],
  ];
  for (const [refusal, harm] of damage) {
    using scene = new Scene();
    const dir = corpus(scene);
    const ledger = join(dir, "expectations.toml");
    writeFileSync(ledger, harm(dir, readFileSync(ledger, "utf8")));
    const run = await scene.run(replay(scene, dir), HERE);
    expect(run.code).toBe(2);
    expect(run.text).toContain(refusal);
  }
});

// ── the replay ───────────────────────────────────────────────────────────────
/** `java`: a gateway that sends the recorded upstream request and gives the recorded answer, in two pieces that split
 *  its first multi-byte character. While a file `hang` lies beside it, it never answers a turn. */
const gateway = String.raw`
import { appendFileSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const log = (line) => appendFileSync(join(import.meta.dir, "java.log"), line + "\n");
const toml = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG, "utf8"));
const fixture = JSON.parse(readFileSync(${JSON.stringify(join(ORACLE_DIR, `${SCENARIO}.json`))}, "utf8"));
writeFileSync(join(process.env.CLAUDEX_STATE_DIR, "mgmt-key"), "synthetic");
async function turn() {
  log("turn " + process.pid + " " + toml.providers.codex.auth.file);
  if (existsSync(join(import.meta.dir, "hang"))) await new Promise(() => {});
  for (const request of fixture.expected_upstream_requests) {
    await (await fetch(toml.providers.codex.base_url + "/responses", { method: "POST", body: JSON.stringify(request) })).text();
  }
  const answer = Buffer.from(fixture.expected_client_sse);
  const middle = answer.findIndex((byte) => byte > 127) + 1;
  return new Response(new ReadableStream({ async start(out) {
    out.enqueue(answer.subarray(0, middle));
    await Bun.sleep(100);
    out.enqueue(answer.subarray(middle));
    out.close();
  } }), { status: fixture.expected_client_status });
}
const serve = (port) => Bun.serve({ hostname: "127.0.0.1", port, idleTimeout: 0, fetch: (req) => req.method === "GET" ? new Response("ok") : turn() });
serve(toml.heads.claudex.port);
serve(toml.daemon.control_port);
`;

/** The corpus with every row graded against its recording, as the stand-in gateway answers it. */
function recordedCorpus(scene: Scene): string {
  scene.program("java", gateway);
  const dir = corpus(scene);
  const names = readdirSync(dir).filter((name) => name.endsWith(".json") && name !== "_manifest.json");
  writeFileSync(join(dir, "expectations.toml"), names
    .map((name) => `[[scenario]]\nname = "${name.replace(/\.json$/, "")}"\nstatus = "passing"\nproof = "recorded"\n`).join("\n"));
  return dir;
}

const turns = (scene: Scene) => scene.read("java.log").split("\n").filter((line) => line !== "").map((line) => {
  const [, pid, auth] = line.split(" ");
  return { pid: Number(pid), auth: auth! };
});

test("replays take the fixed ports in turn, and a finished one gives them up and cleans up after itself", async () => {
  using scene = new Scene();
  const [, ...args] = replay(scene, recordedCorpus(scene));
  const path = process.env["PATH"];
  process.env["PATH"] = scene.env["PATH"];
  try {
    expect(await oracle(args)).toBe(0);
  } finally {
    process.env["PATH"] = path;
  }
  // This process has not ended, yet the ports are free again: the next two runs, started together, each get them.
  for (const run of await Promise.all([scene.run(["oracle", ...args], HERE), scene.run(["oracle", ...args], HERE)])) {
    expect(run.text).toContain("1/1 scenarios byte-match the oracle");
    expect(run.code).toBe(0);
  }
  expect(turns(scene)).toHaveLength(3);
  for (const { auth } of turns(scene)) expect(existsSync(auth)).toBe(false);
});

test("a replay stops the daemon that a killed replay left on the ports", async () => {
  using scene = new Scene();
  const args = replay(scene, recordedCorpus(scene));
  writeFileSync(join(scene.bin, "hang"), "");
  const killed = scene.start(args, HERE);
  while (turns(scene).length === 0) await Bun.sleep(50);
  killed.kill("SIGKILL");
  await killed.exited;
  rmSync(join(scene.bin, "hang"));

  const next = await scene.run(args, HERE);
  const [left] = turns(scene);
  expect(next.text).toContain(`killing oracle daemon pid ${left!.pid} leaked by an earlier run`);
  expect(next.code).toBe(0);
});

test("a process that only looks like a replay's daemon is left running, and the replay says what holds the port", async () => {
  using scene = new Scene();
  const args = replay(scene, recordedCorpus(scene));
  const script = scene.write("server.ts", `Bun.serve({ hostname: "127.0.0.1", port: ${ORACLE_PORTS[0]}, fetch: () => new Response("mine") }); console.log("up");`);
  const other = Bun.spawn([process.execPath, script, "-jar", "app-all.jar", "daemon"], { stdout: "pipe" });
  try {
    await other.stdout.getReader().read();
    const run = await scene.run(args, HERE);
    expect(run.code).toBe(2);
    expect(run.text).toContain(`port ${ORACLE_PORTS[0]} is held by a process that is not a leaked oracle daemon`);
    expect(await (await fetch(`http://127.0.0.1:${ORACLE_PORTS[0]}/`)).text()).toBe("mine");
  } finally {
    other.kill();
    await other.exited;
  }
});
