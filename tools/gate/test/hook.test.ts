// Red/green proof for the write-time wall (walls-first, §17). Every case drives the REAL entry —
// `bun tools/gate rules --stdin pretooluse`, the command .claude/settings.json routes PreToolUse
// to — as a subprocess with a synthetic hook event against a hermetic copy of the repo's sgconfig +
// rules (SPLICE_HOOK_ROOT). The rules themselves are proven by `ast-grep test`; this suite proves
// the ROUTING: proposed-content computation, glob binding via the temp mirror, severity → decision
// mapping, and the fail-closed branch.
//
// THE INTERPRETER IS ADDRESSED ABSOLUTELY (process.execPath): one arm poisons PATH to prove the
// fail-closed branch, so a bare `bun` would not be found and that arm would error out instead of
// testing what it names.
import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { cpSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";
import { CLEAN, TARGET as L3_TARGET, VIOLATION } from "./l3-probe.ts";
import { expectBlock, hookRoot, runHookAt, writeEventAt } from "./write-hook.ts";

const { repoRoot } = layout();
const GATE = join(repoRoot, "tools", "gate", "index.ts");
const BUN = process.execPath;

// An error-severity finding used to prove the hook routes a violation to a block: L3, a
// `message_stop` literal outside the sole emitter (`kt-l3-sole-wire-terminals`, error severity,
// sole-emitter shape with a path `ignores`). Class-wrapped because kt-no-top-level-functions is a
// routed gate rule: these fixtures must be clean under EVERY rule except the one under test, or
// CLEAN stops proving what its name claims. The fixture itself is l3-probe.ts.
const L3_EXEMPT = "features/turns/src/main/kotlin/splice/head/wire/SseEmitter.kt"; // the sole emitter
// The one declaration of the terminal: exempt by its shape (a const val), not by the file that holds it.
const DECLARATION = 'internal const val MESSAGE_STOP: String = "message_stop"\n';
const L3_RULE = "kt-l3-sole-wire-terminals";
// Every test here spawns the gate, and each spawn takes 0.2 to 0.3 s alone. Beside the other push legs on a loaded
// machine they pass bun's 5 s default: four spawns at 6% free memory on Oct 12, and a single MultiEdit spawn at 5.6 s
// on Oct 13 (push 51bc506bf). So the whole file gets 30 s. The tests check exit codes and decisions, not speed.
setDefaultTimeout(30_000);

let root = "";
beforeAll(() => {
  root = hookRoot();
});
afterAll(() => rmSync(root, { recursive: true, force: true }));

const runHook = (lifecycle: string, event: Record<string, unknown>, envExtra: Record<string, string> = {}) => runHookAt(root, lifecycle, event, envExtra);
const writeEvent = (rel: string, content: string) => writeEventAt(root, rel, content);

describe("gate rules --stdin: the write-time wall", () => {
  test("write violation blocks with rule id and note", () => {
    const reason = expectBlock(runHook("pretooluse", writeEvent(L3_TARGET, VIOLATION)), "violation write must block");
    expect(reason).toContain(L3_RULE);
    expect(reason).toContain("SseEmitter");
    expect(reason).toContain("no suppression comments");
    expect(reason).not.toContain("ast-grep-ignore");
  });

  test("the sole declaration of the literal passes by its shape, and the same call inside the emitter file still blocks", () => {
    expect(runHook("pretooluse", writeEvent(L3_EXEMPT, DECLARATION)).decision).toBeNull();
    expectBlock(runHook("pretooluse", writeEvent(L3_EXEMPT, VIOLATION)), "a path is no longer an exemption");
  });

  test("inline suppression is honored", () => {
    const suppressed = VIOLATION.replace("    out.write", `    // ast-grep-ignore: ${L3_RULE}\n    out.write`);
    expect(runHook("pretooluse", writeEvent(L3_TARGET, suppressed)).decision).toBeNull();
  });

  test("edit introducing a violation blocks", () => {
    const target = join(root, L3_TARGET);
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, "class Probe {\n    fun onDone(out: Writer) {\n        finish(out)\n    }\n}\n", "utf8");
    try {
      const result = runHook("pretooluse", {
        tool_name: "Edit",
        tool_input: { file_path: target, old_string: "finish(out)", new_string: 'out.write("message_stop")' },
        cwd: root,
      });
      expect(expectBlock(result, "edit introducing message_stop outside SseEmitter must block")).toContain(L3_RULE);
    } finally {
      rmSync(target, { force: true });
    }
  });

  test("an edit's new text is scanned as written: a $& in it is not the matched text", () => {
    const target = join(root, L3_TARGET);
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, "class Probe {\n    fun onDone(out: Writer) {\n        out.write(message_stop)\n    }\n}\n", "utf8");
    try {
      const edit = (text: string) =>
        runHook("pretooluse", { tool_name: "Edit", tool_input: { file_path: target, old_string: "message_stop", new_string: text }, cwd: root });
      expect(edit('"$&"').decision).toBeNull();
      expect(expectBlock(edit('"message_stop"'))).toContain(L3_RULE);
    } finally {
      rmSync(target, { force: true });
    }
  });

  // A NESTED WORKTREE binds to its own tree. A session that started in the main checkout and then
  // worked in .claude/worktrees/<wt> ran every edit against the MAIN checkout's root, so each rule's
  // path globs saw `.claude/worktrees/<wt>/…`: an exemption stopped binding and a legal edit was
  // blocked (2026-09-23: StatePaths.kt, the one file kt-state-paths-single-source exempts, refused).
  // Both directions are pinned: the exemption binds, and a violation still blocks.
  test("an edit inside a nested git worktree binds that worktree's globs", () => {
    const wt = join(root, ".claude", "worktrees", "wt");
    mkdirSync(wt, { recursive: true });
    writeFileSync(join(wt, ".git"), "gitdir: /nonexistent/.git/worktrees/wt\n", "utf8");
    cpSync(join(root, "sgconfig.yml"), join(wt, "sgconfig.yml"));
    cpSync(join(root, "quality", "rules"), join(wt, "quality", "rules"), { recursive: true });
    const at = (rel: string, content: string): Record<string, unknown> => ({
      tool_name: "Write",
      tool_input: { file_path: join(wt, rel), content },
      cwd: wt,
    });
    try {
      expect(
        runHook("pretooluse", at(L3_EXEMPT, DECLARATION)).decision,
        "the declaration's exemption must bind inside the worktree",
      ).toBeNull();
      expect(expectBlock(runHook("pretooluse", at(L3_TARGET, VIOLATION)), "a violation in the worktree must block")).toContain(L3_RULE);
    } finally {
      rmSync(join(root, ".claude"), { recursive: true, force: true });
    }
  });

  test("edit clean passes and multiedit applies sequentially", () => {
    const target = join(root, "features/turns/src/main/kotlin/splice/gateway/head/Boot.kt");
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, 'class Boot {\n    fun boot() {\n        embeddedServer(Netty, port = PORT, host = "127.0.0.1")\n    }\n}\n', "utf8");
    try {
      // The second edit's old text exists only once the first is applied, and the first alone is clean.
      const rebind = (host: string) =>
        runHook("pretooluse", {
          tool_name: "MultiEdit",
          tool_input: {
            file_path: target,
            edits: [
              { old_string: "PORT", new_string: "3099" },
              { old_string: 'port = 3099, host = "127.0.0.1"', new_string: `port = 3098, host = "${host}"` },
            ],
          },
          cwd: root,
        });
      expect(rebind("127.0.0.1").decision).toBeNull();
      expect(expectBlock(rebind("0.0.0.0"), "second edit rebinds to 0.0.0.0 — must block")).toContain("kt-embedded-server-loopback");
    } finally {
      rmSync(target, { force: true });
    }
  });

  test("non-write tool passes", () => {
    expect(runHook("pretooluse", { tool_name: "Bash", tool_input: { command: "ls" } }).decision).toBeNull();
  });

  test("outside repo passes", () => {
    expect(runHook("pretooluse", { tool_name: "Write", tool_input: { file_path: "/etc/hosts.test", content: VIOLATION } }).decision).toBeNull();
  });

  test("missing ast-grep fails CLOSED", () => {
    const reason = expectBlock(runHook("pretooluse", writeEvent(L3_TARGET, CLEAN), { PATH: "/nonexistent" }), "missing scanner must fail closed on pretooluse");
    expect(reason).toContain("HOOK POLICY INCOMPLETE");
  });

  test("a scanner that exits 1 without naming a finding fails CLOSED", () => {
    const at = hookRoot();
    try {
      mkdirSync(join(at, "node_modules", ".bin"), { recursive: true });
      for (const printed of ["", "{}", "[]"]) {
        writeFileSync(join(at, "node_modules", ".bin", "ast-grep"), `#!/bin/sh\nprintf '%s' '${printed}'\nexit 1\n`, { mode: 0o755 });
        const event = { tool_name: "Write", tool_input: { file_path: join(at, "docs", "NOTES.md"), content: "notes\n" }, cwd: at };
        expect(expectBlock(runHookAt(at, "pretooluse", event), `printed: ${printed}`)).toContain("HOOK POLICY INCOMPLETE");
      }
    } finally {
      rmSync(at, { recursive: true, force: true });
    }
  });
});

describe("gate rules --stdin: the contract", () => {
  test("an unknown lifecycle, a missing one, or --stdin mixed with another flag is refused with exit 2", () => {
    for (const argv of [["--stdin", "posttooluse"], ["--stdin", "stop"], ["--stdin"], ["--stdin", "pretooluse", "--prove-coverage"], ["--prove-coverage", "--stdin", "pretooluse"]]) {
      const proc = Bun.spawnSync([BUN, GATE, "rules", ...argv], { stdin: Buffer.from("{}"), stdout: "pipe", stderr: "pipe" });
      expect(proc.exitCode, `argv ${argv.join(" ")}`).toBe(2);
      expect(proc.stdout.toString()).toBe("");
    }
  });

  test("malformed or non-object stdin is not this wall's business: exit 0, no decision", () => {
    for (const stdin of ["", "not json", "[1,2]", "null"]) {
      const proc = Bun.spawnSync([BUN, GATE, "rules", "--stdin", "pretooluse"], { stdin: Buffer.from(stdin), stdout: "pipe", stderr: "pipe" });
      expect(proc.exitCode).toBe(0);
      expect(proc.stdout.toString()).toBe("");
    }
  });
});
