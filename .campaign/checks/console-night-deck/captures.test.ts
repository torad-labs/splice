// nd-captures: each capture script puts its pictures in the folder --out names, or in its own under
// build/night-deck-captures/ when none is named, and clears from that folder only what an earlier run of it left. Each
// runs in a throwaway checkout, with a browser that does not exist: it stops once its folder is ready.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { copyFileSync, cpSync, mkdirSync, mkdtempSync, readdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ROOT } from "./lib/deck.ts";

const HERE = ".campaign/checks/console-night-deck";
const SCRIPTS = [
  { script: "capture-port.ts", own: "port-here", picture: "accounts-rail-night-1440.png" },
  { script: "capture-reader.ts", own: "reader-here", picture: "talk-whole-day-390.png" },
  { script: "capture-zoom.ts", own: "zoom-here", picture: "sessions-open-2560-window-night.png" },
];

const checkouts: string[] = [];
afterAll(() => {
  for (const c of checkouts) rmSync(c, { recursive: true, force: true });
});

function checkout(script: string): string {
  const root = mkdtempSync(join(tmpdir(), "nd-captures-"));
  checkouts.push(root);
  expect(spawnSync("git", ["init", "-q", root]).status).toBe(0);
  cpSync(join(import.meta.dir, "lib"), join(root, HERE, "lib"), { recursive: true });
  copyFileSync(join(import.meta.dir, script), join(root, HERE, script));
  // tools: lib/deck.ts takes its made-up gateway from tools/console/deck-stub.ts
  for (const dir of ["node_modules", "tools"]) symlinkSync(join(ROOT, dir), join(root, dir));
  return root;
}

/** What is left in [folder] of the checkout after [script] ran over an earlier run's files and one that is not its own. */
function leftIn(root: string, folder: string, script: string, picture: string, args: string[]): string[] {
  const dir = join(root, folder);
  mkdirSync(dir, { recursive: true });
  for (const f of [picture, "report.txt", "not-a-capture.png"]) writeFileSync(join(dir, f), "from before");
  const r = spawnSync(process.execPath, [join(root, HERE, script), ...args], {
    cwd: root, encoding: "utf8", env: { ...process.env, SCREEN_REVIEW_BROWSER: join(root, "no-browser") },
  });
  expect(r.stderr, "it got as far as starting the browser").toContain("no-browser");
  return readdirSync(dir).sort();
}

for (const { script, own, picture } of SCRIPTS) {
  test(`${script} with no --out uses its own folder`, () => {
    expect(leftIn(checkout(script), `build/night-deck-captures/${own}`, script, picture, [])).toEqual(["not-a-capture.png"]);
  }, 60_000);

  test(`${script} --out . leaves the checkout as it was`, () => {
    expect(leftIn(checkout(script), ".", script, picture, ["--out", "."])).toEqual([".campaign", ".git", "node_modules", "not-a-capture.png", "tools"]);
  }, 60_000);
}
