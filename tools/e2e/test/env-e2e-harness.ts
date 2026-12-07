// Tier 1 Environment E2E Harness: hermetic temp-HOME, loopback Cloudflare R2 HTTP mock,
// real Bun PTY driver, stubbed OS/external tools (`claude`, `claude-desktop`, `gh`, `sudo`),
// and deterministic daemon/temp-dir teardown across Linux and macOS.
import { createHash } from "node:crypto";
import {
  chmodSync,
  copyFileSync,
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  readlinkSync,
  realpathSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { dirname, join } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";
import { layout } from "../../gate/src/lib/repo.ts";
import { makeSandbox, sandboxEnv, writeStub, type Sandbox } from "../../release/src/lib/sandbox.ts";
import { shimMarkers, shimPath } from "../../release/src/lib/shim.ts";
import { seatdFixture } from "../../release/test/seatd-fixture.ts";

export interface PtyStep {
  /** Substring or regex matched against newly arrived ANSI-stripped PTY output. */
  readonly match: string | RegExp;
  /** Exact bytes written to the PTY when `match` triggers (include `\n` or `\r` as needed). */
  readonly reply: string;
  /** Optional side-effect executed right before writing `reply` (e.g. healing a corrupt R2 asset before Retry). */
  readonly onMatch?: () => void;
  /** Allow this step to remain unmatched if the flow completes earlier (optional prompts). */
  readonly optional?: boolean;
}

export interface PtyResult {
  readonly code: number;
  readonly raw: string;
  readonly text: string;
  readonly matchedSteps: number;
}

export interface LoopbackR2 {
  readonly origin: string;
  readonly latestUrl: string;
  readonly versionUrl: string;
  readonly legacy064Url: string;
  readonly gatewayVersion: string;
  readonly previousVersion: string;
  readonly shimVersion: string;
  readonly seatdVersion: string;
  readonly seatdAsset: string;
  readonly seatdPinFile: string;
  readonly fixtureProgram: string;
  /** Copy of install.sh outside the repo root so release mode (not checkout build) runs. */
  readonly installerCopy: string;
  readonly requests: string[];
  readonly gets: string[];
  corruptSeatd: boolean;
  resetRequests(): void;
  stop(): void;
}

export interface EnvSandbox {
  readonly box: Sandbox;
  readonly state: string;
  readonly configHome: string;
  readonly configFile: string;
  readonly managedDir: string;
  readonly managedFile: string;
  readonly desktopManagedFile: string;
  readonly desktopLibraryDir: string;
  readonly macAppsDir: string;
  readonly tools: string;
  readonly sudoLog: string;
  readonly desktopLaunchLog: string;
  readonly controlPort: number;
  readonly headPort: number;
  env(extra?: Record<string, string>): Record<string, string>;
  makeManagedDirReadOnly(): void;
  restoreManagedDirWritable(): void;
  installStubDesktopBinary(): void;
  installStubGh(mode: "missing-attestation" | "ok"): void;
  seedInstalled(jarPath: string, shimFile: string, options?: { previousVersion?: string }): void;
  seedMultiHead064Topology(extra?: string): string;
  seedMinimalProviderTopology(): string;
  startDaemon(extraEnv?: Record<string, string>): Promise<number>;
  stopDaemon(): Promise<void>;
  cleanup(): Promise<void>;
}

const ANSI_RE = /\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*(?:\x07|\x1b\\)|\x1b[()][A-B0-2]/g;

export function stripAnsi(text: string): string {
  return text.replace(ANSI_RE, "");
}

export function currentSeatdPlatform(): "linux-x86_64" | "linux-aarch64" | "darwin-arm64" | "darwin-x86_64" {
  const os = process.platform === "darwin" ? "darwin" : "linux";
  const arch = process.arch === "arm64" ? (os === "darwin" ? "arm64" : "aarch64") : "x86_64";
  return `${os}-${arch}` as "linux-x86_64" | "linux-aarch64" | "darwin-arm64" | "darwin-x86_64";
}

const allocatedPorts = new Set<number>();

export function allocateFreePort(): number {
  const held: Array<ReturnType<typeof Bun.serve>> = [];
  try {
    for (let attempt = 0; attempt < 32; attempt++) {
      const probe = Bun.serve({
        hostname: "127.0.0.1",
        port: 0,
        fetch: () => new Response("ok"),
      });
      held.push(probe);
      const port = probe.port ?? 0;
      if (port > 0 && !allocatedPorts.has(port)) {
        allocatedPorts.add(port);
        return port;
      }
    }
    throw new Error("failed to allocate a distinct ephemeral loopback port");
  } finally {
    for (const probe of held) probe.stop(true);
  }
}

export function packagedArtifacts(): { repoRoot: string; jarPath: string; shimFile: string; installerPath: string } {
  const { repoRoot, buildRoot } = layout();
  const jarPath = join(buildRoot, "app/build/libs/app-all.jar");
  const shimFile = shimPath(repoRoot);
  const installerPath = join(repoRoot, "install.sh");
  if (!existsSync(jarPath)) {
    throw new Error(`packaged jar missing at ${jarPath}; build :app:shadowJar first`);
  }
  return { repoRoot, jarPath, shimFile, installerPath };
}

export async function sha256File(path: string): Promise<string> {
  const hasher = new Bun.CryptoHasher("sha256");
  const stream = Bun.file(path).stream();
  const reader = stream.getReader();
  for (;;) {
    const chunk = await reader.read();
    if (chunk.done) break;
    hasher.update(chunk.value);
  }
  return hasher.digest("hex");
}

function sha256Bytes(bytes: Uint8Array | string): string {
  return createHash("sha256").update(bytes).digest("hex");
}

/**
 * Starts a local Bun.serve() loopback HTTP server serving the exact Cloudflare R2 layout:
 * `/latest/`, `/v<gatewayVersion>/`, `/v0.6.4/`, `sha256sums.txt`, `splice.jar`, `splice-launch`,
 * and `seatd-<version>-<platform>.tar.gz` built from `seatd-fixture.ts`.
 */
export async function startLoopbackR2(scratchRoot: string): Promise<LoopbackR2> {
  const { repoRoot, jarPath, shimFile, installerPath } = packagedArtifacts();
  const markers = shimMarkers(shimFile);
  if (markers instanceof Error) throw markers;

  const r2Scratch = join(scratchRoot, "r2");
  mkdirSync(r2Scratch, { recursive: true });
  const installerCopy = join(r2Scratch, "install.sh");
  copyFileSync(installerPath, installerCopy);

  const fixture = seatdFixture(repoRoot, r2Scratch);
  const seatdPinFile = join(r2Scratch, "seatd-pin.json");
  writeFileSync(seatdPinFile, JSON.stringify(fixture.pin, null, 2) + "\n");

  const jarSha = await sha256File(jarPath);
  const shimSha = sha256Bytes(readFileSync(shimFile));
  const installerSha = sha256Bytes(readFileSync(installerPath));

  const seatdFiles = new Map<string, string>();
  const seatdSumLines: string[] = [];
  for (const row of Object.values(fixture.pin.platforms)) {
    seatdFiles.set(row.asset, join(fixture.upstream, row.asset));
    seatdSumLines.push(`${row.sha256}  ${row.asset}`);
  }

  const sumsText = [
    `${jarSha}  splice.jar`,
    `${shimSha}  splice-launch`,
    `${installerSha}  install.sh`,
    ...seatdSumLines,
  ].join("\n") + "\n";

  const legacyJar = "synthetic 0.6.4 jar placeholder\n";
  const legacyShim = '#!/bin/sh\nSPLICE_GATEWAY_VERSION="0.6.4"\nSPLICE_SHIM_VERSION="shim-26"\n';
  const legacySums = `${sha256Bytes(legacyJar)}  splice.jar\n${sha256Bytes(legacyShim)}  splice-launch\n`;

  const versionPrefix = `/v${markers.gateway}`;
  const previousVersion = markers.gateway === "0.6.4" ? "0.6.3" : "0.6.4";
  const previousPrefix = `/v${previousVersion}`;
  const requests: string[] = [];
  const gets: string[] = [];
  const state = { corruptSeatd: false };

  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch(req) {
      const pathname = new URL(req.url).pathname;
      requests.push(pathname);
      if (req.method === "GET") gets.push(pathname);

      if (pathname === "/install.sh") {
        return new Response(Bun.file(installerPath));
      }

      const matchedPrefix = pathname.startsWith("/latest/")
        ? "/latest/"
        : pathname.startsWith(`${versionPrefix}/`)
          ? `${versionPrefix}/`
          : pathname.startsWith("/v0.7.0/")
            ? "/v0.7.0/"
            : null;
      if (matchedPrefix) {
        const asset = pathname.slice(matchedPrefix.length);
        if (asset === "sha256sums.txt") return new Response(sumsText);
        if (asset === "splice.jar") return new Response(Bun.file(jarPath));
        if (asset === "splice-launch") return new Response(Bun.file(shimFile));
        if (asset === "install.sh") return new Response(Bun.file(installerPath));

        const seatdArchive = seatdFiles.get(asset);
        if (seatdArchive) {
          if (state.corruptSeatd) {
            return new Response("corrupted seatd archive bytes for checksum rejection test\n");
          }
          return new Response(Bun.file(seatdArchive));
        }
        return new Response("not found", { status: 404 });
      }

      if (pathname.startsWith(`${previousPrefix}/`)) {
        const asset = pathname.slice(`${previousPrefix}/`.length);
        if (asset === "sha256sums.txt") return new Response(legacySums);
        if (asset === "splice.jar") return new Response(legacyJar);
        if (asset === "splice-launch") return new Response(legacyShim);
        return new Response("not found", { status: 404 });
      }

      return new Response("not found", { status: 404 });
    },
  });

  const origin = `http://127.0.0.1:${server.port}`;
  const platformKey = currentSeatdPlatform();
  const seatdAsset = fixture.pin.platforms[platformKey].asset;

  return {
    origin,
    latestUrl: `${origin}/latest`,
    versionUrl: `${origin}${versionPrefix}`,
    legacy064Url: `${origin}${previousPrefix}`,
    gatewayVersion: markers.gateway,
    previousVersion,
    shimVersion: markers.shim,
    seatdVersion: fixture.pin.version,
    seatdAsset,
    seatdPinFile,
    fixtureProgram: join(fixture.payloadRoot, `seatd-${fixture.pin.version}-${platformKey}`, "seatd"),
    installerCopy,
    requests,
    gets,
    get corruptSeatd() {
      return state.corruptSeatd;
    },
    set corruptSeatd(value: boolean) {
      state.corruptSeatd = value;
    },
    resetRequests() {
      requests.length = 0;
      gets.length = 0;
    },
    stop() {
      server.stop(true);
    },
  };
}

