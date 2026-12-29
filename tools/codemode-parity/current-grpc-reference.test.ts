// The reference driver against a real host process that misbehaves: current-client/fake-host.ts, one fault at a time.
import { afterEach, expect, test } from "bun:test";
import { chmod, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { resolve } from "node:path";
import { CurrentGrpcReference } from "./current-grpc-reference";

const cleanup: Array<() => Promise<unknown>> = [];
afterEach(async () => { for (const step of cleanup.splice(0).reverse()) await step(); });

/** Starts the scripted host as the driver starts the packaged one: a program that speaks gRPC over its own stdio. */
async function launch(fault: string): Promise<CurrentGrpcReference> {
  const directory = await mkdtemp(resolve(tmpdir(), "splice-grpc-reference-test-")), program = resolve(directory, "host");
  cleanup.push(() => rm(directory, { recursive: true, force: true }));
  await writeFile(program, `#!/bin/sh\nSPLICE_GRPC_FAULT=${fault} exec "${process.execPath}" "${resolve(import.meta.dir, "current-client/fake-host.ts")}" "$@"\n`); await chmod(program, 0o755);
  const host = new CurrentGrpcReference(program); cleanup.push(() => host.stop()); return host;
}
const open = (host: CurrentGrpcReference) => host.operation({ method: "session/open", sessionId: "s" }).response;
const execute = (host: CurrentGrpcReference, enabled_tools: unknown[] = []) => host.operation({ method: "session/execute", sessionId: "s", request: { tool_call_id: "call", source: "text('x')", enabled_tools } });
/** Why a wait for no frame at all ended. Awaited here: under Bun 1.4.2 `expect(...).rejects` holds back the stream events it waits for. */
const ended = (host: CurrentGrpcReference, timeoutMs?: number) => host.wait(() => false, timeoutMs).then(() => "a frame", (error: Error) => error.message);
const received = (host: CurrentGrpcReference, method: string) => host.stderr.join("").split("\n").filter(Boolean).map(line => JSON.parse(line)).filter(row => row.direction === "received" && row.method === method).map(row => row.value);

test("a session lease the host ends is a failure at once, before and after the session opened", async () => {
  expect((await open(await launch("lease-end-before-open"))).result).toEqual({ status: "error", message: "the host ended the session lease" });
  const host = await launch("lease-end"); await open(host);
  expect(await ended(host)).toBe("the host ended the session lease");
});

test("closing a session ends its lease without failing the driver", async () => {
  const host = await launch("normal"); await open(host);
  expect((await host.operation({ method: "session/shutdown", sessionId: "s" }).response).result.status).toBe("ok");
  expect(await ended(host, 200)).toBe("current gRPC reference observation timed out");
});

test("a failed execution answers the waiter of the phase it reached", async () => {
  const refused = await launch("execute-status-after-headers"); await open(refused);
  expect((await execute(refused).response).result).toEqual({ status: "error", message: "scripted execution failure" });
  const cut = await launch("execute-held-until-terminate"); await open(cut);
  const started = execute(cut); expect((await started.response).result.value).toEqual({ type: "execution/started", cellId: "cell-1" });
  await cut.operation({ method: "session/terminate", sessionId: "s", cellId: "cell-1" }).response;
  expect((await cut.wait(frame => frame.type === "execute/initialResponse" && frame.id === started.id)).result).toEqual({ status: "error", message: "the host ended the execution without an outcome" });
});

test("a misspelled method never reaches a live cell", async () => {
  const host = await launch("normal"); await open(host);
  expect((await host.operation({ method: "session/waitt", sessionId: "s", cellId: "cell-1" }).response).result).toEqual({ status: "error", message: "unknown code-mode method: session/waitt" });
  await host.operation({ method: "session/terminate", sessionId: "s", cellId: "cell-2" }).response;
  expect(received(host, "Terminate").map(request => request.cell_id)).toEqual(["cell-2"]);
});

test("a tool's explicit null schema reaches the host as null and an absent one stays absent", async () => {
  const host = await launch("normal"); await open(host);
  const tool = { name: "t", tool_name: { name: "t", namespace: null }, description: "t", kind: "function" };
  await execute(host, [{ ...tool, input_schema: null, output_schema: null }, tool]).response;
  const [explicit, absent] = received(host, "Execute")[0].enabled_tools;
  expect([explicit.input_schema_json, explicit.output_schema_json].map(bytes => Buffer.from(bytes).toString())).toEqual(["null", "null"]);
  expect("input_schema_json" in absent || "output_schema_json" in absent).toBe(false);
});
