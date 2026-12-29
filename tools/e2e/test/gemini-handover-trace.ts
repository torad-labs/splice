// The one timeline of H4a.gemini: its driver and its ACP peer are two processes that append to the same file.
import { appendFileSync } from "node:fs";

export type Mark = (event: string, fields?: Record<string, unknown>) => void;

/** Writes events into `out`, each with the machine's monotonic milliseconds. */
export function traceIn(out: string): Mark {
  return (event, fields = {}) =>
    appendFileSync(
      `${out}/gemini-events.jsonl`,
      JSON.stringify({ ms: Number(process.hrtime.bigint() / 1_000_000n), event, ...fields }) + "\n",
    );
}
