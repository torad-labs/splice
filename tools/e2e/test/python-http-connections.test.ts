// How the harness HTTP server and client treat a connection: whose method answers, what closing the server waits for,
// and who closes a socket whose answer cannot be read.
import { expect, test } from "bun:test";
import { connect, createServer, type AddressInfo, type Socket } from "node:net";
import { httpRequest, threadingHTTPServer, type Methods } from "../src/compat/python-http.ts";

const within = <T>(what: string, done: Promise<T>): Promise<T> => Promise.race([done, Bun.sleep(3_000).then(() => {
  throw new Error(`${what} did not happen within 3 s`);
})]);

/** An HTTP/1.1 connection that keeps what it received and stays open until told otherwise. */
function client(port: number) {
  const socket = connect(port, "127.0.0.1");
  let received = "";
  const waiting: (() => void)[] = [];
  socket.on("data", (chunk) => {
    received += chunk.toString("latin1");
    for (const wake of waiting.splice(0)) wake();
  });
  return {
    socket,
    ask: (method: string) => socket.write(`${method} /x HTTP/1.1\r\nHost: x\r\n\r\n`),
    async until(text: string): Promise<string> {
      while (!received.includes(text)) await within(`"${text}"`, new Promise<void>((done) => waiting.push(done)));
      return received;
    },
  };
}

const answering = (before: () => Promise<void> = async () => {}): Methods => ({
  async GET(h) {
    await before();
    h.sendResponse(200);
    h.sendHeader("Content-Length", "4");
    h.endHeaders();
    h.wfile.write("done");
  },
});

test("a method name every object inherits is unsupported, not dispatched", async () => {
  const server = await threadingHTTPServer("127.0.0.1", 0, answering(), "HTTP/1.1");
  const peer = client(server.serverPort);
  try {
    peer.ask("constructor");
    expect(await peer.until("</html>")).toStartWith("HTTP/1.1 501 Unsupported method ('constructor')");
  } finally {
    peer.socket.destroy();
    await within("server close", Promise.resolve(server.serverClose()));
  }
});

test("closing the server ends an idle kept-alive connection and finishes an answer in progress", async () => {
  let entered = () => {};
  const inHandler = new Promise<void>((done) => { entered = done; });
  let isSlow = false;
  const server = await threadingHTTPServer("127.0.0.1", 0, answering(async () => {
    if (!isSlow) return;
    entered();
    await Bun.sleep(200);
  }), "HTTP/1.1");
  const idle = client(server.serverPort);
  const busy = client(server.serverPort);
  try {
    idle.ask("GET");
    await idle.until("done");
    isSlow = true;
    busy.ask("GET");
    await within("the second request", inHandler);
    await within("server close", Promise.resolve(server.serverClose()));
    expect(await busy.until("done")).toStartWith("HTTP/1.1 200");
  } finally {
    idle.socket.destroy();
    busy.socket.destroy();
  }
});

test("an answer that is not HTTP closes the client's socket though the peer holds it open", async () => {
  let peer: Socket | undefined;
  let gone = () => {};
  const closed = new Promise<void>((done) => { gone = done; });
  const server = createServer((socket) => {
    peer = socket;
    socket.on("error", () => {});
    socket.on("close", () => gone());
    socket.once("data", () => socket.write("BAD\r\n"));
  });
  await new Promise<void>((ready) => server.listen(0, "127.0.0.1", ready));
  try {
    const asked = httpRequest("127.0.0.1", (server.address() as AddressInfo).port, "GET", "/", null, [], 60);
    await expect(asked).rejects.toThrow("BAD");
    await within("the client's close", closed);
  } finally {
    peer?.destroy();
    server.close();
  }
});
