// door-link: `splice claude door` makes the move when the shell would not run the `claude` it links, because another
// one is first on PATH or the bin folder is not on it, and ends its answer with the line that changes that.
import { spawnSync } from "node:child_process";
import { afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { chmodSync, lstatSync, mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { Splice, freePort, mockHead } from "../server/lib/harness.ts";
import { lane } from "./lib/claude.ts";

// No test here is a claim about speed: a busy machine must not fail one on bun's default five seconds.
setDefaultTimeout(300_000);

let s: Splice;
afterEach(async () => {
  await s?.dispose();
});

/** A `claude` of its own in `folder`, as a package manager installs one. */
function install(folder: string): string {
  const file = join(folder, "claude");
  mkdirSync(folder, { recursive: true });
  writeFileSync(file, "#!/bin/sh\necho '2.1.326 (Claude Code)'\n");
  chmodSync(file, 0o755);
  return file;
}

/** What the same shell runs for `claude` once the line the answer gave it has been run. */
function claudeAfter(answer: string, path: string): string {
  const line = /`(export PATH=[^`]*)`/.exec(answer)?.[1];
  if (!line) throw new Error(`the answer gives no export line:\n${answer}`);
  return spawnSync("sh", ["-c", `${line}; command -v claude`], { env: { PATH: path }, encoding: "utf8" }).stdout.trim();
}

/** Boot a splice, and type `splice claude door` in a shell whose PATH starts with `path`. */
async function door(path: (bin: string, npm: string) => string[]) {
  s = await Splice.boot(
    mockHead({ key: "acme", command: "claude-acme", port: await freePort(), url: `http://127.0.0.1:${await freePort()}/v1`, model: "acme-large" }),
  );
  const bin = join(s.home, ".local", "bin");
  const npm = join(s.home, "npm-bin");
  const other = install(npm);
  const shell = [...path(bin, npm), "/usr/bin", "/bin"].join(":");
  const r = s.cli(["claude", "door"], undefined, { PATH: shell });
  return { r, bin, other, shell };
}

test("another claude first on PATH: the move is made, and the answer says what this shell still runs", async () => {
  const { r, bin, other, shell } = await door((bin, npm) => [npm, bin]);
  expect(r.code, r.out + r.err).toBe(0);
  expect(r.out).toContain(`but \`claude\` in this shell is still ${other}`);
  expect(claudeAfter(r.out, shell)).toBe(join(bin, "claude"));
  expect(lstatSync(join(bin, "claude")).isSymbolicLink()).toBe(true);
  expect(lane(s).lane).toBe("door");
});

test("the bin folder not on PATH: the move is made, and the answer gives the line that adds it", async () => {
  const { r, bin, shell } = await door((_, npm) => [npm]);
  expect(r.code, r.out + r.err).toBe(0);
  expect(claudeAfter(r.out, shell)).toBe(join(bin, "claude"));
  expect(lstatSync(join(bin, "claude")).isSymbolicLink()).toBe(true);
  expect(lane(s).lane).toBe("door");
});
