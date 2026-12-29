// The sandbox daemon's ports are released before Java binds them, so a stranger may answer there. The management key
// goes only to the daemon the sandbox started, and a daemon that never became healthy is not left running.
import { expect, test } from "bun:test";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { isErrno } from "../../gate/src/lib/handled-error.ts";
import { freePort } from "../../lib/testing/ports.ts";
import { desktopOn, startDaemon, type SandboxState } from "../lib/runtime.ts";

// A stand-in `java` that binds the configured control port and answers /health as some other process.
const STRANGER = String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const here = import.meta.dir;
const port = Number(/control_port = (\d+)/.exec(readFileSync(process.env.SPLICE_CONFIG, "utf8"))[1]);
writeFileSync(join(here, "stub.pid"), String(process.pid));
Bun.serve({ hostname: "127.0.0.1", port, fetch(req) {
  appendFileSync(join(here, "seen.log"), new URL(req.url).pathname + " " + (req.headers.get("authorization") ?? "-") + "\n");
  return Response.json({ ok: true, pid: 1 });
} });
`;

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    throw err;
  }
}

test("a stranger on the control port is refused and the daemon the sandbox spawned is stopped", async () => {
  const root = mkdtempSync(join(tmpdir(), "sandbox-ownership-"));
  const bin = join(root, "bin");
  const savedPath = process.env.PATH;
  try {
    for (const sub of ["bin", "home", "splice-config", "logs"]) mkdirSync(join(root, sub), { recursive: true });
    writeFileSync(join(bin, "stub.ts"), STRANGER);
    writeFileSync(join(bin, "java"), `#!/bin/sh\nexec ${JSON.stringify(process.execPath)} ${JSON.stringify(join(bin, "stub.ts"))} "$@"\n`);
    chmodSync(join(bin, "java"), 0o755);
    process.env.PATH = `${bin}:/usr/bin:/bin`;

    await expect(startDaemon(root, join(root, "app-all.jar"), await freePort(), await freePort()))
      .rejects.toThrow(/control port belongs to a different process/);

    expect(readFileSync(join(bin, "seen.log"), "utf8").trim().split("\n").every((line) => line === "/health -")).toBe(true);
    expect(alive(Number(readFileSync(join(bin, "stub.pid"), "utf8")))).toBe(false);
  } finally {
    process.env.PATH = savedPath;
    rmSync(root, { recursive: true, force: true });
  }
});

function sandbox(root: string, controlPort: number, daemonPid: number): SandboxState {
  return {
    root, display: ":0", displayPid: 0, displayStart: undefined, controlPort, headPort: 0, daemonPid, daemonStart: undefined,
    desktopPid: null, desktopStart: undefined, jar: "", watch: false,
  };
}

test("desktop on withholds the management key from a stranger and sends it to the sandbox's own daemon", async () => {
  const root = mkdtempSync(join(tmpdir(), "sandbox-desktop-on-"));
  const requests: Array<{ path: string; auth: string | null }> = [];
  let reportedPid = 1;
  const server = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch(req) {
      requests.push({ path: new URL(req.url).pathname, auth: req.headers.get("authorization") });
      return new URL(req.url).pathname === "/health" ? Response.json({ ok: true, pid: reportedPid }) : Response.json({ ok: true });
    },
  });
  try {
    mkdirSync(join(root, "splice-state"));
    writeFileSync(join(root, "splice-state", "mgmt-key"), "synthetic-management-key\n");
    const state = sandbox(root, server.port!, 4242);

    await expect(desktopOn(state, "claude-sandbox--sandbox-model")).rejects.toThrow(/different process/);
    expect(requests.every((r) => r.path === "/health" && r.auth === null)).toBe(true);

    reportedPid = 4242;
    await desktopOn(state, "claude-sandbox--sandbox-model");
    expect(requests.find((r) => r.path === "/api/desktop/on")?.auth).toBe("Bearer synthetic-management-key");
  } finally {
    await server.stop(true);
    rmSync(root, { recursive: true, force: true });
  }
});
