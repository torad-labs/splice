import { describe, expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  DaemonStartError,
  isProcessAlive,
  probeHealth,
  startDaemon,
  stopProcess,
  stopProcessSync,
  waitForReady,
  type StartDaemonOptions,
  type StartedDaemon,
} from "./daemon.ts";
import { freePort } from "./testing/ports.ts";

function withTempDir<T>(run: (dir: string) => Promise<T>): Promise<T> {
  const dir = mkdtempSync(join(tmpdir(), "tools-lib-daemon-"));
  return run(dir).finally(() => rmSync(dir, { recursive: true, force: true }));
}

/** A daemon that answers `/health` on `port` with `health`, after running `before`. */
const daemonScript = (port: number, health: string, before = ""): string[] => [
  process.execPath,
  "-e",
  `${before}\nBun.serve({ hostname: "127.0.0.1", port: ${port}, idleTimeout: 0, fetch: async () => { ${health} } });`,
];

const HEALTHY = "return Response.json({ ok: true });";

async function startFailure(options: StartDaemonOptions): Promise<DaemonStartError> {
  try {
    const started = await startDaemon(options);
    await started.stop();
  } catch (err) {
    if (err instanceof DaemonStartError) return err;
    throw err;
  }
  throw new Error("the daemon started");
}

/** Starts a detached daemon that leaves on SIGTERM and a worker in its process group that ignores it. */
async function startWithStubbornWorker(run: (started: StartedDaemon, worker: number) => Promise<void>): Promise<void> {
  const worker = `process.on("SIGTERM", () => {}); setInterval(() => {}, 1000); console.log("ready");`;
  const before = [
    `const worker = Bun.spawn([process.execPath, "-e", ${JSON.stringify(worker)}], { stdio: ["ignore", "pipe", "inherit"] });`,
    `await worker.stdout.getReader().read();`,
    `process.on("SIGTERM", () => process.exit(0));`,
  ].join("\n");
  const port = await freePort();
  let workerPid = 0;
  const started = await startDaemon({
    command: daemonScript(port, "return Response.json({ worker: worker.pid });", before),
    detached: true,
    controlPort: port,
    checkHealth: (body) => {
      workerPid = body.worker as number;
      return true;
    },
    pollIntervalMs: 50,
  });
  try {
    expect(isProcessAlive(workerPid)).toBe(true);
    await run(started, workerPid);
    expect(isProcessAlive(started.pid)).toBe(false);
    expect(isProcessAlive(workerPid)).toBe(false);
  } finally {
    if (isProcessAlive(workerPid)) process.kill(workerPid, "SIGKILL");
  }
}

