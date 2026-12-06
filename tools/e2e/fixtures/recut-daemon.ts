// A stand-in serving daemon for the recut rehearsal: the two control routes a rollback confirms a daemon by, and the
// way a JVM holds its build, without a built release.
//   bun recut-daemon.ts --jar <jar> --port <port> --state <dir> [--version 0.7.0]
// It reads the build fingerprint from the jar's ApplicationArtifactFingerprint.class once, at start, and keeps the jar
// open, as the real daemon keeps the classes it loaded: replacing the jar's path afterwards changes neither.
//   GET /health                             -> { ok, version, pid }
//   GET /api/perf/instrumentation/status    -> Bearer <state>/mgmt-key; { identity: { bootId, build, version, ... },
//                                              process_id }, build = "compiled-artifact-inputs-sha256:<64 hex>"
import { randomUUID } from "node:crypto";
import { openSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { jarFingerprint } from "../test/recut-rehearsal.ts";

const { values } = parseArgs({ options: { jar: { type: "string" }, port: { type: "string" }, state: { type: "string" }, version: { type: "string", default: "0.7.0" } } });
if (!values.jar || !values.port || !values.state) throw new Error("usage: recut-daemon.ts --jar <jar> --port <port> --state <dir> [--version <v>]");

// Read once, at start, from the file as it is; the descriptor then keeps that file the way the JVM keeps its jar.
const fingerprint = await jarFingerprint(values.jar);
openSync(values.jar, "r"); // held for the life of the process, as a JVM holds its jar
const key = readFileSync(join(values.state, "mgmt-key"), "utf8").trim();
const bootId = randomUUID();

Bun.serve({
  hostname: "127.0.0.1",
  port: Number(values.port),
  fetch(request) {
    const path = new URL(request.url).pathname;
    if (path === "/health") return Response.json({ ok: true, version: values.version, pid: process.pid });
    if (path === "/api/perf/instrumentation/status") {
      if (request.headers.get("authorization") !== `Bearer ${key}`) return Response.json({ error: "unauthorized" }, { status: 401 });
      return Response.json({
        schema_version: 1,
        status: "ok",
        identity: { bootId, build: `compiled-artifact-inputs-sha256:${fingerprint}`, version: values.version, configRevision: "fixture", schemaVersion: 1 },
        process_id: process.pid,
        as_of_ms: Date.now(),
        collection_mode: "local",
      });
    }
    return new Response("not found", { status: 404 });
  },
});
