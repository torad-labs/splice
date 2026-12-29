// The sign-in check reports a missing prerequisite by name, in its report, instead of failing on the way to it.
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import type { Report } from "../../src/lib/signin-registry.ts";
import { Scene } from "./scene.ts";

test("a jar that is not there is reported as the missing prerequisite of its cases", async () => {
  using scene = new Scene();
  const run = await scene.run(["signin", "--kind", "kimi-oauth", "--jar", scene.path("absent.jar"), "--json", scene.path("report.json")]);
  expect(run.code).toBe(1);
  expect(run.text).toContain("missing packaged jar");
  const report = JSON.parse(readFileSync(scene.path("report.json"), "utf8")) as Report;
  expect(report).toMatchObject({ ok: false, jarSha256: null, kinds: [{ kind: "kimi-oauth", ok: false }] });
});
