// Runs the gate as CI does, in a small repository of its own, on code a person might commit.
import { afterEach, beforeEach, describe, expect, test } from "bun:test";
import { chmodSync, cpSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { layout } from "../src/lib/repo.ts";
import { hookRoot, runHookAt, writeEventAt } from "./write-hook.ts";

const { repoRoot } = layout();
let repo: string;

const put = (file: string, text: string): void => {
  mkdirSync(dirname(join(repo, file)), { recursive: true });
  writeFileSync(join(repo, file), text);
};

function gate(...args: string[]): { code: number; out: string } {
  // Outside CI a change starts where its branch left main; these tests move main themselves.
  const ran = Bun.spawnSync([process.execPath, join(repo, "tools/gate/index.ts"), ...args], { cwd: repo, env: { ...process.env, GITHUB_ACTIONS: "" } });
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

  test("a test after a class that hands an interface on is seen", () => {
    const recorder = "class Recorder(inner: Sink) : Sink by inner {\n    override fun send() = Unit\n}\n\nclass ";
    put(SENDER_TEST, kotlinTest("        Sender().send(\"hello\")").replace("class ", recorder));
    expect(gate("tests").out).toContain(`asserts-nothing: ${SENDER_TEST}`);
  });

  test("TypeScript is judged too", () => {
    put("web/send.test.ts", 'import { test, expect } from "bun:test";\ntest("sends", () => { expect(send(fake("hello"))).toBe("hello"); });\n');
    expect(gate("tests").out).toContain("echo: web/send.test.ts");
    put("web/send.test.ts", 'import { test, expect } from "bun:test";\ntest("sends", async () => { expect(await (await fetch(url)).text()).toBe("hello"); });\n');
    expect(gate("tests").code).toBe(0);
  });

  test("one a function registers is judged with what its callers hand it", () => {
    const registeredBy = (body: string): string => `import { test, expect } from "bun:test";
function scenario(name: string, run: () => Promise<void>) {
  test(name, async () => { await run(); });
}
scenario("sends", async () => { ${body} });
`;
    put("web/send.test.ts", registeredBy('await send("hello");'));
    expect(gate("tests").out).toContain("asserts-nothing: web/send.test.ts");
    put("web/send.test.ts", registeredBy('expect(await (await fetch(url)).text()).toBe("hello");'));
    expect(gate("tests")).toEqual({ code: 0, out: expect.stringContaining("of 1 older tests") });
  });

  test("a helper counts under the name a test imports it by", () => {
    put("web/test/helper.ts", "export async function runCase() { expect((await fetch(url)).status).toBe(200); }\n");
    put("web/test/send.test.ts", 'import { runCase as exercise } from "./helper.ts";\ntest("sends", () => exercise());\n');
    expect(gate("tests")).toEqual({ code: 0, out: expect.stringContaining("PASS") });
  });

  test("a deleted file is not judged, and a copy of the repository without git is", () => {
    put(SENDER_TEST, kotlinTest("        Sender().send(\"hello\")"));
    Bun.spawnSync(["git", "add", SENDER_TEST], { cwd: repo });
    rmSync(join(repo, SENDER_TEST));
    expect(gate("tests").code).toBe(0);
    rmSync(join(repo, ".git"), { recursive: true });
    expect(gate("tests").code).toBe(0);
    put(SENDER_TEST, kotlinTest("        Sender().send(\"hello\")"));
    expect(gate("tests").out).toContain(`asserts-nothing: ${SENDER_TEST}`);
  });

  test("an older one stays allowed, a second does not, and shrinking never lets one in", () => {
    put(SENDER_TEST, kotlinTest("        Sender().send(\"hello\")"));
    put("quality/rules/test-worth-baseline.tsv", `asserts-nothing\t${SENDER_TEST}\t1\n`);
    expect(gate("tests").code).toBe(0);
    put(SENDER_TEST, `${kotlinTest("        Sender().send(\"hello\")")}\nclass OtherTest {\n    @Test\n    fun again() {\n        Sender().send(\"x\")\n    }\n}\n`);
    expect(gate("tests").code).toBe(1);
    expect(gate("tests", "--shrink").code).toBe(1);
    rmSync(join(repo, SENDER_TEST));
    expect(gate("tests").code).toBe(0);
    expect(gate("tests", "--shrink").code).toBe(0);
    expect(readFileSync(join(repo, "quality/rules/test-worth-baseline.tsv"), "utf8")).not.toContain(SENDER_TEST);
  });
});

