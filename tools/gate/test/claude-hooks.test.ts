// The Claude Code side of the write-time wall: the commands .claude/settings.json hands to a shell, run as Claude Code
// runs them, and the walk that finds the repository for the hook modules.
import { afterAll, describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();
const scratch = realpathSync(mkdtempSync(join(tmpdir(), "claude hooks ")));
afterAll(() => rmSync(scratch, { recursive: true, force: true }));

interface Settings {
  readonly hooks: { readonly PreToolUse: readonly { readonly hooks: readonly { readonly command: string }[] }[] };
}

const spaced = join(scratch, "my repo");
symlinkSync(repoRoot, spaced);

/** The hook command that names [gate], run by a shell in a checkout whose path holds a space. */
function runCommand(gate: string, target: string, content: string) {
  const settings = JSON.parse(readFileSync(join(repoRoot, ".claude", "settings.json"), "utf8")) as Settings;
  const commands = settings.hooks.PreToolUse.flatMap((entry) => entry.hooks.map((hook) => hook.command));
  const named = commands.filter((command) => command.includes(gate));
  expect(named).toHaveLength(1);
  const file_path = join(spaced, target);
  return Bun.spawnSync(["sh", "-c", named[0]!], {
    stdin: Buffer.from(JSON.stringify({ tool_name: "Write", tool_input: { file_path, content }, cwd: spaced })),
    env: {
      ...process.env,
      PATH: `${dirname(process.execPath)}:${process.env.PATH}`,
      CLAUDE_PROJECT_DIR: spaced,
      SPLICE_HOOK_ROOT: spaced,
    },
  });
}

describe("the hook commands in a checkout whose path holds a space", () => {
  test("the rules wall blocks a violation", () => {
    const violation = 'class Probe {\n    fun endTurn(out: Writer) {\n        out.write("message_stop")\n    }\n}\n';
    const ran = runCommand("tools/gate rules", "core/src/main/kotlin/splice/core/Probe.kt", violation);
    expect(ran.stdout.toString()).toContain("kt-l3-sole-wire-terminals");
  });

  test("the no-python guard refuses a Python file", () => {
    const ran = runCommand("tools/gate no-python", "tools/probe.py", "print('hi')\n");
    expect(ran.stdout.toString() + ran.stderr.toString()).toContain("tools/probe.py");
    expect(ran.stderr.toString()).not.toContain("Module not found");
  });
});

test("a nested sgconfig.yml with no .claude beside it does not stop the walk to the repository", () => {
  const root = join(scratch, "outer");
  const nested = join(root, "nested");
  mkdirSync(join(root, ".claude"), { recursive: true });
  mkdirSync(nested);
  writeFileSync(join(root, "sgconfig.yml"), "");
  writeFileSync(join(nested, "sgconfig.yml"), "");
  const module = join(repoRoot, ".claude", "hooks", "lib", "project_root.ts");
  const script = `import { findProjectRoot } from ${JSON.stringify(module)}; console.log(findProjectRoot(process.argv[1]));`;
  const env = { ...process.env, CLAUDE_PROJECT_DIR: "" };
  const ran = Bun.spawnSync([process.execPath, "-e", script, nested], { env });
  expect(ran.stderr.toString()).toBe("");
  expect(ran.stdout.toString().trim()).toBe(root);
});
