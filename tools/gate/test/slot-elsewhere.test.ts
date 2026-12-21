import { afterAll, describe, expect, test } from "bun:test";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir, type } from "node:os";
import { dirname, join } from "node:path";
import { CONSOLE_JVM, CONSOLE_BROWSER } from "../src/lib/console-assets.ts";
import { gradleElsewhere, keptOffThisMachine, noMachineFor, parseRunnerCommand, portableGradleRun } from "../src/lib/elsewhere.ts";
import { runUnderSlot } from "../src/lib/slot.ts";

const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

const jar = "app/build/libs/app-all.jar";
const bytes = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0xff, 0x00]);
const macos = "macos-runner";
const linux = "linux-runner";
const matching = type() === "Darwin" ? macos : linux;
const other = matching === linux ? macos : linux;
const keyOf = (runner: string) => (runner === linux ? "splice.gradleRunnerLinux" : "splice.gradleRunnerMacos");

/** Real slot and remote command, with only the transport and the Gradle workload replaced. [named] are the runners the
 *  checkout's git config names; [runners] those installed on PATH. */
function worktree(runners = [matching, other], named = runners) {
  const dir = mkdtempSync(join(tmpdir(), "gate-elsewhere-test-"));
  folders.push(dir);
  Bun.spawnSync(["git", "init", "-q", dir]);
  for (const name of named) Bun.spawnSync(["git", "-C", dir, "config", "--local", keyOf(name), name]);
  const bin = join(dir, "bin");
  const remote = join(dir, "remote");
  const gate = "tools/gate/index.ts";
  const receipt = join(dir, "built-here");
  mkdirSync(bin);
  symlinkSync(process.execPath, join(bin, "bun"));
  writeFileSync(join(dir, "gradlew"), `#!/bin/sh\nprintf '%s\\n' "$@" > "${receipt}"\n`, { mode: 0o755 });
  for (const root of [dir, remote]) mkdirSync(join(root, dirname(gate)), { recursive: true });
  writeFileSync(join(dir, gate), "throw new Error('this fixture must check off-host');");
  writeFileSync(join(remote, gate), `
    if (Bun.env.SPLICE_GRADLE_HERE !== "1" || process.argv[2] !== "slot" || process.argv[3] !== "elsewhere-test") process.exit(66);
    if (process.argv.includes(":app:test") && !process.argv.some((arg) => arg.startsWith("--tests=")) && !process.argv.includes("splice.Test with spaces")) process.exit(67);
    if (process.argv.includes(":app:shadowJar")) {
      if (!process.argv.includes("-Psplice.allPlatforms=" + (Bun.env.PLATFORMS ?? "true"))) process.exit(68);
      if (!Bun.env.NO_JAR) await Bun.write(${JSON.stringify(jar)}, new Uint8Array(${JSON.stringify([...bytes])}));
      console.log("build logs, not jar bytes");
    }
    process.exit(Number(Bun.env.GRADLE_STATUS ?? "0"));
  `);
  const wrong = join(dir, "wrong-system");
  mkdirSync(wrong);
  writeFileSync(join(wrong, "uname"), "#!/bin/sh\necho \"$FAKE_UNAME\"\n", { mode: 0o755 });
  for (const name of runners) {
    writeFileSync(join(bin, name), [
      "#!/bin/sh",
      'if [ "${UNAVAILABLE_RUNNER:-}" = "${0##*/}" ]; then exit 75; fi',
      'if [ -n "${RUNNER_STATUS:-}" ]; then exit "$RUNNER_STATUS"; fi',
      `if [ -n "\${WRONG_SYSTEM:-}" ]; then export FAKE_UNAME="Wrong wrong"; PATH="${wrong}:$PATH"; export PATH; fi`,
      // Substitute the caller and worker architectures while keeping the real remote slot command.
      'if [ -n "$LINUX_ARM_WORKER" ]; then',
      '  shell=$1 flag=$2 body=$3 label=$4; shift 5',
      '  set -- "$shell" "$flag" "$body" "$label" "Linux arm64" "$@"',
      `  export FAKE_UNAME="Linux $LINUX_ARM_WORKER" PATH="${wrong}:$PATH"`,
      'fi',
      `cd "${remote}" || exit`,
      'exec "$@"',
    ].join("\n"), { mode: 0o755 });
  }
  const location = (env: Record<string, string | undefined> = {}) => ({
    buildRoot: dir,
    env: {
      PATH: `${bin}:/usr/bin:/bin`,
      CI: undefined,
      SPLICE_GRADLE_HERE: undefined,
      GRADLE_SLOT_LOCK: join(dir, ".gradle-slot.lock"),
      ...env,
    },
  });
  return {
    location,
    run: (args: string[], env?: Record<string, string | undefined>) =>
      runUnderSlot({ layout: { repoRoot: dir, buildRoot: dir }, label: "elsewhere-test", args, env: location(env).env }),
    builtHere: () => existsSync(receipt),
    localJar: () => new Uint8Array(readFileSync(join(dir, jar))),
  };
}

