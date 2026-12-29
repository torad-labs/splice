// What a test of who answers on the control port needs: a stranger in the daemon's place, and whether a process is left.
import { isErrno } from "../../gate/src/lib/handled-error.ts";

// A stand-in `java`: it binds the configured control port itself and answers /health as a process that is not itself.
export const STRANGER = String.raw`
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
const here = import.meta.dir;
const port = Number(/control_port = (\d+)/.exec(readFileSync(process.env.SPLICE_CONFIG, "utf8"))[1]);
writeFileSync(join(here, "stub.pid"), String(process.pid));
Bun.serve({ hostname: "127.0.0.1", port, fetch(req) {
  appendFileSync(join(here, "seen.log"), new URL(req.url).pathname + " " + (req.headers.get("authorization") ?? "-") + "\n");
  return Response.json({ ok: true, pid: 1 });
} });
`;

export function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (isErrno(err, "ESRCH")) return false;
    throw err;
  }
}