describe("waitForReady", () => {
  test("throws DaemonStartError(early_exit) with log tail when checkExited fires", async () => {
    let caught: unknown;
    try {
      await waitForReady({
        isReady: () => false,
        checkExited: () => "exit 42",
        getLogTail: () => "fatal: bad config",
        label: "fixture daemon",
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(DaemonStartError);
    const err = caught as DaemonStartError;
    expect(err.reason).toBe("early_exit");
    expect(err.message).toContain("fixture daemon exited early (exit 42)");
    expect(err.message).toContain("fatal: bad config");
  });

  test("throws DaemonStartError(timeout) when deadline expires", async () => {
    let clock = 0;
    let caught: unknown;
    try {
      await waitForReady({
        isReady: () => false,
        now: () => clock,
        sleep: async (ms) => {
          clock += ms;
        },
        timeoutMs: 100,
        pollIntervalMs: 30,
        getLogTail: () => "still booting",
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(DaemonStartError);
    const err = caught as DaemonStartError;
    expect(err.reason).toBe("timeout");
    expect(err.logTail).toBe("still booting");
  });

  test("propagates errors thrown from beforePoll", async () => {
    await expect(
      waitForReady({
        isReady: () => false,
        beforePoll: () => {
          throw new Error("interrupted");
        },
      }),
    ).rejects.toThrow("interrupted");
  });
});

describe("startDaemon", () => {
  test("spawns a process, validates /health JSON body + pid, and stops cleanly", async () => {
    const port = await freePort();
    const serverScript = [
      `const srv = Bun.serve({ hostname: "127.0.0.1", port: ${port}, fetch: () => Response.json({ ok: true, pid: process.pid }) });`,
      `console.log("[daemon] up on " + srv.port);`,
      `process.on("SIGTERM", () => { srv.stop(true); process.exit(0); });`,
    ].join("\n");

    const started = await startDaemon({
      command: [process.execPath, "-e", serverScript],
      controlPort: port,
      checkHealth: (body, proc) => Boolean(body.ok && body.pid === proc.pid),
      timeoutMs: 10_000,
      pollIntervalMs: 50,
    });

    try {
      expect(isProcessAlive(started.pid)).toBe(true);
      expect(started.logTail()).toContain("[daemon] up");
    } finally {
      await started.stop();
    }
    expect(isProcessAlive(started.pid)).toBe(false);
  });

  test("supports detached mode with logFile and stopProcessSync", async () => {
    await withTempDir(async (dir) => {
      const port = await freePort();
      const logFile = join(dir, "daemon.log");
      const serverScript = [
        `const srv = Bun.serve({ hostname: "127.0.0.1", port: ${port}, fetch: () => Response.json({ ok: true }) });`,
        `console.log("detached-ready");`,
        `process.on("SIGTERM", () => { srv.stop(true); process.exit(0); });`,
      ].join("\n");

      const started = await startDaemon({
        command: [process.execPath, "-e", serverScript],
        detached: true,
        logFile,
        logMode: "w",
        controlPort: port,
        timeoutMs: 10_000,
        pollIntervalMs: 50,
      });

      try {
        expect(isProcessAlive(started.pid)).toBe(true);
        expect(started.logTail()).toContain("detached-ready");
      } finally {
        stopProcessSync(started.pid);
      }
      expect(isProcessAlive(started.pid)).toBe(false);
    });
  });

  test("reports early exit with captured output", async () => {
    const port = await freePort();
    let caught: unknown;
    try {
      await startDaemon({
        command: [process.execPath, "-e", 'console.error("boot boom"); process.exit(7);'],
        controlPort: port,
        timeoutMs: 5_000,
        pollIntervalMs: 25,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(DaemonStartError);
    const err = caught as DaemonStartError;
    expect(err.reason).toBe("early_exit");
    expect(err.exitCode).toBe(7);
    expect(err.logTail).toContain("boot boom");
  });

  test("stops spawned child on readiness timeout when stopOnFailure is enabled", async () => {
    const port = await freePort();
    let spawnedPid = 0;
    let caught: unknown;
    try {
      await startDaemon({
        command: [process.execPath, "-e", "setInterval(() => {}, 1000);"],
        controlPort: port,
        onSpawn: (proc) => {
          spawnedPid = proc.pid ?? 0;
        },
        timeoutMs: 200,
        pollIntervalMs: 40,
      });
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(DaemonStartError);
    expect((caught as DaemonStartError).reason).toBe("timeout");
    expect(spawnedPid).toBeGreaterThan(0);
    expect(isProcessAlive(spawnedPid)).toBe(false);
  });

  test("stop ends a worker that outlives the leader of its process group", async () => {
    await startWithStubbornWorker((started) => started.stop(300));
  });

  test("stopProcessSync ends a worker that outlives the leader of its process group", async () => {
    await startWithStubbornWorker(async (started) => stopProcessSync(started.pid, 300));
  });

  test("a health answer that is not whole JSON is not ready", async () => {
    const port = await freePort();
    const err = await startFailure({
      command: daemonScript(port, `return new Response('{"ok":');`),
      controlPort: port,
      timeoutMs: 1_500,
      pollIntervalMs: 50,
    });
    expect(err.reason).toBe("timeout");
  });

  test.each([
    ["never answers", "await new Promise(() => {});"],
    ["answers after the deadline", `await Bun.sleep(1_500); ${HEALTHY}`],
  ])("a readiness check that %s times out", async (_, health) => {
    const port = await freePort();
    const err = await startFailure({
      command: daemonScript(port, health),
      isReady: async () => (await probeHealth(port, 60_000)) !== null,
      timeoutMs: 1_000,
      pollIntervalMs: 50,
    });
    expect(err.reason).toBe("timeout");
  });

  test("a daemon that exits while its readiness check runs did not start", async () => {
    const port = await freePort();
    const err = await startFailure({
      command: daemonScript(port, HEALTHY, `console.error("late boom"); setTimeout(() => process.exit(7), 200);`),
      isReady: async (proc) => {
        await new Promise((resolve) => proc.once("close", resolve));
        return true;
      },
      controlPort: port,
    });
    expect(err.reason).toBe("early_exit");
    expect(err.exitCode).toBe(7);
    expect(err.logTail).toContain("late boom");
  });

  test("logTailChars 0 keeps no output and still forwards it", async () => {
    await withTempDir(async (dir) => {
      for (const logFile of [undefined, join(dir, "daemon.log")]) {
        const port = await freePort();
        let forwarded = "";
        const started = await startDaemon({
          command: daemonScript(port, HEALTHY, `console.log("some noise");`),
          controlPort: port,
          logFile,
          logTailChars: 0,
          onOutput: (chunk) => {
            forwarded += chunk.toString();
          },
        });
        const output = () => (logFile === undefined ? forwarded : readFileSync(logFile, "utf8"));
        try {
          while (!output().includes("some noise")) await Bun.sleep(10);
          expect(started.logTail()).toBe("");
        } finally {
          await started.stop();
        }
      }
    });
  });

  test("the log tail is the end of the log file, whole characters only", async () => {
    await withTempDir(async (dir) => {
      const port = await freePort();
      const logFile = join(dir, "daemon.log");
      writeFileSync(logFile, "an earlier run\n".repeat(1_000));
      const started = await startDaemon({
        command: daemonScript(port, HEALTHY, `console.log("€€€€€€€€€€");`),
        controlPort: port,
        logFile,
        logTailChars: 8,
      });
      try {
        expect(started.logTail()).toBe("€€€€€€€\n");
      } finally {
        await started.stop();
      }
    });
  });

  test("the log tail is the daemon's own output when stdio overrides logFile", async () => {
    await withTempDir(async (dir) => {
      const port = await freePort();
      const logFile = join(dir, "daemon.log");
      writeFileSync(logFile, "stale words of another daemon");
      const started = await startDaemon({
        command: daemonScript(port, HEALTHY, `console.log("fresh words");`),
        controlPort: port,
        logFile,
        stdio: ["ignore", "pipe", "pipe"],
      });
      try {
        while (started.logTail() === "") await Bun.sleep(10);
        expect(started.logTail()).toBe("fresh words\n");
      } finally {
        await started.stop();
      }
    });
  });

  test("a throwing onSpawn stops the daemon, unless stopOnFailure is off", async () => {
    for (const stopOnFailure of [undefined, false]) {
      const port = await freePort();
      let pid = 0;
      const starting = startDaemon({
        command: daemonScript(port, HEALTHY),
        controlPort: port,
        stopOnFailure,
        onSpawn: (proc) => {
          pid = proc.pid!;
          throw new Error("the hook failed");
        },
      });
      try {
        await expect(starting).rejects.toThrow("the hook failed");
        expect(isProcessAlive(pid)).toBe(stopOnFailure === false);
      } finally {
        await stopProcess(pid);
      }
    }
  });
});
