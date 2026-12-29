// `gate run` is the ONE entry to the gate of record. A slot phase ended by a signal cancels the run; the CLI refuses
// arguments it does not know.
import { afterAll, describe, expect, test } from "bun:test";
import { existsSync, rmSync } from "node:fs";
import { join } from "node:path";
import { cancelledBySignal } from "../src/commands/run.ts";
import { layout } from "../src/lib/repo.ts";
import { commit, gateCheckout, put } from "./gate-checkout.ts";

const { repoRoot } = layout();
const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

describe("gate run", () => {
  // #170 review: a slot phase ended by `kill <gate pid>` returned 143 and the runner walked on into
  // the OSS readiness scripts, which launch more gradle builds — a cancellation that resumed work.
  test("a signalled slot phase cancels the run; a red or refused one is a verdict", () => {
    expect(cancelledBySignal(143), "SIGTERM").toBe(true);
    expect(cancelledBySignal(130), "SIGINT").toBe(true);
    expect(cancelledBySignal(129), "SIGHUP").toBe(true);
    expect(cancelledBySignal(1), "BUILD FAILED is a verdict the post-slot phase still follows").toBe(false);
    expect(cancelledBySignal(2), "the slot's no-tasks refusal").toBe(false);
    expect(cancelledBySignal(75), "the slot timeout").toBe(false);
    expect(cancelledBySignal(0)).toBe(false);
  });

  test("a pull request's gate that is stopped ends its direct legs before it gives the tree up", async () => {
    const dir = gateCheckout({
      "settings.gradle.kts": 'include(":core")\nproject(":core").projectDir = file("core")\n',
      "gradle/module-law.txt": ":core ->\n",
      "core/build.gradle.kts": "// a module with nothing to build\n",
      "tools/gate/config/ladder.json": JSON.stringify({ legs: [{ task: "reads", inputs: ["core/**"], why: "It reads the tree.", command: ["sh", "leg.sh"] }] }),
      // It ends by itself after ten seconds, so a gate that forgets it leaves nothing behind for long.
      "leg.sh": "trap 'touch leg-ended; exit 143' TERM\ntouch leg-started\ni=0\nwhile [ $i -lt 200 ]; do sleep 0.05; i=$((i+1)); done\n",
      gradlew: "#!/bin/sh\ntouch gradle-started\nexec sleep 30\n",
      "jdk/bin/java": "#!/bin/sh\necho 'openjdk version \"21.0.1\"' >&2\n",
      "jdk/bin/javac": "#!/bin/sh\n",
    });
    folders.push(dir);
    const base = commit(dir);
    put(dir, { "core/src/main/kotlin/A.kt": "class A\n" });
    commit(dir);
    const gate = Bun.spawn([process.execPath, join(dir, "tools/gate/index.ts"), "run", "--since", base], {
      cwd: dir, env: { PATH: "/usr/bin:/bin", HOME: dir, CI: "1", JAVA_HOME: join(dir, "jdk") }, stdio: ["ignore", "ignore", "ignore"],
    });
    try {
      const running = () => ["leg-started", "gradle-started"].every((file) => existsSync(join(dir, file)));
      for (const deadline = Date.now() + 15_000; !running() && Date.now() < deadline; ) await Bun.sleep(20);
      expect(running(), "the leg and gradle run side by side").toBe(true);
      gate.kill("SIGTERM");
      expect(await gate.exited).toBe(143);
      expect(existsSync(join(dir, "leg-ended")), "the leg was still reading the tree").toBe(true);
    } finally {
      gate.kill("SIGKILL");
    }
  }, 30_000);

  test("arguments it does not know are refused with exit 2, and the answer names every form it takes", () => {
    for (const argv of [["--bogus"], ["--java-home-only", "extra"], ["check"], ["--since"]]) {
      const proc = Bun.spawnSync([process.execPath, join(repoRoot, "tools", "gate", "index.ts"), "run", ...argv], { stdout: "pipe", stderr: "pipe" });
      expect(proc.exitCode, `argv ${argv.join(" ")}`).toBe(2);
      for (const form of ["--java-home-only", "--since <ref>"]) expect(proc.stderr.toString()).toContain(form);
    }
  });
});
