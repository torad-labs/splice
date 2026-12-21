// install.sh and `splice upgrade` write the same live jar, launcher and release links, so they take one lock:
// releases/.upgrade.lock, a POSIX record lock, which is what Java's FileChannel.tryLock takes (UpgradeLock.kt) and what a
// small perl process takes for the installer. These tests hold the lock from outside, as a running upgrade would, and
// check what the installer does: it refuses before it changes anything, it waits for nobody, and the lock is free again
// when the installer is gone, however it went.
//
// A Java holder needs a JDK (the single-file launcher), so the tests that hold the lock the way an upgrade does skip
// where there is none; the tests of two installers and of the helper's own failure never skip.
import { afterAll, describe, expect, test } from "bun:test";
import { mkdtempSync, readFileSync, readlinkSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  type Box, exe, failOnce, flatInstall, install, jarBytes, releasedInstall, removeSandboxes, sandbox, start, tree, until,
} from "./install-fixture.ts";

afterAll(() => {
  removeSandboxes();
  rmSync(holderDir, { recursive: true, force: true });
});

const holderDir = mkdtempSync(join(tmpdir(), "install-lock-holder-"));
const HOLDER = join(holderDir, "Hold.java");
writeFileSync(
  HOLDER,
  `import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public class Hold {
    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[0]);
        Files.createDirectories(path.getParent());
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            System.out.println(lock == null ? "BUSY" : "LOCKED");
            System.out.flush();
            if (lock != null) System.in.read();
        }
    }
}
`,
);
const haveJdk = Boolean(Bun.which("java") && Bun.which("javac"));

/** Holds [lockFile] as `splice upgrade` does, until [release] is called. */
async function holdAsUpgrade(lockFile: string) {
  const proc = Bun.spawn(["java", HOLDER, lockFile], { stdin: "pipe", stdout: "pipe", stderr: "inherit" });
  const said = new TextDecoder().decode((await proc.stdout.getReader().read()).value);
  expect(said.trim()).toBe("LOCKED");
  return {
    release: async () => {
      proc.stdin.end();
      await proc.exited;
    },
  };
}

const lockFile = (box: Box) => join(box.share, "releases", ".upgrade.lock");
const REFUSED = "another splice install or upgrade is running";

describe("install.sh and a running upgrade", () => {
  test.skipIf(!haveJdk)("an install is refused, touching nothing, while an upgrade holds the lock, and lands once it lets go", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const before = tree(box.share);
    const upgrade = await holdAsUpgrade(lockFile(box));
    try {
      const refused = await install(box);

      expect(refused.code).toBe(1);
      expect(refused.out).toContain(REFUSED);
      expect(tree(box.share)).toEqual(before);
    } finally {
      await upgrade.release();
    }

    const landed = await install(box);

    expect(landed.code, landed.out).toBe(0);
    expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
  });

  test.skipIf(!haveJdk)("an upgrade is refused while an installer holds the lock", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const installer = await installerHeldMidway(box);
    try {
      // What UpgradeLock does: FileChannel.tryLock on the same file, answered by null.
      const attempt = Bun.spawn(["java", HOLDER, lockFile(box)], { stdin: "ignore", stdout: "pipe", stderr: "inherit" });
      expect((await new Response(attempt.stdout).text()).trim()).toBe("BUSY");
      await attempt.exited;
    } finally {
      installer.open();
    }
    const finished = await installer.done;
    expect(finished.code, finished.out).toBe(0);
  });
});

/** An installer held at `init`, after the live jar was replaced and before the links are written. */
async function installerHeldMidway(box: Box, env: Record<string, string> = {}) {
  const started = join(box.dir, "init-started");
  const gate = join(box.dir, "init-gate");
  const run = start(box, { ...env, FAKE_INIT_STARTED: started, FAKE_INIT_GATE: gate });
  await until(started);
  return { ...run, open: () => writeFileSync(gate, "") };
}

