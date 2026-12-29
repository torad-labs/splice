// The gate's tree-reading commands, started as a person starts them, in a checkout that names a runner and a checks group: the
// whole tree is read on the runner and answers here as if it had run here, the changed files and the short checks are read here
// in the group, and a runner that ran nothing is never a pass.
import { afterAll, describe, expect, test } from "bun:test";
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { commit } from "./scratch-repo.ts";

const REPO = resolve(import.meta.dir, "../../..");
const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

/** A checkout holding the real gate CLI and walls as its origin/main, the runner it names and the checks group it names. The runner's machine holds a
 *  stand-in for the gate that prints on both streams and exits 3. [answer] replaces what the runner does. */
function checkout(answer?: string) {
  const dir = mkdtempSync(join(tmpdir(), "gate-commands-elsewhere-"));
  folders.push(dir);
  const remote = join(dir, "remote");
  const bin = join(dir, "bin");
  Bun.spawnSync(["git", "init", "-q", dir]);
  Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.gradleRunnerPortable", "job-runner --kind any --"]);
  Bun.spawnSync(["git", "-C", dir, "config", "--local", "splice.checksGroup", "few-cores --"]);
  for (const path of ["tools/gate/index.ts", "tools/gate/src", "tools/gate/config", "settings.gradle.kts", "sgconfig.yml", "quality/rules"]) cpSync(join(REPO, path), join(dir, path), { recursive: true });
  for (const path of ["node_modules", "tools/e2e", "tools/release"]) symlinkSync(join(REPO, path), join(dir, path));
  for (const path of [bin, join(remote, "tools/gate"), join(remote, "node_modules")]) mkdirSync(path, { recursive: true });
  symlinkSync(process.execPath, join(bin, "bun"));
  symlinkSync(Bun.which("node") ?? process.execPath, join(bin, "node"));
  writeFileSync(join(remote, "tools/gate/index.ts"), `
    if (Bun.env.SPLICE_GRADLE_HERE !== "1") process.exit(66);
    console.log("asked: " + process.argv.slice(2).join(" "));
    console.error("said on stderr");
    process.exit(3);
  `);
  if (answer !== "absent") writeFileSync(join(bin, "job-runner"), `#!/bin/sh\ntouch "${dir}/used"\nshift 3\ncd "${remote}" || exit\n${answer ?? 'exec "$@"'}\n`, { mode: 0o755 });
  writeFileSync(join(bin, "few-cores"), `#!/bin/sh\ntouch "${dir}/grouped"\nshift\necho start >> "${dir}/turns"\n"$@"\nstatus=$?\necho end >> "${dir}/turns"\nexit $status\n`, { mode: 0o755 });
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
  const put = (file: string, text: string) => {
    mkdirSync(dirname(join(dir, file)), { recursive: true });
    writeFileSync(join(dir, file), text);
  };
  const land = () => {
    git("add", "-A");
    commit(dir, "chore(test): land");
    git("update-ref", "refs/remotes/origin/main", "HEAD");
  };
  put(".git/info/exclude", "/bin\n/remote\n/node_modules\n/used\n/grouped\n/turns\n");
  land();
  return { dir, bin, gate, git, put, land };
}

describe("a gate command in a checkout that names a runner and a checks group", () => {
  test.each(["rules", "tests"])("%s over the whole tree runs on the runner and answers here", (check) => {
    const ran = checkout().gate([check, "--all"]);
    expect(ran).toMatchObject({ status: 3, stdout: `asked: ${check} --all\n`, sent: true, grouped: false });
    expect(ran.stderr).toContain("said on stderr");
  });

  test("the walls stop a fault in a changed file here, and one in an unchanged file where the whole tree is read", () => {
    const { gate, put, land } = checkout();
    const fault = (name: string) => `package splice.core\n\nclass ${name} {\n    companion object {\n        fun make() = ${name}()\n    }\n}\n`;
    put("core/src/main/kotlin/splice/core/Old.kt", fault("Old"));
    land();
    put("core/src/main/kotlin/splice/core/New.kt", fault("New"));
    const here = gate(["rules"]);
    expect(here).toMatchObject({ status: 1, sent: false, grouped: true });
    expect(here.stdout).toContain("core/New.kt");
    expect(here.stdout).not.toContain("core/Old.kt");
    const whole = gate(["rules"], { CI: "true" });
    expect(whole).toMatchObject({ status: 1, sent: false, grouped: false });
    expect(whole.stdout).toContain("core/New.kt");
    expect(whole.stdout).toContain("core/Old.kt");
  }, 30_000);

  test("a changed test is judged here with the helpers of files nobody changed, and an unchanged one in the whole tree", () => {
    const { gate, put, land } = checkout();
    const at = (name: string) => `core/src/test/kotlin/demo/${name}.kt`;
    const sends = (name: string, body: string) => `package demo\n\nclass ${name} {\n    @Test\n    fun sends() {\n        ${body}\n    }\n}\n`;
    put("quality/rules/test-worth-baseline.tsv", "# older\n");
    put(at("Wire"), "package demo\n\nfun ask(text: String): String = Socket(\"127.0.0.1\", port).use { it.exchange(text) }\n");
    put(at("OldTest"), sends("OldTest", "Sender().send(\"hello\")"));
    land();
    put(at("NewTest"), sends("NewTest", "assertEquals(\"answer\", ask(\"question\"))"));
    expect(gate(["tests"])).toMatchObject({ status: 0, sent: false, grouped: true });
    put(at("NewTest"), sends("NewTest", "Sender().send(\"hello\")"));
    const here = gate(["tests"]);
    expect(here).toMatchObject({ status: 1, sent: false });
    expect(here.stderr).toContain(at("NewTest"));
    expect(here.stderr).not.toContain(at("OldTest"));
    expect(gate(["tests"], { CI: "true" }).stderr).toContain(at("OldTest"));
  }, 30_000);

  test.each(["quality/rules/kotlin/kt-new-wall.yml", "sgconfig.yml", "tools/gate/README.md", "bun.lock"])("a change to %s can turn any file red, so the whole tree goes to the runner", (file) => {
    const { gate, put } = checkout();
    put(file, "# changed\n");
    for (const check of ["rules", "tests"]) {
      const ran = gate([check]);
      expect(ran).toMatchObject({ status: 3, sent: true });
      expect(ran.stderr).toContain(`${file} changed`);
    }
  });

  test("whole-tree checks told to run here take turns", async () => {
    const { dir, bin } = checkout();
    const start = () => Bun.spawn([process.execPath, join(dir, "tools/gate/index.ts"), "tests"], {
      cwd: dir, env: { PATH: `${bin}:/usr/bin:/bin`, HOME: dir, SPLICE_GRADLE_HERE: "1" }, stdout: "ignore", stderr: "ignore",
    }).exited;
    await Promise.all([start(), start(), start()]);
    expect(readFileSync(join(dir, "turns"), "utf8")).toBe("start\nend\n".repeat(3));
  }, 30_000);

  test("a full run keeps the legs that read the history here, where the history is, and sends the rest", () => {
    const { gate, git } = checkout();
    for (const system of ["Linux", "Macos"]) git("config", "--local", `splice.gradleRunner${system}`, "job-runner --kind this --");
    git("-c", "user.name=t", "-c", "user.email=t@example.test", "commit", "--allow-empty", "-qm", "not a conventional subject");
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
      const ran = checkout(answer).gate(["rules", "--all"]);
      expect(ran.status).not.toBe(0);
      expect(ran.stderr).toContain("SPLICE_GRADLE_HERE=1 bun tools/gate rules");
    }
  });
});
