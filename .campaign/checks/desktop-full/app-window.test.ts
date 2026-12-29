// df-app-window: told in splice.toml that Desktop gives its Code tab a 200000-token window, and 1M for a model picked
// as its 1M variant or one that takes 1M by itself, the door reports each turn's counts and each count_tokens answer as the same share
// of that window that they are of the model's own, so a session compacts at its model's own limit. A model whose own
// window reaches 1M is counted against its own window, which discovery gives Claude Code, so its counts are the real ones.

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort, mockHead } from "../server/lib/harness.ts";
import { Upstream } from "../server/lib/upstream.ts";
import { countTokens, reported, slottedHead, turnOn } from "../desktop/lib/desktop.ts";
import { CODE_WINDOW, CODE_WINDOW_1M, WINDOWS_TOML, allModels, base, customHeaders, gatewayTurn } from "./lib/full.ts";

setDefaultTimeout(120_000);

const ASTRA = "claude-astra--astra-large";
const ORION = "claude-orion--oai-orion";
const ASTRA_WINDOW = 131_072;
const ORION_WINDOW = 1_048_576;
// what each provider says a prompt came to: an eighth of astra's window
const PROMPT = 16_384;

let astra: Upstream;
let orion: Upstream;
let s: Splice;
let key: string;

beforeAll(async () => {
  astra = new Upstream("astra", "astra-large", { usage: { prompt: PROMPT, cached: 0, completion: 40 } }).start();
  orion = new Upstream("orion", "gpt-orion", { usage: { prompt: PROMPT, cached: 0, completion: 40 } }).start();
  s = await Splice.boot(
    WINDOWS_TOML +
      slottedHead({ key: "astra", command: "claude-astra", port: await freePort(), url: astra.url, big: "astra-large", small: "astra-small", window: ASTRA_WINDOW }) +
      mockHead({ key: "orion", command: "claude-orion", port: await freePort(), url: orion.url, model: "gpt-orion", window: ORION_WINDOW }),
  );
  key = turnOn(s, "--model", ASTRA).key;
}, 300_000);

afterAll(async () => {
  await s?.dispose();
  astra?.stop();
  orion?.stop();
});

/** What a Code tab turn on [model] reports. */
async function appReported(model: string, headers: Record<string, string> = {}): Promise<number> {
  const t = await gatewayTurn(s, { key, model, session: crypto.randomUUID(), headers });
  expect([model, t.status]).toEqual([model, 200]);
  return reported(t);
}

function near(got: number, want: number): void {
  expect(want).toBeGreaterThan(0);
  expect(got).toBeGreaterThan(0);
  expect(Math.abs(got - want)).toBeLessThanOrEqual(Math.max(2, want * 0.002));
}

describe("df-app-window", () => {
  test("a turn is reported as a share of 200000, and as it was for a model whose own window reaches 1M", async () => {
    near(await appReported(ASTRA), (PROMPT * CODE_WINDOW) / ASTRA_WINDOW);
    expect(await appReported(ORION)).toBe(PROMPT);
  });

  test("a 1M variant, named with [1m] or asked for by Claude Code's 1M beta, is reported as a share of 1000000 and runs the model", async () => {
    const want = (PROMPT * CODE_WINDOW_1M) / ORION_WINDOW;
    const before = orion.completions().length;
    near(await appReported(`${ORION}[1m]`), want);
    expect(orion.completions()[before]?.body?.model).toBe("gpt-orion");
    near(await appReported(ORION, { "anthropic-beta": "claude-code-20250219,context-1m-2025-08-07" }), want);
  });

  test("the models above are named as Desktop's discovery lists them", async () => {
    const ids = (await allModels(base(s), key)).map((r) => r.id);
    expect(ids).toContain(ASTRA);
    expect(ids).toContain(ORION);
  });

  test("count_tokens is in the same measure on each model", async () => {
    const content = Array.from({ length: 6000 }, (_, i) => `word${i}`).join(" ");
    const count = async (model: string) => {
      const c = await countTokens(base(s), { key, model, content, headers: customHeaders(s) });
      expect(c.status).toBe(200);
      return c.input_tokens;
    };
    near(await count(ASTRA), ((await count(ORION)) * CODE_WINDOW) / ASTRA_WINDOW);
  });
});
