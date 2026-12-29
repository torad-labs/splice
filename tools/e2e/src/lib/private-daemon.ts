import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { stopChild } from "../../fixtures/owned-nohup.ts";
import { recordHandledError } from "../../../gate/src/lib/handled-error.ts";

type Child = ReturnType<typeof Bun.spawn>;

/** What the health check needs of a daemon process: who it is and whether it is still running. Bun's and Node's child
 * handles both fit, and so does a recorded pid with no handle. */
export interface DaemonProcess {
  readonly pid?: number | undefined;
  readonly exitCode: number | null;
  readonly signalCode: Child["signalCode"];
}

export class DaemonStartError extends Error {}

/** A released port may be taken before Java binds. Only the child we spawned may receive
 * further requests. Never print arbitrary health payloads or child output. */
export async function waitForDaemonHealth(proc: DaemonProcess, port: number, timeoutMs = 25_000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (proc.exitCode !== null || proc.signalCode !== null) {
      throw new DaemonStartError(`private daemon exited before health (${proc.exitCode ?? proc.signalCode})`);
    }
    const res = await fetch(`http://127.0.0.1:${port}/health`, {
      signal: AbortSignal.timeout(500), redirect: "error",
    }).catch(err => {
      recordHandledError("e2e.private-daemon.health", err);
      return null;
    });
    if (res?.ok) {
      // A stranger's body is never echoed: not JSON, or no pid of ours, is the same answer.
      const body = await res.json().catch(() => null) as { ok?: unknown; pid?: number; process?: { pid?: number } } | null;
      if (proc.pid === undefined || (body?.pid ?? body?.process?.pid) !== proc.pid) throw new DaemonStartError("control port belongs to a different process");
      if (body?.ok === true) return;
    }
    await Bun.sleep(150);
  }
  throw new DaemonStartError(`private daemon on :${port} did not become healthy`);
}

interface DaemonHome {
  home: string;
  start(argv: string[], env: Record<string, string>): Child;
}

/** Hold every generation from spawn, including failures during setup, health and rediscovery. */
export async function withDaemonHome<T>(prefix: string, run: (fixture: DaemonHome) => Promise<T>): Promise<T> {
  const home = mkdtempSync(join(tmpdir(), prefix));
  const children: Child[] = [];
  try {
    return await run({
      home,
      start(argv, env) {
        const child = Bun.spawn(argv, { cwd: home, env, stdio: ["ignore", "ignore", "ignore"] });
        children.push(child);
        return child;
      },
    });
  } finally {
    await Promise.all(children.map(stopChild));
    rmSync(home, { recursive: true, force: true });
  }
}
