// harness-code-mode: a turn of a model that runs in code mode answers a tool splice answers (docs/specs/harness.md,
// decision 12, Code mode). The model is offered `exec` only and writes a script; the script calls a mode's tool the
// way it calls any other; the mode's handler answers it inside splice; the script's output goes back to the model;
// and the person's client is sent one response that holds the model's answer and no call of the mode's tool.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { TOOL, mark, modesTable, requireTemplate } from "../modes/lib/modes.ts";
import { Splice, freePort } from "../server/lib/harness.ts";
import { gptEnv } from "../speed/lib/codex.ts";
import { type Launched, launch } from "../speed/lib/session.ts";
import { assemble } from "./lib/agent.ts";
import { KEYS, first } from "./lib/capability.ts";
import { CodeModeBackend, codeModeHead } from "./lib/codemode.ts";

setDefaultTimeout(120_000);

let up: CodeModeBackend;
let s: Splice;
let logins: string;

beforeAll(async () => {
  requireTemplate();
  up = new CodeModeBackend(TOOL).start();
  logins = mkdtempSync(join(tmpdir(), "harness-code-mode-"));
  s = await Splice.boot(
    codeModeHead({ key: "gpt", command: "claude-gpt", port: await freePort(), backend: up.url, dir: logins }) + modesTable("template", "on = true"),
    { ...KEYS, ...gptEnv(up.url) },
  );
}, 300_000);

/** A session launched on the code-mode head the way the `splice-launch` shim launches one: the test enters the
 *  daemon through its launch route and then through the address and key that route hands out. */
async function session(): Promise<Launched> {
  return launch(s, "claude-gpt");
}

afterAll(async () => {
  await s?.dispose();
  up?.stop();
  if (logins) rmSync(logins, { recursive: true, force: true });
});

describe("harness-code-mode", () => {
  test("a script calls a mode's tool, the mode answers inside splice, and the client gets the model's answer", async () => {
    const m = mark();
    const { sent } = await first(await session(), `say back ${m}`);
    expect(sent.status, sent.body.slice(0, 2000)).toBe(200);
    const got = assemble(sent.body);
    expect(got.blocks.filter((b) => b.type === "tool_use"), "the client is shown no call: the mode's tool is splice's to answer").toEqual([]);
    expect(got.count("message_start")).toBe(1);
    expect(got.count("message_stop")).toBe(1);
    expect(got.stops).toEqual(["end_turn"]);
    // The model quotes what its script wrote: the runner's report that it completed, and the mode's answer.
    const said = got.blocks.filter((b) => b.type === "text").map((b) => b.text ?? "").join("");
    expect(said).toContain("the script wrote: Script completed");
    expect(said).toContain(m);
    expect(said, "the script reached the mode's tool").not.toContain("is not a function");

    const asked = up.with(m);
    expect(asked.length, "the provider was asked twice: the turn, then the turn with the script's output").toBe(2);
    expect(JSON.stringify(asked[0]!.body), "the script's manual names the mode's tool").toContain(TOOL);
    const outputs = ((asked[1]!.body!.input as Record<string, unknown>[]) ?? []).filter((i) => i.type === "custom_tool_call_output");
    expect(outputs.length).toBe(1);
    expect(JSON.stringify(outputs[0])).toContain(m);
  });
});
