// What install.sh does to the live install and the release folders when it cannot finish. The release state is the live
// jar and launcher, the folders under releases/ that each hold one build, and the two links `current` and `previous`
// that name them. An install that stops anywhere, even after the live jar was replaced, puts every one of them back as it
// was: no link names a folder that is not whole, no folder it created or replaced is left, and the live jar is again
// the file or the link it was. Each test makes one step fail, then compares the whole share folder with what it was.
import { afterAll, describe, expect, test } from "bun:test";
import { existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, readlinkSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import {
  type Box, type Run, exe, failNth, failOnce, flatInstall, install, intercept, jarBytes, releasedInstall, removeSandboxes, sandbox, shimBytes,
  start, tree, until,
} from "./install-fixture.ts";

afterAll(removeSandboxes);

const slots = (box: Box) =>
  readdirSync(join(box.share, "releases")).filter((name) => !name.startsWith(".upgrade")).sort();

// The MCP hub ships for Linux x86_64 only; install.sh looks for its pair nowhere else.
const noHub = process.platform !== "linux" || process.arch !== "x64";
const HUB = ["splice-mcp-holder", "splice-mcp-front"];

/** The hub's two programs in [dir], as an install or a candidate holds them. */
function hubPair(dir: string, label: string) {
  for (const name of HUB) writeFileSync(join(dir, name), `${label} ${name}`);
}

/** A hub front that systemd says is running. Returns the file where each reload it is asked for writes the release
 *  that `current` names at that moment. */
function runningFront(box: Box): string {
  const reloads = join(box.dir, "reloads");
  exe(join(box.bin, "systemctl"), `#!/usr/bin/env bash
case "$*" in
  "--user is-active --quiet splice-mcp-front.service") exit 0 ;;
  "--user reload splice-mcp-front.service")
    { readlink "$SPLICE_SHARE_DIR/releases/current" 2>/dev/null || echo none; } >> ${JSON.stringify(reloads)} ;;
esac
`);
  return reloads;
}

describe("install.sh puts the previous installation back whole when it cannot record the new one", () => {
  test("a launcher that cannot be copied into the new release's folder leaves a flat install exactly as it was", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    // The first folder built is the old build's (it becomes previous); the second is the new release's.
    failNth(box, "cp", "*/.staging-install.*/splice-launch", 2);

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("could not record the new release");
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
  });

  test("a folder for the old build that cannot be built leaves a flat install exactly as it was", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    failNth(box, "cp", "*/.staging-install.*/splice-launch", 1);

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("could not record the previous release 9.8.0");
    expect(tree(box.share)).toEqual(before);
  });

  test("a current link that cannot be written, after both folders and previous were, is put back with them", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("could not select the new release");
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
    // The live jar is again the link into its release folder, not a copy of what that link pointed at.
    expect(readlinkSync(join(box.share, "splice.jar"))).toBe(join("releases", "9.8.0", "splice.jar"));
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.7.0");
  });

  test("a rebuilt release keeps the folder it replaced, and gives it back when the install fails", async () => {
    const box = sandbox();
    // 9.9.9 is installed and its folder is current; the candidate is a different build of the same release.
    releasedInstall(box, "9.9.9");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "old"));
    expect(slots(box)).toEqual(["current", "9.9.9"].sort());
  });

  test("a previous link that cannot be written for the rebuilt release's saved build puts everything back", async () => {
    const box = sandbox();
    releasedInstall(box, "9.9.9");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/previous");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("could not select the previous build for rollback");
    expect(tree(box.share)).toEqual(before);
  });

  test("an install that is terminated while it flips the links restores the install before it exits", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const before = tree(box.share);
    // The fake ln stops the installer the way a Ctrl-C or a closed terminal would, between the links.
    const once = JSON.stringify(join(box.dir, "terminated"));
    intercept(
      box,
      "ln",
      `case "\${@: -1}" in */releases/current) if [ ! -e ${once} ]; then : > ${once}; kill -TERM \$PPID; sleep 1; exit 1; fi ;; esac`,
    );

    const r = await install(box);

    expect(r.code).not.toBe(0);
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
  });

  test("an install that is terminated while it puts a failed install back finishes the put-back", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");
    // The put-back of the failed install is under way when the signal comes: the fake mv sends it as the previous jar,
    // of which the backup is the only copy, is about to go back.
    const once = JSON.stringify(join(box.dir, "terminated"));
    intercept(
      box,
      "mv",
      `case "$2" in */.splice.jar.backup.*) if [ ! -e ${once} ]; then : > ${once}; kill -TERM \$PPID; sleep 1; fi ;; esac`,
    );

    const r = await install(box);

    expect(existsSync(join(box.dir, "terminated"))).toBe(true);
    expect(r.code).toBe(1);
    expect(r.out).toContain("could not select the new release; previous installation restored");
    expect(tree(box.share)).toEqual(before);
  });

  for (const signal of ["SIGTERM", "SIGHUP"] as const) {
    test(`an install that gets ${signal} right after it replaced the live jar puts the install back before it exits`, async () => {
      const box = sandbox();
      releasedInstall(box, "9.8.0", "9.7.0");
      const before = tree(box.share);
      const started = join(box.dir, "init-started");
      const gate = join(box.dir, "init-gate");
      const run = start(box, { FAKE_INIT_STARTED: started, FAKE_INIT_GATE: gate });
      let r: Run;
      try {
        await until(started);
        expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));

        run.proc.kill(signal);
        // It exits on the signal, with its child (the fake jar, still waiting at the gate) not yet finished.
        await run.proc.exited;
      } finally {
        // Whatever failed above, the fake jar is let through its gate and the installer is gone before the sandbox is.
        writeFileSync(gate, "");
        r = await run.done;
      }

      expect(r.code).not.toBe(0);
      expect(r.out).toContain("previous installation restored");
      expect(tree(box.share)).toEqual(before);
      expect(readlinkSync(join(box.share, "splice.jar"))).toBe(join("releases", "9.8.0", "splice.jar"));
    });
  }

  test("a live jar that links to a file outside the share is that link again, and the file is untouched", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const outside = join(box.dir, "outside.jar");
    writeFileSync(outside, jarBytes("9.8.0", "old"));
    rmSync(join(box.share, "splice.jar"));
    symlinkSync(outside, join(box.share, "splice.jar"));
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
    expect(readlinkSync(join(box.share, "splice.jar"))).toBe(outside);
    expect(readFileSync(outside, "utf8")).toBe(jarBytes("9.8.0", "old"));
  });

  test.skipIf(noHub)(
    "a partial hub pair move failure followed by a later failure still restores both previous hub binaries",
    async () => {
      const box = sandbox();
      flatInstall(box, "9.8.0");
      hubPair(box.share, "previous");
      hubPair(box.candidate.dir, "new");
      const before = tree(box.share);
      failOnce(box, "mv", "*/splice-mcp-front");
      failOnce(box, "ln", "*/releases/current");

      const r = await install(box);

      expect(r.code).toBe(1);
      expect(r.out).toContain("previous installation restored");
      expect(tree(box.share)).toEqual(before);
    },
  );

  test.skipIf(noHub)("a jar that ships no hub pair retires the installed pair, and a failed install gives it back", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    hubPair(box.share, "previous");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const failed = await install(box);

    expect(failed.code).toBe(1);
    expect(failed.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);

    const landed = await install(box);

    expect(landed.code, landed.out).toBe(0);
    expect(HUB.filter((name) => existsSync(join(box.share, name)))).toEqual([]);
  });

  test.skipIf(noHub)("a running hub front is not reloaded by an install that is then put back", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    hubPair(box.share, "previous");
    hubPair(box.candidate.dir, "new");
    const reloads = runningFront(box);
    failOnce(box, "ln", "*/releases/current");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("previous installation restored");
    expect(existsSync(reloads)).toBe(false);
  });

  test("a share path containing a pipe character never deletes a sibling matching its prefix during recut or rollback", async () => {
    const box = sandbox();
    const canary = join(box.dir, "prefix");
    mkdirSync(canary);
    writeFileSync(join(canary, "keep.txt"), "untouched");
    const pipeShare = join(box.dir, "prefix|with space");
    mkdirSync(pipeShare);
    box.share = pipeShare;
    box.env.SPLICE_SHARE_DIR = pipeShare;
    releasedInstall(box, "9.9.9");
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const failed = await install(box);

    expect(failed.code).toBe(1);
    expect(failed.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
    expect(readFileSync(join(canary, "keep.txt"), "utf8")).toBe("untouched");

    const landed = await install(box);

    expect(landed.code, landed.out).toBe(0);
    expect(readFileSync(join(canary, "keep.txt"), "utf8")).toBe("untouched");
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readlinkSync(join(box.share, "releases", "previous"))).toMatch(/^9\.9\.9\+rollback\./);
    expect(slots(box).filter((name) => name.startsWith("."))).toEqual([]);
  });

  test("a signal right after moving the replaced slot aside restores the original slot and live install", async () => {
    const box = sandbox();
    releasedInstall(box, "9.9.9");
    const before = tree(box.share);
    const once = JSON.stringify(join(box.dir, "sig-after-aside"));
    const realMv = Bun.which("mv")!;
    intercept(
      box,
      "mv",
      `case "\${@: -1}" in */.displaced-install.*) if [ ! -e ${once} ]; then : > ${once}; ${JSON.stringify(realMv)} "$@"; kill -TERM \$PPID; sleep 1; exit 1; fi ;; esac`,
    );

    const r = await install(box);

    expect(r.code).not.toBe(0);
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "old"));
  });

  test("a signal during settlement after current is selected keeps the committed installation intact", async () => {
    const box = sandbox();
    releasedInstall(box, "9.9.9");
    const once = JSON.stringify(join(box.dir, "sig-during-settle"));
    intercept(
      box,
      "rm",
      `for arg in "$@"; do case "$arg" in */.displaced-install.*) if [ ! -e ${once} ]; then : > ${once}; kill -TERM \$PPID; sleep 1; exit 1; fi ;; esac; done`,
    );

    const r = await install(box);

    expect(r.code).not.toBe(0);
    expect(r.out).not.toContain("previous installation restored");
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
  });
});