const checks = [":app:test", "--tests", "splice.Test with spaces"];
const nativeChecks = [":integrations-mcp-hub:check"];

describe("Gradle on another machine", () => {
  test("passes tasks and arguments to the matching runner and returns the check's own status", async () => {
    for (const status of [0, 3, 75]) {
      const tree = worktree([matching]);
      expect(await tree.run(checks, { GRADLE_STATUS: String(status) })).toBe(status);
      expect(tree.builtHere()).toBe(false);
    }
  });

  test("native Linux ARM slots accept uname aarch64 and refuse x86_64", async () => {
    const tree = worktree([matching]);
    expect(await tree.run(nativeChecks, { LINUX_ARM_WORKER: "aarch64" })).toBe(0);
    expect(await tree.run(nativeChecks, { LINUX_ARM_WORKER: "x86_64" })).toBe(75);
    expect(tree.builtHere()).toBe(false);
  });

  test("does not run a native check on a different platform, even if the runner answers", async () => {
    const tree = worktree([matching]);
    expect(await tree.run(nativeChecks, { WRONG_SYSTEM: "1" })).toBe(75);
    expect(tree.builtHere()).toBe(false);
    expect(noMachineFor(tree.location(), nativeChecks)).toBeUndefined();
  });

  test("only an absent platform runner leaves a native tier unrun; a transport failure is not a pass", async () => {
    const missing = worktree([other]);
    expect(noMachineFor(missing.location())).toContain(`git config ${keyOf(matching)}`);
    expect(noMachineFor(missing.location(), nativeChecks)).toContain(`git config ${keyOf(matching)}`);
    expect(await missing.run(nativeChecks)).toBe(75);
    expect(missing.builtHere()).toBe(false);

    const installed = worktree([matching]);
    expect(noMachineFor(installed.location({ RUNNER_STATUS: "75" }))).toBeUndefined();
    for (const status of [64, 75, 255]) expect(await installed.run(checks, { RUNNER_STATUS: String(status) })).toBe(status);
    expect(installed.builtHere()).toBe(false);
  });

  test("portable JVM checks run across platforms; adding a native task still requires a matching host", async () => {
    expect(portableGradleRun(checks)).toBe(true);
    expect(portableGradleRun([":core:check", "lawSuites"])).toBe(true);
    expect(portableGradleRun(nativeChecks)).toBe(false);
    expect(portableGradleRun([":integrations-mcp-hub:linuxX64Test"])).toBe(false);
    expect(portableGradleRun([":envE2eMatrix"])).toBe(false);
    expect(portableGradleRun([":codeModePackagedMock"])).toBe(false);
    expect(portableGradleRun([":launchOwnerPackagedProof"])).toBe(false);
    expect(portableGradleRun([":app:codeModePackagedTest"])).toBe(false);
    expect(portableGradleRun(["app:codeModePackagedTest"])).toBe(false);
    expect(portableGradleRun(["codeModeReferenceTest"])).toBe(false);
    expect(portableGradleRun([":app:shadowJar", "-Psplice.allPlatforms=false"])).toBe(false);
    expect(portableGradleRun([])).toBe(false);
    expect(portableGradleRun(["--info"])).toBe(false);
    expect(portableGradleRun([":app:shadowJar", "-Psplice.allPlatforms"])).toBe(false);
    expect(portableGradleRun([":app:test", ":app:stageRelease"])).toBe(false);
    expect(portableGradleRun([":core:test", ":e2eFullMatrix"])).toBe(false);
    expect(portableGradleRun([":core:test", "unrecognizedTask"])).toBe(false);

    const tree = worktree([other]);
    const args = [...CONSOLE_JVM, "lawSuites", CONSOLE_BROWSER];
    expect(noMachineFor(tree.location(), args)).toBeUndefined();
    expect(noMachineFor(tree.location(), checks)).toBeUndefined();
    expect(await tree.run(args, { WRONG_SYSTEM: "1", GRADLE_STATUS: "3" })).toBe(3);
    expect(await tree.run(checks, { WRONG_SYSTEM: "1", GRADLE_STATUS: "0" })).toBe(0);
    expect(await tree.run([...args, ":integrations-mcp-hub:check"])).toBe(75);
    expect(tree.builtHere()).toBe(false);
  });

  test("portable Gradle work uses the native runner when both are installed", async () => {
    const tree = worktree();
    const env = { UNAVAILABLE_RUNNER: other };
    expect(await tree.run([":app:shadowJar"], env)).toBe(0);
    expect(tree.localJar()).toEqual(bytes);
    expect(await tree.run([...CONSOLE_JVM, "lawSuites", CONSOLE_BROWSER], env)).toBe(0);
  });

  test("a portable jar can return from the other platform, with no build logs in its bytes", async () => {
    const tree = worktree([other]);
    expect(await tree.run([":app:shadowJar"], { WRONG_SYSTEM: "1" })).toBe(0);
    expect(tree.localJar()).toEqual(bytes);
    expect(tree.builtHere()).toBe(false);
  });

  test("a portable jar built alongside a JVM check includes the caller's platform", async () => {
    const tree = worktree([other]);
    expect(await tree.run([":core:test", ":app:shadowJar"], { WRONG_SYSTEM: "1" })).toBe(0);
    expect(tree.localJar()).toEqual(bytes);
    expect(tree.builtHere()).toBe(false);
  });

  test("an explicitly nonportable jar needs a matching platform and keeps the requested setting", async () => {
    const tree = worktree([matching]);
    expect(await tree.run([":app:shadowJar", "-Psplice.allPlatforms=false"], { PLATFORMS: "false" })).toBe(0);
    expect(tree.localJar()).toEqual(bytes);
    expect(await tree.run([":app:shadowJar", "-Psplice.allPlatforms=false"], { PLATFORMS: "false", WRONG_SYSTEM: "1" })).toBe(75);
  });

  test("a missing or failed remote artifact does not publish a replacement jar", async () => {
    const tree = worktree([matching]);
    expect(await tree.run([":app:shadowJar"], { NO_JAR: "1" })).not.toBe(0);
    expect(() => tree.localJar()).toThrow();
    expect(await tree.run([":app:shadowJar"])).toBe(0);
    expect(await tree.run([":app:shadowJar"], { GRADLE_STATUS: "3" })).toBe(3);
    expect(tree.localJar()).toEqual(bytes);
    expect(tree.builtHere()).toBe(false);
  });

  test("paths and outputs that cannot travel require an explicit local run", async () => {
    const tree = worktree();
    for (const args of [[":app:installDist"], ["-p", "/tmp/project", "test"], ["--init-script=/tmp/ci.gradle", "test"]]) {
      expect(await tree.run(args)).toBe(75);
      expect(tree.builtHere()).toBe(false);
    }
  });

  test("CI, an explicit local run and a checkout that names no runner build in place", async () => {
    const cases: [Record<string, string>, string[]][] = [[{ CI: "true" }, [matching, other]], [{ SPLICE_GRADLE_HERE: "1" }, [matching, other]], [{}, []]];
    for (const [env, named] of cases) {
      const tree = worktree([matching, other], named);
      expect(keptOffThisMachine(tree.location(env))).toBe(false);
      expect(noMachineFor(tree.location(env))).toBeUndefined();
      expect(await tree.run(checks, env)).toBe(0);
      expect(tree.builtHere()).toBe(true);
    }
  });

  test("a runner the checkout names but PATH lacks is missing, and nothing builds here in its place", async () => {
    const tree = worktree([], [matching, other]);
    expect(keptOffThisMachine(tree.location())).toBe(true);
    expect(noMachineFor(tree.location())).toContain(`git config ${keyOf(matching)}`);
    expect(await tree.run(checks)).toBe(75);
    expect(tree.builtHere()).toBe(false);
  });

  test("parseRunnerCommand splits multi-word commands and quotes, rejecting unclosed quotes", () => {
    expect(parseRunnerCommand("remote-run run --")).toEqual(["remote-run", "run", "--"]);
    expect(parseRunnerCommand("remote-run run --kind mac --")).toEqual(["remote-run", "run", "--kind", "mac", "--"]);
    expect(parseRunnerCommand('"/opt/my bin/remote-run" run --kind \'portable\' --')).toEqual([
      "/opt/my bin/remote-run", "run", "--kind", "portable", "--",
    ]);
    expect(parseRunnerCommand('remote-run "unclosed')).toEqual([]);
  });

  test("multi-word runner commands and optional portable runner route through a single CLI without stdin", async () => {
    const dir = mkdtempSync(join(tmpdir(), "gate-elsewhere-runner-"));
    folders.push(dir);
    Bun.spawnSync(["git", "init", "-q", dir]);
    const matchingKind = type() === "Darwin" ? "mac" : "build";
    const otherKind = matchingKind === "build" ? "mac" : "build";
    Bun.spawnSync(["git", "-C", dir, "config", "--local", keyOf(matching), `runner-stub run --kind ${matchingKind} --`]);
    Bun.spawnSync(["git", "-C", dir, "config", "--local", keyOf(other), `runner-stub run --kind ${otherKind} --`]);
    Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.gradleRunnerPortable", "runner-stub run --kind portable --"]);

    const bin = join(dir, "bin");
    const remote = join(dir, "remote");
    const kindsLog = join(dir, "kinds.log");
    const gate = "tools/gate/index.ts";
    mkdirSync(bin);
    symlinkSync(process.execPath, join(bin, "bun"));
    for (const root of [dir, remote]) mkdirSync(join(root, dirname(gate)), { recursive: true });
    writeFileSync(join(dir, gate), "throw new Error('must run off-host');");
    writeFileSync(join(remote, gate), `
      if (Bun.env.SPLICE_GRADLE_HERE !== "1") process.exit(66);
      if (Bun.env.LC_ALL !== (process.platform === "darwin" ? "en_US.UTF-8" : "C.UTF-8")) process.exit(69);
      if (process.argv.includes(":app:shadowJar")) {
        await Bun.write(${JSON.stringify(jar)}, new Uint8Array(${JSON.stringify([...bytes])}));
        console.log("logs go to stderr");
      }
      process.exit(Number(Bun.env.GRADLE_STATUS ?? "0"));
    `);
    // Simulate a daemon-backed runner: consumes `run --kind <k> --`, closes remote stdin (/dev/null), and passes UTF-8 stdout.
    writeFileSync(join(bin, "runner-stub"), [
      "#!/bin/sh",
      'if [ "$1" != "run" ] || [ "$2" != "--kind" ]; then exit 64; fi',
      'kind=$3; shift 3',
      'if [ "$1" = "--" ]; then shift; fi',
      `printf '%s\\n' "$kind" >> "${kindsLog}"`,
      `cd "${remote}" || exit`,
      'exec "$@" </dev/null',
    ].join("\n"), { mode: 0o755 });

    const env = {
      PATH: `${bin}:/usr/bin:/bin`,
      CI: undefined,
      SPLICE_GRADLE_HERE: undefined,
      GRADLE_SLOT_LOCK: join(dir, ".gradle-slot.lock"),
    };
    expect(noMachineFor({ buildRoot: dir, env })).toBeUndefined();
    expect(await runUnderSlot({ layout: { repoRoot: dir, buildRoot: dir }, label: "elsewhere-test", args: checks, env })).toBe(0);
    expect(await runUnderSlot({ layout: { repoRoot: dir, buildRoot: dir }, label: "elsewhere-test", args: [":app:shadowJar"], env })).toBe(0);
    expect(new Uint8Array(readFileSync(join(dir, jar)))).toEqual(bytes);
    expect(await runUnderSlot({ layout: { repoRoot: dir, buildRoot: dir }, label: "elsewhere-test", args: nativeChecks, env: { ...env, GRADLE_STATUS: "4" } })).toBe(4);
    expect(readFileSync(kindsLog, "utf8").trim().split("\n")).toEqual(["portable", "portable", matchingKind]);
  });

  test("cancelling via AbortSignal kills a stdin-forwarding remote slot on EOF even if the runner ignores SIGTERM", async () => {
    const dir = mkdtempSync(join(tmpdir(), "gate-elsewhere-eof-"));
    folders.push(dir);
    Bun.spawnSync(["git", "init", "-q", dir]);
    Bun.spawnSync(["git", "-C", dir, "config", "--local", keyOf(matching), "ssh-stub"]);
    const bin = join(dir, "bin");
    const remote = join(dir, "remote");
    const started = join(dir, "started");
    const killed = join(dir, "killed");
    const gate = "tools/gate/index.ts";
    mkdirSync(bin);
    symlinkSync(process.execPath, join(bin, "bun"));
    for (const root of [dir, remote]) mkdirSync(join(root, dirname(gate)), { recursive: true });
    writeFileSync(join(dir, gate), "throw new Error('must run off-host');");
    writeFileSync(join(remote, gate), `
      import { writeFileSync } from "node:fs";
      process.on("SIGTERM", () => {
        writeFileSync(${JSON.stringify(killed)}, "terminated");
        process.exit(143);
      });
      writeFileSync(${JSON.stringify(started)}, "ready");
      // Keep a referenced handle until cancellation. Bun exits 13 on an unsettled top-level await.
      setInterval(() => {}, 60_000);
    `);
    // Runner ignores SIGTERM like raw SSH without -t, so only stdin EOF can stop the remote slot.
    writeFileSync(join(bin, "ssh-stub"), [
      "#!/bin/sh",
      "trap '' TERM",
      `cd "${remote}" || exit`,
      'exec "$@"',
    ].join("\n"), { mode: 0o755 });

    const ac = new AbortController();
    const run = gradleElsewhere(
      { buildRoot: dir, label: "elsewhere-test", args: checks, env: { PATH: `${bin}:/usr/bin:/bin` } },
      { cancel: ac.signal },
    );
    const deadline = Date.now() + 5000;
    while (!existsSync(started) && Date.now() < deadline) await Bun.sleep(20);
    expect(existsSync(started)).toBe(true);
    ac.abort();
    expect(await run).toBe(143);
    expect(existsSync(killed)).toBe(true);
  });

  test("corrupted base64 stdout fails the artifact transfer and preserves any existing local jar", async () => {
    const dir = mkdtempSync(join(tmpdir(), "gate-elsewhere-badb64-"));
    folders.push(dir);
    Bun.spawnSync(["git", "init", "-q", dir]);
    Bun.spawnSync(["git", "-C", dir, "config", "--local", keyOf(matching), "noisy-runner"]);
    const bin = join(dir, "bin");
    const gate = "tools/gate/index.ts";
    mkdirSync(bin);
    mkdirSync(join(dir, dirname(gate)), { recursive: true });
    writeFileSync(join(dir, gate), "throw new Error('must run off-host');");
    mkdirSync(join(dir, dirname(jar)), { recursive: true });
    writeFileSync(join(dir, jar), bytes);
    writeFileSync(join(bin, "noisy-runner"), "#!/bin/sh\necho 'not valid base64!!!'\n", { mode: 0o755 });

    const status = await gradleElsewhere({
      buildRoot: dir,
      label: "elsewhere-test",
      args: [":app:shadowJar"],
      env: { PATH: `${bin}:/usr/bin:/bin` },
    });
    expect(status).toBe(75);
    expect(new Uint8Array(readFileSync(join(dir, jar)))).toEqual(bytes);
  });
});