const HOST_ENV_ALLOWLIST = [
  "TERM",
  "LANG",
  "LC_ALL",
  "LC_CTYPE",
  "USER",
  "LOGNAME",
  "TMPDIR",
  "TZ",
  "SHELL",
  "SSL_CERT_FILE",
  "SSL_CERT_DIR",
] as const;

const ALLOWED_SYSTEM_TOOLS = [
  "awk",
  "basename",
  "bash",
  "cat",
  "chmod",
  "cmp",
  "cp",
  "curl",
  "cut",
  "date",
  "dd",
  "diff",
  "dirname",
  "dscl",
  "env",
  "expr",
  "false",
  "find",
  "flock",
  "getconf",
  "getent",
  "grep",
  "gzip",
  "head",
  "id",
  "install",
  "kill",
  "ln",
  "ls",
  "lsof",
  "mkdir",
  "mkfifo",
  "mktemp",
  "mv",
  "nohup",
  "nproc",
  "od",
  "openssl",
  "perl",
  "pgrep",
  "pkill",
  "plutil",
  "printf",
  "ps",
  "pwd",
  "readlink",
  "realpath",
  "rm",
  "sed",
  "seq",
  "setsid",
  "sh",
  "sha256sum",
  "shasum",
  "sleep",
  "sort",
  "stat",
  "stty",
  "sw_vers",
  "sysctl",
  "tail",
  "tar",
  "tee",
  "test",
  "timeout",
  "touch",
  "tr",
  "true",
  "uname",
  "uniq",
  "unzip",
  "wc",
  "which",
  "xargs",
] as const;

