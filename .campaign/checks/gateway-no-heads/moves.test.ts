// gnh-moves: a value that only a head block holds and that would make the Splice gateway serve that head's provider
// differently once the head goes (an older selector prefix, a context window, the tiers' models, the system prompt mode,
// an override) is a warning that names it, and `splice check-config --fix` offers to move it: the prefix becomes a
// `[door.selector_aliases]` entry, every other value moves to the provider's own table, the head keeps behaving as
// before, and nothing is moved without the person's answer. A head whose values the gateway already serves the same way
// is no warning. upgrade-compat (Nov 23, 2026): these were boot findings, so a 0.6.4 file refused to boot on 0.7.0; the
// gateway now serves the head's values meanwhile, and the file boots.

import { afterAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { Splice, freePort } from "../server/lib/harness.ts";
import { onTerminal, tomlOf } from "./lib/providers.ts";

setDefaultTimeout(300_000);

const BIG = "Quartz-9-Large";
const SMALL = "Quartz-9-Mini";

const made: Splice[] = [];
afterAll(async () => {
  for (const s of made) await s.dispose();
});

async function quartz(head: string): Promise<string> {
  return `
[providers.quartz]
dialect = "openai-chat"
base_url = "http://127.0.0.1:${await freePort()}/v1"
auth = { kind = "api-key", env = "QUARTZ_KEY" }

[[providers.quartz.models]]
id = "${BIG}"
label = "${BIG}"
context_window = 262144

[[providers.quartz.models]]
id = "${SMALL}"
label = "${SMALL}"
context_window = 131072

[heads.qz]
provider = "quartz"
port = ${await freePort()}
${head}
[heads.qz.claude]
command = "claude-qz"
`;
}

const HELD = `discovery_prefix = "qz--"
pinned_model = "${BIG}"
context_window = 200000
model_slots = { opus = "${BIG}", sonnet = "${BIG}", haiku = "${SMALL}", fable = "${BIG}" }
system_prompt_mode = "replace"
[heads.qz.overrides]
maxInflight = "3"`;

describe("gnh-moves", () => {
  test("each value only the head holds is a warning that names it, and the file boots", async () => {
    const s = await Splice.create(await quartz(HELD));
    made.push(s);
    const r = s.cli(["check-config"]);
    const text = `${r.out}\n${r.err}`;
    expect(r.code, text).toBe(0);
    for (const path of [
      "heads.qz.discovery_prefix",
      "heads.qz.context_window",
      "heads.qz.model_slots",
      "heads.qz.system_prompt_mode",
      "heads.qz.overrides.maxInflight",
    ]) {
      expect(text).toContain(path);
    }
    // a pin is where the head's own command starts, not something a gateway turn needs
    expect(text).not.toContain("heads.qz.pinned_model");
  });

  test("a head whose values the gateway serves the same way is no warning", async () => {
    const s = await Splice.create(await quartz(`discovery_prefix = "claude-quartz--"\npinned_model = "${BIG}"`));
    made.push(s);
    const r = s.cli(["check-config"]);
    expect(r.code, `${r.out}\n${r.err}`).toBe(0);
    expect(`${r.out}\n${r.err}`).not.toContain("warning:");
  });

  test("a built-in legacy selector does not require a config move", async () => {
    const config = (await quartz(`discovery_prefix = "claude-grok--"\npinned_model = "${BIG}"`))
      .replaceAll("providers.quartz", "providers.xai")
      .replace('provider = "quartz"', 'provider = "xai"');
    const s = await Splice.create(config);
    made.push(s);
    const r = s.cli(["check-config"]);
    expect(r.code, `${r.out}\n${r.err}`).toBe(0);
    expect(`${r.out}\n${r.err}`).not.toContain("heads.qz.discovery_prefix");
  });

  test("the fix session moves each value where the gateway reads it, backs the file up, and splice starts", async () => {
    const s = await Splice.create(await quartz(HELD));
    made.push(s);
    // one answer per finding: move it
    const r = onTerminal(s, ["check-config", "--fix"], Array.from({ length: 12 }, () => "m"));
    const after = s.cli(["check-config"]);
    expect(after.code, r.out).toBe(0);
    expect(`${after.out}\n${after.err}`, r.out).not.toContain("warning:");
    const toml = tomlOf(s);
    expect(toml.door?.selector_aliases?.["qz--"]).toBe("quartz");
    const quartzTable = toml.providers.quartz;
    expect(quartzTable.context_window).toBe(200000);
    expect(quartzTable.model_slots).toEqual({ opus: BIG, sonnet: BIG, haiku: SMALL, fable: BIG });
    expect(quartzTable.system_prompt_mode).toBe("replace");
    expect(quartzTable.overrides?.maxInflight).toBe("3");
    const head = toml.heads.qz;
    // the head keeps its own prefix and pin for its own command; what moved is no longer written twice
    expect(head.discovery_prefix).toBe("qz--");
    expect(head.pinned_model).toBe(BIG);
    for (const key of ["context_window", "model_slots", "system_prompt_mode"]) expect(head[key]).toBeUndefined();
    expect(head.overrides?.maxInflight).toBeUndefined();
    const backups = join(s.state, "config-backups");
    expect(existsSync(backups) && readdirSync(backups).length > 0).toBe(true);
  });

  test("quitting the session moves nothing", async () => {
    const s = await Splice.create(await quartz(HELD));
    made.push(s);
    const before = readFileSync(s.config, "utf8");
    const r = onTerminal(s, ["check-config", "--fix"], ["q"]);
    // the session offered to quit, took the answer, and the check after it ran to its end
    expect(r.out).toContain("[q] quit");
    expect(r.out).not.toContain("not on offer here");
    expect(r.code, r.out).toBe(0);
    expect(readFileSync(s.config, "utf8")).toBe(before);
  });
});
