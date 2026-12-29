// The harness's commands when a program they start is missing, or hands over its output in pieces: the stand-ins are on PATH.
import { expect, test } from "bun:test";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

async function command(script: string, args: string[], env: Record<string, string> = {}) {
  const run = Bun.spawn([process.execPath, join(import.meta.dir, script), ...args],
    { env: { PATH: "/usr/bin:/bin", ...env }, stdout: "pipe", stderr: "pipe" });
  const [stderr, exitCode] = await Promise.all([new Response(run.stderr).text(), run.exited, new Response(run.stdout).text()]);
  return { stderr, exitCode };
}

test("the legacy baseline reports a Java that is not there", async () => {
  const { stderr, exitCode } = await command("legacy-baseline.ts", ["/no/such/java", "/no/such/splice.jar"]);
  expect(stderr).toContain("ENOENT");
  expect(exitCode).toBe(1);
});

test("the reference check reports a native host that is not there", async () => {
  const { stderr, exitCode } = await command("reference-smoke.ts", ["/no/such/codex-code-mode-host"]);
  expect(stderr).toContain("ENOENT");
  expect(exitCode).toBe(1);
});

test("the audio oracle's source keeps a character that git writes in two pieces", async () => {
  const dir = mkdtempSync(join(tmpdir(), "audio-source-"));
  const program = (name: string, body: string) => { writeFileSync(join(dir, name), `#!/bin/bash\n${body}\n`); chmodSync(join(dir, name), 0o755); };
  try {
    program("git", String.raw`printf 'caf\303'; sleep 0.3; printf '\251'`);
    program("cargo", "echo no build here >&2; exit 1");
    const { stderr } = await command("audio-cases.ts", [join(dir, "oracle")], { PATH: `${dir}:/usr/bin:/bin`, CODEX_REFERENCE_REPO: dir });
    expect(stderr).toContain("no build here");
    expect(readFileSync(join(dir, "oracle/native-audio.rs"), "utf8")).toBe("café");
  } finally { rmSync(dir, { recursive: true, force: true }); }
});
