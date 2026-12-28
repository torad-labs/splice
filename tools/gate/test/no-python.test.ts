// Red-green proof for the no-Python wall (src/lib/no-python.ts), both lifecycles.
//
// THE WALL ARMS grade fixture repositories in-process, one fixture ROOT per shape. Every arm asserts
// its SETUP before it grades: an arm that grades a mutation it did not make is the failure this whole
// wall family exists to catch. There is no list and no exemption, so every charge is a new one and every
// green arm is a file that names Python without running or installing it.
//
// THE SHAPE FIXTURES (fixtures/no-python-shapes.json) are an independent reviewer's probe of the wall: 53
// files, each with the verdict it must get, and two launcher configs added beside them. They were written
// against the previous text-matching wall, which let 36 of them through and charged 8 prose files; they
// stay as the standing proof that the structural reading does neither. Each is graded by the wall AND by
// the write guard. They live in a data file because a launcher entry written out inside this file would
// be a launcher entry of this file.
//
// THE GUARD ARMS drive `bun tools/gate no-python --guard` as a subprocess against THIS repository
// with synthetic PreToolUse events, exactly as .claude/settings.json runs it. THE ALLOW ARMS MATTER
// MORE THAN THE BLOCK ARMS: a write guard that over-refuses blocks the work it exists to allow, and
// the session it blocks cannot route around it.
import { describe, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { WallError, enumerate, factsOf, guardVerdict, mismatchedCalls, wall } from "../src/lib/no-python.ts";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();

// ─── the wall ──────────────────────────────────────────────

function git(cwd: string, ...args: string[]) {
  const r = spawnSync("git", ["-C", cwd, ...args], { encoding: "utf8" });
  return { rc: r.status ?? 1, out: (r.stdout || "").trim(), err: (r.stderr || "").trim() };
}
const isTracked = (cwd: string, path: string) => enumerate(cwd).tracked.includes(path);

/** The wall's verdict over a fixture: RED is any problem or a census that could not run. */
function verdict(root: string): { red: boolean; detail: string } {
  try {
    const report = wall(root);
    return { red: report.problems.length > 0, detail: report.problems.join("\n") };
  } catch (e) {
    if (e instanceof WallError) return { red: true, detail: `${e.message} (exit ${e.exit})` };
    throw e;
  }
}

function fixtureRoot(): string {
  const root = mkdtempSync(join(tmpdir(), "nopy-"));
  git(root, "init", "-q");
  git(root, "config", "user.email", "t@t");
  git(root, "config", "user.name", "t");
  return root;
}

function arm(label: string, expect_: "red" | "green", build: (root: string) => void, setupOk: (root: string) => boolean) {
  test(`${label} -> ${expect_}`, () => {
    const root = fixtureRoot();
    try {
      build(root);
      expect(setupOk(root), `${label} — SETUP did not take; the arm would grade nothing`).toBe(true);
      const { red, detail } = verdict(root);
      expect(red, `${label}: expected ${expect_}, got ${red ? "RED" : "GREEN"}\n${detail}`).toBe(expect_ === "red");
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });
}
const w = (root: string, rel: string, text: string) => {
  mkdirSync(dirname(join(root, rel)), { recursive: true });
  writeFileSync(join(root, rel), text);
};
const commit = (root: string, msg = "base") => {
  git(root, "add", "-A");
  git(root, "commit", "-qm", msg);
};

describe("the no-python wall: the file census", () => {
  arm("a tracked .py", "red", (r) => {
    w(r, "sneaky.py", "print('hi')\n");
    commit(r);
  }, (r) => isTracked(r, "sneaky.py"));

  arm("an EMPTY tracked .py", "red", (r) => {
    w(r, "empty.py", "");
    commit(r);
  }, (r) => isTracked(r, "empty.py"));

  arm("a tree with no Python at all", "green", (r) => {
    w(r, "a.ts", "export const a = 1;\n");
    commit(r);
  }, (r) => isTracked(r, "a.ts") && enumerate(r).all.every((f) => !f.endsWith(".py")));

  // A .py whose docstring names python3 is still a .py: counted by the file census, once.
  arm("a .py whose docstring names python3", "red", (r) => {
    w(r, "a.py", '"""run with python3 a.py"""\n');
    commit(r);
  }, (r) => isTracked(r, "a.py"));

  // `git ls-files` lists a tracked file deleted in the worktree but not yet staged; it exists nowhere.
  arm("a tracked .py DELETED but not yet staged", "green", (r) => {
    w(r, "a.py", "x\n");
    commit(r);
    rmSync(join(r, "a.py"));
  }, (r) => !existsSync(join(r, "a.py")) && !enumerate(r).all.includes("a.py"));

  arm("an UNTRACKED scratch .py in the worktree", "red", (r) => {
    w(r, "a.ts", "export const a = 1;\n");
    commit(r);
    w(r, "scratch.py", "import pathlib\n"); // written, never added
  }, (r) => enumerate(r).untracked.includes("scratch.py"));

  // The leg must charge the AUTHOR, never the package manager.
  arm("a .gitignore'd vendor .py is NOT charged", "green", (r) => {
    w(r, ".gitignore", "vendor/\n");
    w(r, "vendor/dep.py", "x\n");
    commit(r);
  }, (r) => existsSync(join(r, "vendor", "dep.py")) && !enumerate(r).all.includes("vendor/dep.py"));

  // ONE DOMAIN for every kind: an untracked script is judged as the tracked one would be, and an ignored one is not.
  arm("an UNTRACKED shell script that runs python3", "red", (r) => {
    w(r, "a.ts", "export const a = 1;\n");
    commit(r);
    w(r, "scratch.sh", "#!/bin/sh\npython3 -V\n");
  }, (r) => enumerate(r).untracked.includes("scratch.sh"));

  arm("an IGNORED shell script that runs python3", "green", (r) => {
    w(r, ".gitignore", "scratch.sh\n");
    w(r, "scratch.sh", "#!/bin/sh\npython3 -V\n");
    commit(r);
  }, (r) => existsSync(join(r, "scratch.sh")) && !enumerate(r).all.includes("scratch.sh"));

  arm("a tracked shell script that runs python3, DELETED but not staged", "green", (r) => {
    w(r, "gone.sh", "#!/bin/sh\npython3 -V\n");
    commit(r);
    rmSync(join(r, "gone.sh"));
  }, (r) => !existsSync(join(r, "gone.sh")));

  // A path git would quote ("\303\251") is read by its real name, not skipped as unreadable.
  arm("a script under a non-ASCII directory that runs python3", "red", (r) => {
    w(r, "é/run.sh", "#!/bin/sh\npython3 -V\n");
    commit(r);
  }, (r) => enumerate(r).all.includes("é/run.sh"));

  // A tracked file the wall cannot read fails the wall BY NAME. Root reads anything, so the arm needs a user.
  test.skipIf(process.getuid?.() === 0)("an unreadable tracked file fails the wall and names it", () => {
    const r = fixtureRoot();
    try {
      w(r, "locked.txt", "x\n");
      commit(r);
      chmodSync(join(r, "locked.txt"), 0o000);
      expect(() => wall(r)).toThrow(/locked\.txt/);
    } finally {
      chmodSync(join(r, "locked.txt"), 0o644);
      rmSync(r, { recursive: true, force: true });
    }
  });
});

// ─── the shape fixtures ────────────────────────────────────

interface Shape {
  id: string;
  category: string;
  path: string;
  text: string;
  tracked: boolean;
  expected: boolean;
}
const SHAPES_JSON = JSON.parse(readFileSync(join(import.meta.dir, "fixtures", "no-python-shapes.json"), "utf8")) as Shape[];

describe("the no-python wall: the reviewer's shape fixtures", () => {
  for (const s of SHAPES_JSON) {
    test(`${s.id}: the wall is ${s.expected ? "RED" : "GREEN"} and so is the guard`, () => {
      const root = fixtureRoot();
      try {
        w(root, s.path, s.text);
        if (s.tracked) git(root, "add", "-f", "--", s.path);
        expect(enumerate(root).all.includes(s.path), `${s.id}: SETUP — the fixture is not in the wall's domain`).toBe(true);
        expect(enumerate(root).tracked.includes(s.path)).toBe(s.tracked);
        const { red, detail } = verdict(root);
        expect(red, `${s.id}: wall ${red ? "RED" : "GREEN"}\n${detail}`).toBe(s.expected);
        const refused = guardVerdict(root, { tool_name: "Write", tool_input: { file_path: join(root, s.path), content: s.text } });
        expect(refused !== null, `${s.id}: guard ${refused === null ? "allowed" : "refused"}`).toBe(s.expected);
      } finally {
        rmSync(root, { recursive: true, force: true });
      }
    });
  }
});

describe("the no-python wall: callers", () => {
  // ── a caller that outlived the file it calls ───────────────────────────────────────────────
  arm("a .sh calling a script that does NOT exist", "red", (r) => {
    w(r, "run.sh", "bun checks/config/gone.ts check .\n");
    commit(r);
  }, (r) => existsSync(join(r, "run.sh")) && !existsSync(join(r, "checks", "config", "gone.ts")));

  arm("a .sh calling a script that DOES exist", "green", (r) => {
    w(r, "checks/exists.ts", "//\n");
    w(r, "run.sh", "bun checks/exists.ts\n");
    commit(r);
  }, (r) => existsSync(join(r, "checks", "exists.ts")));

  // V4-297: a QUOTED literal path, and a workflow, where CI's own `run:` lines call the gate's scripts.
  arm("a .sh calling a QUOTED path to a script that does NOT exist", "red", (r) => {
    w(r, "run.sh", 'bun "tools/gone.ts" check .\n');
    commit(r);
  }, (r) => existsSync(join(r, "run.sh")) && !existsSync(join(r, "tools", "gone.ts")));

  arm("a workflow calling a script that does NOT exist", "red", (r) => {
    w(r, ".github/workflows/ci.yml", "jobs:\n  gate:\n    steps:\n      - run: bun tools/gone.ts\n");
    commit(r);
  }, (r) => existsSync(join(r, ".github", "workflows", "ci.yml")) && !existsSync(join(r, "tools", "gone.ts")));

  arm("a workflow calling a script that DOES exist", "green", (r) => {
    w(r, "tools/here.ts", "//\n");
    w(r, ".github/workflows/ci.yml", "jobs:\n  gate:\n    steps:\n      - run: bun tools/here.ts\n");
    commit(r);
  }, (r) => existsSync(join(r, "tools", "here.ts")));

  arm("a workflow running a .ts with python3", "red", (r) => {
    w(r, "tools/here.ts", "//\n");
    w(r, ".github/workflows/ci.yml", "jobs:\n  gate:\n    steps:\n      - run: python3 tools/here.ts\n");
    commit(r);
  }, (r) => existsSync(join(r, "tools", "here.ts")));

  // A comment and an echo that NAME a removed script run nothing, so there is no call to dangle.
  arm("a shell COMMENT naming a script that no longer exists", "green", (r) => {
    w(r, "run.sh", "#!/bin/sh\n# previously python3 archived-example.py\necho ok\n");
    commit(r);
  }, (r) => !existsSync(join(r, "archived-example.py")));

  arm("a shell ECHO naming a script that no longer exists", "green", (r) => {
    w(r, "run.sh", '#!/bin/sh\necho "python3 archived-example.py"\n');
    commit(r);
  }, (r) => !existsSync(join(r, "archived-example.py")));

  // A registry row whose wall= names a file that is gone.
  arm("a registry wall= naming a missing file", "red", (r) => {
    w(r, "walls/reg.toml", `[[law]]\ntag = "L1"\nwall = "walls/gone.py"\n`);
    commit(r);
  }, (r) => !existsSync(join(r, "walls", "gone.py")));

  arm("a registry wall= that is EMPTY is not charged", "green", (r) => {
    w(r, "walls/reg.toml", `[[law]]\ntag = "L2"\nwall = ""\n`);
    commit(r);
  }, (r) => readFileSync(join(r, "walls", "reg.toml"), "utf8").includes('wall = ""'));

  // ── a live caller running the WRONG runtime for the extension ──────────────────────────────
  // The red arm carries an ACTUAL slip, quotes and all: a paraphrased arm
  // (`python3 wall.ts`) passes against a reading blind to the only form it has ever had to catch.
  arm("a .sh running a .ts through python3, path QUOTED", "red", (r) => {
    w(r, "checks/mock_chat.ts", "//\n");
    w(r, "inside.sh", 'HERE=checks\npython3 "checks/mock_chat.ts" --port 8080 &\n');
    commit(r);
  }, (r) => readFileSync(join(r, "inside.sh"), "utf8").includes('python3 "checks/mock_chat.ts"'));

  arm("the same caller with the interpreter fixed", "green", (r) => {
    w(r, "checks/mock_chat.ts", "//\n");
    w(r, "inside.sh", 'HERE=checks\nbun "checks/mock_chat.ts" --port 8080 &\n');
    commit(r);
  }, (r) => readFileSync(join(r, "inside.sh"), "utf8").includes('bun "checks/mock_chat.ts"'));

  // THE ARM THAT LICENSES THE WHOLE CENSUS: comment lines are prose, or this would charge every
  // session that documented the defect it fixed.
  arm("a COMMENT quoting the wrong-runtime form", "green", (r) => {
    w(r, "run.sh", '# was: python3 "$HERE/mock_chat.ts", fixed in this commit\nbun a.ts\n');
    w(r, "a.ts", "//\n");
    commit(r);
  }, (r) => readFileSync(join(r, "run.sh"), "utf8").startsWith("#"));

  test("mismatchedCalls names each crossed form and nothing else", () => {
    const crossed = (path: string, text: string) => mismatchedCalls(factsOf(repoRoot, [{ path, text }]).get(path)!.calls);
    expect(crossed("run.sh", 'python3 "m.ts" &')).toHaveLength(1);
    expect(crossed("run.sh", "bun checks/x.py")).toHaveLength(1);
    expect(crossed("run.sh", 'bun "m.ts" &')).toHaveLength(0);
    expect(crossed("run.sh", '# was python3 "m.ts"')).toHaveLength(0);
  });
});

// ─── the guard ─────────────────────────────────────────────────

function guard(payload: unknown): number {
  const r = spawnSync(process.execPath, [join(repoRoot, "tools", "gate", "index.ts"), "no-python", "--guard"], {
    cwd: repoRoot,
    input: typeof payload === "string" ? payload : JSON.stringify(payload),
    encoding: "utf8",
  });
  return r.status ?? 1;
}
const write = (p: string, content: string) => ({ tool_name: "Write", tool_input: { file_path: `${repoRoot}/${p}`, content } });
const edit = (p: string, next: string) => ({ tool_name: "Edit", tool_input: { file_path: `${repoRoot}/${p}`, new_string: next } });

function guardArm(label: string, expect_: "block" | "allow", payload: unknown) {
  test(`${label} -> ${expect_}`, () => {
    const rc = guard(payload);
    expect(rc === 2 ? "block" : "allow", `${label}: exit ${rc}`).toBe(expect_);
  });
}

describe("the no-python write guard", () => {
  // The caller file is only a PATH to the guard: it judges the text the call would put there.
  const caller = "tools/example/caller.sh";
  const spawnImport = 'import { spawnSync } from "node:child_process";\n';
  guardArm("any .py file", "block", write("checks/brand-new.py", "x = 1\n"));
  guardArm("a .ts that SHELLS into python3", "block", write("checks/newthing.ts", `${spawnImport}spawnSync("python3", []);\n`));
  guardArm("a .ts whose COMMENT names python3", "allow", write("checks/newthing.ts", "// run python3 foo.py\n"));
  guardArm("a .ts that runs python through a Bun shell template", "block", write("checks/newthing.ts", "await Bun.$`python3 foo.py`;\n"));
  guardArm("a .sh that runs python3", "block", write("checks/newthing.sh", "#!/bin/sh\npython3 foo.py\n"));
  guardArm("a .md that teaches python3", "allow", write("docs/newthing.md", "run `python3 foo.py`\n"));
  guardArm("a clean .ts", "allow", write("checks/newthing.ts", "export const a = 1;\n"));
  guardArm("an unrelated edit to a caller", "allow", edit(caller, "echo hi\n"));
  guardArm("an edit that adds python3 to a caller", "block", edit(caller, "python3 x.py\n"));
  guardArm("the wall's own source is judged like any file", "block", write("tools/gate/src/lib/no-python.ts", `${spawnImport}spawnSync("python3", []);\n`));
  guardArm("the wall's own source may still name it", "allow", write("tools/gate/src/lib/no-python.ts", "// the pattern python3 is matched here\n"));
  guardArm("a path OUTSIDE the repo", "allow", { tool_name: "Write", tool_input: { file_path: "/tmp/scratch.py", content: "x = 1\n" } });
  guardArm("a non-write tool", "allow", { tool_name: "Bash", tool_input: { cmd: "python3 x.py" } });
  guardArm("MultiEdit smuggling it in a later edit", "block", {
    tool_name: "MultiEdit",
    tool_input: { file_path: `${repoRoot}/checks/newthing.ts`, edits: [{ new_string: spawnImport }, { new_string: "spawnSync('python3', []);" }] },
  });
  guardArm("empty stdin is not a verdict", "allow", "");
  guardArm("unparseable stdin fails OPEN, never closed", "allow", "{not json");

  // An Edit's fragment is not a whole document; the guard reads the part it can.
  guardArm("a workflow fragment that adds a python3 step", "block", edit(".github/workflows/ci.yml", "      - run: python3 x.sh\n"));

  // THE WRITE-TIME HALF OF THE RUNTIME CENSUS: the wrong interpreter in front of a .ts.
  guardArm("the wrong runtime into a caller", "block", edit(caller, 'python3 "$HERE/mock_chat.ts" &'));
  guardArm("the same line with the interpreter fixed", "allow", edit(caller, 'bun "$HERE/mock_chat.ts" &'));
  guardArm("bun running a .py in a caller", "block", edit(caller, "bun checks/config/x.py\n"));
  guardArm("a comment quoting the wrong runtime", "allow", edit(caller, '# was python3 "$HERE/mock_chat.ts"\n'));
});
