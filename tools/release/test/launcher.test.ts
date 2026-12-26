// Run the shipped shim against loopback listeners. The JVM fixture speaks the two-line target protocol;
// the packaged CLI and private systemd suites exercise the actual resolver and supervisor.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir, totalmem } from "node:os";
import { join } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";
import { layout } from "../../gate/src/lib/repo.ts";
import { ARM_NAMES, HEAP_BOUNDS_ARM, SELECTORS, launcherRehearsal } from "../src/lib/launcher.ts";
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

  test("the rehearsal covers every selector and launch path", () => {
    expect(ARM_NAMES.length).toBe(48);
    expect(ARM_NAMES.filter((name) => name.startsWith("UF-03")).length).toBe(SELECTORS.length);
    expect(ARM_NAMES.filter((name) => name.startsWith("V4-218")).length).toBe(3);
    for (const marker of ["JW-01", "JW-04", "UF-01", "UF-02", "UF-04", "UF-05", "V4-258", "V4-457", "V4-218"]) {
      expect(ARM_NAMES.some((name) => name.includes(marker)), `${marker} must still be an arm`).toBe(true);
    }
  });

  test.concurrent("every arm passes against the shipped shim", async () => {
    expect(await launcherRehearsal(shipped)).toBeNull();
  }, 180_000);

  // A container, or a unit with MemoryMax, holds less memory than the machine, and the JVM takes its 75% from that
  // limit. Inside an 8 GiB limit, where 75% is 6 GiB, the 16 GiB ceiling would let the heap outgrow the memory it may
  // use, and the 1.5 GiB minimum would hold a fifth of it. The limit is a real systemd scope, so the test needs systemd's
  // user manager.
  test.skipIf(!userScopes()).concurrent("inside an 8 GiB memory limit the daemon's heap is 512 MiB to 75% of the limit", async () => {
    expect(await launcherRehearsal(shipped, { arms: [HEAP_BOUNDS_ARM], memoryMax: "8G" })).toBeNull();
  }, 60_000);

  // The rehearsal above reads the limit it runs under itself, often one too small for the 1.5 to 16 GiB heap. A scope of
  // its own reaches that heap. The machine needs the 32 GiB too: Java sizes a heap from its limit even where the limit
  // is more than the machine has, and the shim takes the lower of the two.
  test.skipIf(!userScopes() || totalmem() < 32 * 1024 ** 3).concurrent("inside a 32 GiB memory limit the daemon's heap is 1.5 to 16 GiB", async () => {
    expect(await launcherRehearsal(shipped, { arms: [HEAP_BOUNDS_ARM], memoryMax: "32G" })).toBeNull();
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
    expect(await launcherRehearsal(fixture(MARKERS))).toContain("expected the resolved control port");
  });

  // A selector may repeat the default path. Dropping it in shell still changes the intent the JVM sees.
  test.concurrent("dropping an explicit selector fails its own handoff proof", async () => {
    const real = shimMarkers(shipped) as Exclude<ReturnType<typeof shimMarkers>, Error>;
    const wrapper = fixture(
      `SPLICE_GATEWAY_VERSION="${real.gateway}"\nSPLICE_SHIM_VERSION="${real.shim}"\n` +
        `unset SPLICE_CONFIG\nexec ${JSON.stringify(shipped)} "$@"\n`,
    );
    const arm = ARM_NAMES.find((name) => name.startsWith("UF-03 SPLICE_CONFIG "));
    expect(arm).toBeDefined();
    expect(await launcherRehearsal(wrapper, { arms: [arm!] })).toContain("changed selector: SPLICE_CONFIG");
  });

  test.concurrent("discarding the recorded owner's selectors exposes its port to another HOME", async () => {
    const source = readFileSync(shipped, "utf8");
    const mutant = fixture("");
    const changed = source.replace(/^  OWNER_SPLICE_CONFIG=.*$/m, '  OWNER_SPLICE_CONFIG=""');
    expect(changed).not.toBe(source);
    writeFileSync(mutant, changed);
    const arms = ARM_NAMES.filter((name) => name.startsWith("wrapped Claude keeps its owner"));
    expect(arms).toHaveLength(1);
    expect(await launcherRehearsal(mutant, { arms })).toContain("the owner's selected topology port must refuse");
  });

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

  test("the shell no longer owns supervisor mutations or service-wide replacement", () => {
    const code = readFileSync(shipped, "utf8").split("\n").filter((line) => !line.trimStart().startsWith("#"));
    expect(code.filter((line) => /\bsystemctl\s+--user\s+(?:start|restart|stop)\b|\/api\/daemon\/shutdown/.test(line))).toEqual([]);
  });

  test("a launch choice preserves arguments, lets the editor repair settings and never waits unattended", async () => {
    const dir = mkdtempSync(join(tmpdir(), "splice-choices-"));
    workspaces.push(dir);
    const edited = join(dir, "file to edit");
    const editor = join(dir, "editor");
    writeFileSync(editor, '#!/bin/sh\n[ -t 0 ] && touch "$1"\n', { mode: 0o755 });
    const script = [
      'SPLICE_LAUNCH_FUNCTIONS_ONLY=1',
      '. "$SHIM"',
      'read_key() { echo test; }',
      'auth_config() { :; }',
      'daemon_curl() {',
      '  printf "%s\\n" "$@" >> "$CAPTURE"',
      '  case "$*" in',
      '    *claudeSettings=last*) echo "splice-launch 1"; echo end ;;',
      '    *) if [ -e "$EDITED" ]; then echo "splice-launch 1"; echo end; else',
      '       printf "splice-launch-error 1\\nE bad settings\\nF claudeSettings\\nO last\\tUse last\\nX %s\\tEdit\\nend\\n" "$EDITED"',
      '       fi ;;',
      '  esac',
      '  echo SPLICE_HTTP_STATUS=200',
      '}',
      'request_launch "a b"',
      'echo "$LAUNCH_RECIPE"',
    ].join("\n");
    async function ask(reply: string, quiet = false) {
      const capture = join(dir, "args-" + reply + quiet);
      let text = "", sent = false;
      const proc = Bun.spawn(["sh", "-c", script], {
        cwd: dir,
        env: {
          HOME: dir, SHIM: shipped, PATH: "/bin:/usr/bin", EDITOR: editor, EDITED: edited, CAPTURE: capture,
          SPLICE_NONINTERACTIVE: quiet ? "1" : "0",
        },
        terminal: { data(terminal, bytes) {
          text += Buffer.from(bytes).toString();
          if (!sent && text.includes("q = cancel")) { sent = true; terminal.write(reply + "\n"); }
        } },
      });
      const code = await proc.exited;
      proc.terminal?.close();
      return { code, sent, args: readFileSync(capture, "utf8") };
    }
    const skipped = await ask("1", true);
    expect(skipped.code).toBe(4);
    expect(skipped.sent).toBe(false);
    const cancelled = await ask("q");
    expect(cancelled.code).toBe(1);
    const last = await ask("1");
    expect(last.code).toBe(0);
    expect(last.args).toContain("claudeSettings=last");
    expect(last.args.match(/arg=a b/g)).toHaveLength(2);
    expect((await ask("2")).code).toBe(0);
    expect(existsSync(edited)).toBe(true);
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

      const jar = join(dir, "splice.jar");
      writeFileSync(jar, "");
      const java = join(bin, "java");
      writeFileSync(java, '#!/bin/sh\nprintf "%s\\n%s\\n" "$SPLICE_CONTROL_PORT" "$SPLICE_STATE_DIR"\n');
      chmodSync(java, 0o755);
      const baseEnv = {
        SPLICE_JAVA: java,
        SPLICE_JAR: jar,
        DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus",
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
    writeFileSync(javaStub, '#!/bin/sh\ncase " $* " in *" target --lines "*) printf "12345\\n%s\\n" "$SPLICE_STATE_DIR";; *) printf "%s\\n" "$@";; esac\n');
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

  test("a failed or malformed JVM target never falls back to probing the apparent TOML port", async () => {
    const home = mkdtempSync(join(tmpdir(), "release-shim-target-"));
    workspaces.push(home);
    const state = join(home, "state");
    mkdirSync(state);
    writeFileSync(join(state, "mgmt-key"), "fixture-key\n");
    const jar = join(home, "splice.jar");
    writeFileSync(jar, "");
    const config = join(home, "splice.toml");
    const java = join(home, "java");
    writeFileSync(java, '#!/bin/sh\nprintf "%s\\n" "$REPLY"\nexit "$STATUS"\n');
    chmodSync(java, 0o755);
    const paths: string[] = [];
    const server = Bun.serve({
      hostname: "127.0.0.1", port: 0,
      fetch(req) {
        paths.push(new URL(req.url).pathname);
        return new Response("unexpected request", { status: 409 });
      },
    });
    try {
      writeFileSync(config, `[daemon]\ncontrol_port = ${server.port}\n`);
      const valid = `${server.port}\n${state}`;
      // An external shim verifies ownership via target first. An installed shim goes to ensure-launch.
      const share = join(home, ".local", "share", "splice");
      mkdirSync(share, { recursive: true });
      const installed = join(share, "splice-launch");
      writeFileSync(installed, readFileSync(shipped), { mode: 0o755 });
      for (const [command, verb, reply, status] of [
        [installed, "ensure-launch", valid, "3"],
        [installed, "ensure-launch", String(server.port), "0"],
        [installed, "ensure-launch", `${server.port}\nrelative`, "0"],
        [installed, "ensure-launch", `${valid}\nextra`, "0"],
        [installed, "ensure-launch", `bad-port\n${state}`, "0"],
        [shipped, "target", valid, "3"],
        [shipped, "target", `65536\n${state}`, "0"],
      ] as const) {
        const proc = Bun.spawn([command], {
          cwd: home,
          env: {
            PATH: "/usr/bin:/bin", HOME: home, SPLICE_HEAD: "test", SPLICE_JAR: jar, SPLICE_JAVA: java,
            SPLICE_STATE_DIR: state, SPLICE_CONFIG: config, REPLY: reply, STATUS: status,
            DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus",
          },
          stdout: "pipe", stderr: "pipe",
        });
        const [code, err] = await Promise.all([proc.exited, new Response(proc.stderr).text()]);
        expect(code, err).toBe(1);
        expect(err).toContain(status === "0" ? `invalid target from ${verb}` : `${verb} failed`);
        expect(paths, err).toEqual([]);
      }
    } finally {
      server.stop(true);
    }
  });
});