/** Symlinks ONLY explicitly allowlisted host tool executables (plus bun & java) into an isolated shim directory so
 *  child PATH never exposes whole host bin directories or unrelated user binaries. */
function buildToolOnlyShimDir(hostToolsDir: string, javaBinDir: string): string {
  mkdirSync(hostToolsDir, { recursive: true });
  const linkIfMissing = (name: string, target: string) => {
    const dest = join(hostToolsDir, name);
    if (!existsSync(dest) && existsSync(target)) {
      try {
        symlinkSync(target, dest);
      } catch (err) {
        if (!isErrno(err, "EEXIST")) recordHandledError("e2e.env-harness.link-host-tool", err);
      }
    }
  };
  linkIfMissing("bun", process.execPath);
  linkIfMissing("java", join(javaBinDir, "java"));
  for (const tool of ALLOWED_SYSTEM_TOOLS) {
    const found = Bun.which(tool);
    if (found) linkIfMissing(tool, found);
  }
  return hostToolsDir;
}

/** Minimal allowlisted host environment: prevents host SPLICE_*, JAVA_HOME, XDG_*, or provider keys from leaking. */
export function sanitizedHostEnv(): Record<string, string> {
  const clean: Record<string, string> = {};
  for (const key of HOST_ENV_ALLOWLIST) {
    const val = Bun.env[key];
    if (val !== undefined && val !== "") clean[key] = val;
  }
  return clean;
}

function resolveJavaBinDir(): string {
  const macJavaHome =
    process.platform === "darwin" && existsSync("/usr/libexec/java_home")
      ? Bun.spawnSync(["/usr/libexec/java_home", "-v", "21"]).stdout.toString().trim()
      : "";
  const candidates = [
    Bun.env.JAVA_HOME ? join(Bun.env.JAVA_HOME, "bin") : null,
    macJavaHome ? join(macJavaHome, "bin") : null,
    "/opt/homebrew/opt/openjdk@21/bin",
    "/opt/homebrew/opt/openjdk/bin",
    "/usr/local/opt/openjdk@21/bin",
    "/usr/local/opt/openjdk/bin",
    "/usr/lib/jvm/java-21-openjdk-amd64/bin",
    "/usr/lib/jvm/java-21-openjdk-arm64/bin",
  ];
  for (const dir of candidates) {
    if (dir && existsSync(join(dir, "java"))) return dir;
  }
  const whichJava = Bun.which("java");
  if (!whichJava) throw new Error("Java 21+ is required on PATH for Tier 1 E2E tests");
  return dirname(whichJava);
}

