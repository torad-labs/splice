// `release hub <sha>` keeps the pair a maintainer then qualifies, so what it keeps is a whole pair, built from that sha,
// whatever else is building at the time.
import { afterAll, expect, setDefaultTimeout, test } from "bun:test";
import { existsSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { checkout, ended, removeCheckouts } from "./build-fixture.ts";

setDefaultTimeout(60_000);
afterAll(() => removeCheckouts());

/** Links both binaries, each naming the commit it was built from. With HOLD it says it has started and waits for a word
 *  to go on; with NO_FRONT the second binary does not come out. */
const LINK = `
import { existsSync, mkdirSync, writeFileSync } from "node:fs";
const commit = Bun.spawnSync(["git", "rev-parse", "--short=9", "HEAD"]).stdout.toString().trim();
const { HOLD, NO_FRONT } = process.env;
if (HOLD) {
  writeFileSync(HOLD + "/started", "");
  while (!existsSync(HOLD + "/go-on")) Bun.sleepSync(20);
}
for (const b of NO_FRONT ? ["holder"] : ["holder", "front"]) {
  const out = "integrations/mcp-hub/build/bin/linuxX64/" + b + "ReleaseExecutable";
  mkdirSync(process.cwd() + "/" + out, { recursive: true });
  writeFileSync(process.cwd() + "/" + out + "/" + b + ".kexe", b + " of " + commit);
}
`;

const pairIn = (dir: string): string[] => ["splice-mcp-holder", "splice-mcp-front"].map((name) => readFileSync(join(dir, name), "utf8"));

test("a build with one binary missing keeps nothing, so the next one can keep the pair", async () => {
  const repo = checkout({ gate: LINK });
  const short = repo.first.slice(0, 9);
  const half = await ended(repo.start("hub", short, { NO_FRONT: "1" }));
  expect(half.output).toContain("frontReleaseExecutable, found 0");
  expect(half.code).toBe(1);
  expect(existsSync(repo.kept) ? readdirSync(repo.kept) : []).toEqual([]);

  const whole = await ended(repo.start("hub", short));
  expect(whole.output).toContain(`bun tools/release hub pin ${short}`);
  expect(whole.code).toBe(0);
  expect(readdirSync(repo.kept)).toEqual([short]);
  expect(pairIn(join(repo.kept, short))).toEqual([`holder of ${short}`, `front of ${short}`]);

  const again = await ended(repo.start("hub", short));
  expect(again.output).toContain("is already kept; a kept pair is never rebuilt over");
  expect(again.code).toBe(1);
});

test("two commits built at once each keep their own pair", async () => {
  const repo = checkout({ gate: LINK });
  const second = repo.commit("second").slice(0, 9);
  const first = repo.first.slice(0, 9);
  const slow = repo.start("hub", first, { HOLD: repo.dir });
  while (!existsSync(join(repo.dir, "started")) && slow.exitCode === null) await Bun.sleep(20);
  const quick = await ended(repo.start("hub", second));
  writeFileSync(join(repo.dir, "go-on"), "");
  const held = await ended(slow);
  expect(quick.output).toContain(`kept ${join(repo.kept, second)}`);
  expect(quick.code).toBe(0);
  expect(held.output).toContain(`kept ${join(repo.kept, first)}`);
  expect(held.code).toBe(0);
  expect(pairIn(join(repo.kept, first))).toEqual([`holder of ${first}`, `front of ${first}`]);
  expect(pairIn(join(repo.kept, second))).toEqual([`holder of ${second}`, `front of ${second}`]);
});