describe("install.sh records the release when nothing fails", () => {
  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("a fresh install makes one whole folder current and leaves nothing else", async () => {
    const box = sandbox();

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
    expect(existsSync(join(box.share, "releases", "previous"))).toBe(false);
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice-launch"), "utf8")).toBe(shimBytes("9.9.9", "new"));
    expect(slots(box)).toEqual(["current", "9.9.9"].sort());
    expect(existsSync(join(box.share, "managed-install"))).toBe(true);
    expect(r.out).toContain("claude-splice");
    expect(r.out).toContain("leaving your default claude,");
    expect(r.out).toContain("personal skills untouched.");
    // This fixture models a release without setup --next. Do not guess at its configuration.
    expect(r.out).toContain("splice doctor");
  });

  test("over a flat install, the old build becomes previous in a folder of its own", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.8.0");
    expect(readFileSync(join(box.share, "releases", "9.8.0", "splice.jar"), "utf8")).toBe(jarBytes("9.8.0", "old"));
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
  });

  test("a flat install with no launcher is no rollback target, and the install lands without a previous", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    rmSync(join(box.share, "splice-launch"));

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(r.out).toContain("has no launcher, so it is no rollback target");
    expect(slots(box)).toEqual(["9.9.9", "current"]);
  });

  test.skipIf(noHub)("a running hub front is reloaded once, after the new release is current", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    hubPair(box.share, "previous");
    hubPair(box.candidate.dir, "new");
    const reloads = runningFront(box);

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(readFileSync(reloads, "utf8")).toBe("9.9.9\n");
  });

  test("over a released install, the release that was current becomes previous and the older one is pruned", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.8.0");
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
    expect(slots(box)).toEqual(["9.8.0", "9.9.9", "current", "previous"]);
  });

  test("repeated rebuilt releases prune older rollback slots and keep only current and previous", async () => {
    const box = sandbox();
    releasedInstall(box, "9.9.9", "9.8.0");
    // Stale rollback and staging debris left by earlier runs should be pruned once the new build commits.
    mkdirSync(join(box.share, "releases", "9.9.9+rollback.OLD00001"));
    writeFileSync(join(box.share, "releases", "9.9.9+rollback.OLD00001", "splice.jar"), jarBytes("9.9.9", "ancient"));
    mkdirSync(join(box.share, "releases", ".staging-install.STALE001"));
    mkdirSync(join(box.share, "releases", ".displaced-install.999999"));
    // A live PID staging folder belongs to a running process and must be left alone.
    const liveStaging = `.staging-${process.pid}`;
    mkdirSync(join(box.share, "releases", liveStaging));

    const first = await install(box);
    expect(first.code, first.out).toBe(0);
    const firstPrev = readlinkSync(join(box.share, "releases", "previous"));
    expect(firstPrev).toMatch(/^9\.9\.9\+rollback\./);
    expect(slots(box)).toEqual([liveStaging, "9.9.9", firstPrev, "current", "previous"].sort());

    // Rebuilding again replaces previous and prunes the first rollback slot.
    writeFileSync(box.candidate.jar, jarBytes("9.9.9", "newer"));
    const second = await install(box);
    expect(second.code, second.out).toBe(0);
    const secondPrev = readlinkSync(join(box.share, "releases", "previous"));
    expect(secondPrev).toMatch(/^9\.9\.9\+rollback\./);
    expect(secondPrev).not.toBe(firstPrev);
    expect(readFileSync(join(box.share, "releases", secondPrev, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "newer"));
    expect(slots(box)).toEqual([liveStaging, "9.9.9", secondPrev, "current", "previous"].sort());
  });

  test("a failed install never prunes older releases before commit", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    mkdirSync(join(box.share, "releases", "9.6.0"));
    writeFileSync(join(box.share, "releases", "9.6.0", "splice.jar"), jarBytes("9.6.0", "older"));
    const before = tree(box.share);
    failOnce(box, "ln", "*/releases/current");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("previous installation restored");
    expect(tree(box.share)).toEqual(before);
  });

  test("a previous that is a real folder is said and left alone, and the install still lands", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    mkdirSync(join(box.share, "releases", "previous"));
    writeFileSync(join(box.share, "releases", "previous", "mine"), "keep");

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(r.out).toContain("something else is in its way");
    expect(readFileSync(join(box.share, "releases", "previous", "mine"), "utf8")).toBe("keep");
    expect(lstatSync(join(box.share, "releases", "previous")).isDirectory()).toBe(true);
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
  });

  test("a current link that names no whole folder does not become previous", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    // 9.8.0's folder lost its jar: it is no rollback target.
    rmSync(join(box.share, "releases", "9.8.0", "splice.jar"));

    const r = await install(box);

    expect(r.code, r.out).toBe(0);
    expect(r.out).toContain("names no complete release");
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.7.0");
  });
});
