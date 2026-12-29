import { expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

test("restarting the observer with duplicate history and a rewound cursor counts each call once", () => {
  const dir = mkdtempSync(join(tmpdir(), "splice-observer-"));
  try {
    const path = join(dir, "measure.db");
    const db = new Database(path, { create: true });
    db.exec("CREATE TABLE observations(id INTEGER PRIMARY KEY, summary TEXT)");
    const row = { chat: "anon", model: 1, step: 1, index: 0, at: 100, transport: "cli", fresh: 3000, cached: 150000, output: 17 };
    for (const index of [0, 0]) db.query("INSERT INTO observations(summary) VALUES(?)").run(JSON.stringify({ ...row, index }));
    db.close();
    const result = Bun.spawnSync([process.execPath, "-e", `
      import { Measures } from "./agy-measures";
      const store = new Measures(process.argv[1]);
      const row = ${JSON.stringify(row)};
      store.record("anon", [row, { ...row, step: 2, index: 1, at: 130, cached: 28000 },
        { ...row, step: 3, index: 2, at: 155, cached: 0 }], 0, true);
      store.record("anon", [{ ...row, index: 40, cached: undefined }], 0, true);
      console.log(store.metrics());
    `, path], { cwd: import.meta.dir });
    expect(result.stderr.toString()).toBe("");
    expect(result.exitCode).toBe(0);
    const metrics = result.stdout.toString();
    expect(metrics).toContain('agy_input_tokens_total{transport="cli",bucket="fresh"} 9000\n');
    expect(metrics).toContain('agy_output_tokens_total{transport="cli",origin="unknown"} 51\n');
    for (const drop of ["partial", "zero"]) {
      expect(metrics).toContain(`agy_warm_drops_total{drop="${drop}",transport="cli",execution="unknown"} 1\n`);
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a generation whose record failed to commit is counted once, when it is recorded again", () => {
  const dir = mkdtempSync(join(tmpdir(), "splice-observer-"));
  try {
    const result = Bun.spawnSync([process.execPath, "-e", `
      import { Database } from "bun:sqlite";
      import { Measures } from "./agy-measures";
      const store = new Measures(process.argv[1]);
      const row = { model: 1, step: 1, index: 0, at: 100, transport: "cli", trigger: "other", resultBytes: 0, input: 3000, fresh: 3000, cached: 0 };
      const db = new Database(process.argv[1]);
      db.exec("CREATE TRIGGER full BEFORE INSERT ON observations BEGIN SELECT RAISE(ABORT, 'no room'); END");
      try {
        store.record("anon", [row], 0, false);
      } catch (error) {
        console.log(error.message);
      }
      db.exec("DROP TRIGGER full");
      store.record("anon", [row], 0, false);
      console.log(store.metrics());
    `, join(dir, "measure.db")], { cwd: import.meta.dir });
    expect(result.stderr.toString()).toBe("");
    const out = result.stdout.toString();
    expect(out).toStartWith("no room\n");
    expect(out).toContain('agy_generations_total{transport="cli",result="zero"} 1\n');
    expect(out).toContain('agy_input_tokens_total{transport="cli",bucket="fresh"} 3000\n');
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