test("a fault that main no longer has cannot come back, whatever the stored number says", () => {
  const git = (...args: string[]) => {
    const ran = Bun.spawnSync(["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", ...args], { cwd: repo });
    if (ran.exitCode !== 0) throw new Error(ran.stderr.toString());
  };
  const refusal = "web/send.js", test = (name: string): string => kotlinTest("        Sender().send(\"hello\")").replace("fun sends", `fun ${name}`);
  put(refusal, "");
  put(SENDER_TEST, "package demo\n");
  put("quality/rules/test-worth-baseline.tsv", `asserts-nothing\t${SENDER_TEST}\t1\n`);
  put("quality/rules/dead-ends-baseline.tsv", `${refusal}\t1\n`);
  git("add", "web", "core", "quality");
  git("commit", "-qm", "main");
  git("update-ref", "refs/remotes/origin/main", "HEAD");
  expect([gate("tests").code, gate("dead-ends").code]).toEqual([0, 0]);
  put(SENDER_TEST, test("again"));
  put(refusal, 'export const no = "An upgrade is already running.";\n');
  expect([gate("tests").code, gate("dead-ends").code]).toEqual([1, 1]);
  // Once main has them, they are older ones again.
  git("commit", "-qam", "main has them");
  git("update-ref", "refs/remotes/origin/main", "HEAD");
  expect([gate("tests").code, gate("dead-ends").code]).toEqual([0, 0]);
});

test.each([
  ["tests", "test-worth", "--shrink Sender"],
  ["tests", "test-worth", "--list Sender echo"],
  ["dead-ends", "dead-ends", "--shrink --list"],
])("%s refuses options it would ignore, and leaves %s's baseline alone: %s", (verb, wall, options) => {
  expect(gate(verb, ...options.split(" ")).code).toBe(2);
  expect(readFileSync(join(repo, `quality/rules/${wall}-baseline.tsv`), "utf8")).toBe("# older\n");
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

  test("a baseline row without a count is an error, not a file allowed any number", () => {
    put(SOURCE, says("An upgrade is already running."));
    put("quality/rules/dead-ends-baseline.tsv", `${SOURCE}\tbad\n`);
    const { code, out } = gate("dead-ends");
    expect(out).toContain("is not a file and a count");
    expect(code).toBe(1);
  });

  // Root reads every folder, whatever its mode.
  test.skipIf(process.getuid?.() === 0)("a folder that cannot be read fails the check, not passes as empty", () => {
    put(SOURCE, says("An upgrade is already running."));
    const folder = dirname(join(repo, SOURCE));
    chmodSync(folder, 0o000);
    try {
      const { code, out } = gate("dead-ends");
      expect(out).toContain("EACCES");
      expect(code).toBe(1);
    } finally {
      chmodSync(folder, 0o755);
    }
  });

  test("the write hook stops one before it reaches the disk, and lets an older one be edited around", () => {
    for (const [older, answer] of [["# older\n", "block"], [`${SOURCE}\t1\n`, undefined]] as const) {
      const root = hookRoot();
      try {
        writeFileSync(join(root, "quality/rules/dead-ends-baseline.tsv"), older);
        const event = writeEventAt(root, SOURCE, says("its turn did not stop, so nothing was started"));
        expect(runHookAt(root, "pretooluse", event).decision?.decision).toBe(answer);
      } finally {
        rmSync(root, { recursive: true, force: true });
      }
    }
  });
});