/** Verifies via the OS kernel (`/proc/<pid>` on Linux, `ps`/`lsof` on macOS) that `pid` is owned by our effective UID
 *  and references paths inside this sandbox's `boxDir`. Returns its immutable kernel `startTicks` so any signal stops
 *  immediately on process exit or PID reuse. */
function inspectSandboxOwnedProcess(pid: number, boxDir: string): { startTicks: string } | null {
  if (!Number.isInteger(pid) || pid <= 1) return null;
  const roots = [...new Set([boxDir, existsSync(boxDir) ? realpathSync(boxDir) : boxDir])];
  const containsSandboxPath = (text: string): boolean =>
    roots.some((root) => text === root || text.startsWith(`${root}/`) || text.includes(`${root}/`));
  const myUid = typeof process.getuid === "function" ? process.getuid() : -1;

  if (process.platform === "linux") {
    try {
      const base = `/proc/${pid}`;
      const status = readFileSync(`${base}/status`, "utf8");
      const uidLine = status.split("\n").find((line) => line.startsWith("Uid:"));
      const euid = uidLine ? Number(uidLine.trim().split(/\s+/)[2]) : -2;
      if (myUid >= 0 && euid !== myUid) return null;
      const stat = readFileSync(`${base}/stat`, "utf8");
      const startTicks = stat.slice(stat.lastIndexOf(")") + 2).split(" ")[19];
      if (!startTicks) return null;
      const cmdline = readFileSync(`${base}/cmdline`, "utf8").split("\0").join(" ");
      if (containsSandboxPath(cmdline)) return { startTicks };
      try {
        if (containsSandboxPath(readlinkSync(`${base}/cwd`))) return { startTicks };
      } catch (err) {
        if (!isErrno(err, "ENOENT", "ESRCH", "EACCES")) recordHandledError("e2e.env-harness.proc-cwd", err);
      }
      for (const fd of readdirSync(`${base}/fd`)) {
        try {
          if (containsSandboxPath(readlinkSync(`${base}/fd/${fd}`))) return { startTicks };
        } catch (err) {
          if (!isErrno(err, "ENOENT", "ESRCH", "EACCES")) recordHandledError("e2e.env-harness.proc-fd", err);
        }
      }
      return null;
    } catch (err) {
      if (!isErrno(err, "ENOENT", "ESRCH")) recordHandledError("e2e.env-harness.proc-inspect", err);
      return null;
    }
  }

  if (process.platform === "darwin") {
    const uidRes = Bun.spawnSync(["/bin/ps", "-o", "uid=", "-p", String(pid)]);
    if (uidRes.exitCode !== 0) return null;
    const procUid = Number(uidRes.stdout.toString("utf8").trim());
    if (myUid >= 0 && procUid !== myUid) return null;
    const startRes = Bun.spawnSync(["/bin/ps", "-o", "lstart=", "-p", String(pid)]);
    const argsRes = Bun.spawnSync(["/bin/ps", "-o", "args=", "-p", String(pid)]);
    if (startRes.exitCode !== 0 || argsRes.exitCode !== 0) return null;
    const startTicks = startRes.stdout.toString("utf8").trim();
    const args = argsRes.stdout.toString("utf8").trim();
    if (!startTicks) return null;
    if (containsSandboxPath(args)) return { startTicks };
    if (existsSync("/usr/sbin/lsof")) {
      const lsofRes = Bun.spawnSync(["/usr/sbin/lsof", "-nP", "-w", "-p", String(pid), "-F", "n"]);
      if (lsofRes.exitCode === 0 && containsSandboxPath(lsofRes.stdout.toString("utf8"))) {
        return { startTicks };
      }
    }
  }
  return null;
}

async function stopDetachedSandboxProcess(pid: number, boxDir: string): Promise<void> {
  const initial = inspectSandboxOwnedProcess(pid, boxDir);
  if (!initial) return;
  try {
    if (inspectSandboxOwnedProcess(pid, boxDir)?.startTicks === initial.startTicks) {
      process.kill(pid, "SIGTERM");
    }
  } catch (err) {
    if (isErrno(err, "ESRCH")) return;
    throw err;
  }
  const deadline = Date.now() + 5_000;
  while (Date.now() < deadline) {
    const current = inspectSandboxOwnedProcess(pid, boxDir);
    if (!current || current.startTicks !== initial.startTicks) return;
    await Bun.sleep(50);
  }
  const stillSame = inspectSandboxOwnedProcess(pid, boxDir);
  if (stillSame && stillSame.startTicks === initial.startTicks) {
    try {
      process.kill(pid, "SIGKILL");
    } catch (err) {
      if (!isErrno(err, "ESRCH")) throw err;
    }
    for (let i = 0; i < 20; i++) {
      const after = inspectSandboxOwnedProcess(pid, boxDir);
      if (!after || after.startTicks !== initial.startTicks) break;
      await Bun.sleep(50);
    }
  }
}

