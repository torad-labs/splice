import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fingerprint } from "./agy-generation";

test("local usage distinguishes senders sharing a label and joins only matching planner receipts", () => {
  const home = mkdtempSync(join(tmpdir(), "usage-"));
  try {
    const chat = "01234567-1234-1234-1234-123456789abc";
    const child = "11234567-1234-1234-1234-123456789abc";
    const agy = join(home, ".gemini/antigravity-cli");
    const logs = join(agy, "brain", chat, ".system_generated/logs");
    const state = join(home, ".local/state/splice-agy-observer");
    mkdirSync(logs, { recursive: true });
    mkdirSync(state, { recursive: true });
    const meta = new Database(join(agy, "conversation_summaries.db"), { create: true });
    meta.exec("CREATE TABLE conversation_summaries(conversation_id,workspace_uris,parent_conversation_id)");
    const insert = meta.query("INSERT INTO conversation_summaries VALUES(?,?,?)");
    insert.run(chat, '["file:///local/splice/repo"]', "");
    insert.run(child, "unknown", chat);
    meta.close();
    const db = new Database(join(state, "measures.sqlite"), { create: true });
    db.exec("CREATE TABLE observations(id INTEGER PRIMARY KEY,summary TEXT)");
    const at = Math.floor(Date.now() / 1000) - 30;
    const lines = [];
    for (const [step, source] of ["a", "b", "a", "late", "schedule", "workflow", "child"].entries()) {
      const row = { chat: fingerprint(source === "child" ? child : chat), at, step, model: 1, fresh: 100, cached: 500 };
      db.query("INSERT INTO observations(summary) VALUES(?)").run(JSON.stringify(row));
      if (step === 0) db.query("INSERT INTO observations(summary) VALUES(?)").run(JSON.stringify(row));
      const tag = source === "schedule" ? '<scheduled-task id="check">' : source === "workflow" ?
        '<workflow-event run-id="build">' : `<cross-session-message from="private-${source}" from-name="lead">`;
      lines.push(JSON.stringify({ type: "USER_INPUT", content: tag + "private body" }));
      lines.push(JSON.stringify({ type: "PLANNER_RESPONSE", step_index: step, input_tokens: 100,
        created_at: new Date((at - Number(source === "late")) * 1000).toISOString() }));
    }
    db.close();
    writeFileSync(join(logs, "transcript.jsonl"), lines.join("\n"));
    const run = Bun.spawnSync([process.execPath, join(import.meta.dir, "agy-usage.ts"), "1", "--json"],
      { env: { ...process.env, HOME: home } });
    expect(run.exitCode).toBe(0);
    const json = run.stdout.toString();
    expect(json).not.toContain("private");
    const report = JSON.parse(json);
    expect(report.total).toMatchObject({ calls: 7, fresh: 700, cached: 3500, missingOutput: 7 });
    expect(report.groups[0].workspace).toBe("splice");
    expect(report.byInitiator.filter((s: { kind: string }) => s.kind === "peer")).toHaveLength(2);
    expect(report.byInitiator[0]).toMatchObject({ name: "lead", calls: 2, freshPercent: 28.6 });
    for (const kind of ["schedule", "workflow", "unknown", "subagent"]) {
      expect(report.byInitiator.find((s: { kind: string }) => s.kind === kind)).toMatchObject({ calls: 1 });
    }
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});

test("job and seat lookups never send messages, a quiet post requests a progress receipt", () => {
  const dir = mkdtempSync(join(tmpdir(), "status-"));
  try {
    const commands: Record<string, string> = {
      seatd: '{"ok":true,"result":{"seat":"busy","activity":{"state":"working"},"lastAssistant":"private"}}',
      rig: '{"workId":"w_abc","lastSeq":10,"state":"succeeded","endedAt":500,"command":"private"}',
      gh: '{"databaseId":123,"status":"completed","conclusion":"success","updatedAt":"2026-01-01T01:00:00Z"}',
      splice: '{"status":"recorded","woke":false,"revision":10}',
    };
    for (const [name, reply] of Object.entries(commands)) {
      writeFileSync(join(dir, name), `#!/bin/sh
echo "${name} $*" >> "$LOG"
echo '${reply}'
`, { mode: 0o700 });
    }
    const log = join(dir, "commands");
    const invoke = (...args: string[]) => {
      const result = Bun.spawnSync([process.execPath, join(import.meta.dir, "splice-status.ts"), ...args],
        { env: { ...process.env, PATH: dir, LOG: log } });
      expect(result.exitCode).toBe(0);
      expect(result.stdout.toString()).not.toContain("private");
      return JSON.parse(result.stdout.toString());
    };
    expect(invoke("seat", "busy")).toEqual({ seat: "busy", state: "working" });
    expect(invoke("ci", "owner/project", "123")).toMatchObject({ task: "ci/owner/project/123", conclusion: "success" });
    expect(invoke("rig", "w_abc", "--post", "lead", "--follow")).toMatchObject({ task: "rig/w_abc", revision: 10 });
    const calls = readFileSync(log, "utf8").trim().split("\n");
    expect(calls.map(c => c.split(" ").slice(0, 3).join(" "))).toEqual([
      "seatd status busy", "gh run view", "rig work status", "splice peer update",
    ]);
    expect(calls[3]).toContain("--json lead rig/w_abc 10");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a Rig job finishing during subscription is observed without registering a notification", () => {
  const dir = mkdtempSync(join(tmpdir(), "passive-"));
  try {
    const db = new Database(join(dir, "rigd.sqlite"), { create: true });
    db.exec("CREATE TABLE jobs(work_id TEXT PRIMARY KEY,record_json TEXT,last_seq INTEGER,updated_at INTEGER)");
    db.query("INSERT INTO jobs VALUES(?,?,14,400)").run("w_7", JSON.stringify({
      workId: "w_7", lastSeq: 11, state: "succeeded", endedAt: 400, progress: { completed: 4, total: 4, message: "private" },
    }));
    db.close();
    writeFileSync(join(dir, "rig"), `#!/bin/sh
[ "$*" = "work status w_7 --json" ] || exit 1
echo '{"workId":"w_7","state":"running","lastSeq":12}'
`, { mode: 0o700 });
    const result = Bun.spawnSync([process.execPath, join(import.meta.dir, "splice-status.ts"), "rig", "w_7", "--follow"],
      { env: { ...process.env, PATH: dir, RIG_DAEMON_DIR: dir } });
    expect(result.exitCode).toBe(0);
    const events = result.stdout.toString().trim().split("\n").map(line => JSON.parse(line));
    expect(events).toEqual([
      { task: "rig/w_7", revision: 12, state: "running" },
      { task: "rig/w_7", revision: 14, state: "succeeded", updatedAt: 400, completed: 4, total: 4 },
    ]);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
