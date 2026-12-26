import { closeSync, constants, fstatSync, openSync, writeSync } from "node:fs";
import { join } from "node:path";
import type { Register, RequestTagged } from "../../contract/index.ts";

// Project the wire explicitly: an additive host field must not silently expand this export.
function row(event: RequestTagged) {
  const { event_id, episode_id, session_id, turn_id, timestamp_ms, kind, task, phase, role } = event;
  const common = { source: "splice", event_id, episode_id, session_id, turn_id, timestamp_ms, kind, task, phase, role };
  if (event.kind === "turn_complete") {
    const { input, output, cacheRead, cacheWrite } = event.usage;
    return { ...common, outcome: event.outcome, usage: { input, output, cacheRead, cacheWrite } };
  }
  const request = { ...common, request_id: event.request_id, round: event.round, model: event.model };
  switch (event.kind) {
    case "request": return request;
    case "attempt": return { ...request, attempt: event.attempt, transport: event.transport };
    case "response": return { ...request, attempt: event.attempt, status: event.status };
    case "tool_requested": return { ...request, tool: event.tool };
  }
}

// A live, owner-only reader or nothing. Never create a file, keep a backlog or wait for Shape.
export const register: Register = on => {
  const path = join(process.env.SPLICE_MOD_DATA!, "events.fifo");
  on("request.tagged", async (_, event) => {
    let fd: number | undefined;
    try {
      fd = openSync(path, constants.O_WRONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW);
      const file = fstatSync(fd);
      if (!file.isFIFO() || file.uid !== process.getuid?.() || (file.mode & 0o077) !== 0) return;
      writeSync(fd, JSON.stringify(row(event)) + "\n");
    } catch (failure) {
      // A missing, full or disconnected reader is normal. Never copy errors containing paths to the host log.
      const code = (failure as NodeJS.ErrnoException).code;
      if (!["ENOENT", "ENXIO", "EAGAIN", "EPIPE"].includes(code ?? "")) throw new Error("Local FIFO unavailable");
    } finally {
      if (fd !== undefined) closeSync(fd);
    }
  });
};
