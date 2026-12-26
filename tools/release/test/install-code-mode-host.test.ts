// install.sh asks the jar it is about to make live whether it can run code mode on this machine (`check-code-mode`),
// before it touches the install. On Dec 15, 2026 a jar built on a Mac, which holds the code-mode host of that Mac alone,
// was installed on a Linux server: the installer said "installed", `splice doctor` passed, and from the next turn every
// tool call on the ChatGPT provider failed. A jar that answers 3 (splice.toml turns code mode on and this jar lacks the
// host a build for this machine holds) is refused with the install it would replace left as it was. A jar that answers
// 0 with a line (no provider has code mode on yet, or no build holds a host for this machine, as on an Intel Mac)
// installs, and the line is printed. A jar from before the verb cannot say, and installs as it always did.
//
// The jar's own answer is DoctorCodeModeBuildTest's (a real build with its hosts taken out); here java is the
// fixture's fake, answering the verb with the exit and the words such a jar gives.
import { afterAll, describe, expect, test } from "bun:test";
import { renameSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { type Box, exe, flatInstall, install, removeSandboxes, sandbox, tree } from "./install-fixture.ts";

afterAll(removeSandboxes);

const REFUSAL = [
  "splice: this build cannot run code mode on this machine: This splice artifact has no pinned native code-mode host for linux-amd64. Models that run tools only through code mode fail every tool call on codex.",
  "splice:   fix: install this machine's release build (the release installer takes it), or build the jar with -Psplice.allPlatforms=true",
  "splice:   to install this build as it is, turn code mode off first: code_mode = false under [providers.<name>.quirks] in splice.toml",
].join("\n");

const NOTE = [
  "splice: note: This splice artifact has no pinned native code-mode host for linux-amd64. On this build, a provider with code mode on fails every tool call of the models that run tools only through it.",
  "splice:   fix: install this machine's release build (the release installer takes it), or build the jar with -Psplice.allPlatforms=true",
].join("\n");

/** Makes the candidate jar answer `check-code-mode` with [exit], [said] on stdout and [complaint] on stderr. Every
 *  other verb is the fixture's. */
function answers(box: Box, exit: number, said: string, complaint = "") {
  const fixture = join(box.bin, "java.fixture");
  renameSync(join(box.bin, "java"), fixture);
  const stdout = join(box.dir, "check-code-mode.stdout");
  const stderr = join(box.dir, "check-code-mode.stderr");
  writeFileSync(stdout, said === "" ? "" : `${said}\n`);
  writeFileSync(stderr, complaint === "" ? "" : `${complaint}\n`);
  exe(join(box.bin, "java"), `#!/usr/bin/env bash
case "$*" in
  *" check-code-mode") cat ${JSON.stringify(stdout)}; cat ${JSON.stringify(stderr)} >&2; exit ${exit} ;;
esac
exec ${JSON.stringify(fixture)} "$@"
`);
}

describe("install.sh asks the jar whether it can run code mode on this machine before it replaces anything", () => {
  test("a jar made for another machine, under a splice.toml with code mode on, is refused and the install it would replace is untouched", async () => {
    const box = sandbox();
    flatInstall(box, "9.8.0");
    const before = tree(box.share);
    answers(box, 3, REFUSAL);

    const r = await install(box);

    expect(r.code).toBe(1);
    expect(r.out).toContain(REFUSAL);
    expect(r.out).toContain("splice: nothing was installed");
    expect(r.out).not.toContain("splice: installed");
    expect(tree(box.share)).toEqual(before);
  });

  test("a jar with a line to say and nothing to refuse installs, and the line is printed", async () => {
    const box = sandbox();
    answers(box, 0, NOTE);

    const r = await install(box);

    expect(r.code).toBe(0);
    expect(r.out).toContain(NOTE);
    expect(r.out).toContain("splice: installed 9.9.9");
  });

  test("a jar from before the verb answers it as an unknown command, and installs with nothing said about code mode", async () => {
    const box = sandbox();
    answers(box, 2, "", "usage: splice [setup|launch <claude|claude-desktop>|…]");

    const r = await install(box);

    expect(r.code).toBe(0);
    expect(r.out).toContain("splice: installed 9.9.9");
    expect(r.out).not.toContain("code mode");
    expect(r.out).not.toContain("usage: splice");
  });
});
