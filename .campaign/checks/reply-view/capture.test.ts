// rv-capture: capture.ts clears from the folder --out names only what an earlier run of it left, and its report says
// when a fold did not open and when a reply is cut off where nobody can reach the rest. Each run is in a throwaway
// checkout, whose copy of the host fixture a test may break.
import { afterAll, expect, test } from "bun:test";
import { spawnSync } from "node:child_process";
import { appendFileSync, cpSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { ROOT } from "./lib/rv.ts";

const CHECKS = ".campaign/checks";
const checkouts: string[] = [];
afterAll(() => {
  for (const c of checkouts) rmSync(c, { recursive: true, force: true });
});

function checkout(): string {
  const root = mkdtempSync(join(tmpdir(), "rv-capture-"));
  checkouts.push(root);
  expect(spawnSync("git", ["init", "-q", root]).status).toBe(0);
  const copy = (path: string) => {
    mkdirSync(dirname(join(root, CHECKS, path)), { recursive: true });
    cpSync(join(ROOT, CHECKS, path), join(root, CHECKS, path), { recursive: true });
  };
  for (const path of ["reply-view/capture.ts", "reply-view/lib", "reply-view/fixtures", "console-night-deck/lib"]) copy(path);
  for (const dir of ["app", "node_modules", "tools"]) symlinkSync(join(ROOT, dir), join(root, dir));
  return root;
}

const capture = (root: string, args: string[], env: Record<string, string> = {}) =>
  spawnSync(process.execPath, [join(root, CHECKS, "reply-view/capture.ts"), ...args], {
    cwd: root, encoding: "utf8", env: { ...process.env, CAPTURE_HERE: "1", ...env },
  });

/** The report of [scene] drawn on a host fixture with [more] added to its [file]: one line for each width and theme. */
function report(scene: string, file: string, more: string): string[] {
  const root = checkout();
  appendFileSync(join(root, CHECKS, "reply-view/fixtures", file), more);
  const r = capture(root, [scene, "--out", "shots"]);
  expect(r.status, r.stderr).toBe(0);
  const lines = readFileSync(join(root, "shots/report.txt"), "utf8").trim().split("\n");
  expect(lines).toHaveLength(4);
  return lines;
}

test("--out . leaves the checkout as it was, without an earlier run's pictures and report", () => {
  const root = checkout();
  for (const f of ["history-night-375.png", "page-day-3840-screen.png", "report.txt", "not-a-capture.png"]) writeFileSync(join(root, f), "from before");
  // a browser that does not exist: the run stops once its folder is ready
  const r = capture(root, ["history", "--out", "."], { SCREEN_REVIEW_BROWSER: join(root, "no-browser") });
  expect(r.stderr).toContain("no-browser");
  expect(readdirSync(root).sort()).toEqual([".campaign", ".git", "app", "node_modules", "not-a-capture.png", "tools"]);
}, 60_000);

test("the open scene fails when a fold does not open", () => {
  for (const line of report("open", "host.js", '\ndocument.addEventListener("click", (e) => e.preventDefault(), true);\n')) {
    expect(line).toMatch(/: failed: \d+ folds stayed closed$/);
  }
}, 180_000);

test("a reply cut off past the reader's edge is reported", () => {
  for (const line of report("history", "host.css", "\n.rv .rv-md { overflow-x: clip; }\n.rv .rv-md p { width: 4000px; }\n")) {
    expect(line).toMatch(/spills: p\. reaches \d+ past \d+/);
  }
}, 180_000);
