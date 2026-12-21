import { expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { mkdtempSync, readdirSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { probeSeams, runComparison } from "../src/commands/code-mode.ts";
import { obj } from "../src/compat/python-json.ts";

test("a stopped comparison records one code-mode.ts digest covering the entire harness", async () => {
  const dir = mkdtempSync(join(tmpdir(), "code-mode-receipt-"));
  const receipt = join(dir, "comparison.json");
  const { requestJson } = probeSeams;
  try {
    probeSeams.requestJson = async () => obj([["error", "stopped"]]);
    await expect(runComparison({
      artifact: import.meta.path, receipt, model: "test", baseline_port: 0, code_mode_port: 0, metrics_port: 0,
    })).rejects.toThrow("proxy budget halted");

    const commands = join(import.meta.dir, "../src/commands");
    const modules = join(commands, "code-mode");
    const digest = createHash("sha256");
    digest.update(readFileSync(join(commands, "code-mode.ts")));
    digest.update(readFileSync(join(commands, "code-mode-guidance.ts")));
    for (const name of readdirSync(modules).filter((file) => file.endsWith(".ts")).sort()) {
      digest.update(readFileSync(join(modules, name)));
    }
    const { experiment } = JSON.parse(readFileSync(receipt, "utf8"));
    expect(experiment.harness_sha256).toEqual({ "code-mode.ts": digest.digest("hex") });
  } finally {
    probeSeams.requestJson = requestJson;
    rmSync(dir, { recursive: true, force: true });
  }
});
