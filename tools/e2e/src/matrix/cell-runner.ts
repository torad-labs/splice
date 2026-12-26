// Zero-Override Namespace & CoW Cell Runner for Splice's E2E Matrix.
//
// On Linux (with bubblewrap):
//   Every cell executes inside `bwrap --die-with-parent --unshare-user --unshare-pid --unshare-net --unshare-ipc`
//   with its OWN private `127.0.0.1` loopback (so `:3096` and `:3100+` never collide across concurrent workers),
//   its OWN writable `/home/tester`, `/etc/claude-code`, `/etc/claude-desktop`, `/opt/Claude`, and `/run/user/<uid>`,
//   and any host `/usr/bin/claude-desktop` hidden behind a 0000 bind.
//   That lets Splice, `install.sh`, `splice-launch`, and clients run with ZERO `SPLICE_CONFIG`, `SPLICE_STATE_DIR`,
//   `SPLICE_CONTROL_PORT`, `SPLICE_LINUX_SYSTEM_ROOT`, `SPLICE_SUPERVISOR_UNIT`, or `-Dsplice.managedSettingsDir`
//   overrides on native default-path cases (plus optional private `/usr/lib/systemd/systemd --user`).
//
// On macOS (or local developer boxes without bwrap when not in Linux CI):
//   Clones pre-built golden `$HOME` trees via APFS zero-copy `cp -cR` (`clonefile` when available), and supports
//   zero-override host convention runs on disposable macOS CI VMs (`SPLICE_E2E_DISPOSABLE_MACOS=1`).

import {
  chmodSync,
  cpSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readlinkSync,
  realpathSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir, userInfo } from "node:os";
import { dirname, join, resolve } from "node:path";
import { isErrno, recordHandledError } from "../../../gate/src/lib/handled-error.ts";

// setup-java can put a symlink to a whole JDK on PATH. A bind of just its bin/ under
// the masked /opt tree loses ../lib/libjli.so. Seed links and mount the same real JDK.
export function matrixJava(): string {
  const java = Bun.which("java");
  if (!java) throw new Error("The packaged matrix requires Java on PATH");
  return realpathSync(java);
}

export interface LinuxNamespaceCapabilities {
  readonly bwrapPath: string | null;
  readonly canUnshareNet: boolean;
  readonly systemdBin: string | null;
  readonly dbusRunSession: string | null;
  readonly outerSystemdRunScope: boolean;
  readonly canPrivateSystemdUser: boolean;
}

let cachedCaps: LinuxNamespaceCapabilities | null = null;

export function detectLinuxCapabilities(): LinuxNamespaceCapabilities {
  if (cachedCaps) return cachedCaps;
  if (process.platform !== "linux") {
    cachedCaps = {
      bwrapPath: null,
      canUnshareNet: false,
      systemdBin: null,
      dbusRunSession: null,
      outerSystemdRunScope: false,
      canPrivateSystemdUser: false,
    };
    return cachedCaps;
  }

  const bwrapPath = Bun.which("bwrap");
  let canUnshareNet = false;
  if (bwrapPath) {
    const probe = Bun.spawnSync(
      [
        bwrapPath,
        "--die-with-parent",
        "--unshare-user",
        "--unshare-pid",
        "--unshare-net",
        "--unshare-ipc",
        "--ro-bind",
        "/",
        "/",
        "--dev",
        "/dev",
        "--proc",
        "/proc",
        "/bin/true",
      ],
      { stdout: "ignore", stderr: "ignore" },
    );
    canUnshareNet = probe.exitCode === 0;
  }

  const systemdBin = existsSync("/usr/lib/systemd/systemd")
    ? "/usr/lib/systemd/systemd"
    : existsSync("/lib/systemd/systemd")
      ? "/lib/systemd/systemd"
      : null;
  const dbusRunSession = Bun.which("dbus-run-session");

  let outerSystemdRunScope = false;
  if (Bun.which("systemd-run")) {
    const scopeProbe = Bun.spawnSync(
      ["systemd-run", "--user", "--scope", "--quiet", "--collect", "-p", "Delegate=yes", "/bin/true"],
      { stdout: "ignore", stderr: "ignore" },
    );
    outerSystemdRunScope = scopeProbe.exitCode === 0;
  }

  cachedCaps = {
    bwrapPath,
    canUnshareNet,
    systemdBin,
    dbusRunSession,
    outerSystemdRunScope,
    canPrivateSystemdUser: Boolean(canUnshareNet && systemdBin && dbusRunSession),
  };
  return cachedCaps;
}

