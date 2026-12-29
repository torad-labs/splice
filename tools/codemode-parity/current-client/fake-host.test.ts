import { afterEach, expect, test } from "bun:test";
import * as grpc from "@grpc/grpc-js";
import * as loader from "@grpc/proto-loader";
import { createServer, type AddressInfo, type Socket } from "node:net";

const schema = new URL("../../../integrations/codemode/src/main/resources/splice/codemode/native/grpc/codex.code_mode.v1.proto", import.meta.url).pathname;
const definition: any = grpc.loadPackageDefinition(loader.loadSync(schema, { keepCase: true, longs: String, enums: Number, defaults: false, oneofs: true }));
const cleanups: Array<() => void> = [];
afterEach(() => { for (const cleanup of cleanups.splice(0).reverse()) cleanup(); });

/** A client of the scripted peer, over the same stdin and stdout the real clients use. */
async function peer(fault: string): Promise<any> {
  const child = Bun.spawn([new URL("fake-host.ts", import.meta.url).pathname], { env: { ...process.env, SPLICE_GRPC_FAULT: fault, SPLICE_GRPC_TRACE_PATH: "/dev/null" }, stdin: "pipe", stdout: "pipe", stderr: "inherit" });
  cleanups.push(() => child.kill("SIGKILL"));
  const sockets: Socket[] = [];
  const bridge = createServer(socket => {
    sockets.push(socket);
    socket.on("data", chunk => { child.stdin.write(chunk); child.stdin.flush(); });
    void (async () => { for await (const chunk of child.stdout) socket.write(chunk); })();
  });
  await new Promise<void>(ready => bridge.listen(0, "127.0.0.1", ready));
  // The client may still be sending as it closes, and the peer is killed next: nothing more may be written to it.
  cleanups.push(() => { bridge.close(); for (const socket of sockets) socket.destroy(); });
  const client = new definition.codex.code_mode.v1.CodeModeHost(`127.0.0.1:${(bridge.address() as AddressInfo).port}`, grpc.credentials.createInsecure());
  cleanups.push(() => client.close());
  return client;
}
function nextEvent(stream: any, key: string): Promise<any> {
  return new Promise((found, failed) => {
    const listen = (value: any) => { if (value[key]) { stream.off("data", listen); found(value[key]); } };
    stream.on("data", listen); stream.on("error", failed);
  });
}

test("a wait closes the cell it waited for when the next execution arrives before the closure", async () => {
  const client = await peer("wait-empty-content"), lease = client.openSession({}), session_id = (await nextEvent(lease, "opened")).session_id;
  const execute = (execution_id: string) => { const call = client.execute({ session_id, execution_id, tool_call_id: "call", source: "scripted" }); call.on("error", () => {}); return call; };
  for (let round = 0; round < 8; round++) {
    const waited = `waited-${round}`, cell = (await nextEvent(execute(waited), "started")).cell_id, closed = nextEvent(lease, "cell_closed");
    client.wait({ session_id, wait_id: `wait-${round}`, cell_id: cell }, () => {});
    execute(`next-${round}`);
    expect(await closed).toMatchObject({ execution_id: waited, cell_id: cell });
  }
});

test("a cell that called a tool ends only after the client's answer, however late that is", async () => {
  const client = await peer("callback-omitted"), lease = client.openSession({}), session_id = (await nextEvent(lease, "opened")).session_id;
  const calls = client.subscribeToToolCalls({ session_id }); calls.on("error", () => {});
  const called = nextEvent(calls, "invocation_id"), order: string[] = [];
  const execution = client.execute({ session_id, execution_id: "execution", tool_call_id: "call", source: "scripted" }); execution.on("error", () => {});
  const ended = nextEvent(execution, "outcome").then(() => order.push("outcome"));
  const invocation_id = await called;
  await Bun.sleep(100);
  order.push("answer");
  client.completeToolCall({ session_id, invocation_id, succeeded: { output_json: Buffer.from("{}") } }, () => {});
  await ended;
  expect(order).toEqual(["answer", "outcome"]);
});
