// THE RUN SENTINEL — "is a verdict open over this tree?", answered by the kernel rather than by a
// heuristic.
//
// THE DEFECT IT ANSWERS. The gradle slot lock is taken and released PER LEG. Measured in
// gate-242dd749.log: TEN acquire/release pairs in one run — `gate-of-record` (l.2 -> l.950), seven
// more inside `:gateTests` (l.471-494, slot.test.ts's own fixtures, which print "gradle free
// (exit 0)" and once "(exit 7)"), then `release-verify` (l.958-959). So neither the lock nor the log
// answers whether a verdict is open over this worktree, and with four sessions sharing one checkout
// that question got answered wrong twice in one day, in both directions: a live gate killed because
// the slot read FREE, and a verdict nearly reported from a run whose tree had been edited under it.
//
// LIVENESS IS AN FLOCK HELD FOR THE WHOLE RUN, never a staleness heuristic. A pid plus
// /proc/<pid>/stat field 22 (starttime, to defeat pid recycling) was the alternative, and it is
// strictly worse: a bash trap cannot catch SIGKILL, and SIGKILL is a DESIGNED-FOR case here —
// an out-of-memory killer may be active system-wide and a host build wrapper may set `choom -n 800` so builds volunteer to die first
// under pressure, which makes a 12-minute gradle run the intended victim. An flock makes staleness
// INEXPRESSIBLE instead of detectable: the kernel drops it on exit, SIGKILL, OOM-kill and reboot.
// Proven in that order, control first, so the FREEs are not vacuous:
//     no holder -> FREE     holder alive -> HELD     after kill -9 -> FREE
//
// ORDER IS LOAD-BEARING, AND NOT THE ORDER THIS WAS DESIGNED WITH. The design said: write the
// metadata atomically (temp + rename), THEN open and lock. That is wrong, and building it is what
// showed why — a rename onto the final path replaces the INODE, so a second run starting while a
// first holds the lock would orphan the holder's lock, acquire the new inode, and both would believe
// they held it. The one thing the sentinel exists to prevent. So: open the stable path, lock it,
// and only then write the metadata into the locked fd. No rename, ever.
//
// THE CONTENTS ARE FOR HUMANS. Liveness is the lock; the fields exist so a peer that finds the file
// HELD can say what it is waiting on. `head_at_start`, never `sha`: the verdict covers the WORKTREE,
// and the gate checks `git status` precisely because worktree and HEAD can differ, so a field named
// `sha` would invite the inference the gate exists to refuse.
//
// IT LIVES OUTSIDE THE WORKTREE. A sentinel inside the tree dirties it, and an empty `git status` is
// the gate of record's own precondition — a marker that fails the check it exists to protect.
// $XDG_RUNTIME_DIR is tmpfs and clears on reboot, which matches the lock's own lifetime. It gets
// splice's OWN directory rather than a host build wrapper's: borrowing another component's runtime directory
// couples this to a layout we do not control.
import { closeSync, ftruncateSync, mkdirSync, openSync, readFileSync, writeSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { libcFlock } from "./flock.ts";
import { isErrno, recordHandledError } from "./handled-error.ts";

const LOCK_EX = 2;
const LOCK_NB = 4;

// flock.ts's loader, not a dlopen of `libc.so.6` here: that name exists only on glibc, so the gate could not start on
// macOS at all (a macOS clone once pushed with no gate).
const libc = { flock: (fd: number, op: number): number => libcFlock()(fd, op) };

const UNKNOWN_RUN: OpenRun = { headAtStart: "unknown", start: "unknown", pid: 0 };

export interface OpenRun {
  readonly headAtStart: string;
  readonly start: string;
  readonly pid: number;
}

/** `SPLICE_GATE_SENTINEL` exists so the tests can point at a scratch path; a test that locked the
 *  real one would block the machine's next gate for the length of the suite.
 *
 *  ONE SENTINEL PER TREE. A verdict covers the tree it runs in, so [tree] names it: the local gate's build tree, the
 *  pre-push build tree, or a CI runner's checkout. With one sentinel for every tree, a local gate in its own tree made
 *  every push refuse for the gate's whole run (a push behind a gate in .git/splice-prepush/gate), though
 *  the two verdicts read different trees. No [tree] is the shared checkout's own name, kept for the probe. */
export function sentinelPath(tree?: string): string {
  const override = process.env.SPLICE_GATE_SENTINEL;
  if (override) return override;
  const runtime = process.env.XDG_RUNTIME_DIR ?? join(process.env.HOME ?? "/tmp", ".cache");
  if (tree === undefined) return join(runtime, "splice", "gate-run.lock");
  const key = new Bun.CryptoHasher("sha256").update(resolve(tree)).digest("hex").slice(0, 12);
  return join(runtime, "splice", `gate-run-${key}.lock`);
}

/** Held for the life of the process, deliberately never closed: releasing IS dying. */
let held: number | undefined;

/**
 * Take the sentinel. Returns null on success — the caller now holds it until the process ends by any
 * means. Returns the OPEN RUN when another gate already holds it, so the caller can name what it is
 * refusing to run beside.
 */
export function acquireRunSentinel(headAtStart: string, tree?: string): OpenRun | null {
  const path = sentinelPath(tree);
  mkdirSync(dirname(path), { recursive: true });
  const fd = openSync(path, "a+");
  if (libc.flock(fd, LOCK_EX | LOCK_NB) !== 0) {
    const open = readOpenRun(path);
    closeSync(fd);
    return open ?? UNKNOWN_RUN;
  }
  // TRUNCATE AFTER THE LOCK, BEFORE THE WRITE. `a+` is the only safe OPEN mode — `w+` would truncate
  // a live holder's metadata before we know whether we get the lock — but it sets O_APPEND, and on
  // Linux a positional write on an O_APPEND fd IGNORES the offset and appends anyway (pwrite(2),
  // BUGS; contrary to POSIX). So the offset-0 write this replaced appended a record instead of
  // overwriting one, records accumulated for the life of the file, and readOpenRun's non-global
  // .match() returned the OLDEST — every HELD report naming the first run since boot, because tmpfs
  // clears only on reboot. Safe by the same argument that fixed the ordering: no rename, no new
  // inode, and any reader that matters takes the lock first.
  ftruncateSync(fd, 0);
  writeSync(fd, `head_at_start=${headAtStart}\nstart=${new Date().toISOString()}\npid=${process.pid}\n`);
  held = fd;
  return null;
}

/** What a peer asks. null means no verdict is open over this tree. */
export function probeRunSentinel(tree?: string): OpenRun | null {
  const path = sentinelPath(tree);
  mkdirSync(dirname(path), { recursive: true });
  const fd = openSync(path, "a+");
  const free = libc.flock(fd, LOCK_EX | LOCK_NB) === 0;
  // LIVENESS IS THE LOCK, NEVER THE CONTENTS. With readOpenRun now able to return null, a bare
  // `free ? null : readOpenRun(path)` would return null while the file is HELD-but-unreadable, and a
  // caller reads null as FREE — turning a metadata lie into a liveness lie, which is the one thing
  // this file may not do. Coalescing here keeps exit 0/1 answering the flock alone.
  const open = free ? null : (readOpenRun(path) ?? UNKNOWN_RUN);
  closeSync(fd); // closing releases the probe's own lock; the holder's is untouched
  return open;
}

function readOpenRun(path: string): OpenRun | null {
  let text: string;
  try {
    text = readFileSync(path, "utf8");
  } catch (err) {
    if (!isErrno(err, "ENOENT")) recordHandledError("sentinel.readOpenRun", err);
    return null;
  }
  const field = (name: string): string => text.match(new RegExp(`^${name}=(.*)$`, "m"))?.[1]?.trim() ?? "";
  // Without this the fallbacks below are DEAD CODE: this returns null only when readFileSync throws,
  // which cannot happen on a path just opened successfully. An empty or malformed file matched no
  // field, every field fell through to "", and the caller got a non-null record reading `pid 0`
  // instead of an honest "unknown" — true today for any partially-written sentinel, and true for the
  // microsecond window the ftruncate above opens.
  if (field("head_at_start") === "") return null;
  const pid = Number.parseInt(field("pid"), 10);
  return { headAtStart: field("head_at_start"), start: field("start"), pid: Number.isNaN(pid) ? 0 : pid };
}

export function describeOpenRun(open: OpenRun): string {
  // pid 0 is the ABSENCE of a pid, never a process — rendering it literally is the same misreport
  // the "unknown" fields exist to prevent, and it is the one field a reader is most likely to go
  // check against /proc, where an arbitrary old number can match a recycled, unrelated process.
  const pid = open.pid === 0 ? "unknown" : String(open.pid);
  return `pid ${pid}, started ${open.start}, HEAD at start ${open.headAtStart}`;
}

/** Test seam only: drop the lock inside one process so an arm can prove both states. */
export function releaseForTests(): void {
  if (held !== undefined) closeSync(held);
  held = undefined;
}
