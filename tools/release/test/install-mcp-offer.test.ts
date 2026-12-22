// Dec 22, 2026: an update offers to move every app's MCP servers into Splice, and a first install leaves that to
// `splice setup`, which asks it. The fake java says the offer the way the jar's own `mcp move --offer --show` does.
import { afterAll, expect, test } from "bun:test";
import { mkdirSync, renameSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { exe, flatInstall, install, removeSandboxes, sandbox } from "./install-fixture.ts";

afterAll(removeSandboxes);

const OFFER = "2 MCP servers from Codex can run once in Splice";

function offering() {
  const box = sandbox();
  const java = join(box.bin, "java");
  renameSync(java, join(box.bin, "java-base"));
  exe(java, `#!/usr/bin/env bash
case "$*" in *" mcp move --offer --show") echo "${OFFER}"; exit "\${FAKE_MOVE_EXIT:-0}" ;; esac
exec java-base "$@"
`);
  return box;
}

test("an update with no terminal says how to move the MCP servers, and a first install does not", async () => {
  const updated = offering();
  flatInstall(updated, "9.9.8");
  mkdirSync(join(updated.dir, ".config", "splice"), { recursive: true });
  writeFileSync(join(updated.dir, ".config", "splice", "splice.toml"), "[daemon]\n");
  const update = await install(updated);
  expect(update.code, update.out).toBe(0);
  expect(update.out).toContain(OFFER);

  const refused = await install(updated, { FAKE_MOVE_EXIT: "1" });
  expect(refused.code, "a move that failed does not fail the update").toBe(0);
  expect(refused.out).toContain("run 'splice mcp move' to finish");

  const first = await install(offering());
  expect(first.code, first.out).toBe(0);
  expect(first.out).not.toContain(OFFER);
});