/** Creates an isolated temp-HOME sandbox with stubbed OS tools (`claude`, `gh`, `sudo`, `systemctl`). */
export function createEnvSandbox(r2: { gatewayVersion: string; versionUrl: string; seatdPinFile?: string }): EnvSandbox {
  const box = makeSandbox("splice-env-e2e-");
  const state = join(box.dir, "state");
  const configHome = join(box.dir, "config");
  const configFile = join(configHome, "splice", "splice.toml");
  const managedDir = join(box.dir, "etc", "claude-code");
  const managedFile = join(managedDir, "managed-settings.json");
  const desktopManagedFile = join(box.dir, "etc", "claude-desktop", "managed-settings.json");
  const desktopLibraryDir =
    process.platform === "darwin"
      ? join(box.home, "Library", "Application Support", "Claude-3p", "configLibrary")
      : join(configHome, "Claude-3p", "configLibrary");
  const macAppsDir = join(box.dir, "Applications");
  const tools = join(box.dir, "tools");
  const sudoLog = join(box.dir, "sudo.log");
  const desktopLaunchLog = join(box.dir, "claude-desktop.log");
  mkdirSync(state, { recursive: true });
  mkdirSync(join(configHome, "splice"), { recursive: true });
  mkdirSync(managedDir, { recursive: true });
  mkdirSync(macAppsDir, { recursive: true });
  mkdirSync(tools, { recursive: true });

  const controlPort = allocateFreePort();
  const headPort = allocateFreePort();
  const javaBinDir = resolveJavaBinDir();
  const trackedProcs = new Set<ReturnType<typeof Bun.spawn>>();
  const hostToolsDir = buildToolOnlyShimDir(join(box.dir, "host-tools"), javaBinDir);

  // Stub `claude` so install.sh preflight and doctor never depend on host Claude Code.
  writeStub(
    join(tools, "claude"),
    `if (process.argv.includes("--version")) console.log("2.1.323 (Claude Code)");\nprocess.exit(0);\n`,
  );

  // Stub `systemctl` so SupervisedStart never interacts with a host user's real systemd units.
  writeStub(join(tools, "systemctl"), `process.exit(1);\n`);

  // Stub `sudo` that logs invocations, temporarily ensures managedDir is writable, executes the
  // privileged command (e.g. `sh -c ...`), and restores read-only mode on managedDir if requested.
  writeStub(
    join(tools, "sudo"),
    [
      'import { appendFileSync, chmodSync, existsSync } from "node:fs";',
      'const log = process.env.SPLICE_E2E_SUDO_LOG;',
      'const mdir = process.env.SPLICE_E2E_MANAGED_DIR;',
      'const args = process.argv.slice(2);',
      'if (log) appendFileSync(log, JSON.stringify(args) + "\\n");',
      'const wasRo = process.env.SPLICE_E2E_MANAGED_RO === "1";',
      'if (wasRo && mdir && existsSync(mdir)) chmodSync(mdir, 0o755);',
      'try {',
      '  const proc = Bun.spawnSync(args, { stdin: "inherit", stdout: "inherit", stderr: "inherit" });',
      '  process.exit(proc.exitCode ?? 1);',
      '} finally {',
      '  if (wasRo && mdir && existsSync(mdir)) chmodSync(mdir, 0o555);',
      '}',
    ].join("\n") + "\n",
  );

  let managedReadOnly = false;

  const installStubGh = (mode: "missing-attestation" | "ok") => {
    const verifyBody =
      mode === "ok"
        ? `process.exit(0);`
        : `console.error("no attestations found for subject"); process.exit(1);`;
    writeStub(
      join(tools, "gh"),
      [
        "const args = process.argv.slice(2);",
        'if (args[0] === "auth" && args[1] === "status") process.exit(0);',
        `if (args[0] === "attestation" && args[1] === "verify") { ${verifyBody} }`,
        "process.exit(0);",
      ].join("\n") + "\n",
    );
  };
  if (r2.seatdPinFile) installStubGh("missing-attestation");

  const installStubDesktopBinary = () => {
    const body =
      [
        'import { appendFileSync } from "node:fs";',
        `appendFileSync(${JSON.stringify(desktopLaunchLog)}, JSON.stringify(process.argv.slice(2)) + "\\n");`,
        "process.exit(0);",
      ].join("\n") + "\n";
    if (process.platform === "darwin") {
      const macBin = join(box.home, "Applications", "Claude.app", "Contents", "MacOS", "Claude");
      mkdirSync(dirname(macBin), { recursive: true });
      writeStub(macBin, body);
    } else {
      writeStub(join(tools, "claude-desktop"), body);
    }
  };

  const env = (extra: Record<string, string> = {}): Record<string, string> => {
    const jvmProps = [
      "-Djdk.console=java.base",
      `-Duser.home=${box.home}`,
      ...(r2.seatdPinFile ? [`-Dsplice.seatdPinFile=${r2.seatdPinFile}`] : []),
      `-Dsplice.managedSettingsDir=${managedDir}`,
      // Always isolate Desktop MDM detection from any host /etc/claude-desktop/managed-settings.json.
      `-Dsplice.desktopManagedFile=${desktopManagedFile}`,
    ];
    return {
      ...sanitizedHostEnv(),
      ...sandboxEnv(box),
      XDG_CONFIG_HOME: configHome,
      XDG_DATA_HOME: join(box.home, ".local", "share"),
      SPLICE_CONFIG: configFile,
      SPLICE_STATE_DIR: state,
      SPLICE_CONTROL_PORT: String(controlPort),
      SPLICE_MAC_APPLICATIONS_DIR: macAppsDir,
      SPLICE_SUPERVISOR_UNIT: "splice-env-e2e-absent.service",
      SPLICE_RELEASE_BASE_URL: r2.versionUrl,
      SPLICE_JVM_OPTS: "-Xms64m -Xmx256m",
      JAVA_TOOL_OPTIONS: jvmProps.join(" "),
      SPLICE_E2E_SUDO_LOG: sudoLog,
      SPLICE_E2E_MANAGED_DIR: managedDir,
      SPLICE_E2E_MANAGED_RO: managedReadOnly ? "1" : "0",
      // Prevent host proxy or unrelated env vars from leaking into the sandbox.
      ANTHROPIC_BASE_URL: "",
      CLAUDE_CONFIG_DIR: "",
      NO_PROXY: "127.0.0.1,localhost",
      PATH: `${box.bin}:${tools}:${hostToolsDir}`,
      ...extra,
    };
  };

  const makeManagedDirReadOnly = () => {
    mkdirSync(managedDir, { recursive: true });
    chmodSync(managedDir, 0o555);
    managedReadOnly = true;
  };

  const restoreManagedDirWritable = () => {
    managedReadOnly = false;
    if (existsSync(managedDir)) {
      try {
        chmodSync(managedDir, 0o755);
      } catch (err) {
        if (!isErrno(err, "ENOENT")) recordHandledError("e2e.env-harness.restore-managed-chmod", err);
      }
    }
  };

  const seedInstalled = (jarPath: string, shimFile: string, options: { previousVersion?: string } = {}) => {
    copyFileSync(jarPath, join(box.share, "splice.jar"));
    copyFileSync(shimFile, join(box.share, "splice-launch"));
    chmodSync(join(box.share, "splice-launch"), 0o755);
    const ver = options.previousVersion ?? r2.gatewayVersion;
    const relDir = join(box.share, "releases", ver);
    mkdirSync(relDir, { recursive: true });
    copyFileSync(jarPath, join(relDir, "splice.jar"));
    copyFileSync(shimFile, join(relDir, "splice-launch"));
    chmodSync(join(relDir, "splice-launch"), 0o755);
    const currentLink = join(box.share, "releases", "current");
    rmSync(currentLink, { force: true });
    Bun.spawnSync(["ln", "-sfn", ver, currentLink]);
    const spliceLink = join(box.bin, "splice");
    rmSync(spliceLink, { force: true });
    Bun.spawnSync(["ln", "-sfn", join(box.share, "splice-launch"), spliceLink]);
  };

  const seedMultiHead064Topology = (extra = ""): string => {
    const port2 = allocateFreePort();
    const port3 = allocateFreePort();
    const toml = [
      "[daemon]",
      `control_port = ${controlPort}`,
      "auto_update = false",
      "",
      "[providers.codex]",
      'dialect = "openai-responses"',
      'base_url = "http://127.0.0.1:1"',
      'auth = { kind = "api-key", env = "E2E_CODEX_KEY" }',
      "[[providers.codex.models]]",
      'id = "gpt-5-codex"',
      "context_window = 272000",
      "",
      "[providers.xai]",
      'dialect = "openai-responses"',
      'base_url = "http://127.0.0.1:1"',
      'auth = { kind = "api-key", env = "E2E_GROK_KEY" }',
      "[[providers.xai.models]]",
      'id = "grok-4.6"',
      "context_window = 256000",
      "",
      "[providers.anthropic]",
      'dialect = "anthropic-passthrough"',
      'base_url = "http://127.0.0.1:1"',
      'auth = { kind = "api-key", env = "E2E_ANTHROPIC_KEY" }',
      "[[providers.anthropic.models]]",
      'id = "claude-sonnet-4-6"',
      "context_window = 200000",
      "",
      "[heads.claudex]",
      'provider = "codex"',
      `port = ${headPort}`,
      'discovery_prefix = "claude-codex--"',
      'pinned_model = "gpt-5-codex"',
      "[heads.claudex.claude]",
      'command = "claudex"',
      "",
      "[heads.claude-grok]",
      'provider = "xai"',
      `port = ${port2}`,
      'discovery_prefix = "claude-grok--"',
      'pinned_model = "grok-4.6"',
      "[heads.claude-grok.claude]",
      'command = "claude-grok"',
      "",
      "[heads.claude]",
      'provider = "anthropic"',
      `port = ${port3}`,
      'discovery_prefix = "claude-anthropic--"',
      'pinned_model = "claude-sonnet-4-6"',
      "[heads.claude.claude]",
      'command = "claude"',
      extra ? `\n${extra}` : "",
    ].join("\n") + "\n";
    mkdirSync(dirname(configFile), { recursive: true });
    writeFileSync(configFile, toml);
    chmodSync(configFile, 0o600);
    return toml;
  };

  const seedMinimalProviderTopology = (): string => {
    const toml = [
      "[daemon]",
      `control_port = ${controlPort}`,
      "auto_update = false",
      "",
      "[providers.mockchat]",
      'dialect = "openai-chat"',
      'base_url = "http://127.0.0.1:1"',
      'auth = { kind = "api-key", env = "E2E_MOCK_KEY" }',
      "[[providers.mockchat.models]]",
      'id = "mock-chat"',
      'label = "Mock Chat"',
      "context_window = 128000",
      "",
      "[heads.mockchat]",
      'provider = "mockchat"',
      `port = ${headPort}`,
      'discovery_prefix = "claude-mockchat--"',
      'pinned_model = "mock-chat"',
    ].join("\n") + "\n";
    mkdirSync(dirname(configFile), { recursive: true });
    writeFileSync(configFile, toml);
    chmodSync(configFile, 0o600);
    return toml;
  };

  const stopDaemon = async () => {
    const live = [...trackedProcs].filter((p) => p.exitCode === null);
    const livePids = new Set(live.map((p) => p.pid));
    let healthPid: number | undefined;
    try {
      const probe = await fetch(`http://127.0.0.1:${controlPort}/health`, { signal: AbortSignal.timeout(500) });
      if (probe.ok) {
        const body = (await probe.json()) as { pid?: number; process?: { pid?: number } };
        const candidate = body.pid ?? body.process?.pid;
        if (typeof candidate === "number") healthPid = candidate;
      }
    } catch (err) {
      recordHandledError("e2e.env-harness.stop-daemon-probe", err);
    }

    // Never send the management bearer key to a listener unless its PID matches a live Subprocess handle we own.
    const mgmtKeyFile = join(state, "mgmt-key");
    if (healthPid !== undefined && livePids.has(healthPid) && existsSync(mgmtKeyFile)) {
      try {
        const key = readFileSync(mgmtKeyFile, "utf8").trim();
        if (key.length > 0) {
          await fetch(`http://127.0.0.1:${controlPort}/api/daemon/shutdown`, {
            method: "POST",
            headers: { authorization: `Bearer ${key}` },
            signal: AbortSignal.timeout(1000),
          });
        }
      } catch (err) {
        recordHandledError("e2e.env-harness.stop-daemon-shutdown", err);
      }
    }

    for (const proc of live) {
      if (proc.exitCode === null) proc.kill("SIGTERM");
    }
    const deadline = Date.now() + 5_000;
    for (const proc of live) {
      if (proc.exitCode !== null) continue;
      const remaining = Math.max(0, deadline - Date.now());
      if (remaining > 0) {
        await Promise.race([proc.exited, Bun.sleep(remaining)]);
      }
      if (proc.exitCode === null) {
        proc.kill("SIGKILL");
        await proc.exited;
      }
    }
    trackedProcs.clear();

    // If a restart, rollback, or cold-start spawned a detached daemon on our port (not in trackedProcs), stop it
    // ONLY after kernel verification proves it belongs to our UID and this sandbox's box.dir (re-checking startTicks).
    if (healthPid !== undefined && !livePids.has(healthPid)) {
      await stopDetachedSandboxProcess(healthPid, box.dir);
    }
  };

  const startDaemon = async (extraEnv: Record<string, string> = {}): Promise<number> => {
    const daemonEnv = env({ E2E_MOCK_KEY: "test-key-value", ...extraEnv });
    const proc = Bun.spawn([join(box.bin, "splice"), "daemon"], {
      cwd: box.work,
      env: daemonEnv,
      stdout: "ignore",
      stderr: "pipe",
    });
    trackedProcs.add(proc);
    const deadline = Date.now() + 25_000;
    while (Date.now() < deadline) {
      if (proc.exitCode !== null) {
        const stderr = await new Response(proc.stderr).text();
        throw new Error(
          `sandbox daemon on :${controlPort} exited (${proc.exitCode}) before becoming healthy: ${stderr.trim()}`,
        );
      }
      try {
        const res = await fetch(`http://127.0.0.1:${controlPort}/health`, { signal: AbortSignal.timeout(500) });
        if (res.ok) {
          const body = (await res.json()) as { ok?: boolean; pid?: number; process?: { pid?: number } };
          const pid = body.pid ?? body.process?.pid;
          if (body.ok && pid === proc.pid) return proc.pid;
        }
      } catch (err) {
        recordHandledError("e2e.env-harness.start-daemon-health", err);
      }
      await Bun.sleep(150);
    }
    throw new Error(`sandbox daemon on :${controlPort} did not become healthy within 25s`);
  };

  const cleanup = async () => {
    await stopDaemon();
    restoreManagedDirWritable();
    rmSync(box.dir, { recursive: true, force: true });
  };

  return {
    box,
    state,
    configHome,
    configFile,
    managedDir,
    managedFile,
    desktopManagedFile,
    desktopLibraryDir,
    macAppsDir,
    tools,
    sudoLog,
    desktopLaunchLog,
    controlPort,
    headPort,
    env,
    makeManagedDirReadOnly,
    restoreManagedDirWritable,
    installStubDesktopBinary,
    installStubGh,
    seedInstalled,
    seedMultiHead064Topology,
    seedMinimalProviderTopology,
    startDaemon,
    stopDaemon,
    cleanup,
  };
}

