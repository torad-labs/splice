// The probe's daemon is started on ports it released first, so what answers there may be a stranger. The management key
// goes only to the daemon the probe spawned, on the control port and on the head port, and a daemon that never became ready is not left running.
import { expect, test } from "bun:test";
import type { ChildProcess } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { isErrno } from "../gate/src/lib/handled-error";
import { freePort } from "../lib/testing/ports.ts";
import { startOwnedDaemon } from "./interactive-gateway";

// A stand-in daemon on the configured control and head ports. Honest, when told so, it reports its own pid; otherwise it
// answers as some other process. Every request it sees is written down.
const STUB = String.raw`
import { appendFileSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const here = import.meta.dir;
const toml = readFileSync(process.env.SPLICE_CONFIG, "utf8");
const honest = existsSync(join(here, "honest"));
const seen = (who, req) => appendFileSync(join(here, "seen.log"), who + " " + new URL(req.url).pathname + " " + (req.headers.get("authorization") ?? "-") + "\n");
writeFileSync(join(here, "stub.pid"), String(process.pid));
Bun.serve({ hostname: "127.0.0.1", port: Number(/control_port = (\d+)/.exec(toml)[1]), fetch(req) {
  seen("control", req);
  return Response.json({ ok: true, pid: honest ? process.pid : 1 });
} });
if (!existsSync(join(here, "headless"))) Bun.serve({ hostname: "127.0.0.1", port: Number(/^port = (\d+)/m.exec(toml)[1]), fetch(req) {
  seen("head", req);
  return req.headers.get("authorization") ? Response.json({ data: [] }) : new Response("no", { status: 401 });
} });
`;
const KEY = "synthetic-management-key";

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    throw err;
  }
}

async function rig(honest: boolean) {
  const dir = mkdtempSync(join(tmpdir(), "probe-ownership-"));
  const [control, head] = [await freePort(), await freePort()];
  const config = join(dir, "splice.toml");
  writeFileSync(config, `[daemon]\ncontrol_port = ${control}\n[heads.probe]\nport = ${head}\n`);
  writeFileSync(join(dir, "stub.ts"), STUB);
  writeFileSync(join(dir, "mgmt-key"), KEY + "\n");
  if (honest) writeFileSync(join(dir, "honest"), "");
  const start = () => startOwnedDaemon([process.execPath, join(dir, "stub.ts")], dir,
    { PATH: process.env.PATH ?? "/usr/bin:/bin", SPLICE_CONFIG: config }, { control, head }, join(dir, "mgmt-key"));
  const read = (name: string) => readFileSync(join(dir, name), "utf8");
  return { dir, head, start, read };
}

test("a stranger on the control port never receives the management key, and the spawned daemon is stopped", async () => {
  const { dir, start, read } = await rig(false);
  try {
    await expect(start()).rejects.toThrow(/different process/);
    const seen = read("seen.log").trim().split("\n");
    expect(seen.every((line) => line.endsWith(" -"))).toBe(true);
    expect(seen.some((line) => line.startsWith("head "))).toBe(false);
    expect(alive(Number(read("stub.pid")))).toBe(false);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the daemon that answers as the spawned child is ready once its head accepts the key", async () => {
  const { dir, start, read } = await rig(true);
  let daemon: ChildProcess | undefined;
  try {
    daemon = await start();
    expect(daemon.pid).toBe(Number(read("stub.pid")));
    expect(read("seen.log")).toContain(`head /v1/models Bearer ${KEY}`);
  } finally {
    if (daemon) process.kill(-daemon.pid!, "SIGKILL");
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a stranger on the head port never receives the management key, though the control port is the spawned daemon's", async () => {
  const { dir, head, start, read } = await rig(true);
  writeFileSync(join(dir, "headless"), "");
  const seen: (string | null)[] = [];
  const stranger = Bun.serve({ hostname: "127.0.0.1", port: head, fetch(req) {
    seen.push(req.headers.get("authorization"));
    return Response.json({ data: [] });
  } });
  let daemon = undefined as ChildProcess | undefined;
  try {
    await expect(start().then(started => { daemon = started; })).rejects.toThrow("head port belongs to a different process");
    expect(seen).toEqual([]);
    expect(alive(Number(read("stub.pid")))).toBe(false);
  } finally {
    if (daemon) process.kill(-daemon.pid!, "SIGKILL");
    await stranger.stop(true);
    rmSync(dir, { recursive: true, force: true });
  }
});
