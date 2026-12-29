// modes-mcp-real-client: the check clears from the folder --out names only what an earlier run of it left, and a wrong
// entry for splice's own server is reported without the key the entry carries. Each run is in a throwaway checkout,
// with stand-ins on PATH for `bun add` and `java`: no network, no build and no real daemon.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { chmodSync, cpSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../../../tools/gate/src/lib/repo.ts";

const ROOT = layout().repoRoot;
const SCRIPT = ".campaign/checks/modes/mcp-real-client.ts";
const PARTS = [
  SCRIPT, "tools/console-own", "tools/lib", "tools/gate/src/lib/repo.ts", "tools/gate/src/lib/handled-error.ts", "tools/e2e/src", "tools/e2e/docker/mock_chat.ts",
];
const OWN = "build/modes-mcp-real-client";
const BEARER = "made-up-session-word";
const ELSEWHERE = "http://127.0.0.1:9/elsewhere";

/** A daemon as far as a launch goes: its own servers' file names templateapp at the wrong address, with a key. */
const DAEMON = `
const state = process.env.SPLICE_STATE_DIR;
const port = Number(/control_port = (\\d+)/.exec(await Bun.file(process.env.SPLICE_CONFIG).text())[1]);
const own = state + "/own-mcp-1.json";
await Bun.write(state + "/mgmt-key", "made-up-management-key");
await Bun.write(own, JSON.stringify({ mcpServers: { templateapp: { type: "http", url: "${ELSEWHERE}", headers: { authorization: "Bearer ${BEARER}" } } } }));
Bun.serve({ hostname: "127.0.0.1", port, fetch: () => Response.json({ env: {}, unset: [], argv: ["--mcp-config=" + own] }) });
console.log("[daemon] up");
`;

const scratches: string[] = [];
afterAll(() => {
  for (const s of scratches) rmSync(s, { recursive: true, force: true });
});
function scratch(): string {
  const dir = mkdtempSync(join(tmpdir(), "modes-mcp-check-"));
  scratches.push(dir);
  return dir;
}

function checkout(): string {
  const root = scratch();
  for (const part of PARTS) {
    mkdirSync(dirname(join(root, part)), { recursive: true });
    cpSync(join(ROOT, part), join(root, part), { recursive: true });
  }
  mkdirSync(join(root, ".git"));
  writeFileSync(join(root, "settings.gradle.kts"), "");
  symlinkSync(join(ROOT, "node_modules"), join(root, "node_modules"));
  return root;
}

/** The check run in [root], where installing its two packages ends with [added]. */
function run(root: string, args: string[], added: number): string {
  const bin = scratch();
  const program = (name: string, body: string) => {
    writeFileSync(join(bin, name), `#!/bin/sh\n${body}\n`);
    chmodSync(join(bin, name), 0o755);
  };
  program("bun", `case "$1" in add) echo "made-up: no network" >&2; exit ${added} ;; build) exit 0 ;; esac\nexec "${process.execPath}" "$@"`);
  program("java", `exec "${process.execPath}" "${join(bin, "daemon.ts")}"`);
  writeFileSync(join(bin, "daemon.ts"), DAEMON);
  writeFileSync(join(bin, "made-up.jar"), "");
  const r = spawnSync(process.execPath, [join(root, SCRIPT), ...args], {
    cwd: root, encoding: "utf8", env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, TMPDIR: bin, SPLICE_JAR: join(bin, "made-up.jar") },
  });
  expect(r.status, `${r.stdout}${r.stderr}`).toBe(1);
  return `${r.stdout}${r.stderr}`;
}

/** What is left in [folder] of the checkout after a run over an earlier run's files and one that is not its own. */
function leftIn(folder: string, args: string[]): string[] {
  const root = checkout();
  mkdirSync(join(root, folder), { recursive: true });
  for (const f of ["note-drawn.png", "report.txt", "not-a-capture.png"]) writeFileSync(join(root, folder, f), "from before");
  // the install fails, so the run stops once its folder is ready
  expect(run(root, args, 1)).toContain("made-up: no network");
  return readdirSync(join(root, folder)).sort();
}

test("with no --out it uses its own folder", () => {
  expect(leftIn(OWN, [])).toEqual(["not-a-capture.png"]);
}, 60_000);

test("--out . leaves the checkout as it was", () => {
  expect(leftIn(".", ["--out", "."])).toEqual([".campaign", ".git", "node_modules", "not-a-capture.png", "settings.gradle.kts", "tools"]);
}, 60_000);

test("a wrong entry is reported by its type and address, never its key", () => {
  const root = checkout();
  const said = run(root, [], 0);
  const report = readFileSync(join(root, OWN, "report.txt"), "utf8");
  expect(report).toContain(`FAIL the file names templateapp as an http server at the daemon's own address: {"type":"http","url":"${ELSEWHERE}"}`);
  expect(report).not.toContain(BEARER);
  expect(said).not.toContain(BEARER);
}, 120_000);