/**
 * Spawns a command attached to a real Bun PTY, driving ordered prompt responses deterministically.
 * ANSI escape sequences are stripped before matching so color/style changes never flake prompt checks.
 */
export async function runPty(
  argv: readonly string[],
  options: {
    cwd: string;
    env: Record<string, string>;
    steps?: readonly PtyStep[];
    /** Repeatable matchers applied in any order after all ordered `steps` have matched (e.g. host-dependent update prompts). */
    trailingReplies?: readonly Pick<PtyStep, "match" | "reply">[];
    timeoutMs?: number;
  },
): Promise<PtyResult> {
  const steps = options.steps ?? [];
  const trailing = options.trailingReplies ?? [];
  const timeoutMs = options.timeoutMs ?? 45_000;
  let raw = "";
  let stripped = "";
  let cursor = 0;
  let stepIndex = 0;
  let matchedSteps = 0;

  const findMatchEnd = (tail: string, match: string | RegExp): number => {
    if (typeof match === "string") {
      const idx = tail.indexOf(match);
      return idx >= 0 ? idx + match.length : -1;
    }
    const hit = match.exec(tail);
    return hit && hit.index !== undefined ? hit.index + hit[0].length : -1;
  };

  const tryAdvance = (terminal: { write(data: string): number }) => {
    while (stepIndex < steps.length) {
      const step = steps[stepIndex]!;
      const matchEnd = findMatchEnd(stripped.slice(cursor), step.match);
      if (matchEnd < 0) break;
      cursor += matchEnd;
      stepIndex += 1;
      matchedSteps += 1;
      step.onMatch?.();
      terminal.write(step.reply);
    }
    if (stepIndex < steps.length || trailing.length === 0) return;
    for (;;) {
      const tail = stripped.slice(cursor);
      let bestEnd = -1;
      let bestReply = "";
      for (const rule of trailing) {
        const end = findMatchEnd(tail, rule.match);
        if (end >= 0 && (bestEnd < 0 || end < bestEnd)) {
          bestEnd = end;
          bestReply = rule.reply;
        }
      }
      if (bestEnd < 0) break;
      cursor += bestEnd;
      terminal.write(bestReply);
    }
  };

  const proc = Bun.spawn([...argv], {
    cwd: options.cwd,
    env: { ...sanitizedHostEnv(), ...options.env },
    terminal: {
      cols: 120,
      rows: 36,
      data(terminal, bytes) {
        raw += Buffer.from(bytes).toString("utf8");
        stripped = stripAnsi(raw);
        tryAdvance(terminal);
      },
    },
  });

  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    try {
      proc.kill("SIGKILL");
    } catch (err) {
      if (!isErrno(err, "ESRCH")) recordHandledError("e2e.env-harness.pty-kill", err);
    }
  }, timeoutMs);

  try {
    const code = await proc.exited;
    clearTimeout(timer);
    if (timedOut) {
      const waitingOn = steps[stepIndex]?.match ?? "<exit>";
      throw new Error(
        `PTY command timed out after ${timeoutMs}ms waiting for ${String(waitingOn)}\n` +
          `argv: ${argv.join(" ")}\n--- output ---\n${stripped.slice(-3000)}`,
      );
    }
    const missed = steps.slice(stepIndex).filter((s) => !s.optional);
    if (missed.length > 0 && code === 0) {
      throw new Error(
        `PTY command exited 0 without matching expected prompt(s): ${missed.map((s) => String(s.match)).join(", ")}\n` +
          `--- output ---\n${stripped.slice(-3000)}`,
      );
    }
    return { code, raw, text: stripped, matchedSteps };
  } finally {
    clearTimeout(timer);
    proc.terminal?.close();
  }
}

/** Runs a non-interactive CLI command inside the sandbox (stdin closed) and returns code + combined output. */
export async function runQuiet(
  argv: readonly string[],
  options: { cwd: string; env: Record<string, string>; timeoutMs?: number },
): Promise<{ code: number; text: string }> {
  const proc = Bun.spawn([...argv], {
    cwd: options.cwd,
    env: { ...sanitizedHostEnv(), ...options.env },
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  const timer = setTimeout(() => {
    try {
      proc.kill("SIGKILL");
    } catch (err) {
      if (!isErrno(err, "ESRCH")) recordHandledError("e2e.env-harness.quiet-kill", err);
    }
  }, options.timeoutMs ?? 30_000);
  try {
    const [out, err, code] = await Promise.all([
      new Response(proc.stdout).text(),
      new Response(proc.stderr).text(),
      proc.exited,
    ]);
    return { code, text: stripAnsi(out + err) };
  } finally {
    clearTimeout(timer);
  }
}
