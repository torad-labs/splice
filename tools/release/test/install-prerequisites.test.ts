// What install.sh says and does about the programs it needs before it downloads anything: the package command it prints
// for Java, the fix it offers to run for a missing runtime dependency, and the Java it links for the launcher.
import { afterAll, describe, expect, test } from "bun:test";
import { readlinkSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { dirname, isAbsolute, join } from "node:path";
import { type Box, exe, install, removeSandboxes, sandbox } from "./install-fixture.ts";

afterAll(removeSandboxes);

/** What java_fix prints. install.sh run as a program takes any Java 21 the machine has, wherever it is, and then
 *  never prints the fix, so the script is sourced (which defines its steps and installs nothing) and asked for it. */
async function javaFix(box: Box): Promise<string> {
  const proc = Bun.spawn([process.env.INSTALL_TEST_BASH ?? "bash", "-c", 'source "$1"; java_fix', "bash", box.installer], {
    cwd: box.dir,
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    env: box.env,
  });
  const [out, err, code] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text(), proc.exited]);
  expect(code, err).toBe(0);
  return out.trim();
}

describe("install.sh names the Java package this machine needs", () => {
  for (const manager of ["dnf", "zypper"]) {
    test(`with ${manager}, a build from a checkout is told the package with javac, and a release install the runtime`, async () => {
      const box = sandbox();
      exe(join(box.bin, manager), "#!/usr/bin/env bash\nexit 1\n");

      expect(await javaFix(box)).toBe(`sudo ${manager} install -y java-21-openjdk-headless`);

      // install.sh takes its own folder for a checkout, which it builds, when settings.gradle.kts sits beside it.
      writeFileSync(join(dirname(box.installer), "settings.gradle.kts"), "");

      expect(await javaFix(box)).toBe(`sudo ${manager} install -y java-21-openjdk-devel`);
    });
  }
});

describe("install.sh offers to install a missing runtime dependency", () => {
  for (const [what, curl] of [["fails", "exit 22"], ["succeeds and installs nothing", "exit 0"]] as const) {
    test(`a claude installer whose download ${what} leaves claude counted as missing`, async () => {
      const box = sandbox();
      rmSync(join(box.bin, "claude"));
      // No network: this curl is the whole download, and it hands the shell it is piped into nothing to run.
      rmSync(join(box.bin, "curl"));
      exe(join(box.bin, "curl"), `#!/usr/bin/env bash\n${curl}\n`);
      let output = "";
      let answered = false;
      const proc = Bun.spawn([process.env.INSTALL_TEST_BASH ?? "bash", box.installer], {
        cwd: box.dir,
        env: box.env,
        terminal: { data(terminal, data) {
          output += Buffer.from(data).toString();
          if (!answered && output.includes("run that now to install claude? [y/N] ")) {
            answered = true;
            terminal.write("y\n");
          }
        } },
      });
      try {
        expect(await proc.exited, output).toBe(0);
        expect(answered).toBe(true);
        expect(output).toContain("1 runtime dependency gap(s) noted");
        expect(output.includes("installing claude failed")).toBe(curl === "exit 22");
        expect(output.includes("claude installed")).toBe(curl === "exit 0");
      } finally { proc.terminal?.close(); }
    });
  }
});

describe("install.sh links the Java it runs on for the launcher", () => {
  test("a SPLICE_JAVA given relative to the folder the installer runs in is linked by its full path", async () => {
    const box = sandbox();

    const r = await install(box, { SPLICE_JAVA: "./path/java" });

    expect(r.code, r.out).toBe(0);
    const link = join(box.share, "java");
    expect(isAbsolute(readlinkSync(link))).toBe(true);
    expect(realpathSync(link)).toBe(realpathSync(join(box.bin, "java")));
  });
});
