import { expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { calibrate } from "../src/ci/calibrate.ts";

const put = (path: string, text: string) => { mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, text); };
const row = (path: string, time: string) => `<tr>\n<td class="indentPath">${path}</td>\n<td class="numeric">${time}</td>\n<td></td>\n</tr>\n`;
const suite = (name: string, time: number) => `<?xml version="1.0"?>\n<testsuite name="${name}" tests="1" skipped="0" failures="0" errors="0" timestamp="t" hostname="h" time="${time}">\n</testsuite>\n`;
const test_ = (path: string, reports: string) => ({ path, deps: [], kind: "test", actions: true, reports });

function artifacts(options: { main?: boolean; coreProfiled?: boolean } = {}): string {
  const dir = mkdtempSync(join(tmpdir(), "ci-calibrate-"));
  put(join(dir, "ci-plan-1/plan.json"), JSON.stringify({
    main: options.main ?? true,
    graph: [test_(":app:test", "app/build/test-results/test"), test_(":features-server:test", "features/server/build/test-results/test"), test_(":core:test", "core/build/test-results/test")],
    workers: [{ id: "source", tasks: [] }, { id: "jvm-0", tasks: [":app:test", ":features-server:test", ":core:test"] }, { id: "jvm-1", tasks: [":app:test", ":features-server:test"] }],
  }));
  put(join(dir, "gate-timings-1-jvm-0/build/reports/profile/p.html"), row(":app:test", "1m30.50s") + row(":features-server:test", "40.00s") + (options.coreProfiled === false ? "" : row(":core:test", "12.25s")) + row(":app:compileKotlin", "2m0s"));
  put(join(dir, "gate-timings-1-jvm-1/build/reports/profile/p.html"), row(":app:test", "1m0s") + row(":features-server:test", "20.00s"));
  for (const shard of [0, 1]) put(join(dir, `ci-receipt-1-jvm-${shard}/shards/_app_test.json`), JSON.stringify({ candidates: ["splice.app.ATest", "splice.app.BTest", "splice.app.Helper"] }));
  const reports = (shard: number) => join(dir, `ci-receipt-1-jvm-${shard}/reports`);
  put(join(reports(0), "app/build/test-results/test/TEST-splice.app.ATest.xml"), suite("splice.app.ATest", 3));
  put(join(reports(0), "app/build/test-results/test/TEST-splice.app.ATest$Inner.xml"), suite("splice.app.ATest$Inner", 2));
  put(join(reports(1), "app/build/test-results/test/TEST-splice.app.BTest.xml"), suite("splice.app.BTest", 7));
  put(join(reports(1), "features/server/build/test-results/test/TEST-splice.server.RoutesTest.xml"), suite("splice.server.RoutesTest", 11));
  put(join(reports(0), "core/build/test-results/test/TEST-splice.core.CoreTest.xml"), suite("splice.core.CoreTest", 5));
  return dir;
}

test("task weights sum a split suite's shards and class weights charge nested suites to their top-level class", () => {
  const { tasks, classes } = calibrate(artifacts());
  expect(tasks).toEqual({ ":app:test": 150.5, ":core:test": 12.25, ":features-server:test": 60 });
  // A manifest's helper without a result weighs zero; an unsplit suite's classes are not weighed.
  expect(classes).toEqual({ "splice.app.ATest": 5, "splice.app.BTest": 7, "splice.app.Helper": 0, "splice.server.RoutesTest": 11 });
});

test("calibration refuses a pull request's selection and an owned suite the profiles never timed", () => {
  expect(() => calibrate(artifacts({ main: false }))).toThrow("full main run");
  expect(() => calibrate(artifacts({ coreProfiled: false }))).toThrow("No profile time for :core:test");
});
