// shim-40's crash-loop guard on the shipped launcher: three failed daemon starts within the crash window roll
// the live install back to releases/previous (when the live pair still matches releases/current), keep the failed
// slot for diagnosis, remove previous so two bad builds cannot ping-pong, and re-exec the rolled-back shim with
// systemd's sockets and pid intact. A failed HUP successor leaves the older serving daemon alive.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readlinkSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";

const { repoRoot } = layout();
const shipped = readFileSync(join(repoRoot, "app/src/main/dist/bin/splice-launch"), "utf8");
const previousShim = `${shipped}\n# previous release launcher\n`;
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});

interface Box {
  dir: string;
  share: string;
  state: string;
  bin: string;
  link: string;
  stateFile: string;
  log: string;
  out: string;
}

const CURRENT_JAR = "jar 2.0.0 bad\n";
const PREVIOUS_JAR = "jar 1.0.0 good\n";
// A build whose daemon refuses the splice.toml or the sockets it was given (DAEMON_REFUSED_EXIT in Main.kt).
const REFUSING_JAR = "jar 2.0.0 refusing\n";

function write(path: string, bytes: string, mode = 0o644) {
  writeFileSync(path, bytes);
  chmodSync(path, mode);
}

function sandbox(options: { previous?: boolean; symlinkJar?: boolean; localEdit?: boolean; shim?: string } = {}): Box {
  const dir = mkdtempSync(join(tmpdir(), "launcher-rollback-"));
  workspaces.push(dir);
  const share = join(dir, "share");
  const releases = join(share, "releases");
  const current = join(releases, "2.0.0");
  const previous = join(releases, "1.0.0");
  const bin = join(dir, "bin");
  const state = join(dir, "state");
  mkdirSync(current, { recursive: true });
  mkdirSync(previous, { recursive: true });
  mkdirSync(bin);
  mkdirSync(state);
  write(join(current, "splice.jar"), CURRENT_JAR);
  write(join(current, "splice-launch"), options.shim ?? shipped, 0o755);
  write(join(previous, "splice.jar"), PREVIOUS_JAR);
  write(join(previous, "splice-launch"), previousShim, 0o755);
  symlinkSync("2.0.0", join(releases, "current"));
  if (options.previous !== false) symlinkSync("1.0.0", join(releases, "previous"));
  write(join(share, "splice-launch"), options.shim ?? shipped, 0o755);
  if (options.symlinkJar) symlinkSync("releases/2.0.0/splice.jar", join(share, "splice.jar"));
  else write(join(share, "splice.jar"), CURRENT_JAR);
  if (options.localEdit) write(join(share, "splice-launch"), `${options.shim ?? shipped}\n# local edit\n`, 0o755);
  const link = join(bin, "splice");
  symlinkSync(join(share, "splice-launch"), link);
  const java = join(bin, "java");
  write(
    java,
    `#!/bin/sh
jar=""
prev=""
for a in "$@"; do
  [ "$prev" = "-jar" ] && jar="$a"
  prev="$a"
done
what=$(cat "$jar" 2>/dev/null)
printf '%s\\n' "$what" >> "$FAKE_LOG"
case "$what" in
  *" bad") exit 7 ;;
  *" refusing") exit 78 ;;
  "jar 1.0.0 good")
    [ "$LISTEN_PID" = "$$" ] && [ "$LISTEN_FDS" = 1 ] || exit 9
    [ -z "\${SPLICE_HEAD-}" ] || exit 10
    exit 0 ;;
esac
exit 11
`,
    0o755,
  );
  return { dir, share, state, bin, link, stateFile: join(state, "launcher-crashes"), log: join(dir, "java.log"), out: join(dir, "daemon.out") };
}

function envOf(box: Box, extra: Record<string, string> = {}): Record<string, string> {
  return {
    HOME: box.dir,
    PATH: `${box.bin}:/usr/bin:/bin`,
    SPLICE_SHARE_DIR: box.share,
    SPLICE_STATE_DIR: box.state,
    SPLICE_JAVA: join(box.bin, "java"),
    FAKE_LOG: box.log,
    LISTEN_FDS: "1",
    ...extra,
  };
}