describe("two installers", () => {
  test("the second is refused while the first is midway, and neither disturbs the other", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const first = await installerHeldMidway(box);
    try {
      const second = await install(box);

      expect(second.code).toBe(1);
      expect(second.out).toContain(REFUSED);
      // The first one's work is as it left it: its jar is live, and the second changed no link.
      expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
      expect(tree(box.share)["releases/current"]).toBe("-> 9.8.0");
    } finally {
      first.open();
    }
    const finished = await first.done;
    expect(finished.code, finished.out).toBe(0);
    expect(tree(box.share)["releases/current"]).toBe("-> 9.9.9");
    expect(tree(box.share)["releases/previous"]).toBe("-> 9.8.0");

    const again = await install(box);

    expect(again.code, again.out).toBe(0);
  });

  test("the lock goes with an installer that is killed, and the next one is not refused for it", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const first = await installerHeldMidway(box);
    first.proc.kill("SIGKILL");
    first.open(); // lets the orphaned fake java leave, which holds the installer's pipes until it does
    await first.done;
    // The helper sees its parent gone within a moment; a deadline, not a guess at how long.
    const deadline = Date.now() + 15000;
    let next = await install(box);
    while (next.out.includes(REFUSED) && Date.now() < deadline) {
      await Bun.sleep(100);
      next = await install(box);
    }

    expect(next.out).not.toContain(REFUSED);
    expect(next.code, next.out).toBe(0);
  });

  test("an install that failed lets go of the lock", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    failOnce(box, "ln", "*/releases/current");

    const failed = await install(box);
    const after = await install(box);

    expect(failed.code).toBe(1);
    expect(after.out).not.toContain(REFUSED);
    expect(after.code, after.out).toBe(0);
  });

  test("a busy installer leaves the launcher Java link untouched, and a failed install restores it", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const origJava = join(box.bin, "java");
    const altJava = join(box.dir, "alt-java");
    exe(altJava, readFileSync(origJava, "utf8"));
    symlinkSync(origJava, join(box.share, "java"));

    const first = await installerHeldMidway(box, { SPLICE_JAVA: origJava });
    try {
      const busy = await install(box, { SPLICE_JAVA: altJava });

      expect(busy.code).toBe(1);
      expect(busy.out).toContain(REFUSED);
      expect(readlinkSync(join(box.share, "java"))).toBe(origJava);
    } finally {
      first.open();
    }
    const finished = await first.done;
    expect(finished.code, finished.out).toBe(0);

    // After the lock is free, a failing install that repoints the Java link restores the original link on rollback.
    failOnce(box, "ln", "*/releases/current");
    const failed = await install(box, { SPLICE_JAVA: altJava });

    expect(failed.code).toBe(1);
    expect(readlinkSync(join(box.share, "java"))).toBe(origJava);
  });

  test("the shared lock stays held through required seatd preparation and releases once it finishes", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0", "9.7.0");
    const started = join(box.dir, "seatd-started");
    const gate = join(box.dir, "seatd-gate");
    const first = start(box, { FAKE_SEATD_STARTED: started, FAKE_SEATD_GATE: gate });
    await until(started);
    try {
      const competing = await install(box);
      expect(competing.code).toBe(1);
      expect(competing.out).toContain(REFUSED);

      if (haveJdk) {
        const attempt = Bun.spawn(["java", HOLDER, lockFile(box)], { stdin: "ignore", stdout: "pipe", stderr: "inherit" });
        expect((await new Response(attempt.stdout).text()).trim()).toBe("BUSY");
        await attempt.exited;
      }
    } finally {
      writeFileSync(gate, "");
    }
    const finished = await first.done;
    expect(finished.code, finished.out).toBe(0);

    const after = await install(box);
    expect(after.out).not.toContain(REFUSED);
    expect(after.code, after.out).toBe(0);
  });
});

describe("a machine whose perl cannot take the lock", () => {
  test("no perl is said before anything is downloaded or changed", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    rmSync(join(box.bin, "perl"));

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("perl");
    expect(tree(box.share)).toEqual(before);
  });

  test("a perl that says the platform is unsupported stops the install before it changes anything", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    rmSync(join(box.bin, "perl"));
    exe(join(box.bin, "perl"), "#!/usr/bin/env bash\necho unsupported\n");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("cannot take the lock");
    expect(tree(box.share)).toEqual(before);
  });

  test("a perl that fails without a word stops the install before it changes anything", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    rmSync(join(box.bin, "perl"));
    exe(join(box.bin, "perl"), "#!/usr/bin/env bash\nexit 1\n");

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain("could not take the install lock");
    expect(tree(box.share)).toEqual(before);
  });
});
