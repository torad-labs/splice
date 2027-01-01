import { expect, test } from "bun:test";
import { existsSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { waitForCodexHelper } from "../profile-journeys.ts";

test("a successful Codex attach can precede both the helper record and its socket", async () => {
  const mailbox = mkdtempSync(join(tmpdir(), "peer-"));
  const file = join(mailbox, "helper.json");
  const socket = join(mailbox, "inbox");
  const listeners: { stop(closeActive: boolean): void }[] = [];
  try {
    // Advance the publisher only when the reader actually waits. An early return at either
    // step leaves no socket to connect to. No assumptions about scheduler timing.
    await waitForCodexHelper(mailbox, async () => {
      if (!existsSync(file)) writeFileSync(file, JSON.stringify({ pid: process.pid, socket }));
      else listeners.push(Bun.listen({ unix: socket, socket: { data() {} } }));
    });
    const client = await Bun.connect({ unix: socket, socket: { data() {} } });
    expect(client.readyState).toBe(1);
    client.end();
  } finally {
    for (const listener of listeners) listener.stop(true);
    rmSync(mailbox, { recursive: true, force: true });
  }
});
