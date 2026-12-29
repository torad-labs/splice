// Evidence for the published-recut rehearsal: which build is SERVING, and which program a launch ran.
//
// A recut keeps the version and changes the bytes, so neither the version a daemon reports nor the file now on disk
// says what is running: a daemon keeps the jar it opened after the path is replaced, and a launcher keeps the
// executable it started from after the directory is swapped. The evidence here comes from the process itself:
//   - the build identity the daemon's own control plane reports (/health pid, and /api/perf/instrumentation/status
//     process_id and identity.build, the fingerprint baked into splice/app/ApplicationArtifactFingerprint.class),
//   - the kernel's view of that pid: its start time, its executable, and the bytes of every file it holds open.
//     Linux reads them through /proc/<pid>/fd, so a replaced or moved path cannot change what is hashed.
//     macOS has no such door: lsof names the held vnode (device and inode), its bytes are hashed from the path while the
//     path still names that vnode and remembered by vnode, and a later look at a vnode whose path was replaced answers
//     from what was remembered. A held file never seen before its path was replaced has no known bytes there ("").
import { createHash } from "node:crypto";
import { closeSync, copyFileSync, createReadStream, existsSync, fstatSync, mkdirSync, mkdtempSync, openSync, readdirSync, readFileSync, readlinkSync, realpathSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";

/** The two classes of a jar that carry the build fingerprint as a constant. */
export const FINGERPRINT_CLASSES = ["splice/app/ApplicationArtifactFingerprint.class", "splice/app/ApplicationArtifactStamp.class"] as const;
const BUILD_PREFIX = "compiled-artifact-inputs-sha256:";
const HEX64 = /(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])/g;
/** How a rollback reads the stamp off the saved jar: a class-file UTF8 constant (tag 1, length 64) holding the digits. */
const STAMP = /\u0001\u0000@([0-9a-f]{64})/g;

/** A process can be looked at: /proc on Linux, lsof on macOS. */
export const procEvidence = process.platform === "linux" || process.platform === "darwin";
/** A process that lives for milliseconds can be caught in the act: /proc answers at once, lsof takes longer than the run. */
export const watchable = process.platform === "linux";

/** The digest of a file: the one `path` names now, or the one the open descriptor `fd` holds, which the stream then closes. */
export function sha256Stream(path: string, fd?: number): Promise<string> {
  return new Promise((resolve, reject) => {
    const hash = createHash("sha256");
    createReadStream(path, fd === undefined ? {} : { fd }).on("data", (chunk) => hash.update(chunk)).on("error", reject).on("end", () => resolve(hash.digest("hex")));
  });
}

async function run(argv: readonly string[]): Promise<Buffer> {
  const proc = Bun.spawn([...argv], { stdout: "pipe", stderr: "pipe" });
  const [out, err, code] = await Promise.all([new Response(proc.stdout).arrayBuffer(), new Response(proc.stderr).text(), proc.exited]);
  if (code !== 0) throw new Error(`${argv.join(" ")} exited ${code}: ${err}`);
  return Buffer.from(out);
}

function jarTool(): string {
  const java = Bun.which("java");
  const home = process.platform === "darwin" ? Bun.spawnSync(["/usr/libexec/java_home"]).stdout.toString().trim() : "";
  const candidates = [Bun.env.JAVA_HOME ? join(Bun.env.JAVA_HOME, "bin", "jar") : "", home ? join(home, "bin", "jar") : "", java ? join(dirname(realpathSync(java)), "jar") : "", Bun.which("jar") ?? ""];
  const found = candidates.find((path) => path !== "" && existsSync(path));
  if (!found) throw new Error("the jar tool of a JDK is needed to build a recut jar; set JAVA_HOME");
  return found;
}

