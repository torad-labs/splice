// install.sh's install boot canary (safety audit phase 1): the candidate jar boots in isolation before anything
// live is replaced. A candidate that cannot boot or become healthy is refused with its message, and the live
// install, release slots and commands stay exactly as they were.
import { afterAll, describe, expect, test } from "bun:test";
import { existsSync, readFileSync, readlinkSync } from "node:fs";
import { join } from "node:path";
import { install, jarBytes, releasedInstall, removeSandboxes, sandbox, tree } from "./install-fixture.ts";

afterAll(removeSandboxes);

describe("install.sh refuses a candidate that fails its isolated boot check", () => {
  test("a failed boot prints the jar's reason and nothing was installed", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    const before = tree(box.share);
    const binBefore = existsSync(box.binDir) ? tree(box.binDir) : {};

    const r = await install(box, {
      FAKE_BOOT_EXIT: "1",
      FAKE_BOOT_SAID: "splice: the candidate jar failed its isolated boot check: exited with status 7",
    });

    expect(r.code).toBe(1);
    expect(r.out).toContain("splice: the candidate jar failed its isolated boot check: exited with status 7");
    expect(r.out).toContain("splice: nothing was installed");
    expect(tree(box.share)).toEqual(before);
    expect(existsSync(box.binDir) ? tree(box.binDir) : {}).toEqual(binBefore);
  });

  test("a topology refusal prints its findings and nothing was installed", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    const before = tree(box.share);
    const binBefore = existsSync(box.binDir) ? tree(box.binDir) : {};

    const r = await install(box, {
      FAKE_BOOT_EXIT: "3",
      FAKE_BOOT_SAID: "splice: splice.toml refuses boot:\n  heads.demo.provider: no such provider",
    });

    expect(r.code).toBe(4);
    expect(r.out).toContain("bash <(curl");
    expect(r.out).not.toContain("opened the fix session");
    expect(r.out).toContain("heads.demo.provider: no such provider");
    expect(r.out).toContain("splice: nothing was installed");
    expect(tree(box.share)).toEqual(before);
    expect(existsSync(box.binDir) ? tree(box.binDir) : {}).toEqual(binBefore);
  });

  for (const repair of [true, false]) {
    test(`repair runs once in the terminal, then the check ${repair ? "passes" : "still fails"}`, async () => {
      const box = sandbox();
      let output = "";
      let answered = false;
      const proc = Bun.spawn([process.env.INSTALL_TEST_BASH ?? "bash", box.installer], {
        cwd: box.dir,
        env: { ...box.env, FAKE_BOOT_EXIT: "3", FAKE_BOOT_SAID: "bad config", FAKE_BOOT_REPAIR: repair ? "1" : "0" },
        terminal: { data(terminal, data) {
          output += Buffer.from(data).toString();
          if (!answered && output.includes("backed up first. [Y/n] ")) {
            answered = true;
            terminal.write("y\n");
          }
        } },
      });
      try {
        expect(await proc.exited, output).toBe(repair ? 0 : 1);
        expect(output.match(/opened the fix session/g)?.length).toBe(1);
        expect(existsSync(join(box.share, "splice.jar"))).toBe(repair);
      } finally { proc.terminal?.close(); }
    });
  }

  test("a partial start tells a piped installer what is off and goes on", async () => {
    const box = sandbox();
    const r = await install(box, { FAKE_BOOT_SAID: "splice: off: providers.work" });
    expect(r.code, r.out).toBe(0);
    expect(r.out).toContain("splice: off: providers.work");
    expect(r.out).not.toContain("opened the fix session");
  });

  test("a jar from before check-boot exits 2 and installs as before", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");

    const r = await install(box, { FAKE_BOOT_EXIT: "2" });

    expect(r.code, r.out).toBe(0);
    expect(readlinkSync(join(box.share, "releases", "current"))).toBe("9.9.9");
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.8.0");
  });

  test("a passing candidate replaces the live pair and keeps the prior release as previous", async () => {
    const box = sandbox();
    releasedInstall(box, "9.8.0");

    const r = await install(box, { FAKE_BOOT_EXIT: "0" });

    expect(r.code, r.out).toBe(0);
    expect(readFileSync(join(box.share, "releases", "9.9.9", "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
    expect(readlinkSync(join(box.share, "releases", "previous"))).toBe("9.8.0");
  });

  test("the class archive a boot check records stays beside its own jar, live and in its release", async () => {
    const box = sandbox();
    const live = join(box.share, "splice.jsa");
    const slot = join(box.share, "releases", "9.9.9", "splice.jsa");

    const first = await install(box, { FAKE_ARCHIVE: "first build" });
    expect(first.code, first.out).toBe(0);
    expect(readFileSync(live, "utf8")).toBe("first build");
    expect(readFileSync(slot, "utf8")).toBe("first build");

    const refused = await install(box, { FAKE_ARCHIVE: "refused build", FAKE_BOOT_EXIT: "1" });
    expect(refused.code).toBe(1);
    expect(readFileSync(live, "utf8")).toBe("first build");
    expect(Object.keys(tree(box.share)).filter((path) => path.endsWith(".jsa")).length).toBe(2);

    // A build that records none must not start on the archive of the jar it replaced.
    const none = await install(box);
    expect(none.code, none.out).toBe(0);
    expect(existsSync(live)).toBe(false);
    expect(existsSync(slot)).toBe(false);
  });
});

test("a name awaiting a choice keeps the installed jar, while an install failure rolls back", async () => {
  for (const code of ["4", "1"]) {
    const box = sandbox();
    releasedInstall(box, "9.8.0");
    const before = readFileSync(join(box.share, "splice.jar"));
    const result = await install(box, { FAKE_INSTALL_EXIT: code });
    expect(result.code).toBe(code === "4" ? 0 : 1);
    expect(readFileSync(join(box.share, "splice.jar")).equals(before)).toBe(code === "1");
  }
});
