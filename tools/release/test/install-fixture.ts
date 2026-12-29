// A sandbox for running install.sh in SPLICE_JAR mode (a prebuilt jar with its sibling launcher, no release server) over
// an install of a chosen shape, shared by the tests of what the installer does to the share folder. The sandbox is
// a PATH farm of the real tools the script needs, java faked (the fake reads a jar's first
// line, `jar <version> <label>`, as the release it reports), and a copy of the script outside the repo so it never
// builds. Tools can be wrapped to fail or to stop the script at an exact step, which is how a failure is put "after the
// jar was replaced".
import { chmodSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, readlinkSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, relative } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";

const { repoRoot } = layout();
const workspaces: string[] = [];

/** Removes every sandbox the tests of this file made. Call it from afterAll. */
export function removeSandboxes() {
  for (const dir of workspaces.splice(0)) rmSync(dir, { recursive: true, force: true });
}

const INSTALLER_SOURCE = join(repoRoot, "install.sh");

const TOOLS = [
  "bash", "env", "sh", "uname", "curl", "grep", "sed", "awk", "mktemp", "cp", "mv", "rm", "ln", "readlink", "install",
  "cmp", "chmod", "mkdir", "dirname", "cat", "head", "tr", "printf", "perl", "mkfifo", "sleep",
];

export function exe(path: string, body: string) {
  writeFileSync(path, body);
  chmodSync(path, 0o755);
}

// The real tools install.sh calls in release mode, where it downloads and checks the release's files.
const RELEASE_TOOLS = [
  "bash", "env", "sh", "uname", "curl", "sha256sum", "awk", "grep", "sed", "mktemp", "cmp", "cp", "mv", "rm",
  "ln", "readlink", "install", "chmod", "mkdir", "dirname", "cat", "head", "tr", "printf", "perl", "mkfifo",
];

/** For the tests that run install.sh in release mode with fakes of their own: a copy of the script outside the repo,
 *  the way `curl … | bash` runs it, so it never builds, and one folder of links to the real tools, which a test puts on
 *  PATH behind its fakes. A missing tool fails the setup. [timeout] adds `timeout` where the machine has it: it is
 *  optional to the installer and is not on a stock Mac. The suite removes the two folders, [made], when it is done. */
export function releaseFarm(name: string, timeout = false): { installer: string; tools: string; made: string[] } {
  const script = mkdtempSync(join(tmpdir(), `${name}-script-`));
  const tools = mkdtempSync(join(tmpdir(), `${name}-tools-`));
  writeFileSync(join(script, "install.sh"), readFileSync(INSTALLER_SOURCE));
  for (const tool of RELEASE_TOOLS) {
    const real = Bun.which(tool);
    if (!real) throw new Error(`the installer test needs ${tool} on PATH`);
    symlinkSync(real, join(tools, tool));
  }
  const realTimeout = timeout ? Bun.which("timeout") : null;
  if (realTimeout) symlinkSync(realTimeout, join(tools, "timeout"));
  return { installer: join(script, "install.sh"), tools, made: [script, tools] };
}

/** What a fake jar says it is: `splice <version>` from its first line. */
export const jarBytes = (version: string, label: string) => `jar ${version} ${label}\n`;

/** A launcher that pairs with a jar of [version] (install.sh refuses a pair that does not match). */
export const shimBytes = (version: string, label: string) =>
  `#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = "shim-test";\nconst SPLICE_GATEWAY_VERSION = "${version}";\n// ${label}\n`;

export type Box = {
  dir: string;
  /** The PATH the installer runs with. */
  bin: string;
  share: string;
  binDir: string;
  candidate: { dir: string; jar: string; shim: string; version: string };
  installer: string;
  env: Record<string, string>;
};

