// cp-schema: the keys a team's provider definition is written with are splice.toml's own. A file that uses every one
// of them boots. A file with a mistake in any of them boots too, with each wrong part off and the rest running, and
// every finding listed at once by `check-config`, `status` and the running daemon (from 0.8.0).

import { afterAll, beforeAll, describe, expect, setDefaultTimeout, test } from "bun:test";
import { Splice, freePort } from "../server/lib/harness.ts";
import { lane } from "../door/lib/claude.ts";
import { MODEL, TeamCli, acme, keyProvider, withCli } from "./lib/team.ts";
import { type Authority, authority } from "./lib/tls.ts";

setDefaultTimeout(300_000);

let cli: TeamCli;
let ca: Authority;

beforeAll(() => {
  cli = new TeamCli();
  ca = authority();
});

afterAll(() => {
  cli?.dispose();
  ca?.dispose();
});

/** Start a daemon on `toml`; the log it wrote and whether it came up. */
async function boot(toml: string): Promise<{ up: boolean; log: string; s: Splice }> {
  const s = await Splice.create(toml, withCli(cli));
  try {
    await s.start();
    return { up: true, log: s.logTail(100_000), s };
  } catch {
    return { up: false, log: s.logTail(100_000), s };
  }
}

describe("cp-schema", () => {
  test("a splice.toml that uses every key of a team's definition boots", async () => {
    const { up, log, s } = await boot(
      acme({
        url: "https://ai.acme.example/v1",
        port: await freePort(),
        cli,
        provider: `picker = true
ca_file = "${ca.ca}"
error_messages = "whole"
send_version = true
served_window = { url = "https://ai.acme.example/props", field = "default_generation_settings.n_ctx" }
model_slots = { opus = "${MODEL}", sonnet = "${MODEL}", haiku = "${MODEL}", fable = "${MODEL}" }`,
        model: "max_output_tokens = 16384",
        head: `picker = true`,
        after: `
[door.commands.claude-acme]
head = "acme"
models = "head"
`,
      }),
    );
    try {
      expect(up, log.slice(-3000)).toBe(true);
      const r = s.cli(["claude", "--json"]);
      expect(r.code, `${r.out}\n${r.err}`).toBe(0);
    } finally {
      await s.dispose();
    }
  });

  test("a mistake in any of them switches that part off, the rest runs, and every finding is listed at once", async () => {
    const { up, log, s } = await boot(
      keyProvider({ key: "good", url: "https://good.example/v1", port: await freePort() }) +
      acme({
        url: "https://ai.acme.example/v1",
        port: await freePort(),
        cli,
        provider: `ca_file = "/nonexistent/acme-root.pem"
error_messages = "loud"
served_window = { url = "props", field = "" }`,
        model: "max_output_tokens = 0",
        after: `
[providers.bare]
dialect = "openai-chat"
base_url = "https://bare.example/v1"
auth = { kind = "command" }

[[providers.bare.models]]
id = "bare-model"
context_window = 8192

[providers.keyed]
dialect = "openai-chat"
base_url = "https://keyed.example/v1"
auth = { kind = "api-key", env = "MOCK_UPSTREAM_KEY", credential_command = "acme-ai token --json" }

[[providers.keyed.models]]
id = "keyed-model"
context_window = 8192

[door.commands.claude-nohead]
head = "nope"

[door.commands.claude]
head = "acme"

[door.commands.claude-somemodels]
head = "acme"
models = "some"
`,
      }),
    );
    try {
      expect(up, log.slice(-6000)).toBe(true);
      const off = ["providers.acme", "providers.bare", "providers.keyed", "door.commands.claude-nohead", "door.commands.claude", "door.commands.claude-somemodels"];
      const named = [
        /providers\.acme\b[^\n]*ca_file/,
        /providers\.acme\.error_messages/,
        /providers\.acme\b[^\n]*served_window/,
        /max_output_tokens/,
        /providers\.bare\b[^\n]*auth/,
        /providers\.keyed\b[^\n]*auth/,
        /door\.commands\.claude-nohead/,
        /door\.commands\.claude(?![-\w])/,
        /door\.commands\.claude-somemodels/,
      ];
      // reported: by the check, and by status of the running daemon
      const checked = s.cli(["check-config"]);
      expect(checked.code, checked.out + checked.err).toBe(3);
      const status = s.cli(["status"]);
      for (const [where, text] of [["check-config", checked.out + checked.err], ["status", status.out + status.err]] as const) {
        expect([where, named.filter((r) => !r.test(text)).map(String)], text).toEqual([where, []]);
      }
      const health = (await (await s.api("/health")).json()) as { switchedOff?: { part: string }[] };
      expect(health.switchedOff?.map((p) => p.part)).toEqual(expect.arrayContaining(off));
      // off: no broken provider's model is served, and no broken command launches; the rest does run
      expect([...new Set((lane(s).models ?? []).map((m) => m.provider))]).toEqual(["good"]);
      for (const command of ["claude-nohead", "claude-somemodels"]) {
        const r = await s.api(`/launch/${command}`, { method: "POST", body: new URLSearchParams({ cwd: s.home }).toString(), headers: { "content-type": "application/x-www-form-urlencoded" } });
        expect([command, r.ok], await r.text()).toEqual([command, false]);
      }
    } finally {
      await s.dispose();
    }
  });
});
