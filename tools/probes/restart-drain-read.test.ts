// What the drain reader reports for the route's own JSON shape, recorded in fixtures/. The restart is at 1000000040000.
import { expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { managementKey, readDrain, report, type Fetcher } from "./restart-drain-read";

const recorded = JSON.parse(readFileSync(join(import.meta.dir, "fixtures/turns-around-a-restart.json"), "utf8")) as { heads: Record<string, unknown> };
const restart = 1_000_000_040_000;
const fetcher: Fetcher = async (path) => {
  if (path === "/api/heads") return { heads: Object.keys(recorded.heads).map((key) => ({ key })) };
  const head = new URL(`http://x${path}`).searchParams.get("head") ?? "";
  return recorded.heads[head];
};

test("restarted turns are split by when they arrived and whether the budget cut them, and empty retries are summed", async () => {
  const counts = await readDrain(fetcher, restart, 120_000, 300_000);
  expect(counts.claudex).toEqual({ before: 1, during: 2, budget: 1, emptyRetries: 3, partial: false });
  expect(counts["claude-splice"]).toEqual({ before: 0, during: 0, budget: 0, emptyRetries: 0, partial: true });
});

test("the report names counts and carries no row, id or body", async () => {
  const text = report(await readDrain(fetcher, restart, 120_000, 300_000), restart);
  expect(text).toContain("all heads: before the drain 1, during the drain 2, cut at the budget 1, empty_retries 3");
  expect(text).toContain("claude-splice: before the drain 0, during the drain 0, cut at the budget 0, empty_retries 0 (window held more than 2,000 rows");
  expect(text).not.toContain("error:restarted");
});

function withTempHome(run: (home: string, other: string) => void): void {
  const root = mkdtempSync(join(tmpdir(), "restart-drain-read-"));
  const home = join(root, "home");
  const other = join(root, "other");
  mkdirSync(join(home, ".splice", "state"), { recursive: true });
  mkdirSync(join(home, ".claude-codex", "state"), { recursive: true });
  mkdirSync(other, { recursive: true });
  try {
    run(home, other);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test("managementKey honors SPLICE_MGMT_KEY, SPLICE_STATE_DIR, then CLAUDEX_STATE_DIR without falling through explicit overrides", () => {
  withTempHome((home, other) => {
    const defaultKey = join(home, ".splice", "state", "mgmt-key");
    const legacyKey = join(home, ".claude-codex", "state", "mgmt-key");
    const overrideDir = join(other, "override");
    const missingDir = join(other, "missing");
    mkdirSync(overrideDir, { recursive: true });
    writeFileSync(defaultKey, "default-fixture-token\n");
    writeFileSync(legacyKey, "legacy-fixture-token\n");
    writeFileSync(join(overrideDir, "mgmt-key"), "override-fixture-token\n");

    expect(managementKey({ SPLICE_MGMT_KEY: " env-fixture-token ", SPLICE_STATE_DIR: missingDir }, home)).toBe("env-fixture-token");
    expect(managementKey({ SPLICE_STATE_DIR: overrideDir, CLAUDEX_STATE_DIR: missingDir }, home)).toBe("override-fixture-token");
    expect(() => managementKey({ SPLICE_STATE_DIR: missingDir, CLAUDEX_STATE_DIR: overrideDir }, home)).toThrow(join(missingDir, "mgmt-key"));
    expect(managementKey({ SPLICE_STATE_DIR: "   ", CLAUDEX_STATE_DIR: overrideDir }, home)).toBe("override-fixture-token");
    expect(() => managementKey({ CLAUDEX_STATE_DIR: missingDir }, home)).toThrow(join(missingDir, "mgmt-key"));
    expect(managementKey({ SPLICE_STATE_DIR: " ", CLAUDEX_STATE_DIR: "" }, home)).toBe("default-fixture-token");

    rmSync(defaultKey);
    expect(managementKey({}, home)).toBe("legacy-fixture-token");

    rmSync(legacyKey);
    expect(() => managementKey({}, home)).toThrow("no management key");
  });
});
