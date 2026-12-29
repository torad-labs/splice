// What the drain reader reports for the route's own JSON shape, recorded in fixtures/. The restart is at 1000000040000.
import { expect, test } from "bun:test";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readDrain, report, type Fetcher } from "./restart-drain-read";

const recorded = JSON.parse(readFileSync(join(import.meta.dir, "fixtures/turns-around-a-restart.json"), "utf8")) as { heads: Record<string, unknown> };
const restart = 1_000_000_040_000;
const fetcher: Fetcher = async (path) => {
  if (path === "/api/heads") return { heads: Object.keys(recorded.heads).map((key) => ({ key })) };
  const head = new URL(`http://x${path}`).searchParams.get("head") ?? "";
  return recorded.heads[head];
};

test("the report names counts and carries no row, id or body", async () => {
  const text = report(await readDrain(fetcher, restart, 120_000, 300_000), restart);
  expect(text).toContain("all heads: before the drain 1, during the drain 2, cut at the budget 1, empty_retries 3");
  expect(text.split("\n").at(-1)).toContain("(window held more than 2,000 rows");
  expect(text).toContain("claude-splice: before the drain 0, during the drain 0, cut at the budget 0, empty_retries 0 (window held more than 2,000 rows");
  expect(text).not.toContain("error:restarted");
});

const KEY = "drain-fixture-key";

/** Runs the reader as a command whose key is in a temporary state directory, against [controlPort]. */
async function read(controlPort: string, restartAt: string): Promise<{ code: number; out: string; err: string }> {
  const state = mkdtempSync(join(tmpdir(), "restart-drain-read-"));
  try {
    writeFileSync(join(state, "mgmt-key"), `${KEY}\n`);
    const run = Bun.spawn([process.execPath, join(import.meta.dir, "restart-drain-read.ts"), restartAt], {
      env: { PATH: process.env.PATH, HOME: state, SPLICE_STATE_DIR: state, SPLICE_CONTROL_PORT: controlPort },
      stdout: "pipe",
      stderr: "pipe",
    });
    const [out, err, code] = await Promise.all([run.stdout.text(), run.stderr.text(), run.exited]);
    return { code, out, err };
  } finally {
    rmSync(state, { recursive: true, force: true });
  }
}

test("the command counts only turns this restart cut, and names those whose arrival is unknown", async () => {
  const rows = [
    { ts: 9_000, outcome: "error:restarted", total: 500, empty_retries: 2 },
    { ts: 9_500, outcome: "error:restarted" },
    { ts: 11_000, outcome: "error:restarted" },
    { ts: 11_000, outcome: "error:restarted", total: 500, empty_retries: 1 },
    { ts: 12_000, outcome: "error:restarted", total: 5_000 },
  ];
  using daemon = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: (request) => {
      if (request.headers.get("authorization") !== `Bearer ${KEY}`) return new Response(null, { status: 401 });
      if (new URL(request.url).pathname === "/api/heads") return Response.json({ heads: [{ key: "solo" }] });
      return Response.json({ heads: [{ key: "solo", count: rows.length, returned: rows.length, truncated: false, rows }] });
    },
  });
  const { code, out, err } = await read(String(daemon.port), "10000");
  expect(err).toBe("");
  expect(code).toBe(0);
  const counts = "before the drain 1, during the drain 1, cut at the budget 0, empty_retries 3, arrival unknown 1";
  expect(out.trimEnd().split("\n").slice(1)).toEqual([`solo: ${counts}`, `all heads: ${counts}`]);
});

test("the key goes to the loopback control port alone", async () => {
  const seen: string[] = [];
  using elsewhere = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: (request) => {
      seen.push(new URL(request.url).pathname);
      return Response.json({ heads: [] });
    },
  });
  for (const port of [`3096@127.0.0.1:${elsewhere.port}`, "0", "65536"]) {
    const refused = await read(port, "10000");
    expect(refused.code).toBe(2);
    expect(refused.err).toContain("a number from 1 to 65535");
  }
  using daemon = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: () => Response.redirect(`http://127.0.0.1:${elsewhere.port}/moved`, 307),
  });
  expect((await read(String(daemon.port), "10000")).code).not.toBe(0);
  expect(seen).toEqual([]);
});