function supervisor(box: Box, extra: Record<string, string> = {}) {
  const script = 'export LISTEN_PID=$$; exec "$1" daemon > "$DAEMON_OUT" 2>&1';
  return Bun.spawn(["sh", "-c", script, "sh", box.link], {
    cwd: box.dir,
    stdin: "ignore",
    stdout: "ignore",
    stderr: "ignore",
    env: envOf(box, { DAEMON_OUT: box.out, ...extra }),
  });
}

async function runSupervisor(box: Box): Promise<{ code: number; out: string }> {
  const proc = supervisor(box);
  const code = await proc.exited;
  return { code, out: existsSync(box.out) ? readFileSync(box.out, "utf8") : "" };
}

async function until(what: string, check: () => boolean, ms = 10_000) {
  const deadline = Date.now() + ms;
  while (!check()) {
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
    await Bun.sleep(25);
  }
}

function installCurrent(box: Box, jar: string) {
  write(join(box.share, "splice.jar"), jar);
  write(join(box.share, "releases", "2.0.0", "splice.jar"), jar);
}

function expectRolledBack(box: Box, out: string) {
  expect(readlinkSync(join(box.share, "releases", "current"))).toBe("1.0.0");
  expect(existsSync(join(box.share, "releases", "previous"))).toBe(false);
  expect(readlinkSync(join(box.share, "splice.jar"))).toBe("releases/1.0.0/splice.jar");
  expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(PREVIOUS_JAR);
  expect(readFileSync(join(box.share, "splice-launch"), "utf8")).toBe(previousShim);
  expect(existsSync(join(box.share, "releases", "2.0.0", "splice.jar"))).toBe(true);
  expect(existsSync(box.stateFile)).toBe(false);
  expect(readFileSync(join(box.state, "upgrade-rejected"), "utf8")).toBe("2.0.0\n");
  expect(out).toContain("failed its boot 3 times within 300 seconds; rolled back the live install to release '1.0.0'");
  expect(out).toContain("release '2.0.0' is kept at");
  expect(out).toContain("systemctl --user status splice.service");
  expect(out).toContain("splice upgrade --to v<fixed version>");
  const lines = existsSync(box.log) ? readFileSync(box.log, "utf8").trim().split("\n") : [];
  expect(lines).toEqual([CURRENT_JAR.trim(), CURRENT_JAR.trim(), CURRENT_JAR.trim(), PREVIOUS_JAR.trim()]);
}

