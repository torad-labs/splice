// The launch shim's rehearsal: green against the SHIPPED shim, and red against three fixtures.
//
// checks/release/launcher-test.sh had no mutants — its arms ARE the assertions, and the shim is
// the only positive control there can be. What needed proving on the port is that the harness can
// still fail: a shim with no markers, a shim that does nothing, and a shim that behaves exactly
// like the real one except for the unit-first law (the arm that costs the most to get wrong —
// three stray daemons squatted :3096 on 2026-09-21).
//
// The mock daemon is a real loopback server, NOT a fake `curl`: the shim speaks node:http as of
// PR 6, so a curl stub is never called and every arm after the first would be dead while the
// harness still said OK (astra's review of fc67eb5c — checks/release/launcher-test.sh is red at
// that commit for exactly that reason).
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";
import { layout } from "../../gate/src/lib/repo.ts";
import { ARM_NAMES, HEAP_CEILING_ARM, SELECTORS, launcherRehearsal } from "../src/lib/launcher.ts";
import { shimMarkers, shimPath } from "../src/lib/shim.ts";

const { repoRoot } = layout();
const shipped = shimPath(repoRoot);
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});

function fixture(body: string): string {
  const dir = mkdtempSync(join(tmpdir(), "release-shim-"));
  workspaces.push(dir);
  const path = join(dir, "splice-launch");
  writeFileSync(path, `#!/bin/sh\n${body}`);
  chmodSync(path, 0o755);
  return path;
}

const MARKERS = 'SPLICE_GATEWAY_VERSION="0.0.0"\nSPLICE_SHIM_VERSION="shim-0"\n';

/** Whether the host can hold a process in an 8 GiB memory limit as this user, a systemd scope whose cgroup v2
 *  memory.max reads 8 GiB, the way the memory-limit test runs the shim. */
function userScopes(): boolean {
  const memoryMax = 'read -r group </proc/self/cgroup && cat "/sys/fs/cgroup${group#0::}/memory.max"';
  try {
    const probe = Bun.spawnSync(["systemd-run", "--user", "--scope", "--quiet", "-p", "MemoryMax=8G", "--", "sh", "-c", memoryMax]);
    return probe.exitCode === 0 && probe.stdout.toString().trim() === String(8 * 1024 * 1024 * 1024);
  } catch (err) {
    if (!isErrno(err, "ENOENT")) recordHandledError("release.launcher-test.probeUserScopes", err);
    return false;
  }
}