export function linuxNamespaceRequired(): boolean {
  return process.platform === "linux" &&
    (process.env.GITHUB_ACTIONS === "true" || process.env.SPLICE_REQUIRE_NAMESPACE_E2E === "1");
}

/** Fail closed in Linux CI if bubblewrap or private systemd prerequisites are missing. */
export function assertCiIsolationPrerequisites(requireSystemd = false): LinuxNamespaceCapabilities {
  const caps = detectLinuxCapabilities();
  const mustHaveLinuxNs = linuxNamespaceRequired();
  if (mustHaveLinuxNs && !caps.canUnshareNet) {
    throw new Error(
      "Linux CI requires bubblewrap (`bwrap --unshare-net`) for zero-override E2E isolation, " +
        `but bwrapPath=${String(caps.bwrapPath)} canUnshareNet=${String(caps.canUnshareNet)}`,
    );
  }
  if (mustHaveLinuxNs && requireSystemd && !caps.canPrivateSystemdUser) {
    throw new Error(
      "Linux CI requires `/usr/lib/systemd/systemd` + `dbus-run-session` + `bwrap` for real systemd --user E2E, " +
        `got systemdBin=${String(caps.systemdBin)} dbusRunSession=${String(caps.dbusRunSession)}`,
    );
  }
  return caps;
}

let cachedCopyMode: "apfs-clone" | "reflink" | "cp-sync" | null = null;

/** Fast Copy-on-Write directory clone (`cp -cR` on macOS APFS, `cp --reflink=auto -a` on Linux, else `cpSync`). */
export function cloneDirectoryCoW(src: string, dest: string): void {
  mkdirSync(dirname(dest), { recursive: true });
  if (cachedCopyMode === null) {
    const probeRoot = mkdtempSync(join(tmpdir(), "splice-cow-probe-"));
    try {
      const a = join(probeRoot, "a");
      const b = join(probeRoot, "b");
      mkdirSync(a);
      writeFileSync(join(a, "f"), "probe");
      if (
        process.platform === "darwin" &&
        Bun.spawnSync(["/bin/cp", "-cR", a, b], { stdout: "ignore", stderr: "ignore" }).exitCode === 0
      ) {
        cachedCopyMode = "apfs-clone";
      } else if (
        process.platform === "linux" &&
        Bun.spawnSync(["/bin/cp", "--reflink=auto", "-a", a, b], { stdout: "ignore", stderr: "ignore" }).exitCode === 0
      ) {
        cachedCopyMode = "reflink";
      } else {
        cachedCopyMode = "cp-sync";
      }
    } finally {
      rmSync(probeRoot, { recursive: true, force: true });
    }
  }

  if (cachedCopyMode === "apfs-clone") {
    const res = Bun.spawnSync(["/bin/cp", "-cR", src, dest], { stderr: "pipe" });
    if (res.exitCode === 0) return;
  } else if (cachedCopyMode === "reflink") {
    const res = Bun.spawnSync(["/bin/cp", "--reflink=auto", "-a", src, dest], { stderr: "pipe" });
    if (res.exitCode === 0) return;
  }
  cpSync(src, dest, { recursive: true, verbatimSymlinks: true });
}

export interface BwrapCellLayout {
  readonly hostRoot: string;
  readonly hostHome: string;
  readonly hostEtcView: string;
  readonly hostEtcClaudeCode: string;
  readonly hostEtcClaudeDesktop: string;
  readonly hostOptClaude: string;
  readonly hostTools: string;
  readonly hostOut: string;
  /** Canonical HOME inside the cell (`/home/tester`). */
  readonly guestHome: string;
  readonly guestTools: string;
  readonly guestOut: string;
  readonly uid: number;
  cleanup(): void;
}

/**
 * Prepares a lightweight canonical-path filesystem view for `bwrap`:
 * - `/etc` exposes host entries except login environments (resolving relative symlinks against `/etc`)
 *   plus dedicated cell-owned `/etc/claude-code` and `/etc/claude-desktop` directories.
 * - `/opt/Claude` is cell-owned (empty by default, or holding `claude-desktop` when testing Desktop).
 * - `/home/tester` is cell-owned.
 */
