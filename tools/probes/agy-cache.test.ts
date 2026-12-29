// The observer as its service runs it: a process that watches a made-up home and answers over HTTP.
import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { appendFileSync, chmodSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const source = join(import.meta.dir, "agy-cache.ts");
const chat = "01234567-1234-1234-1234-123456789abc";
// The observer is a Linux service.
const linuxTest = test.skipIf(process.platform !== "linux");

interface Observer {
  readonly page: () => Promise<string>;
  /** The metrics, once they hold every one of [lines]. */
  readonly until: (...lines: string[]) => Promise<string>;
}

async function withHome(run: (home: string) => Promise<void>): Promise<void> {
  const home = mkdtempSync(join(tmpdir(), "agy-cache-"));
  try {
    for (const dir of ["log", "conversations"]) mkdirSync(join(home, ".gemini/antigravity-cli", dir), { recursive: true });
    await run(home);
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
}

/** Runs [program] on a port of its own: the service's is fixed, and a real observer may hold it. */
async function observe(home: string, run: (observer: Observer) => Promise<void>, env: Record<string, string> = {}, program = source) {
  const preload = join(home, "port.ts");
  writeFileSync(preload, `const serve = Bun.serve;
    Bun.serve = (options) => { const server = serve({ ...options, port: 0 }); console.log(server.port); return server; };`);
  const child = Bun.spawn([process.execPath, "--preload", preload, program],
    { env: { PATH: process.env.PATH, HOME: home, ...env }, stdout: "pipe", stderr: "inherit" });
  try {
    const { value } = await child.stdout.getReader().read();
    const port = Number(new TextDecoder().decode(value));
    const get = async (path: string) =>
      (await fetch(`http://127.0.0.1:${port}${path}`, { headers: { host: "127.0.0.1:9726" } })).text();
    await run({
      page: () => get("/"),
      until: async (...lines) => {
        let metrics = "";
        for (let i = 0; i < 400; i++) {
          metrics = await get("/metrics");
          if (lines.every((line) => metrics.includes(line + "\n"))) return metrics;
          await Bun.sleep(50);
        }
        throw new Error(`the metrics never held ${lines.join(" and ")}:\n${metrics.replaceAll(/^#.*\n/gm, "")}`);
      },
    });
  } finally {
    child.kill();
    await child.exited;
  }
}

function varint(n: number): Buffer {
  const bytes: number[] = [];
  for (; n > 127; n = Math.floor(n / 128)) bytes.push((n % 128) | 128);
  return Buffer.from([...bytes, n]);
}

/** One protobuf field, as agy writes its records. */
function field(number: number, value: number | string | Buffer): Buffer {
  if (typeof value === "number") return Buffer.concat([varint(number * 8), varint(value)]);
  const bytes = Buffer.from(value);
  return Buffer.concat([varint(number * 8 + 2), varint(bytes.length), bytes]);
}

interface Call { step: number; at: number; fresh: number; cached?: number; id?: string }

/** Puts agy's database of [calls] at [path] whole, as a rename. */
function writeConversation(path: string, calls: readonly Call[]): void {
  const db = new Database(path + ".new", { create: true });
  db.exec("CREATE TABLE gen_metadata(idx INTEGER PRIMARY KEY, data BLOB); BEGIN");
  db.exec("CREATE TABLE steps(idx INTEGER PRIMARY KEY, step_type INTEGER, metadata BLOB, step_payload BLOB)");
  for (const [index, { step, at, fresh, cached, id }] of calls.entries()) {
    const usage = Buffer.concat([field(2, fresh), cached === undefined ? Buffer.alloc(0) : field(5, cached)]);
    const generation = Buffer.concat([field(3, 1), field(4, Buffer.concat([usage, id ? field(7, id) : Buffer.alloc(0)]))]);
    db.query("INSERT INTO gen_metadata VALUES(?,?)").run(index, Buffer.concat([field(1, generation), field(2, varint(step))]));
    db.query("INSERT INTO steps VALUES(?,15,?,NULL)").run(step, Buffer.concat([field(1, field(1, at)), field(9, usage)]));
  }
  db.exec("COMMIT");
  db.close();
  renameSync(path + ".new", path);
}

const conversationIn = (home: string) => join(home, ".gemini/antigravity-cli/conversations", chat + ".db");
const now = () => Math.floor(Date.now() / 1000);
const perfRow = (cached?: number) => JSON.stringify({ in_tokens: 5, outcome: "ok",
  ...(cached === undefined ? {} : { usage_observed_cache_read: 1, cached_tokens: cached }) }) + "\n";
const responseLine = (id: string) => `streamGenerateContent ResponseID: ${id}\n`;

linuxTest("the installed service reads the state root and logs of a current install", async () => {
  await withHome(async (home) => {
    const [state, logs, bin] = [".splice/state", ".splice/logs", "bin"].map((dir) => join(home, dir)) as [string, string, string];
    for (const dir of [state, logs, bin]) mkdirSync(dir, { recursive: true });
    writeFileSync(join(bin, "systemctl"), "#!/bin/sh\n");
    chmodSync(join(bin, "systemctl"), 0o700);
    const install = Bun.spawnSync([join(import.meta.dir, "agy-observer/install-user.sh")],
      { env: { PATH: `${bin}:${process.env.PATH}`, HOME: home } });
    expect(install.stderr.toString()).toBe("");
    expect(install.exitCode).toBe(0);
    const unit = readFileSync(join(home, ".config/systemd/user/splice-agy-observer.service"), "utf8");
    const program = /^ExecStart=\S+ (\S+)$/m.exec(unit)?.[1]?.replace("%h", home);
    expect(program).toBe(join(home, ".local/share/splice-agy-observer/agy-cache.js"));
    await observe(home, async ({ until }) => {
      writeFileSync(join(state, "solo-perf.jsonl"), perfRow(5));
      writeFileSync(join(logs, "daemon.log"), "[antigravity] door session resumed=true matched=true\n");
      await until('splice_observer_turns_total{result="positive"} 1', 'splice_agy_door_sessions_total{kind="resumed"} 1');
    }, {}, program);
  });
}, 60_000);

linuxTest("a performance log that was emptied is read from its start again, in the state directory that was named", async () => {
  await withHome(async (home) => {
    const state = join(home, "elsewhere/state");
    mkdirSync(state, { recursive: true });
    const log = join(state, "solo-perf.jsonl");
    await observe(home, async ({ until }) => {
      writeFileSync(log, perfRow(5).repeat(3));
      await until('splice_observer_turns_total{result="positive"} 3');
      writeFileSync(log, "");
      // Read after the emptied file, so its count says that one was seen.
      writeFileSync(join(state, "other-perf.jsonl"), perfRow());
      await until('splice_observer_turns_total{result="unknown"} 1');
      appendFileSync(log, perfRow(0).repeat(6));
      await until('splice_observer_turns_total{result="zero"} 6');
    }, { SPLICE_STATE_DIR: state });
  });
}, 60_000);

linuxTest("a response in two logs has no transport, whichever log names it last, and the page shows a gap without snapshots", async () => {
  await withHome(async (home) => {
    const logs = join(home, ".gemini/antigravity-cli/log");
    writeFileSync(join(logs, "acp-server-20260101_000000-1.log"), responseLine("shared") + responseLine("lone"));
    await observe(home, async ({ page, until }) => {
      writeFileSync(join(logs, "cli-20260101_000000.log"), responseLine("shared").repeat(2) +
        "MCP server connection closed unexpectedly for exa: gone\n");
      await until('agy_mcp_disconnects_total{server="exa",reason="other"} 1');
      const at = now();
      writeConversation(conversationIn(home), [
        { step: 1, at, fresh: 100, cached: 500, id: "shared" },
        { step: 2, at: at + 5, fresh: 100, cached: 500, id: "lone" },
      ]);
      const metrics = await until('agy_generations_total{transport="unknown",result="positive"} 1',
        'agy_generations_total{transport="acp",result="positive"} 1');
      expect(metrics).not.toContain('agy_generations_total{transport="cli"');
      expect(await page()).toContain("<td>5s</td>");
    });
  });
}, 60_000);

linuxTest("a transcript line of the step before a rewind says nothing of the call after it", async () => {
  await withHome(async (home) => {
    const at = now() + 1;
    const transcripts = join(home, ".gemini/antigravity-cli/brain", chat, ".system_generated/logs");
    mkdirSync(transcripts, { recursive: true });
    const planner = (step: number, seconds: number, cached: number) => JSON.stringify({ type: "PLANNER_RESPONSE",
      step_index: step, input_tokens: 100, cache_read_tokens: cached, output_tokens: 17, created_at: new Date(seconds * 1000).toISOString() });
    writeFileSync(join(transcripts, "transcript.jsonl"), [planner(7, at - 60, 500), planner(8, at + 1, 0)].join("\n") + "\n");
    await observe(home, async ({ until }) => {
      writeConversation(conversationIn(home), [{ step: 7, at, fresh: 100 }, { step: 8, at: at + 1, fresh: 100 }]);
      const metrics = await until('agy_generations_total{transport="unknown",result="zero"} 1',
        'agy_generations_total{transport="unknown",result="unknown"} 1');
      expect(metrics).toContain('agy_output_tokens_total{transport="unknown",origin="unknown"} 17\n');
    });
  });
}, 60_000);

linuxTest("a long chat found late is counted from the observer's start", async () => {
  await withHome(async (home) => {
    writeFileSync(join(home, ".gemini/antigravity-cli/log/acp-server-20260101_000000-1.log"), responseLine("lone"));
    await observe(home, async ({ until }) => {
      const at = now();
      writeConversation(conversationIn(home), Array.from({ length: 70 }, (_, step) =>
        ({ step, at: step === 0 ? at - 600 : at + step, fresh: 100, cached: 500, id: "lone" })));
      await until('agy_generations_total{transport="acp",result="positive"} 69');
    });
  });
}, 60_000);

test("one look at a long chat reads a bounded number of rows and the next goes on from there", () => {
  const dir = mkdtempSync(join(tmpdir(), "agy-generation-"));
  try {
    const path = join(dir, "chat.db");
    writeConversation(path, Array.from({ length: 200 }, (_, step) => ({ step, at: step === 0 ? 100 : 1000 + step, fresh: 100, cached: 0 })));
    const result = Bun.spawnSync([process.execPath, "-e", `
      import { inspect } from "./agy-generation";
      const looks = [];
      let result;
      do {
        result = inspect(process.argv[1], undefined, new Map(), () => new Map(), 1000, new Map(), result?.seek);
        looks.push(result.seek ?? result.rows.map((row) => row.index));
      } while (result.seek !== undefined);
      console.log(JSON.stringify(looks));
    `, path], { cwd: import.meta.dir });
    expect(result.stderr.toString()).toBe("");
    expect(JSON.parse(result.stdout.toString())).toEqual([135, 71, 7, [0, 1, 2, 3, 4, 5, 6, 7]]);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
