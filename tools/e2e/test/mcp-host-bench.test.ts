// bun tools/e2e/mcp-host/bench.ts with a stand-in `claude` and a stand-in daemon: the build it names, the time it
// reports, and the launch error it passes on. No paid session and no real daemon.
import { afterAll, beforeAll, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { mkdirSync, mkdtempSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { procTable, Sampler } from "../mcp-host/bench.ts";

const script = join(import.meta.dir, "../mcp-host/bench.ts");
const linux = process.platform === "linux";
let root: string;
let daemon: ReturnType<typeof Bun.spawn> | undefined;

beforeAll(async () => {
  root = realpathSync(mkdtempSync(join(tmpdir(), "mcp-bench-")));
  mkdirSync(join(root, "bin"));
  writeFileSync(join(root, ".claude.json"), JSON.stringify({ mcpServers: { fs: { command: "fs-server" } } }));
  writeFileSync(join(root, "mgmt-key"), "standin-key");
  writeFileSync(join(root, "app-all.jar"), "the build it runs");
  // Holds its jar open as a JVM does, and runs one hosted server.
  daemon = Bun.spawn(["/bin/sh", "-c", "exec 5<app-all.jar; sleep 120 & echo ready; wait", "java", "-jar", "app-all.jar", "daemon"], {
    cwd: root, detached: true, stdout: "pipe",
  });
  await (daemon.stdout as ReadableStream<Uint8Array>).getReader().read();
});

afterAll(() => {
  if (daemon) process.kill(-daemon.pid, "SIGKILL");
  rmSync(root, { recursive: true, force: true });
});

async function bench(...args: string[]) {
  const child = Bun.spawn([process.execPath, script, ...args], {
    cwd: root, env: { HOME: root, PATH: `${join(root, "bin")}:/usr/bin:/bin` }, stdout: "pipe", stderr: "pipe",
  });
  const [code, stdout, stderr] = await Promise.all([child.exited, new Response(child.stdout).text(), new Response(child.stderr).text()]);
  return { code, stdout, stderr };
}
const run = () => bench("--control-port", "1", "--mgmt-key-file", join(root, "mgmt-key"), "--servers", "fs", "--sessions", "1",
  "--daemon-pid", String(daemon!.pid), "--out", join(root, "receipt.json"));

test("its own selftest passes", async () => {
  const { code, stderr } = await bench("--selftest");
  expect(code, stderr).toBe(0);
}, 30_000);

test.skipIf(!linux)("the receipt names the build the daemon loaded, and times the workload without its cleanup", async () => {
  // Each session leaves a server that ignores SIGTERM, so cleaning up takes the whole five-second grace.
  writeFileSync(join(root, "bin/claude"), `#!/bin/sh
(trap '' TERM; exec sleep 60) &
echo '{"type":"system","subtype":"init","tools":["mcp__fs__read"],"mcp_servers":[{"name":"fs","status":"connected"}]}'
sleep 1.25
`, { mode: 0o755 });
  writeFileSync(join(root, "next.jar"), "a later build");
  renameSync(join(root, "next.jar"), join(root, "app-all.jar"));
  const { code, stderr } = await run();
  expect(code, stderr).toBe(0);
  const receipt = JSON.parse(readFileSync(join(root, "receipt.json"), "utf8"));
  expect(receipt.daemon_jar_sha256).toBe(createHash("sha256").update("the build it runs").digest("hex"));
  for (const mode of ["unhosted", "hosted"]) {
    expect(receipt[mode].wall_s).toBeGreaterThanOrEqual(1.2);
    expect(receipt[mode].wall_s).toBeLessThan(5);
  }
}, 60_000);

test.skipIf(!linux)("a process that ended is not a missing measurement, and a running one without its memory is", () => {
  const gaps = (pid: number, table: ReturnType<typeof procTable>) => {
    const sampler = new Sampler(new Set([pid]), null);
    sampler.sample(table);
    return [...sampler.measurementGaps];
  };
  // Nothing can reap it before this test returns, so /proc still lists it, without its memory.
  const ended = Bun.spawn(["/bin/true"]).pid;
  Bun.sleepSync(200);
  const table = procTable();
  expect(table.find(([pid]) => pid === ended)?.[2]).toBeNull();
  expect(gaps(ended, table)).toEqual([]);
  // The scan listed it, and it was gone when its files were read. No pid is this high.
  expect(gaps(2 ** 22 + 1, [[2 ** 22 + 1, null, null, null]])).toEqual([]);
  expect(gaps(process.pid, [[process.pid, 1, null, null]])).toEqual([process.pid]);
  expect(gaps(process.pid, [])).toEqual([process.pid]);
});

test.skipIf(!linux)("a client that may not be started is reported as refused, not as missing", async () => {
  writeFileSync(join(root, "bin/claude"), "#!/etc/passwd\n", { mode: 0o755 });
  const { code, stderr } = await run();
  expect(code).not.toBe(0);
  expect(stderr).toContain("[Errno 13] Permission denied: 'claude'");
}, 30_000);
