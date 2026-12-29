// The gate's tree-reading commands, started as a person starts them, in a checkout that names a runner and a checks group: the
// long one runs on the runner and answers here as if it had run here, the short ones run here in the group, and a runner that
// ran nothing is never a pass.
import { afterAll, describe, expect, test } from "bun:test";
import { cpSync, existsSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";

const REPO = resolve(import.meta.dir, "../../..");
const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

/** A checkout holding the real gate CLI, the runner it names and the checks group it names. The runner's machine holds a
 *  stand-in for the gate that prints on both streams and exits 3. [answer] replaces what the runner does. */
function checkout(answer?: string) {
  const dir = mkdtempSync(join(tmpdir(), "gate-commands-elsewhere-"));
  folders.push(dir);
  const remote = join(dir, "remote");
  const bin = join(dir, "bin");
  Bun.spawnSync(["git", "init", "-q", dir]);
  Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.gradleRunnerPortable", "job-runner --kind any --"]);
  Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.checksGroup", "few-cores --"]);
  for (const path of ["tools/gate/index.ts", "tools/gate/src", "tools/gate/config", "settings.gradle.kts"]) cpSync(join(REPO, path), join(dir, path), { recursive: true });
  for (const path of ["node_modules", "tools/e2e", "tools/release"]) symlinkSync(join(REPO, path), join(dir, path));
  for (const path of [bin, join(remote, "tools/gate"), join(remote, "node_modules")]) mkdirSync(path, { recursive: true });
  symlinkSync(process.execPath, join(bin, "bun"));
  writeFileSync(join(remote, "tools/gate/index.ts"), `
    if (Bun.env.SPLICE_GRADLE_HERE !== "1") process.exit(66);
    console.log("asked: " + process.argv.slice(2).join(" "));
    console.error("said on stderr");
    process.exit(3);
  `);
  if (answer !== "absent") writeFileSync(join(bin, "job-runner"), `#!/bin/sh\ntouch "${dir}/used"\nshift 3\ncd "${remote}" || exit\n${answer ?? 'exec "$@"'}\n`, { mode: 0o755 });
  writeFileSync(join(bin, "few-cores"), `#!/bin/sh\ntouch "${dir}/grouped"\nshift\nexec "$@"\n`, { mode: 0o755 });
  const marks = ["used", "grouped"].map((name) => join(dir, name));
  const gate = (args: readonly string[], env: Record<string, string> = {}) => {
    for (const mark of marks) rmSync(mark, { force: true });
    const ran = Bun.spawnSync([process.execPath, join(dir, "tools/gate/index.ts"), ...args], {
      cwd: dir,
      env: { PATH: `${bin}:/usr/bin:/bin`, HOME: dir, ...env },
    });
    return { status: ran.exitCode, stdout: ran.stdout.toString(), stderr: ran.stderr.toString(), sent: existsSync(marks[0]!), grouped: existsSync(marks[1]!) };
  };
  const git = (...args: string[]) => Bun.spawnSync(["git", "-C", dir, ...args]);
  return { gate, git };
}

describe("a gate command in a checkout that names a runner and a checks group", () => {
  test("rules over the whole tree runs on the runner and answers here", () => {
    const ran = checkout().gate(["rules"]);
    expect(ran).toMatchObject({ status: 3, stdout: "asked: rules\n", sent: true, grouped: false });
    expect(ran.stderr).toContain("said on stderr");
  });

  test("a full run keeps the legs that read the history here, where the history is, and sends the rest", () => {
    const { gate, git } = checkout();
    for (const system of ["Linux", "Macos"]) git("config", "--local", `splice.gradleRunner${system}`, "job-runner --kind this --");
    git("add", "tools", "settings.gradle.kts");
    git("-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "-qm", "not a conventional subject");
    const ran = gate(["run"], { JAVA_HOME: Bun.env.JAVA_HOME ?? "" });
    expect(ran.status).toBe(1);
    expect(ran.stdout).toMatch(/^asked: slot .* gateOfRecord .*--exclude-task=prTitle --exclude-task=attribution/m);
    expect(ran.stderr).toContain('not a conventional subject');
    expect(ran.stderr).toContain("✗ prTitle (exit 1)");
    expect(ran.stderr).toContain("bun tools/release verify runs through job-runner --kind this");
  });

  test("a check of seconds runs here, in the group, with its own output and exit code", () => {
    const { gate } = checkout();
    for (const verb of ["typecheck", "tests", "dead-ends"]) {
      const ran = gate([verb, "--no-such-option"]);
      expect(ran).toMatchObject({ status: 2, sent: false, grouped: true });
      expect(ran.stderr).toContain(verb);
    }
  });

  test("a run told to stay runs here in the group, and one already there is not put there again", () => {
    const { gate } = checkout();
    const args = ["rules", "--stdin", "no-such-lifecycle"];
    expect(gate(args)).toMatchObject({ status: 2, sent: false, grouped: false });
    expect(gate(args, { SPLICE_GRADLE_HERE: "1" })).toMatchObject({ status: 2, sent: false, grouped: true });
    expect(gate(args, { SPLICE_GRADLE_HERE: "1", SPLICE_PLACED: "1" })).toMatchObject({ status: 2, sent: false, grouped: false });
    expect(gate(["typecheck", "extra"], { CI: "true" })).toMatchObject({ status: 2, sent: false, grouped: false });
  });

  test("RED: a runner that queues the job, breaks or is missing is no verdict, and the message names the way to run it here", () => {
    for (const answer of ["echo job-17 submitted", "echo no machine >&2; exit 1", "absent"]) {
      const ran = checkout(answer).gate(["rules"]);
      expect(ran.status).not.toBe(0);
      expect(ran.stderr).toContain("SPLICE_GRADLE_HERE=1 bun tools/gate rules");
    }
  });
});