describe("the launch shim", () => {
  test("the shipped shim is where the build stages it from, and carries both markers", () => {
    expect(existsSync(shipped), `${shipped} must exist — it is what :app:stageRelease stages`).toBe(true);
    expect(shimMarkers(shipped)).not.toBeInstanceOf(Error);
  });

  // The inventory, so an arm cannot be dropped in a refactor without this number moving: the six
  // behavioural arms of launcher-test.sh (port, port precedence, stale replace, env-key injection,
  // JW-01, JW-04), UF-01 and UF-02, one UF-03 arm per selector the shim's unitDefaults() names, and
  // UF-04 and UF-05, V4-258's boot-log flag, V4-457's OOM flags, the heap ceiling, V4-218's three HOME arms, the
  // wrapped-HOME arms, the CLI console arm, and the two launch-busy arms (six concurrent launches, and a 529 tried
  // again), the earlier-daemon arm, the LAN node's inherited token arm, the retired key's arm, the arm of a plain
  // `claude` that gets no launch, a command's heap ceiling, the arm of a stale daemon the unit runs, and the arm of
  // `splice launch claude` routing to the CLI while `claude-splice` keeps the direct fast path.
  test("the rehearsal is the script's arms, all of them", () => {
    expect(ARM_NAMES.length).toBe(6 + 2 + SELECTORS.length + 2 + 1 + 1 + 1 + 3 + 5 + 1 + 1 + 1 + 2 + 2 + 1 + 1 + 1 + 1 + 1 + 1 + 1 + 1);
    expect(ARM_NAMES.length).toBe(45);
    expect(ARM_NAMES.filter((name) => name.startsWith("UF-03")).length).toBe(SELECTORS.length);
    expect(ARM_NAMES.filter((name) => name.startsWith("V4-218")).length).toBe(3);
    for (const marker of ["JW-01", "JW-04", "UF-01", "UF-02", "UF-04", "UF-05", "V4-258", "V4-457", "V4-218"]) {
      expect(ARM_NAMES.some((name) => name.includes(marker)), `${marker} must still be an arm`).toBe(true);
    }
  });

  // The four whole rehearsals run side by side. Each has its own sandbox and its own mock daemon on OS-assigned ports, and
  // the arms inside one rehearsal still run in order. One after another they took 69.5 s of the release suite's 74.6 s.
  test.concurrent("every arm passes against the shipped shim", async () => {
    expect(await launcherRehearsal(shipped)).toBeNull();
  }, 180_000);

  // A container, or a unit with MemoryMax, holds less memory than the machine, and the JVM takes its 75% from that
  // limit. Inside an 8 GiB limit, where 75% is 6 GiB, the 16 GiB ceiling would let the heap outgrow the memory it may
  // use. The limit is a real systemd scope, so the test needs systemd's user manager.
  test.skipIf(!userScopes()).concurrent("inside an 8 GiB memory limit the daemon's heap ceiling is 75% of the limit", async () => {
    expect(await launcherRehearsal(shipped, { arms: [HEAP_CEILING_ARM], memoryMax: "8G" })).toBeNull();
  }, 60_000);

  test("a rehearsal of an arm that does not exist is a refusal, not a pass", async () => {
    expect(await launcherRehearsal(shipped, { arms: ["no such arm"] })).toContain("no arm is named");
  });

  test.concurrent("ambient selectors cannot escape the rehearsal sandbox", async () => {
    const dir = mkdtempSync(join(tmpdir(), "release-shim-ambient-"));
    workspaces.push(dir);
    const script =
      `import { launcherRehearsal } from ${JSON.stringify(join(repoRoot, "tools/release/src/lib/launcher.ts"))};\n` +
      `const problem = await launcherRehearsal(${JSON.stringify(shipped)});\n` +
      'if (problem) { console.error(problem); process.exit(1); }\n';
    const child = Bun.spawn([process.execPath, "-e", script], {
      cwd: dir,
      env: {
        ...Bun.env,
        ...Object.fromEntries(SELECTORS.map((selector) => [selector, join(dir, "ambient")])),
      },
      stdout: "pipe",
      stderr: "pipe",
    });
    const [stdout, stderr, code] = await Promise.all([
      new Response(child.stdout).text(),
      new Response(child.stderr).text(),
      child.exited,
    ]);
    expect(code, `${stdout}${stderr}`).toBe(0);
  }, 180_000);

  test("a shim with no readable markers is a refusal, not a pair of blanks", async () => {
    expect(await launcherRehearsal(fixture('VERSION="0.0.0"\n'))).toContain("could not read version markers");
  });

  test("a shim that does nothing fails the first arm", async () => {
    expect(await launcherRehearsal(fixture(MARKERS))).toContain("expected the TOML control port");
  });

  // The unit-first law, mutated: the same shim, with the mock supervisor told there is no unit.
  // Every earlier arm sets a selector and takes the raw-spawn path, so the rehearsal reaches UF-01
  // and reds there — the arm is not carried by the arms before it.
  test.concurrent("a shim that never starts the unit reds on UF-01", async () => {
    // The wrapper carries the SHIPPED markers, not the placeholder ones: the mock daemon's version
    // is derived from the shim under test, so a fixture that lies about its version is a stale
    // daemon to the shim it delegates to, and the rehearsal reds on the handshake instead.
    const real = shimMarkers(shipped) as Exclude<ReturnType<typeof shimMarkers>, Error>;
    const wrapper = fixture(
      `SPLICE_GATEWAY_VERSION="${real.gateway}"\nSPLICE_SHIM_VERSION="${real.shim}"\n` +
        `LAUNCHER_UNIT_PRESENT=0 exec ${JSON.stringify(shipped)} "$@"\n`,
    );
    expect(await launcherRehearsal(wrapper)).toContain("UF-01");
  }, 180_000);

  test.concurrent("dropping owner selectors exposes the selected-port collision before health", async () => {
    const source = readFileSync(shipped, "utf8");
    const selectors = [...source.matchAll(/^ {2}OWNER_(?:SPLICE_CONFIG|XDG_CONFIG_HOME|SPLICE_CONTROL_PORT|CONTROL_PROXY_PORT)=.*$/gm)];
    expect(selectors.length).toBe(4);
    const mutant = fixture("");
    writeFileSync(mutant, selectors.reduce((text, line) => text.replace(line[0], "  true"), source));
    expect(await launcherRehearsal(mutant)).toContain("the owner's selected topology port must refuse");
  }, 180_000);

  test("the shim needs no Node: POSIX sh and the real curl, so PATH mocks are java and systemctl only", () => {
    const source = readFileSync(join(repoRoot, "tools/release/src/lib/launcher.ts"), "utf8");
    const stubbed = [...source.matchAll(/writeStub\(\s*join\(bin, "([^"]+)"\)/g)].map((match) => match[1]);
    expect(stubbed).toEqual(["java", "systemctl"]);
    const shimSource = readFileSync(shipped, "utf8");
    expect(shimSource.split("\n")[0]).toBe("#!/bin/sh");
    // a comment may name Node, to say why it is gone; a line of code never runs it
    const code = shimSource.split("\n").filter((line) => !line.trimStart().startsWith("#"));
    expect(code.filter((line) => /\bnode\b/i.test(line))).toEqual([]);
    expect(code.some((line) => /\bcurl\b/.test(line))).toBe(true);
  });

  // a host memory-containment wrapper's scheduled verify runs its cold-start classifier on the installed
  // launcher, and a shape it does not recognise is drift. These are its unit-first patterns, copied; the shipped shim
  // must match one on a line of real code, not in a comment.
  test("the shipped shim carries the unit-first cold start a host wrapper's classifier recognises", () => {
    const BASH_UNIT_START = /^[ \t\n\v\f\r]*(if ! )?systemctl --user start (splice\.service|"\$SUPERVISOR_UNIT")([ \t\n\v\f\r]|$)/m;
    const text = readFileSync(shipped, "utf8");
    expect(BASH_UNIT_START.test(text)).toBe(true);
    const line = text.split("\n").find((l) => /^\s*systemctl --user start "\$SUPERVISOR_UNIT"/.test(l));
    expect(line, "an executable unit-first line").toBeDefined();
    expect(text).toContain("SUPERVISOR_UNIT=$1");
  });

  test("the shipped shim decodes splice-launch-error 1, escaped JSON errors, and blocks self-exec PATH loops", async () => {
    const dir = mkdtempSync(join(tmpdir(), "release-shim-errors-"));
    workspaces.push(dir);
    const state = join(dir, "state");
    mkdirSync(state, { recursive: true });
    writeFileSync(join(state, "mgmt-key"), "test-mgmt-key\n");
    const markers = shimMarkers(shipped) as Exclude<ReturnType<typeof shimMarkers>, Error>;

    let mode: "line-error" | "json-error" | "json-unicode" | "self-exec" = "line-error";
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      fetch(req) {
        const path = new URL(req.url).pathname;
        if (path === "/health") {
          return Response.json({ ok: true, version: markers.gateway, wantShimVersion: markers.shim });
        }
        if (path.startsWith("/launch/")) {
          if (mode === "line-error") {
            return new Response('splice-launch-error 1\nE bad "quote" and \\\\ path\nend\n', {
              status: 404,
              headers: { "content-type": "text/x-splice-launch" },
            });
          }
          if (mode === "json-error") {
            return new Response(JSON.stringify({ error: 'legacy "quoted" \\path error' }), {
              status: 404,
              headers: { "content-type": "application/json" },
            });
          }
          if (mode === "json-unicode") {
            return new Response('{"error":"unicode \\u003cerror\\u003e"}', {
              status: 404,
              headers: { "content-type": "application/json" },
            });
          }
          return new Response("splice-launch 1\nA claude\nend\n", {
            status: 200,
            headers: { "content-type": "text/x-splice-launch" },
          });
        }
        return new Response("ok");
      },
    });
    try {
      const bin = join(dir, "bin");
      mkdirSync(bin, { recursive: true });
      const headLink = join(bin, "claudex");
      symlinkSync(shipped, headLink);
      // Stray `claude` symlink on PATH pointing at the same splice-launch shim.
      symlinkSync(shipped, join(bin, "claude"));

      const baseEnv = {
        HOME: dir,
        PATH: `${bin}:/usr/bin:/bin`,
        SPLICE_STATE_DIR: state,
        SPLICE_CONTROL_PORT: String(server.port),
      };

      const runShim = async () => {
        const proc = Bun.spawn([headLink], { cwd: dir, env: baseEnv, stdout: "pipe", stderr: "pipe" });
        const [stdout, stderr, exitCode] = await Promise.all([
          new Response(proc.stdout).text(),
          new Response(proc.stderr).text(),
          proc.exited,
        ]);
        return { exitCode, stdout, stderr };
      };

      mode = "line-error";
      const lineRes = await runShim();
      expect(lineRes.exitCode).toBe(1);
      expect(lineRes.stderr).toContain('splice: bad "quote" and \\ path');
      expect(lineRes.stderr).not.toContain("splice-launch-error");

      mode = "json-error";
      const jsonRes = await runShim();
      expect(jsonRes.exitCode).toBe(1);
      expect(jsonRes.stderr).toContain('splice: legacy "quoted" \\path error');
      expect(jsonRes.stderr).not.toContain('{"error"');

      mode = "json-unicode";
      const unicodeRes = await runShim();
      expect(unicodeRes.exitCode).toBe(1);
      expect(unicodeRes.stderr).toContain("splice: launch failed (HTTP 404)");
      expect(unicodeRes.stderr).not.toContain("u003c");

      mode = "self-exec";
      const loopRes = await runShim();
      expect(loopRes.exitCode).toBe(1);
      expect(loopRes.stderr).toContain("resolved to this launcher");
    } finally {
      server.stop(true);
    }
  });

  test.skipIf(process.platform !== "linux")("handover uses the new manager PATH without changing the install", async () => {
    const dir = mkdtempSync(join(tmpdir(), "release-shim-handover-"));
    workspaces.push(dir);
    const bin = join(dir, "jdk", "bin");
    const fresh = join(dir, "after login");
    for (const path of [bin, fresh]) mkdirSync(path, { recursive: true });
    const executable = (path: string, body: string) => {
      writeFileSync(path, "#!/bin/sh\n" + body + "\n", { mode: 0o755 });
    };
    writeFileSync(join(dir, "splice.jar"), "jar");
    const splice = join(bin, "splice");
    symlinkSync(shipped, splice);
    executable(join(fresh, "agy"), 'printf "%s\\n" "found:$1"');
    executable(join(bin, "systemctl"), [
      '[ "$*" = "--user show-environment" ] || exit 2',
      `echo "PATH=\\$'${fresh}:/usr/bin:/bin'"`,
      "echo DBUS_SESSION_BUS_ADDRESS=session",
      "echo SPLICE_STATE_DIR=wrong",
      "echo HOME=wrong",
      "echo UNRELATED=wrong",
    ].join("\n"));
    executable(join(bin, "java"), [
      '[ "$LISTEN_PID" = "$$" ] && [ "$LISTEN_FDS" = 1 ] || exit 3',
      'if [ -z "$SPLICE_SUCCEEDS" ]; then',
      '  mkfifo "$HOME/hold" || exit 4',
      '  kill -HUP "$PPID"',
      '  read -r done < "$HOME/hold"',
      '  exit 0',
      "fi",
      '[ "$HOME" = "$SPLICE_STATE_DIR" ] && [ -z "$UNRELATED" ] || exit 5',
      '[ "$DBUS_SESSION_BUS_ADDRESS" = session ] || exit 6',
      '[ "$(command -v java)" = "$JAVA_HOME/bin/java" ] || exit 7',
      'echo stop > "$HOME/hold"',
      "exec agy acp",
    ].join("\n"));
    const proc = Bun.spawn(["sh", "-c", 'export LISTEN_PID=$$; exec "$1" daemon', "sh", splice], {
      cwd: dir,
      env: {
        HOME: dir, PATH: `${bin}:/usr/bin:/bin`, SPLICE_SHARE_DIR: dir, SPLICE_STATE_DIR: dir,
        JAVA_HOME: join(dir, "jdk"), LISTEN_FDS: "1", INVOCATION_ID: "fixture",
      },
      stdout: "pipe", stderr: "pipe",
    });
    const [stdout, stderr, code] = await Promise.all([
      new Response(proc.stdout).text(), new Response(proc.stderr).text(), proc.exited,
    ]);
    expect(code, stderr).toBe(0);
    expect(stdout.trim()).toBe("found:acp");
  });

  test("the shipped shim resolves a symlinked splice.jar for CLI verbs while keeping the live symlink for daemon supervision", async () => {
    const dir = mkdtempSync(join(tmpdir(), "release-shim-jarlink-"));
    workspaces.push(dir);
    const share = join(dir, "share");
    const releaseDir = join(share, "releases", "0.7.3");
    const bin = join(dir, "bin");
    const state = join(dir, "state");
    mkdirSync(releaseDir, { recursive: true });
    mkdirSync(bin, { recursive: true });
    mkdirSync(state, { recursive: true });
    const releaseJar = join(releaseDir, "splice.jar");
    const liveJar = join(share, "splice.jar");
    writeFileSync(releaseJar, "jar");
    symlinkSync("releases/0.7.3/splice.jar", liveJar);
    const spliceLink = join(bin, "splice");
    symlinkSync(shipped, spliceLink);
    const javaStub = join(bin, "java");
    writeFileSync(javaStub, '#!/bin/sh\nprintf "%s\\n" "$@"\n');
    chmodSync(javaStub, 0o755);

    const env = {
      HOME: dir,
      PATH: `${bin}:/usr/bin:/bin`,
      SPLICE_SHARE_DIR: share,
      SPLICE_STATE_DIR: state,
      SPLICE_JAVA: javaStub,
      SPLICE_HANDOVER: "off",
    };

    const run = async (verb: string) => {
      const proc = Bun.spawn([spliceLink, verb], { cwd: dir, env, stdout: "pipe", stderr: "pipe" });
      const [stdout, stderr, exitCode] = await Promise.all([
        new Response(proc.stdout).text(),
        new Response(proc.stderr).text(),
        proc.exited,
      ]);
      expect(exitCode, stderr).toBe(0);
      const lines = stdout.trim().split("\n");
      const jarIdx = lines.indexOf("-jar");
      expect(jarIdx).toBeGreaterThanOrEqual(0);
      return lines[jarIdx + 1] ?? "";
    };

    const cliJar = await run("upgrade");
    expect(cliJar).not.toBe(liveJar);
    expect(cliJar.endsWith("/releases/0.7.3/splice.jar")).toBe(true);

    const daemonJar = await run("daemon");
    expect(daemonJar).toBe(liveJar);
  });
});