describe("splice-launch crash-loop rollback", () => {
  test("three crashes within the window roll back to previous and re-exec it with the sockets", async () => {
    const box = sandbox();
    expect((await runSupervisor(box)).code).toBe(7);
    expect((await runSupervisor(box)).code).toBe(7);
    const third = await runSupervisor(box);

    expect(third.code).toBe(0);
    expectRolledBack(box, third.out);
  });

  test("rollback also works when the live jar is a release symlink", async () => {
    const box = sandbox({ symlinkJar: true });
    await runSupervisor(box);
    await runSupervisor(box);
    const third = await runSupervisor(box);

    expect(third.code).toBe(0);
    expectRolledBack(box, third.out);
  });

  test("no previous release: crashes stay bounded and the warning names systemd backoff", async () => {
    const box = sandbox({ previous: false });
    await runSupervisor(box);
    await runSupervisor(box);
    const third = await runSupervisor(box);

    expect(third.code).toBe(7);
    expect(third.out).toContain("the daemon crashed 3 times within 300 seconds; no auto-rollback was applied, systemd will restart it with backoff");
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("2.0.0");
    expect(readfileOrEmpty(join(box.share, "splice.jar"))).toBe(CURRENT_JAR);
    expect(existsSync(box.stateFile)).toBe(false);
  });

  test("a daemon that refuses its configuration keeps the installed release, however often it is started", async () => {
    const box = sandbox();
    installCurrent(box, REFUSING_JAR);
    for (let i = 0; i < 4; i++) {
      const run = await runSupervisor(box);
      expect(run.code).toBe(78);
      expect(run.out).toContain("the daemon refused its splice.toml or its sockets");
      expect(run.out).not.toContain("crashed");
    }

    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("2.0.0");
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("1.0.0");
    expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(REFUSING_JAR);
    expect(readFileSync(join(box.share, "splice-launch"), "utf8")).toBe(shipped);
  });

  test("a refusal between crashes is not one of the three", async () => {
    const box = sandbox();
    await runSupervisor(box);
    await runSupervisor(box);
    installCurrent(box, REFUSING_JAR);
    expect((await runSupervisor(box)).code).toBe(78);
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("2.0.0");

    installCurrent(box, CURRENT_JAR);
    expect((await runSupervisor(box)).code).toBe(0);
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("1.0.0");
  });

  test("a locally edited live launcher is never overwritten by auto-rollback", async () => {
    const box = sandbox({ localEdit: true });
    await runSupervisor(box);
    await runSupervisor(box);
    const third = await runSupervisor(box);

    expect(third.code).toBe(7);
    expect(third.out).toContain("no auto-rollback was applied");
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("2.0.0");
    expect(readFileSync(join(box.share, "splice-launch"), "utf8")).toContain("# local edit");
    expect(existsSync(box.stateFile)).toBe(false);
  });

  test("a failed HUP successor leaves the serving daemon and install running", async () => {
    const box = sandbox({ shim: shipped });
    write(join(box.share, "splice.jar"), "jar 2.0.0 good-old\n");
    write(join(box.share, "releases", "2.0.0", "splice.jar"), "jar 2.0.0 good-old\n");
    const oldPid = join(box.dir, "old.pid");
    const finish = join(box.dir, "finish");
    const successor = join(box.dir, "successor");
    write(
      join(box.bin, "java"),
      `#!/bin/sh
jar=""
prev=""
for a in "$@"; do
  [ "$prev" = "-jar" ] && jar="$a"
  prev="$a"
done
if [ "$(cat "$jar" 2>/dev/null)" = "jar 2.0.0 good-old" ]; then
  if [ -z "\${SPLICE_SUCCEEDS-}" ]; then
    echo "$$" > "$OLD_PID"
    while [ ! -e "$FINISH_FILE" ]; do sleep 0.05; done
    exit 0
  fi
  echo failed > "$SUCCESSOR_FILE"
  exit 7
fi
exit 11
`,
      0o755,
    );
    const proc = supervisor(box, {
      OLD_PID: oldPid,
      FINISH_FILE: finish,
      SUCCESSOR_FILE: successor,
    });
    try {
      await until("the serving daemon to start", () => existsSync(oldPid));
      const pid = Number(readFileSync(oldPid, "utf8").trim());
      process.kill(proc.pid, "SIGHUP");
      await until("the failed successor to exit", () => existsSync(successor));
      await until("the supervisor to report the failed successor", () =>
        existsSync(box.out) && readFileSync(box.out, "utf8").includes("the serving daemon"),
      );
      expect(process.kill(pid, 0)).toBe(true);
      expect(readFileSync(box.out, "utf8")).toContain("exited with status 7; the serving daemon");
      expect(readlinkSync(join(box.share, "releases", "current"))).toBe("2.0.0");
      expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe("jar 2.0.0 good-old\n");
      expect(existsSync(box.stateFile)).toBe(false);
      write(finish, "");
      expect(await proc.exited).toBe(0);
    } finally {
      if (existsSync(oldPid)) {
        const pid = Number(readFileSync(oldPid, "utf8").trim());
        try {
          process.kill(pid, "SIGKILL");
        } catch (err) {
          if ((err as NodeJS.ErrnoException).code !== "ESRCH") throw err;
        }
      }
      proc.kill("SIGKILL");
    }
  });

  test("after rollback a failing previous release is not swapped back and forth", async () => {
    const box = sandbox();
    write(join(box.share, "releases", "1.0.0", "splice.jar"), "jar 1.0.0 bad\n");
    for (let i = 0; i < 3; i++) expect((await runSupervisor(box)).code).toBe(7);

    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("1.0.0");
    expect(existsSync(join(box.share, "releases", "previous"))).toBe(false);
    expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe("jar 1.0.0 bad\n");

    await runSupervisor(box);
    const last = await runSupervisor(box);
    expect(last.code).toBe(7);
    expect(last.out).toContain("no auto-rollback was applied");
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("1.0.0");
    expect(existsSync(join(box.share, "releases", "previous"))).toBe(false);
    expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe("jar 1.0.0 bad\n");
    expect(existsSync(box.stateFile)).toBe(false);
  });
});

function readfileOrEmpty(path: string): string {
  return existsSync(path) ? readFileSync(path, "utf8") : "";
}
