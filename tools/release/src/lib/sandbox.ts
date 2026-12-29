// THE INSTALL SANDBOX — install.sh driven against the staged bundle, in a throwaway HOME, with the
// network faked (checks/release/accept.sh:83-351 until PR 6).
//
// Two things here are the whole point and are kept exactly:
//   - the installer is run as `bash -s < install.sh` from a work directory, with every path it
//     resolves (HOME, share, bin, java's user.home) inside the sandbox — an acceptance run must
//     never touch the operator's own install;
//   - the "network" is a stub `curl` that serves the STAGED assets and logs every URL, and a stub
//     `gh` that logs every call so acceptance proves runtime installs never invoke `gh`. The URLs
//     are the assertion: a default install must go to splice.torad.ai's stable `latest` and a
//     pinned one to its exact tag. The stubs are Bun scripts rather than shell (PR 6: no new shell
//     in the tree); they take the same argv positions curl and gh are called with.
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { daemonEnv } from "../../../e2e/src/daemon-env.ts";

export interface Sandbox {
  readonly dir: string;
  readonly home: string;
  readonly share: string;
  readonly bin: string;
  readonly work: string;
}

export interface InstallResult {
  readonly ok: boolean;
  readonly code: number;
  /** stdout and stderr together, as `>output 2>&1` produced */
  readonly output: string;
}

/** What the installed command answered, and how it ended: a verb can print the right words and still fail. */
export interface InstalledRun {
  readonly code: number;
  readonly stdout: string;
}

/** Held with `using`, the sandbox is removed however its scope ends. */
export function makeSandbox(prefix = "release-accept-"): Sandbox & Disposable {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  const sandbox = { dir, home: join(dir, "home"), share: join(dir, "share"), bin: join(dir, "bin"), work: join(dir, "work") };
  for (const path of [sandbox.home, sandbox.share, sandbox.bin, sandbox.work]) mkdirSync(path, { recursive: true });
  return { ...sandbox, [Symbol.dispose]: () => rmSync(dir, { recursive: true, force: true }) };
}

/** An executable Bun script at `path`. `#!<bun>` by absolute path: the stub must resolve even when
 *  the caller's PATH is the sandbox's own bin directory. */
export function writeStub(path: string, body: string): void {
  writeFileSync(path, `#!${process.execPath}\n${body}`);
  chmodSync(path, 0o755);
}

/** The environment every install scenario shares: the sandbox IS the machine. */
export function sandboxEnv(sandbox: Sandbox): Record<string, string> {
  const startup = process.env.GITHUB_EVENT_NAME === "pull_request" ? " -XX:TieredStopAtLevel=1" : "";
  return {
    HOME: sandbox.home,
    JAVA_TOOL_OPTIONS: `-Duser.home=${sandbox.home}${startup}`,
    SPLICE_SHARE_DIR: sandbox.share,
    SPLICE_BIN_DIR: sandbox.bin,
  };
}

/** The name a release gives this machine's own jar, or null where it publishes none (an Intel Mac). It is
 *  install.sh's `platform_jar`, for the code that says what an install must have asked for. */
export function platformJar(): string | null {
  const system = process.platform === "linux" ? "linux" : process.platform === "darwin" ? "darwin" : null;
  const machine = process.arch === "x64" ? "amd64" : process.arch === "arm64" ? "aarch64" : null;
  return system && machine && `${system}-${machine}` !== "darwin-amd64" ? `splice-${system}-${machine}.jar` : null;
}

/** The installer sees [env] and the machine's own conventions, never a selector the operator exported (SPLICE_JAR,
 *  SPLICE_CONFIG, a channel): one of those would install something other than these assets. */
export function runInstall(assets: string, sandbox: Sandbox, env: Record<string, string>): InstallResult {
  const script = readFileSync(join(assets, "install.sh"));
  const proc = Bun.spawnSync(["bash", "-s"], {
    cwd: sandbox.work,
    env: daemonEnv(env),
    stdin: new Uint8Array(script),
    stdout: "pipe",
    stderr: "pipe",
  });
  const output = `${proc.stdout.toString()}${proc.stderr.toString()}`;
  return { ok: proc.exitCode === 0, code: proc.exitCode ?? 1, output };
}

/** The installed command, `"$sandbox/bin/splice" version`, in the same environment as runInstall. */
export function runInstalled(sandbox: Sandbox, argv: readonly string[], env: Record<string, string>): InstalledRun {
  const proc = Bun.spawnSync([join(sandbox.bin, "splice"), ...argv], {
    env: daemonEnv(env),
    stdout: "pipe",
    stderr: "pipe",
  });
  return { code: proc.exitCode ?? 1, stdout: proc.stdout.toString().trim() };
}

/**
 * A bundle that MUST NOT install: the run has to fail AND must not have printed success. A failure
 * that still says "splice: installed" is the shape the operator acts on, so it is checked
 * separately from the exit code. It also has to fail for `reason`, the installer's own words: a
 * machine without a tool the installer needs refuses every bundle.
 */
