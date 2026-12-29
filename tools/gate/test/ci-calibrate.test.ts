import { afterAll, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { calibrate } from "../src/ci/calibrate.ts";

const folders: string[] = [];
afterAll(() => {
  for (const dir of folders) rmSync(dir, { recursive: true, force: true });
});

const put = (path: string, text: string) => { mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, text); };
const row = (path: string, time: string) => `<tr>\n<td class="indentPath">${path}</td>\n<td class="numeric">${time}</td>\n<td></td>\n</tr>\n`;
const suite = (name: string, time: number) => `<?xml version="1.0"?>\n<testsuite name="${name}" tests="1" skipped="0" failures="0" errors="0" timestamp="t" hostname="h" time="${time}">\n</testsuite>\n`;
const test_ = (path: string, reports: string) => ({ path, deps: [], kind: "test", actions: true, reports });

/** A run's downloaded artifacts. [coreTime] is the profile's text for :core:test, null for no row; [secondProfile] the folder of
 *  the second profile; [lost] a report whose file is gone from its worker's upload. */
function artifacts(options: { main?: boolean; coreTime?: string | null; secondProfile?: string; lost?: string } = {}): string {
  const dir = mkdtempSync(join(tmpdir(), "ci-calibrate-"));
  folders.push(dir);
  const { coreTime = "12.25s", secondProfile = "gate-timings-1-jvm-1" } = options;
  put(join(dir, "ci-plan-1/plan.json"), JSON.stringify({
    main: options.main ?? true,
    graph: [test_(":app:test", "app/build/test-results/test"), test_(":features-server:test", "features/server/build/test-results/test"), test_(":core:test", "core/build/test-results/test")],
    workers: [{ id: "source", tasks: [] }, { id: "jvm-0", tasks: [":app:test", ":features-server:test", ":core:test"] }, { id: "jvm-1", tasks: [":app:test", ":features-server:test"] }],
  }));
  put(join(dir, "gate-timings-1-jvm-0/build/reports/profile/p.html"), row(":app:test", "1m30.50s") + row(":features-server:test", "40.00s") + (coreTime === null ? "" : row(":core:test", coreTime)) + row(":app:compileKotlin", "2m0s"));
  put(join(dir, secondProfile, "build/reports/profile/p.html"), row(":app:test", "1m0s") + row(":features-server:test", "20.00s"));
  const receipt = (index: number, selected: Record<string, string[]>, times: [folder: string, name: string, time: number][]) => {
    const folder = join(dir, `ci-receipt-1-jvm-${index}`);
    for (const [task, classes] of Object.entries(selected)) {
      const candidates = task === ":app:test" ? ["splice.app.ATest", "splice.app.BTest", "splice.app.Helper"] : ["splice.server.RoutesTest"];
      put(join(folder, "shards", `${task.replaceAll(":", "_")}.json`), JSON.stringify({ task, candidates, selected: classes, index, count: 2 }));
    }
    const files = times.map(([module, name]) => ({ path: `${module}/build/test-results/test/TEST-${name}.xml`, hash: "" }));
    put(join(folder, "receipt.json"), JSON.stringify({ worker: `jvm-${index}`, ok: true, files }));
    times.forEach(([, name, time], at) => {
      if (name !== options.lost) put(join(folder, "reports", files[at]!.path), suite(name, time));
    });
  };
  receipt(0, { ":app:test": ["splice.app.ATest", "splice.app.Helper"], ":features-server:test": [] },
    [["app", "splice.app.ATest", 3], ["app", "splice.app.ATest$Inner", 2], ["core", "splice.core.CoreTest", 5]]);
  receipt(1, { ":app:test": ["splice.app.BTest"], ":features-server:test": ["splice.server.RoutesTest"] },
    [["app", "splice.app.BTest", 7], ["features/server", "splice.server.RoutesTest", 11]]);
  return dir;
}

test("task weights sum a split suite's shards and class weights charge nested suites to their top-level class", () => {
  const { tasks, classes } = calibrate(artifacts());
  expect(tasks).toEqual({ ":app:test": 150.5, ":core:test": 12.25, ":features-server:test": 60 });
  // A manifest's helper without a result weighs zero; an unsplit suite's classes are not weighed.
  expect(classes).toEqual({ "splice.app.ATest": 5, "splice.app.BTest": 7, "splice.app.Helper": 0, "splice.server.RoutesTest": 11 });
});

test("calibration refuses a pull request's selection, and times or reports that are not complete", () => {
  expect(() => calibrate(artifacts({ main: false }))).toThrow("full main run");
  expect(() => calibrate(artifacts({ coreTime: null }))).toThrow("No profile time for :core:test");
  expect(() => calibrate(artifacts({ coreTime: "N/A" }))).toThrow('Unreadable profile time "N/A" for :core:test');
  expect(calibrate(artifacts({ coreTime: "0s" })).tasks[":core:test"]).toBe(0);
  // Two profiles of worker 0 and none of worker 1.
  expect(() => calibrate(artifacts({ secondProfile: "gate-timings-2-jvm-0" }))).toThrow("Expected one profile from each of jvm-0, jvm-1");
  // Without its report BTest would be taken for a helper and weigh nothing.
  expect(() => calibrate(artifacts({ lost: "splice.app.BTest" }))).toThrow("TEST-splice.app.BTest.xml of jvm-1");
});
