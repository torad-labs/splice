// Runs the gate as CI does, in a small repository of its own, on code a person might commit.
import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { cpSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";

const { repoRoot } = layout();
let repo: string;

const put = (file: string, text: string): void => {
  mkdirSync(dirname(join(repo, file)), { recursive: true });
  writeFileSync(join(repo, file), text);
};

function gate(...args: string[]): { code: number; out: string } {
  const ran = Bun.spawnSync([process.execPath, join(repo, "tools/gate/index.ts"), ...args], { cwd: repo });
  if (ran.exitCode === null) throw new Error(`Gate process ended without an exit code (signal ${ran.signalCode}).`);
  return { code: ran.exitCode, out: ran.stdout.toString() + ran.stderr.toString() };
}

beforeEach(() => {
  repo = realpathSync(mkdtempSync(join(tmpdir(), "splice-gate-")));
  Bun.spawnSync(["git", "init", "-q", repo]);
  for (const part of ["index.ts", "config", "src"]) cpSync(join(repoRoot, "tools/gate", part), join(repo, "tools/gate", part), { recursive: true });
  for (const other of ["tools/e2e", "tools/release"]) symlinkSync(join(repoRoot, other), join(repo, other));
  symlinkSync(join(repoRoot, "node_modules"), join(repo, "node_modules"));
  cpSync(join(repoRoot, "settings.gradle.kts"), join(repo, "settings.gradle.kts"));
  put("quality/rules/test-worth-baseline.tsv", "# older\n");
  put("quality/rules/dead-ends-baseline.tsv", "# older\n");
});
afterEach(() => rmSync(repo, { recursive: true, force: true }));

const kotlinTest = (body: string): string => `package demo\n\nclass SenderTest {\n    @Test\n    fun sends() {\n${body}\n    }\n}\n`;
const SENDER_TEST = "core/src/test/kotlin/demo/SenderTest.kt";

describe("tests that catch nothing", () => {
  test.each([
    ["asserts-nothing", "        Sender().send(\"hello\")"],
    ["echo", "        val sender = Sender(FakeModel(\"hello\"))\n        assertEquals(\"hello\", sender.send())"],
    ["counts-calls", "        val model = FakeModel()\n        Sender(model).send(\"hello\")\n        assertEquals(1, model.calls)"],
    ["no-entrance", "        assertEquals(\"HELLO there\", Sender().shout(\"hello\"))"],
  ])("%s is rejected in Kotlin", (fault, body) => {
    put(SENDER_TEST, kotlinTest(body));
    const { code, out } = gate("tests");
    expect(out).toContain(`${fault}: ${SENDER_TEST}`);
    expect(code).toBe(1);
  });

  test("one that sends a real request and reads the answer passes", () => {
    put(SENDER_TEST, kotlinTest("        val client = HttpClient(CIO)\n        assertEquals(\"hello\", client.post(url) { setBody(\"hello\") }.bodyAsText())"));
    expect(gate("tests").code).toBe(0);
  });

  test("one whose helper opens the socket passes, and one that only mocks HTTP does not", () => {
    put("core/src/test/kotlin/demo/Wire.kt", "package demo\n\nfun ask(text: String): String = Socket(\"127.0.0.1\", port).use { it.exchange(text) }\n");
    put(SENDER_TEST, kotlinTest("        assertEquals(\"answer\", ask(\"question\"))"));
    expect(gate("tests").code).toBe(0);
    put(SENDER_TEST, kotlinTest("        val client = HttpClient(MockEngine { respond(\"answer\") })\n        assertEquals(\"answer\", client.get(url))"));
    expect(gate("tests").code).toBe(1);
  });

  test("TypeScript is judged too", () => {
    put("web/send.test.ts", 'import { test, expect } from "bun:test";\ntest("sends", () => { expect(send(fake("hello"))).toBe("hello"); });\n');
    expect(gate("tests").out).toContain("echo: web/send.test.ts");
    put("web/send.test.ts", 'import { test, expect } from "bun:test";\ntest("sends", async () => { expect(await (await fetch(url)).text()).toBe("hello"); });\n');
    expect(gate("tests").code).toBe(0);
  });

  test("an older one stays allowed, a second does not, and shrinking never lets one in", () => {
    put(SENDER_TEST, kotlinTest("        Sender().send(\"hello\")"));
    put("quality/rules/test-worth-baseline.tsv", `asserts-nothing\t${SENDER_TEST}\t1\n`);
    expect(gate("tests").code).toBe(0);
    put(SENDER_TEST, `${kotlinTest("        Sender().send(\"hello\")")}\nclass OtherTest {\n    @Test\n    fun again() {\n        Sender().send(\"x\")\n    }\n}\n`);
    expect(gate("tests").code).toBe(1);
    expect(gate("tests", "--shrink").code).toBe(1);
    rmSync(join(repo, SENDER_TEST));
    expect(gate("tests").out).toContain("--shrink");
    expect(gate("tests", "--shrink").code).toBe(0);
    expect(readFileSync(join(repo, "quality/rules/test-worth-baseline.tsv"), "utf8")).not.toContain(SENDER_TEST);
  });
});

const SOURCE = "features/demo/src/main/kotlin/demo/Say.kt";
const says = (text: string): string => `package demo\n\nclass Say {\n    val text = "${text}"\n}\n`;

describe("messages that hand the work back", () => {
  test.each([
    "every slot is taken; try again later",
    "This chat has a draft. Finish or save it first.",
    "An upgrade is already running.",
    "another save is under way; wait for it",
    "the file exists; move it aside",
    "its turn did not stop, so nothing was started",
  ])("%s", (text) => {
    put(SOURCE, says(text));
    const { code, out } = gate("dead-ends");
    expect(out).toContain(`${SOURCE}:4`);
    expect(code).toBe(1);
  });

  test.each([
    "a turn is running. Stop it and restart now with --now, or it restarts when the turn ends",
    "restarting when this turn ends",
    "splice will try again in 5 s",
    "the script was not run again",
    "Try again",
  ])("%s is fine", (text) => {
    put(SOURCE, says(text));
    expect(gate("dead-ends")).toEqual({ code: 0, out: expect.stringContaining("PASS") });
  });

  test("the write hook stops one before it reaches the disk, and lets an older one be edited around", () => {
    for (const [older, answer] of [["# older\n", "block"], [`${SOURCE}\t1\n`, ""]] as const) {
      const root = mkdtempSync(join(tmpdir(), "splice-hook-"));
      try {
        cpSync(join(repoRoot, "sgconfig.yml"), join(root, "sgconfig.yml"));
        cpSync(join(repoRoot, "quality/rules"), join(root, "quality/rules"), { recursive: true });
        writeFileSync(join(root, "quality/rules/dead-ends-baseline.tsv"), older);
        const ran = Bun.spawnSync([process.execPath, join(repoRoot, "tools/gate/index.ts"), "rules", "--stdin", "pretooluse"], {
          stdin: Buffer.from(JSON.stringify({ tool_name: "Write", cwd: root, tool_input: { file_path: join(root, SOURCE), content: says("its turn did not stop, so nothing was started") } })),
          env: { ...process.env, SPLICE_HOOK_ROOT: root },
        });
        const out = ran.stdout.toString();
        expect(out === "" ? "" : JSON.parse(out).decision).toBe(answer);
      } finally {
        rmSync(root, { recursive: true, force: true });
      }
    }
  });
});
