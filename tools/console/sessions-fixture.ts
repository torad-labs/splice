// What the Sessions page's tests share: a made-up session's row, and a stub daemon whose board holds the rows a test gives.
import { servedFamilies, stub, type Answer } from "./deck-stub.ts";

const MIN = 60_000;

/** A made-up live session of the harbor project on the acme command, its times counted from now; [over] is any field. */
export const row = (id: string, name: string, over: Record<string, unknown> = {}) => ({
  session_id: id, name, head: "acme", route: "head", availability: "live", status: "idle", cwd: `/work/harbor/${name}`,
  last: { role: "assistant", tool: null, text: `${name} finished a step.`, ts: Date.now() - MIN },
  updated_at: new Date(Date.now() - 2 * MIN).toISOString(), status_updated_at: Date.now() - 2 * MIN,
  project: { id: "/work/harbor", name: "harbor", label: "harbor" }, ...over,
});

/** a page over [sessions], with [more] answers; the sessions are read afresh on every request */
export const board = (sessions: () => unknown[], more: Record<string, Answer> = {}) => stub({
  "/api/heads": { heads: [{ key: "acme", label: "claude-acme", gate: {} }] },
  ...servedFamilies([{ key: "acme", family: "anthropic", provider: "acme", models: [["acme-1", "Acme 1"]] }]),
  "/api/models": { heads: [{ head: "acme", models: [{ id: "acme-1", label: "Acme 1" }] }] },
  "/api/sessions": () => ({ reading: true, sessions: sessions() }),
  "/api/teams": { teams: [] },
  "/api/sessions/history": { sessions: [] },
  ...more,
});
