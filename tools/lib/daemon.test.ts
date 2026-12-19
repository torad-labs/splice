import { describe, expect, test } from "bun:test";
import { mkdtempSync, rmSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  DaemonStartError,
  isProcessAlive,
  startDaemon,
  stopProcessSync,
  waitForReady,
} from "./daemon.ts";

function freePort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const srv = createServer();
    srv.unref();
    srv.on("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const addr = srv.address();
      const port = typeof addr === "object" && addr ? addr.port : 0;
      srv.close(() => resolve(port));
    });
  });
}

function withTempDir<T>(run: (dir: string) => Promise<T>): Promise<T> {
  const dir = mkdtempSync(join(tmpdir(), "tools-lib-daemon-"));
  return run(dir).finally(() => rmSync(dir, { recursive: true, force: true }));
}

describe("waitForReady", () => {
  test("resolves once isReady returns true", async () => {
    let attempts = 0;
    await waitForReady({
      isReady: () => ++attempts >= 3,
      pollIntervalMs: 5,
      timeoutMs: 1_000,
    });
    expect(attempts).toBe(3);
  });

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
});