export function createBwrapCellLayout(prefix = "splice-bwrap-cell-"): BwrapCellLayout {
  const hostRoot = mkdtempSync(join(tmpdir(), prefix));
  try {
    return prepareLayout(hostRoot);
  } catch (err) {
    rmSync(hostRoot, { recursive: true, force: true });
    throw err;
  }
}

function prepareLayout(hostRoot: string): BwrapCellLayout {
  const hostHome = join(hostRoot, "home");
  const hostEtcView = join(hostRoot, "etc-view");
  const hostEtcClaudeCode = join(hostEtcView, "claude-code");
  const hostEtcClaudeDesktop = join(hostEtcView, "claude-desktop");
  const hostOptClaude = join(hostRoot, "opt-claude");
  const hostTools = join(hostRoot, "tools");
  const hostOut = join(hostRoot, "out");
  const hideBin = join(hostRoot, "nonexec");

  for (const dir of [
    hostHome,
    hostEtcClaudeCode,
    hostEtcClaudeDesktop,
    hostOptClaude,
    hostTools,
    hostOut,
  ]) {
    mkdirSync(dir, { recursive: true });
  }
  writeFileSync(hideBin, "");
  chmodSync(hideBin, 0o000);

  // --clearenv only cleans the initial process. A user manager reads /etc/environment
  // and environment.d again, which can point its services at the host's XDG profile.
  writeFileSync(join(hostEtcView, "environment"), "");
  mkdirSync(join(hostEtcView, "environment.d"));
  for (const name of readdirSync("/etc")) {
    if (["claude-code", "claude-desktop", "environment", "environment.d"].includes(name)) continue;
    const hostEntry = join("/etc", name);
    const linkDest = join(hostEtcView, name);
    try {
      const st = lstatSync(hostEntry);
      if (st.isSymbolicLink()) {
        const target = readlinkSync(hostEntry);
        // Relative symlinks in /etc (e.g. localtime -> ../usr/share/zoneinfo/...) must resolve
        // against /etc rather than /tmp/.host-etc.
        const resolvedTarget = target.startsWith("/") ? target : resolve("/etc", target);
        symlinkSync(resolvedTarget, linkDest);
      } else {
        symlinkSync(`/tmp/.host-etc/${name}`, linkDest);
      }
    } catch (err) {
      if (!isErrno(err, "ENOENT", "EACCES")) {
        recordHandledError("e2e.bwrap-cell.etc-entry", err);
      }
    }
  }

  const uid = userInfo().uid;

  return {
    hostRoot,
    hostHome,
    hostEtcView,
    hostEtcClaudeCode,
    hostEtcClaudeDesktop,
    hostOptClaude,
    hostTools,
    hostOut,
    guestHome: "/home/tester",
    guestTools: "/tmp/.cell-tools",
    guestOut: "/tmp/.cell-out",
    uid,
    cleanup() {
      // Restore write bits on any read-only MDM policy dirs before removal.
      for (const dir of [hostEtcClaudeCode, hostEtcClaudeDesktop]) {
        try {
          if (existsSync(dir)) chmodSync(dir, 0o755);
        } catch (err) {
          if (!isErrno(err, "ENOENT")) {
            recordHandledError("e2e.bwrap-cell.restore-chmod", err);
          }
        }
      }
      rmSync(hostRoot, { recursive: true, force: true });
    },
  };
}

export interface RunBwrapScriptOptions {
  readonly cell: BwrapCellLayout;
  readonly repoRoot: string;
  readonly script: string;
  readonly env?: Record<string, string | undefined>;
  /** Extra host->guest read-only bind mounts (e.g. shared scratch R2/jar root). */
  readonly roBinds?: ReadonlyArray<{ readonly src: string; readonly dest: string }>;
  /** Boot a real private `/usr/lib/systemd/systemd --user` + `dbus-run-session` inside the cell. */
  readonly withSystemdUser?: boolean;
  readonly timeoutMs?: number;
}

export interface CellExecResult {
  readonly code: number;
  readonly stdout: string;
  readonly stderr: string;
  readonly durationMs: number;
}

