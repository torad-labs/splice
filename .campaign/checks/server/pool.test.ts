// upstream-pool: one provider spread over several OpenAI-compatible upstreams, health-checked, balanced by the
// least in flight, with a person's preferred upstream and failover when one goes down or refuses a connection.
import { afterAll, beforeAll, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { until } from "./lib/harness.ts";
import { bootPool } from "./lib/pool.ts";
import { MODEL, type Server } from "./lib/server.ts";
import { Upstream } from "./lib/upstream.ts";

const HEALTH_S = 1;
let srv: Server;
let b: Upstream;

beforeAll(async () => {
  b = new Upstream("b", MODEL).start();
  srv = await bootPool(b, HEALTH_S);
}, 900_000);
afterAll(async () => {
  await srv?.dispose();
  b?.stop();
}, 60_000);

interface Up {
  provider: string;
  name: string;
  url: string;
  healthy: boolean;
  inflight: number;
}
const upstreams = async (of = srv) => ((await (await of.s.api("/api/server/upstreams")).json()) as { upstreams: Up[] }).upstreams;
const healthOf = async (name: string, of = srv) => (await upstreams(of)).find((u) => u.name === name)?.healthy;
const burst = async (key: string, n: number, of = srv) => Promise.all(Array.from({ length: n }, () => of.turn(key)));

test("the control plane lists each upstream with its health and what it has in flight", async () => {
  const ups = await upstreams();
  expect(ups.map((u) => u.name).sort()).toEqual(["a", "b"]);
  for (const u of ups) {
    expect(u.provider).toBe("mock");
    expect(u.healthy).toBe(true);
    expect(u.inflight).toBe(0);
  }
  expect(ups.find((u) => u.name === "b")!.url).toBe(b.url);
});

test("turns in flight together are spread over the healthy upstreams", async () => {
  const key = srv.mint("ann@example.com").key;
  const turns = await burst(key, 6);
  for (const t of turns) expect(t.status).toBe(200);
  const fromA = turns.filter((t) => t.reply.includes("from-a")).length;
  const fromB = turns.filter((t) => t.reply.includes("from-b")).length;
  expect(fromA).toBeGreaterThanOrEqual(2);
  expect(fromB).toBeGreaterThanOrEqual(2);
}, 120_000);

test("an upstream failing its health check gets no turns until it is healthy again", async () => {
  const key = srv.mint("hal@example.com").key;
  b.behaviour.healthy = false;
  await until("b reads unhealthy", async () => (await healthOf("b")) === false, (HEALTH_S + 5) * 1000);
  const sentToB = b.completions().length;
  for (const t of await burst(key, 4)) {
    expect(t.status).toBe(200);
    expect(t.reply).toContain("from-a");
  }
  expect(b.completions().length).toBe(sentToB);
  b.behaviour.healthy = true;
  await until("b reads healthy", async () => (await healthOf("b")) === true, (HEALTH_S + 5) * 1000);
  const back = await burst(key, 6);
  expect(back.some((t) => t.reply.includes("from-b"))).toBe(true);
}, 120_000);

test("a turn whose upstream refuses the connection is sent to another one, before the health check notices", async () => {
  // a pool of its own, asked for its health once an hour: after the first check only a turn can find that b is gone
  const gone = new Upstream("b", MODEL).start();
  const pool = await bootPool(gone, 3600);
  try {
    expect(pool.cli(["server", "person", "set", "rob@example.com", "--upstream", "b"]).code).toBe(0);
    const key = pool.mint("rob@example.com").key;
    await until("b's first health check", () => gone.seen.some((r) => r.path.endsWith("/health")));
    gone.stop();
    expect(await healthOf("b", pool)).toBe(true);
    for (const t of await burst(key, 4, pool)) {
      expect(t.status).toBe(200);
      expect(t.reply).toContain("from-a");
    }
    expect(await healthOf("b", pool)).toBe(false);
    expect(readFileSync(pool.s.log, "utf8")).toContain("upstream b took no connection");
  } finally {
    await pool.dispose();
    gone.stop();
  }
}, 300_000);

test("a person's preferred upstream takes their turns, and another takes them while it is down", async () => {
  expect(srv.cli(["server", "person", "set", "pia@example.com", "--upstream", "b"]).code).toBe(0);
  const pia = srv.mint("pia@example.com").key;
  for (const t of await burst(pia, 3)) expect(t.reply).toContain("from-b");
  b.behaviour.healthy = false;
  await until("b reads unhealthy", async () => (await healthOf("b")) === false, (HEALTH_S + 5) * 1000);
  const t = await srv.turn(pia);
  expect(t.status).toBe(200);
  expect(t.reply).toContain("from-a");
  b.behaviour.healthy = true;
  await until("b reads healthy", async () => (await healthOf("b")) === true, (HEALTH_S + 5) * 1000);
}, 120_000);

test("with every upstream down, a turn is refused soon, saying no upstream is up", async () => {
  const key = srv.mint("zed@example.com").key;
  srv.up.behaviour.healthy = false;
  b.behaviour.healthy = false;
  try {
    const read = async () => (await upstreams()).map((u) => [u.name, u.healthy]).sort();
    await until("both read unhealthy", async () => Bun.deepEquals(await read(), [["a", false], ["b", false]]), (HEALTH_S + 5) * 1000);
    const t = await srv.turn(key);
    expect(t.status === 503 || t.error !== null).toBe(true);
    expect(t.reply).toBe("");
    expect(`${t.error?.message ?? ""}${t.body}`.toLowerCase()).toContain("upstream");
    expect(t.totalMs).toBeLessThan(30_000);
  } finally {
    srv.up.behaviour.healthy = true;
    b.behaviour.healthy = true;
  }
}, 120_000);