/** The 64 hex digits a jar's two fingerprint classes carry; they must agree, and each must hold exactly one. */
export async function jarFingerprint(jar: string): Promise<string> {
  const found = new Set<string>();
  for (const [at, member] of FINGERPRINT_CLASSES.entries()) {
    const text = (await run(["unzip", "-p", jar, member])).toString("latin1");
    // The first class is the one a rollback reads, and only in that form; the second must merely agree with it.
    const hits = at === 0 ? [...text.matchAll(STAMP)].map((hit) => hit[1]!) : (text.match(HEX64) ?? []);
    if (hits.length !== 1) throw new Error(`${jar}: expected one fingerprint in ${member}, found ${hits.length}`);
    found.add(hits[0]!);
  }
  if (found.size !== 1) throw new Error(`${jar}: its fingerprint classes disagree: ${[...found].join(" ")}`);
  return [...found][0]!;
}

/**
 * `out` is `base` with another build identity: the same code, the same version, a different fingerprint in the two
 * classes that carry it, and so different bytes. It is what a recut of a release is to the daemon that loads it.
 */
export async function recutJar(base: string, out: string, label: string): Promise<string> {
  const original = await jarFingerprint(base);
  const replacement = createHash("sha256").update(`${original}:${label}`).digest("hex");
  copyFileSync(base, out);
  const work = mkdtempSync(join(tmpdir(), "recut-classes-"));
  try {
    const update = [jarTool(), "--update", "--file", out];
    for (const member of FINGERPRINT_CLASSES) {
      const bytes = await run(["unzip", "-p", base, member]);
      const at = bytes.toString("latin1").indexOf(original);
      if (at < 0) throw new Error(`${base}: ${member} lost its fingerprint`);
      bytes.write(replacement, at, "latin1");
      mkdirSync(dirname(join(work, member)), { recursive: true });
      writeFileSync(join(work, member), bytes);
      update.push("-C", work, member);
    }
    await run(update);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
  if ((await jarFingerprint(out)) !== replacement) throw new Error(`${out}: the recut fingerprint did not land`);
  return replacement;
}

/** A jar of the two fingerprint classes and nothing else, for what must run without a built release. */
export async function stubJar(out: string, fingerprint: string): Promise<void> {
  const work = mkdtempSync(join(tmpdir(), "recut-stub-"));
  try {
    const create = [jarTool(), "--create", "--file", out];
    for (const member of FINGERPRINT_CLASSES) {
      mkdirSync(dirname(join(work, member)), { recursive: true });
      writeFileSync(join(work, member), Buffer.concat([Buffer.from([0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 0x40, 0x01, 0x00, 0x40]), Buffer.from(fingerprint, "ascii")]));
      create.push("-C", work, member);
    }
    await run(create);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

export interface HeldFile {
  readonly fd: number;
  /** where the kernel says the file is now: a replaced one ends in " (deleted)", a moved one shows its new path */
  readonly target: string;
  readonly sha256: string;
}

export interface ProcessEvidence {
  readonly pid: number;
  /** boot id and start time: the same pid number can never name two processes with both the same */
  readonly bootId: string;
  readonly startTicks: string;
  readonly argv: readonly string[];
  readonly exe: string;
  /** the bytes the kernel would run for this process, whatever the path now holds */
  readonly exeSha256: string;
  /** regular files held open (fd 3 and up); "" is a vnode whose bytes were never seen (macOS only) */
  readonly held: readonly HeldFile[];
}

/**
 * What the kernel says process `pid` is. `holds` picks the open files worth hashing (a jar can be hundreds of MB).
 * A script run by its interpreter shows the interpreter as `exe`; the script is then the one file it holds open.
 */
export async function observeProcess(pid: number, holds: (target: string) => boolean = () => true): Promise<ProcessEvidence> {
  if (process.platform === "linux") return observeLinux(pid, holds);
  if (process.platform === "darwin") return observeDarwin(pid, holds);
  throw new Error("process evidence needs /proc (Linux) or lsof (macOS)");
}

async function observeLinux(pid: number, holds: (target: string) => boolean): Promise<ProcessEvidence> {
  const base = `/proc/${pid}`;
  const stat = readFileSync(`${base}/stat`, "utf8");
  const startTicks = stat.slice(stat.lastIndexOf(")") + 2).split(" ")[19]!;
  const argv = readFileSync(`${base}/cmdline`, "utf8").split("\0");
  if (argv.at(-1) === "") argv.pop();
  const exe = readlinkSync(`${base}/exe`);
  const exeSha256 = await sha256Stream(`${base}/exe`);
  const held: HeldFile[] = [];
  for (const name of readdirSync(`${base}/fd`)) {
    const fd = Number(name);
    if (fd < 3) continue;
    try {
      const target = readlinkSync(`${base}/fd/${name}`);
      if (!holds(target) || !statSync(`${base}/fd/${name}`).isFile()) continue;
      held.push({ fd, target, sha256: await sha256Stream(`${base}/fd/${name}`) });
    } catch (err) {
      // A descriptor closed between the listing and the look is not held any more.
      if (!isErrno(err, "ENOENT", "ESRCH")) throw err;
    }
  }
  return { pid, bootId: readFileSync("/proc/sys/kernel/random/boot_id", "utf8").trim(), startTicks, argv, exe, exeSha256, held };
}

interface Vnode {
  readonly fd: string;
  readonly type: string;
  readonly key: string;
  readonly inode: string;
  readonly name: string;
}

/** What each held vnode was while its path still named it, by device, inode and size: the only bytes macOS lets us keep. */
const remembered = new Map<string, { sha256: string; name: string }>();

/** lsof -F: a "p" line for the process, then per open file an "f" line and its fields, each on a line of its own. */
async function lsofVnodes(pid: number): Promise<Vnode[]> {
  const text = (await run(["lsof", "-nP", "-w", "-p", String(pid), "-F", "ftDsin"])).toString("utf8");
  const files: Vnode[] = [];
  let current: Record<string, string> | null = null;
  const close = () => {
    if (current?.f !== undefined) files.push({ fd: current.f, type: current.t ?? "", key: `${current.D ?? ""}:${current.i ?? ""}:${current.s ?? ""}`, inode: current.i ?? "", name: current.n ?? "" });
  };
  for (const line of text.split("\n")) {
    if (line === "" || line[0] === "p") continue;
    if (line[0] === "f") {
      close();
      current = { f: line.slice(1) };
    } else if (current) {
      current[line[0]!] = line.slice(1);
    }
  }
  close();
  return files;
}

/**
 * The bytes of a held vnode: hashed from its path while the path still names it, else what was remembered of it.
 * The path is opened once, and the inode checked and the bytes hashed are those of that one descriptor: a file put at
 * the path after the look cannot be hashed under the held vnode.
 */
async function vnodeBytes(file: Vnode): Promise<{ sha256: string; target: string }> {
  let fd: number | undefined;
  try {
    if (file.name !== "") fd = openSync(file.name, "r");
  } catch (err) {
    if (!isErrno(err, "ENOENT", "ENOTDIR")) throw err;
  }
  if (fd !== undefined) {
    if (String(fstatSync(fd).ino) === file.inode) {
      const sha256 = await sha256Stream(file.name, fd);
      remembered.set(file.key, { sha256, name: file.name });
      return { sha256, target: file.name };
    }
    closeSync(fd);
  }
  const known = remembered.get(file.key);
  return { sha256: known?.sha256 ?? "", target: `${file.name || known?.name || ""} (deleted)` };
}

async function observeDarwin(pid: number, holds: (target: string) => boolean): Promise<ProcessEvidence> {
  const started = (await run(["ps", "-o", "lstart=", "-p", String(pid)])).toString("utf8").trim();
  const args = (await run(["ps", "-o", "args=", "-p", String(pid)])).toString("utf8").trim();
  const boot = (await run(["sysctl", "-n", "kern.boottime"])).toString("utf8").trim();
  const files = await lsofVnodes(pid);
  const program = files.find((file) => file.fd === "txt" && file.type === "REG");
  if (!program) throw new Error(`lsof shows no executable for pid ${pid}`);
  const exe = await vnodeBytes(program);
  const held: HeldFile[] = [];
  for (const file of files) {
    if (!/^\d+$/.test(file.fd) || Number(file.fd) < 3 || file.type !== "REG") continue;
    if (!holds(file.name || remembered.get(file.key)?.name || "")) continue;
    const bytes = await vnodeBytes(file);
    held.push({ fd: Number(file.fd), target: bytes.target, sha256: bytes.sha256 });
  }
  return { pid, bootId: boot, startTicks: started, argv: args.split(" "), exe: exe.target, exeSha256: exe.sha256, held };
}

/** Did this process run, or hold open, exactly these bytes? */
export function ranBytes(evidence: ProcessEvidence, sha256: string): boolean {
  if (sha256 === "") return false;
  return evidence.exeSha256 === sha256 || evidence.held.some((file) => file.sha256 === sha256);
}

export function isJar(target: string): boolean {
  return /\.jar( \(deleted\))?$/.test(target);
}

export interface ServingDaemon {
  readonly pid: number;
  readonly version: string;
  /** the fingerprint the running code carries, from identity.build */
  readonly fingerprint: string;
  readonly bootId: string;
}

async function control(port: number, path: string, key?: string): Promise<unknown> {
  const response = await fetch(`http://127.0.0.1:${port}${path}`, {
    headers: key === undefined ? {} : { authorization: `Bearer ${key}` },
    signal: AbortSignal.timeout(5_000),
  });
  if (!response.ok) throw new Error(`GET ${path} on :${port} answered ${response.status}`);
  return response.json();
}

/**
 * The daemon answering on `port`, asked twice and made to agree with itself: /health names a pid, and the
 * instrumentation status (management key) names the same pid and the build fingerprint of the code that process loaded.
 */
export async function servingDaemon(port: number, stateDir: string): Promise<ServingDaemon> {
  const key = readFileSync(join(stateDir, "mgmt-key"), "utf8").trim();
  const health = (await control(port, "/health")) as { pid?: unknown; version?: unknown };
  const status = (await control(port, "/api/perf/instrumentation/status", key)) as {
    process_id?: unknown;
    identity?: { build?: unknown; bootId?: unknown };
  };
  if (typeof health.pid !== "number") throw new Error(`/health on :${port} names no pid`);
  if (typeof health.version !== "string" || health.version === "") throw new Error(`/health on :${port} names no version`);
  if (status.process_id !== health.pid) throw new Error(`/health pid ${health.pid} is not the instrumented process ${String(status.process_id)}`);
  const build = status.identity?.build;
  if (typeof build !== "string" || !build.startsWith(BUILD_PREFIX) || !/^[0-9a-f]{64}$/.test(build.slice(BUILD_PREFIX.length))) {
    throw new Error(`identity.build is not a compiled-artifact fingerprint: ${String(build)}`);
  }
  const bootId = status.identity?.bootId;
  if (typeof bootId !== "string" || bootId === "") throw new Error(`identity on :${port} names no boot`);
  return { pid: health.pid, version: health.version, fingerprint: build.slice(BUILD_PREFIX.length), bootId };
}

/** Wait for a daemon on `port` to answer and agree with itself; the last refusal is the failure. */
export async function awaitServing(port: number, stateDir: string, notPid?: number, seconds = 60): Promise<ServingDaemon> {
  const deadline = Date.now() + seconds * 1_000;
  let last: unknown = new Error("never asked");
  while (Date.now() < deadline) {
    try {
      const serving = await servingDaemon(port, stateDir);
      if (serving.pid !== notPid) return serving;
      last = new Error(`still pid ${notPid}`);
    } catch (err) {
      last = err;
      recordHandledError("e2e.recut.await-serving", err);
    }
    await Bun.sleep(250);
  }
  throw new Error(`no new serving daemon on :${port} within ${seconds}s: ${String(last)}`);
}

export interface Launched {
  readonly pid: number;
  readonly evidence: ProcessEvidence;
  stop(): Promise<void>;
}

/**
 * Starts `program` (path as given, so a multi-call name such as `seatd-daemon` is what the program sees) and returns
 * once it serves, with what the kernel shows of it. The rehearsal seatd announces itself in $SEATD_FIXTURE_READY.
 */
export async function launchServing(program: string, env: Record<string, string>, ready: string, holds: (target: string) => boolean = () => true): Promise<Launched> {
  rmSync(ready, { force: true });
  const proc = Bun.spawn([program], { env: { ...Bun.env, ...env, SEATD_FIXTURE_READY: ready }, stdin: "ignore", stdout: "ignore", stderr: "ignore" });
  try {
    const deadline = Date.now() + 10_000;
    while (!existsSync(ready) || readFileSync(ready, "utf8") === "") {
      if (Date.now() > deadline || proc.exitCode !== null) throw new Error(`${program} did not start serving`);
      await Bun.sleep(20);
    }
    const evidence = await observeProcess(proc.pid, holds);
    return {
      pid: proc.pid,
      evidence,
      async stop() {
        proc.kill("SIGTERM");
        await proc.exited;
      },
    };
  } catch (err) {
    // Until the caller holds `stop`, the child is ours to end.
    proc.kill("SIGKILL");
    await proc.exited;
    throw err;
  }
}

/**
 * Starts a program that blocks reading stdin (e.g. `seatd legacy`), observes its live executable from the kernel
 * (`/proc/<pid>/exe` on Linux, `lsof` on macOS) once execve has landed on the target binary, then closes stdin so it
 * exits cleanly.
 */
export async function launchHeldOnStdin(
  program: string,
  args: readonly string[],
  env: Record<string, string>,
): Promise<{ code: number; stdout: string; evidence: ProcessEvidence }> {
  const expectedExe = realpathSync(program);
  const proc = Bun.spawn([program, ...args], {
    env: { ...Bun.env, ...env },
    stdin: "pipe",
    stdout: "pipe",
    stderr: "pipe",
  });
  try {
    const deadline = Date.now() + 5_000;
    let evidence: ProcessEvidence | undefined;
    let lastError: unknown;
    while (Date.now() < deadline) {
      if (proc.exitCode !== null) {
        const stderr = await new Response(proc.stderr).text();
        throw new Error(`${program} ${args.join(" ")} exited (${proc.exitCode}) before it could be observed: ${stderr}`);
      }
      try {
        const seen = await observeProcess(proc.pid);
        if (seen.exe === expectedExe && seen.exeSha256 !== "") {
          evidence = seen;
          break;
        }
      } catch (err) {
        lastError = err;
        recordHandledError("e2e.recut.observe-held", err);
      }
      await Bun.sleep(25);
    }
    if (!evidence) {
      throw new Error(`could not observe ${program} within 5s: ${String(lastError ?? "exe never matched target")}`);
    }
    proc.stdin.end();
    const [stdout, code] = await Promise.all([new Response(proc.stdout).text(), proc.exited]);
    return { code, stdout, evidence };
  } finally {
    proc.stdin.end();
    if (proc.exitCode === null) proc.kill("SIGTERM");
  }
}

/** Every seatd launcher directory an install holds: the live one and each one saved when a recut replaced it. */
export function seatdDirs(share: string, version: string): { live: string; saved: string[] } {
  const root = join(share, "seatd");
  const rollback = join(root, ".rollback");
  const saved = existsSync(rollback) ? readdirSync(rollback).sort().map((name) => join(rollback, name)) : [];
  return { live: join(root, version), saved };
}