export async function runInBwrapCell(options: RunBwrapScriptOptions): Promise<CellExecResult> {
  const caps = detectLinuxCapabilities();
  if (!caps.bwrapPath || !caps.canUnshareNet) {
    throw new Error("runInBwrapCell called on a host without working `bwrap --unshare-net`");
  }
  if (options.withSystemdUser && !caps.canPrivateSystemdUser) {
    throw new Error("runInBwrapCell(withSystemdUser) called without systemd/dbus-run-session");
  }

  const { cell } = options;
  const hideBin = join(cell.hostRoot, "nonexec");
  const hideDesktopTargets = new Set<string>();
  for (const candidate of ["/usr/bin/claude-desktop", "/usr/local/bin/claude-desktop"]) {
    if (existsSync(candidate)) {
      try {
        hideDesktopTargets.add(realpathSync(candidate));
      } catch (err) {
        if (!isErrno(err, "ENOENT", "ELOOP")) {
          recordHandledError("e2e.bwrap-cell.hide-desktop-realpath", err);
        }
      }
    }
  }

  const javaBinDir = dirname(matrixJava());
  const javaHomeDir = dirname(javaBinDir);
  const bunExecDir = dirname(process.execPath);
  const bunReal = realpathSync(process.execPath);
  const bunBinDir = dirname(bunReal);

  // setup-java lives under /opt/hostedtoolcache, setup-bun under /home.
  // Bind toolchains back after masking those trees, without exposing the host's Claude install.
  const toolRoBinds: string[] = [];
  const candidateToolDirs = new Set([
    bunExecDir,
    bunBinDir,
    javaHomeDir,
  ]);
  const sortedDirs = [...candidateToolDirs]
    .filter((dir) => /^\/(home|opt|tmp)\//.test(dir) && dir !== cell.guestHome && !dir.startsWith(`${cell.guestHome}/`))
    .sort();
  const keptDirs: string[] = [];
  for (const dir of sortedDirs) {
    if (!keptDirs.some((parent) => dir.startsWith(`${parent}/`))) {
      keptDirs.push(dir);
      toolRoBinds.push("--ro-bind", dir, dir);
    }
  }

  const runtimeDir = `/run/user/${cell.uid}`;
  const bwrapArgs: string[] = [
    caps.bwrapPath,
    "--die-with-parent",
    "--unshare-user",
    "--unshare-pid",
    "--unshare-net",
    "--unshare-ipc",
    "--ro-bind",
    "/",
    "/",
    ...(options.withSystemdUser ? ["--bind", "/sys/fs/cgroup", "/sys/fs/cgroup"] : []),
    "--dev",
    "/dev",
    "--proc",
    "/proc",
    "--tmpfs",
    "/tmp",
    "--tmpfs",
    "/run",
    ...(options.withSystemdUser ? ["--dir", "/run/systemd/system"] : []),
    "--dir",
    runtimeDir,
    "--chmod",
    "0700",
    runtimeDir,
    "--ro-bind",
    "/etc",
    "/tmp/.host-etc",
    "--bind",
    cell.hostEtcView,
    "/etc",
    "--tmpfs",
    "/opt",
    "--bind",
    cell.hostOptClaude,
    "/opt/Claude",
    ...[...hideDesktopTargets].flatMap((target) => ["--ro-bind", hideBin, target]),
    "--tmpfs",
    "/home",
    "--bind",
    cell.hostHome,
    cell.guestHome,
    ...toolRoBinds,
    "--ro-bind",
    options.repoRoot,
    options.repoRoot,
    "--bind",
    cell.hostTools,
    cell.guestTools,
    "--bind",
    cell.hostOut,
    cell.guestOut,
    ...(options.roBinds ?? []).flatMap((b) => ["--ro-bind", b.src, b.dest]),
    "--clearenv",
    "--setenv",
    "HOME",
    cell.guestHome,
    "--setenv",
    "USER",
    "tester",
    "--setenv",
    "LOGNAME",
    "tester",
    "--setenv",
    "TERM",
    "xterm-256color",
    "--setenv",
    "LANG",
    process.env.LANG || "C.UTF-8",
    "--setenv",
    "TMPDIR",
    "/tmp",
    "--setenv",
    "XDG_RUNTIME_DIR",
    runtimeDir,
    "--setenv",
    "NO_PROXY",
    "127.0.0.1,localhost",
    "--setenv",
    "SPLICE_JVM_OPTS",
    "-Xms64m -Xmx192m -XX:TieredStopAtLevel=1 -Dsplice.noSystemBrowser=1",
    "--setenv",
    "SPLICE_CLI_JVM_OPTS",
    "-Xms32m -Xmx128m -XX:TieredStopAtLevel=1",
    "--setenv",
    "SPLICE_BUN",
    bunReal,
    "--chdir",
    cell.guestHome,
  ];

  // Default realistic user PATH: ~/.local/bin + cell tools + standard system directories + Java/Bun dirs.
  const defaultPath = [
    `${cell.guestHome}/.local/bin`,
    cell.guestTools,
    bunBinDir,
    javaBinDir,
    "/usr/local/bin",
    "/usr/bin",
    "/bin",
    "/usr/sbin",
    "/sbin",
  ].join(":");
  bwrapArgs.push("--setenv", "PATH", defaultPath);

  for (const [key, val] of Object.entries(options.env ?? {})) {
    if (val === undefined) {
      bwrapArgs.push("--unsetenv", key);
    } else {
      bwrapArgs.push("--setenv", key, val);
    }
  }

  const scriptFile = join(cell.hostOut, "cell-entry.sh");
  writeFileSync(scriptFile, options.script, { mode: 0o755 });
  const guestScriptFile = `${cell.guestOut}/cell-entry.sh`;

  if (options.withSystemdUser) {
    const wrapperScript = join(cell.hostOut, "systemd-wrapper.sh");
    writeFileSync(
      wrapperScript,
      [
        "#!/usr/bin/env bash",
        "set -euo pipefail",
        `${caps.systemdBin!} --user --log-level=err 2>"${cell.guestOut}/systemd-user.err" &`,
        "SD_PID=$!",
        "cleanup_sd() {",
        `  jobs -pr >"${cell.guestOut}/systemd-jobs"`,
        `  if grep -Fxq "$SD_PID" "${cell.guestOut}/systemd-jobs"; then kill -TERM "$SD_PID"; fi`,
        "  wait \"$SD_PID\" 2>/dev/null || true",
        "}",
        "trap cleanup_sd EXIT",
        "trap 'exit 1' TERM INT HUP",
        "for _ in $(seq 1 80); do",
        "  if systemctl --user list-units >/dev/null 2>&1; then break; fi",
        "  sleep 0.05",
        "done",
        "systemctl --user list-units >/dev/null 2>&1 || { echo 'private systemd --user failed to start' >&2; cat \"" +
          `${cell.guestOut}/systemd-user.err` +
          "\" >&2; exit 1; }",
        `bash "${guestScriptFile}"`,
      ].join("\n") + "\n",
      { mode: 0o755 },
    );
    bwrapArgs.push(caps.dbusRunSession!, "--", "/bin/bash", `${cell.guestOut}/systemd-wrapper.sh`);
  } else {
    bwrapArgs.push("/bin/bash", guestScriptFile);
  }

  const fullArgv =
    options.withSystemdUser && caps.outerSystemdRunScope
      ? ["systemd-run", "--user", "--scope", "--quiet", "--collect", "-p", "Delegate=yes", ...bwrapArgs]
      : bwrapArgs;

  const t0 = performance.now();
  const proc = Bun.spawn(fullArgv, {
    stdout: "pipe",
    stderr: "pipe",
    stdin: "ignore",
  });

  const timeoutMs = options.timeoutMs ?? 120_000;
  let timedOut = false;
  const timer = setTimeout(() => {
    if (proc.exitCode !== null || proc.signalCode !== null) return;
    timedOut = true;
    proc.kill("SIGKILL");
  }, timeoutMs);

  try {
    const [stdout, stderr, code] = await Promise.all([
      new Response(proc.stdout).text(),
      new Response(proc.stderr).text(),
      proc.exited,
    ]);
    const durationMs = Math.round(performance.now() - t0);
    if (timedOut) {
      throw new Error(`bwrap cell timed out after ${timeoutMs}ms`);
    }
    return { code, stdout, stderr, durationMs };
  } finally {
    clearTimeout(timer);
    if (proc.exitCode === null && proc.signalCode === null) {
      proc.kill("SIGKILL");
      await proc.exited;
    }
  }
}
