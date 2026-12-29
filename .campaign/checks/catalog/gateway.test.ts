// What the head-catalog checks say of a launch that is not in gateway mode goes to a test log, so it names what is
// wrong and never the bearer the launch carries.

import { expect, test } from "bun:test";
import type { Splice } from "../server/lib/harness.ts";
import { launchOf, mustGateway } from "./lib/gateway.ts";

test("a launch off gateway mode is refused by the names of what is wrong, without its bearer", async () => {
  const env = {
    ANTHROPIC_BASE_URL: "http://127.0.0.1:1/desktop",
    ANTHROPIC_AUTH_TOKEN: "the-terminals-own-bearer",
    CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY: "0",
    CLAUDE_CODE_USE_VERTEX: "1",
  };
  const daemon = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: () => Response.json({ argv: [], env, unset: [] }) });
  try {
    const s = { home: "/nowhere", api: (path: string, init: RequestInit) => fetch(new URL(path, daemon.url), init) } as unknown as Splice;
    const x = await launchOf(s, "claude-astra");
    expect(() => mustGateway(x)).toThrow(
      new Error("the launch of claude-astra is not in gateway mode: CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY is not 1; CLAUDE_CODE_USE_VERTEX is set"),
    );
  } finally {
    daemon.stop(true);
  }
});
