import { expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { pullRequestBase } from "../src/ci/pr-base.ts";
import { pathsSince } from "../src/commands/hook.ts";
import { ciChanges, ciSelection } from "../src/lib/ci-selection.ts";
import { layout } from "../src/lib/repo.ts";
import { sameCode } from "../src/lib/same-code.ts";

function git(root: string, ...args: string[]): string {
  const result = Bun.spawnSync(["git", ...args], { cwd: root, env: { ...process.env, GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null", GIT_AUTHOR_NAME: "Fixture", GIT_AUTHOR_EMAIL: "fixture@example.invalid", GIT_COMMITTER_NAME: "Fixture", GIT_COMMITTER_EMAIL: "fixture@example.invalid" } });
  if (result.exitCode !== 0) throw new Error(result.stderr.toString());
  return result.stdout.toString().trim();
}
test("a two-generation checkout selects all PR changes even after long branch divergence", () => {
  for (const length of [1, 4, 11]) {
    const root = mkdtempSync("/tmp/splice-pr-base-");
    const shallow = root + "-shallow";
    try {
      git(root, "init", "-b", "main");
      writeFileSync(join(root, "deleted.txt"), "original");
      writeFileSync(join(root, "renamed.txt"), "rename me");
      git(root, "add", "."); git(root, "commit", "-m", "initial");
      const eventBase = git(root, "rev-parse", "HEAD");
      git(root, "checkout", "-b", "feature");
      for (let i = 0; i < length; i++) {
        writeFileSync(join(root, "feature.txt"), String(i));
        git(root, "add", "."); git(root, "commit", "-m", "feature");
      }
      git(root, "rm", "deleted.txt"); git(root, "mv", "renamed.txt", "new-name.txt");
      git(root, "commit", "-m", "rename and delete");
      const head = git(root, "rev-parse", "HEAD");
      git(root, "checkout", "main");
      writeFileSync(join(root, "base-only.txt"), "upstream advanced");
      git(root, "add", "."); git(root, "commit", "-m", "base");
      const base = git(root, "rev-parse", "HEAD");
      git(root, "merge", "--no-ff", "feature", "-m", "candidate");
      git(root, "clone", "--depth", "2", "--no-tags", "file://" + root, shallow);
      expect(git(shallow, "rev-parse", "--is-shallow-repository")).toBe("true");
      const selectedBase = pullRequestBase(shallow, head);
      const selected = pathsSince(shallow, selectedBase);
      expect(selected).toEqual(["deleted.txt", "feature.txt", "new-name.txt", "renamed.txt"]);
      expect(selected).toEqual(pathsSince(root, base));
      // GitHub can retain the PR-open base SHA after rebuilding its merge on newer main.
      expect(selectedBase).not.toBe(eventBase);
      expect(selectedBase).toBe(base);
      expect(() => pullRequestBase(shallow, base)).toThrow();
      expect(() => pullRequestBase(shallow, "0".repeat(40))).toThrow();
      expect(() => pullRequestBase(shallow, "--all")).toThrow();
      git(shallow, "checkout", "--detach", base);
      expect(() => pullRequestBase(shallow, head)).toThrow();
    } finally {
      rmSync(root, { recursive: true, force: true });
      rmSync(shallow, { recursive: true, force: true });
    }
  }
});

const repo = layout().repoRoot;
const source = "core/src/main/kotlin/splice/core/Value.kt";

function write(root: string, path: string, text: string) {
  const file = join(root, path);
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, text);
}

function snapshot(root: string, message: string): string {
  git(root, "add", ".");
  git(root, "commit", "-m", message);
  return git(root, "rev-parse", "HEAD");
}

test("a merge compares actual Kotlin blobs, keeping literals, token boundaries, compiler inputs and unknown syntax", () => {
  const root = mkdtempSync("/tmp/splice-ci-code-");
  const raw = 'val s = """a // one\nb /* literal */"""\n';
  const template = 'val s = "${f("x")}"\n';
  // In a multi-dollar string the first ${ is literal, not a template. Losing its
  // closing quote would turn the last string into a line comment.
  const dollars = 'fun f(): String = $$"${" + \'"\' + \'}\' + "// A"\n';
  const spanning = "val a = 1 /*\n*/ + 2\n";
  const code = "class A(val n: Int = 1)\n";
  const pairs: [string, string, boolean][] = [
    [code, "// a header\n\n  class A(val n: Int  = 1) // trailing\r\n", true],
    [code, "class /* outer /* nested */ end */ A(val n: Int = 1)\n", true],
    [code, code.replace("1)", "1/* note */)"), false],
    [code, code.replace("val n", "valn"), false],
    [code, code.replace("= 1", "=\n 1"), false],
    [code, code.replace("= 1", "= 2"), false],
    ["val a = 1 // note\rval b = 2\n", "val a = 1\nval b = 2\n", true],
    ["val a = 1 // note\rval b = 2\n", "val a = 1 // note val b = 2\n", false],
    [spanning, "val a = 1\n+ 2\n", false],
    [spanning, "val a = 1 + 2\n", false],
    [spanning, "val a = 1 /*\n * note\n */ + 2\n", true],
    [raw, raw.replace("one", "two"), false],
    [raw, 'val s = """a // one\r\nb /* literal */"""\n', false],
    ['val a = "x\\t"', 'val a = "x\\u0009"', false],
    ["val c = 'c'\n", "val c = 'd'\n", false],
    ["val `in` = 0\n", "val `is` = 0\n", false],
    [template, template.replace("f(", "f(/* x */ "), false],
    ['val s = "${a}"\n+b\n', 'val s = "${a\n}" +b\n', false],
    [dollars, dollars.replace("// A", "// B"), false],
    ["/** Input */\n" + code, "/** Output */\n" + code, false],
    [code, "// LANGUAGE: +ContextParameters\n" + code, false],
    [code, "// !DIAGNOSTICS: -UNUSED_VARIABLE\n" + code, false],
    [code, "//> using option -Xfoo\n" + code, false],
    [code, "// ktlint-disable\n" + code, false],
    [code, "/* unclosed\n" + code, false],
  ];
  const at = (index: number) => source.replace("Value.kt", "Example" + index + ".kt");
  const also = ["core/src/main/resources/Example.kt", "core/src/main/kotlin/Example.kts", "unknown/src/main/kotlin/Example.kt"];
  try {
    git(root, "init", "-b", "main");
    write(root, "settings.gradle.kts", 'project(":core").projectDir = file("core")\n');
    pairs.forEach(([before], index) => write(root, at(index), before));
    for (const path of also) write(root, path, code);
    write(root, source, code);
    const base = snapshot(root, "base");
    pairs.forEach(([, after], index) => write(root, at(index), after));
    for (const path of also) write(root, path, "// comment\n" + code);
    git(root, "mv", source, source.replace("Value.kt", "Renamed.kt"));
    snapshot(root, "candidate");
    // The judgment belongs to the commit, not an editor's newer bytes.
    write(root, at(0), "class Replaced\n");
    const diff = ciChanges(root, base);
    expect(diff.changed).toContain(source);
    expect(diff.changed).toContain(source.replace("Value.kt", "Renamed.kt"));
    expect([...diff.comments].sort()).toEqual(pairs.flatMap(([, , same], i) => same ? [at(i)] : []).sort());
    for (const bad of [dollars, 'val s = "${f($$"""${x}""")}"', 'val s = "open\n', 'val s = "${a\n', "val c = 'x\n", "fun `open() = 1\n", "class X {"]) {
      expect(sameCode(bad, bad, source), bad).toBe(false);
    }
    expect(sameCode("// \\u000a int x = 1;", "// \\u000a int x = 2;", "A.java")).toBe(false);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("the PR platform command and Gradle planner keep laws, unfiltered suites and journeys while skipping inert reruns", () => {
  const root = mkdtempSync("/tmp/splice-ci-platforms-");
  const code = "package splice.core\n\nclass Value\n";
  const config = "core/src/main/kotlin/splice/core/config/Knob.kt";
  try {
    git(root, "init", "-b", "main");
    write(root, "settings.gradle.kts", 'project(":core").projectDir = file("core")\n');
    write(root, source, code);
    write(root, config, code);
    const base = snapshot(root, "base");
    git(root, "checkout", "-b", "feature");
    write(root, source, "// a note\n" + code);
    const head = snapshot(root, "ordinary comment");
    git(root, "checkout", "main");
    git(root, "merge", "--no-ff", "feature", "-m", "candidate");
    const output = join(root, "lanes");
    const command = Bun.spawnSync([process.execPath, join(repo, "tools/gate/src/ci/platforms.ts")], {
      cwd: root, env: { ...process.env, GITHUB_EVENT_NAME: "pull_request", GITHUB_OUTPUT: output, PR_HEAD_SHA: head },
    });
    expect(command.exitCode, command.stderr.toString()).toBe(0);
    expect(readFileSync(output, "utf8")).toBe("macos=[]\ndocker=[]\n");
    const { changed, comments } = ciChanges(root, base);
    const scope = ciSelection(repo, changed, comments);
    expect(scope.direct.map((row) => row.task)).toContain("gateRules");
    expect(scope.gradle).toContain(":core:check");
    expect(scope.gradle).toContain(":app:check");
    expect(scope.gradle).toContain("lawSuites");
    expect(scope.gradle).toContain("--exclude-task=:app:codeModePackagedTest");
    expect(scope.gradle.some((task) => task.startsWith("--tests"))).toBe(false);
    for (const other of ["tools/gate/ci.init.gradle", "app/src/main/resources/manager-home/manifest.txt", "core/src/main/java/A.java"]) {
      const mixed = ciSelection(repo, [...changed, other], comments);
      expect(mixed.gradle, other).not.toContain("--exclude-task=:app:codeModePackagedTest");
    }
    write(root, config, "// note\n" + code);
    snapshot(root, "journey owner");
    const second = ciChanges(root, base);
    expect(ciSelection(repo, second.changed, second.comments).gradle).toContain(":envE2eMatrix");
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("a module whose settings and build script use Gradle's other spellings is checked, and so is what depends on it", () => {
  const root = mkdtempSync("/tmp/splice-ci-spelling-");
  try {
    git(root, "init", "-b", "main");
    write(root, "tools/gate/config/ladder.json", '{ "legs": [] }\n');
    write(root, "gradle/module-law.txt", ":core ->\n");
    // :core keeps the folder Gradle derives, :base:text a nested one, and :app is moved by a spaced mapping.
    write(root, "settings.gradle.kts", 'include(":core", ":base:text")\ninclude( ":app" )\nproject( ":app" ).projectDir = file( "daemon/app/" )\n');
    write(root, "core/build.gradle.kts", "");
    write(root, "base/text/build.gradle.kts", "");
    write(root, "daemon/app/build.gradle.kts", 'dependencies {\n  implementation(project( ":core" ))\n  runtimeOnly(project( path = ":base:text" ))\n}\n');
    snapshot(root, "base");
    const checked = (path: string): readonly string[] => {
      write(root, path, "class Changed\n");
      snapshot(root, path);
      const { changed } = ciChanges(root, git(root, "rev-parse", "HEAD~1"));
      return ciSelection(root, changed).gradle.filter((task) => task.endsWith(":check")).sort();
    };
    expect(checked(source)).toEqual([":app:check", ":core:check"]);
    expect(checked("base/text/src/main/kotlin/Text.kt")).toEqual([":app:check", ":base:text:check"]);
    expect(checked("daemon/app/src/main/kotlin/App.kt")).toEqual([":app:check"]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