/** A sandbox whose candidate is release [version]. The share folder starts empty. */
export function sandbox(candidateVersion = "9.9.9"): Box {
  const dir = mkdtempSync(join(tmpdir(), "install-fixture-"));
  workspaces.push(dir);
  const bin = join(dir, "path");
  mkdirSync(bin);
  for (const tool of TOOLS) {
    const real = Bun.which(tool);
    // printf is a bash builtin, so the installer runs where there is no program of it; the rest it runs as programs.
    if (!real && tool === "printf") continue;
    if (!real) throw new Error(`the installer test needs ${tool} on PATH`);
    symlinkSync(real, join(bin, tool));
  }
  exe(join(bin, "java"), `#!/usr/bin/env bash
case "$*" in
  -version) echo 'openjdk version "21.0.4" 2024-07-16' >&2 ;;
  *" shim-version") echo shim-test ;;
  *" version") sed -n '1s/^jar \\([^ ]*\\).*$/splice \\1/p' "$2" ;;
  *" check-config --fix")
    echo "opened the fix session"
    if [ "$FAKE_BOOT_REPAIR" = 1 ]; then : > "$HOME/repaired"; fi ;;
  *" check-boot")
    if [ -f "$HOME/repaired" ]; then exit 0; fi
    if [ -n "\${FAKE_ARCHIVE:-}" ] && [ -n "\${SPLICE_BOOT_ARCHIVE:-}" ]; then
      # Java 21 refuses an archive once the jar it was recorded from has left its path: only a release folder's stays.
      case "$3" in
        */releases/*/splice.jar) printf '%s' "$FAKE_ARCHIVE" > "$SPLICE_BOOT_ARCHIVE" ;;
        *) printf 'recorded from %s' "$3" > "$SPLICE_BOOT_ARCHIVE" ;;
      esac
    fi
    if [ -n "\${FAKE_BOOT_SAID:-}" ]; then printf '%s\\n' "\$FAKE_BOOT_SAID"; fi
    exit "\${FAKE_BOOT_EXIT:-0}" ;;
  *" init")
    if [ -n "\${FAKE_INIT_GATE:-}" ]; then
      : > "$FAKE_INIT_STARTED"
      while [ ! -e "$FAKE_INIT_GATE" ]; do sleep 0.05; done
    fi ;;
  *" install-seatd")
    if [ -n "\${FAKE_SEATD_GATE:-}" ]; then
      : > "$FAKE_SEATD_STARTED"
      while [ ! -e "$FAKE_SEATD_GATE" ]; do sleep 0.05; done
    fi ;;
  *" install --all")
    mkdir -p "$SPLICE_BIN_DIR"
    ln -sfn "$SPLICE_SHARE_DIR/splice-launch" "$SPLICE_BIN_DIR/splice"
    ln -sfn "$SPLICE_SHARE_DIR/splice-launch" "$SPLICE_BIN_DIR/claude-splice"
    exit "\${FAKE_INSTALL_EXIT:-0}"
    ;;
  *) : ;;
esac
`);
  exe(join(bin, "node"), "#!/usr/bin/env bash\n[ \"$1\" = -v ] && echo v24.0.0\nexit 0\n");
  exe(join(bin, "claude"), "#!/usr/bin/env bash\nexit 0\n");
  const share = join(dir, "share");
  mkdirSync(share);
  // The script runs from a copy outside the repo, so it never builds, and each sandbox owns its copy.
  const script = join(dir, "script");
  mkdirSync(script);
  writeFileSync(join(script, "install.sh"), readFileSync(INSTALLER_SOURCE));
  const candidateDir = join(dir, "candidate");
  mkdirSync(candidateDir);
  const jar = join(candidateDir, "splice.jar");
  const shim = join(candidateDir, "splice-launch");
  writeFileSync(jar, jarBytes(candidateVersion, "new"));
  writeFileSync(shim, shimBytes(candidateVersion, "new"));
  const binDir = join(dir, "bin");
  return {
    dir,
    bin,
    share,
    binDir,
    installer: join(script, "install.sh"),
    candidate: { dir: candidateDir, jar, shim, version: candidateVersion },
    env: { PATH: bin, HOME: dir, SPLICE_SHARE_DIR: share, SPLICE_BIN_DIR: binDir, SPLICE_JAR: jar },
  };
}

/** The pair a release folder or the live install holds: a jar and its launcher. */
export function writePair(dir: string, version: string, label: string) {
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(dir, "splice.jar"), jarBytes(version, label));
  writeFileSync(join(dir, "splice-launch"), shimBytes(version, label));
}