export function assertFailedWithoutSuccess(assets: string, label: string, reason: string): string | null {
  using sandbox = makeSandbox();
  const result = runInstall(assets, sandbox, { ...sandboxEnv(sandbox), SPLICE_RELEASE_BASE_URL: `file://${assets}`, PATH: `${sandbox.bin}:${Bun.env.PATH ?? ""}` });
  if (result.ok) return `release accept: ${label} unexpectedly succeeded\n${result.output}`;
  if (result.output.includes("splice: installed")) {
    return `release accept: ${label} printed success while failing\n${result.output}`;
  }
  if (!result.output.includes(reason)) return `release accept: ${label} failed for another reason\n${result.output}`;
  return null;
}

/** The fake network: a `curl` that serves the staged assets and logs every URL, and a `gh` that
 *  logs every call. Returns the directory to put FIRST on PATH, plus the two log paths. */
export interface FakeNetwork {
  readonly dir: string;
  readonly ghLog: string;
  readonly curlLog: string;
}

export function fakeNetwork(): FakeNetwork & Disposable {
  const dir = mkdtempSync(join(tmpdir(), "release-accept-net-"));
  writeStub(
    join(dir, "curl"),
    // install.sh's download() calls `curl <options> -o <dest> <url>`: the destination follows -o and the url is last.
    // `splice doctor`, which the installer runs at its end, asks `curl --version`: that is answered as curl answers
    // it and is no download, so it never reaches the URL log the acceptance run compares.
    'import { appendFileSync, copyFileSync } from "node:fs";\n' +
      'import { basename, join } from "node:path";\n' +
      "const argv = process.argv.slice(2);\n" +
      'if (argv.includes("--version")) {\n' +
      '  console.log("curl 8.0.0 (release-accept stub)");\n' +
      "  process.exit(0);\n" +
      "}\n" +
      "const url = argv[argv.length - 1] ?? \"\";\n" +
      "const dest = argv[argv.indexOf(\"-o\") + 1] ?? \"\";\n" +
      'appendFileSync(process.env.SPLICE_FAKE_CURL_LOG, `${url}\\n`);\n' +
      "copyFileSync(join(process.env.SPLICE_FAKE_RELEASE_ASSETS, basename(url)), dest);\n",
  );
  writeStub(
    join(dir, "gh"),
    'import { appendFileSync } from "node:fs";\n' +
      'appendFileSync(process.env.SPLICE_FAKE_GH_LOG, `${process.argv.slice(2).join(" ")}\\n`);\n' +
      "process.exit(1);\n",
  );
  return {
    dir,
    ghLog: join(dir, "gh.log"),
    curlLog: join(dir, "curl.log"),
    [Symbol.dispose]: () => rmSync(dir, { recursive: true, force: true }),
  };
}

/** The stub's pre-commit answers, so install.sh reaches the failure each stub is there to cause: the
 *  preflight's `-version` (Java 21, on stderr as the JDK prints it), the jar's `version`, and its
 *  `shim-version`, answered with the staged launcher's marker for the pairing check. Without the
 *  first, both scenarios stopped at "Java 21+ is required" and passed without reaching a commit
 *  (2026-10-01). The verb follows the jar path: run_jar puts `-Duser.home=…` before `-jar` (V4-231),
 *  so a fixed argv index read the jar path instead, and neither stub's `install` arm ever ran. `version`
 *  names the staged launcher's release: since 93863df48 (Oct 22) install.sh pairs the launcher's release with
 *  the jar's, and a stub that said "splice test" stopped there, before the failure it is there to cause. */
function stubPreamble(shimVersion: string, release: string): string {
  return (
    "const argv = process.argv.slice(2);\n" +
    'if (argv[0] === "-version") { console.error(\'openjdk version "21.0.4" 2024-07-16\'); process.exit(0); }\n' +
    'const verb = argv[argv.indexOf("-jar") + 2];\n' +
    `if (verb === "version") { console.log(${JSON.stringify(`splice ${release}`)}); process.exit(0); }\n` +
    `if (verb === "shim-version") { console.log(${JSON.stringify(shimVersion)}); process.exit(0); }\n` +
    'if (verb === "init") process.exit(0);\n'
  );
}

/** A `java` whose `install` leaves a DANGLING command; `version` and `init` behave. */
export function danglingJava(dir: string, shimVersion: string, release: string): void {
  writeStub(
    join(dir, "java"),
    'import { symlinkSync } from "node:fs";\n' +
      'import { join } from "node:path";\n' +
      stubPreamble(shimVersion, release) +
      'if (verb === "install") symlinkSync("/missing", join(process.env.SPLICE_BIN_DIR, "splice"));\n',
  );
}

/** A `java` whose `install` fails AFTER the artifacts were committed — the rollback's trigger. */
export function failingInstallJava(dir: string, shimVersion: string, release: string): void {
  writeStub(join(dir, "java"), stubPreamble(shimVersion, release) + 'if (verb === "install") process.exit(9);\n');
}