/** A flat install, as install.sh wrote it before 0.4.0: the live jar and launcher, no releases folder. */
export function flatInstall(box: Box, version: string, label = "old") {
  writePair(box.share, version, label);
}

/** The install `splice upgrade` leaves: [current]'s folder under releases/, `current` naming it, [previous]'s folder and
 *  link when given, and the live jar a link into the current folder (UpgradeActivation.kt). */
export function releasedInstall(box: Box, current: string, previous?: string) {
  const releases = join(box.share, "releases");
  writePair(join(releases, current), current, "old");
  symlinkSync(current, join(releases, "current"));
  if (previous) {
    writePair(join(releases, previous), previous, "older");
    symlinkSync(previous, join(releases, "previous"));
  }
  symlinkSync(join("releases", current, "splice.jar"), join(box.share, "splice.jar"));
  writeFileSync(join(box.share, "splice-launch"), shimBytes(current, "old"));
}

/** Runs [tool] as a wrapper that first runs [guard] (bash, with the tool's "$@") and then the real tool. A guard that
 *  does not exit lets the real tool run. */
export function intercept(box: Box, tool: string, guard: string) {
  const real = Bun.which(tool);
  if (!real) throw new Error(`the installer test needs ${tool} on PATH`);
  const path = join(box.bin, tool);
  rmSync(path, { force: true });
  exe(path, `#!/usr/bin/env bash\n${guard}\nexec ${JSON.stringify(real)} "$@"\n`);
}

/** Makes the [nth] call of the tool whose last argument matches [lastArg] (a bash case pattern) fail; the others run. */
export function failNth(box: Box, tool: string, lastArg: string, nth: number) {
  const counter = JSON.stringify(join(box.dir, `count-${tool}`));
  intercept(
    box,
    tool,
    `case "\${@: -1}" in ${lastArg}) n=$(( $(cat ${counter} 2>/dev/null || echo 0) + 1 )); echo $n > ${counter}; if [ "$n" = ${nth} ]; then echo "${tool}: refused" >&2; exit 1; fi ;; esac`,
  );
}

/** Makes the first such call fail. */
export function failOnce(box: Box, tool: string, lastArg: string) {
  failNth(box, tool, lastArg, 1);
}

/** Every file, link and folder under [root] as `path -> what it holds` (a link as `-> target`), so two states compare
 *  with one assertion. The lock file the installer leaves, and the folder its lock helper lives in while it runs, are not part
 *  of an install and are left out. */
export function tree(root: string): Record<string, string> {
  const found: Record<string, string> = {};
  const walk = (dir: string) => {
    for (const name of readdirSync(dir)) {
      const path = join(dir, name);
      const key = relative(root, path);
      if (name === ".upgrade.lock" || name.startsWith(".splice-lock.")) continue; // the lock and the folder of the helper that holds it
      const stat = lstatSync(path);
      if (stat.isSymbolicLink()) found[key] = `-> ${readlinkSync(path)}`;
      else if (stat.isDirectory()) {
        if (key !== "releases") found[`${key}/`] = "";
        walk(path);
      } else if (stat.isFile()) found[key] = readFileSync(path, "utf8");
      else found[key] = "special file";
    }
  };
  walk(root);
  return found;
}

export type Run = { code: number; out: string };

/** Starts the installer; [env] adds to the sandbox's. */
export function start(box: Box, env: Record<string, string> = {}) {
  const proc = Bun.spawn([process.env.INSTALL_TEST_BASH ?? "bash", box.installer], {
    cwd: box.dir,
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    env: { ...box.env, ...env },
  });
  const done: Promise<Run> = Promise.all([
    new Response(proc.stdout).text(),
    new Response(proc.stderr).text(),
    proc.exited,
  ]).then(([out, err, code]) => ({ code, out: out + err }));
  return { proc, done };
}

export async function install(box: Box, env: Record<string, string> = {}): Promise<Run> {
  return start(box, env).done;
}

/** Waits until [path] exists, or fails the test after [ms] (a poll with a deadline, never a fixed sleep). */
export async function until(path: string, ms = 15000) {
  const deadline = Date.now() + ms;
  while (!existsSync(path)) {
    if (Date.now() > deadline) throw new Error(`${path} never appeared`);
    await Bun.sleep(25);
  }
}
