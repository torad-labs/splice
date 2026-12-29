// Golden parity for tools/e2e/src/compat/python-http.ts: BaseHTTPRequestHandler's wire bytes
// (HTTP/1.0 close, no chunking, send_error's exact HTML), the client's response parsing and the
// http.client/socket exception classes whose names the harness receipts record.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { createServer as netCreateServer, connect as netConnect, type Server } from "node:net";
import { join } from "node:path";
import {
  BadStatusLine, IncompleteRead, RemoteDisconnected, TimeoutError,
} from "../src/compat/python-values.ts";
import {
  Headers, httpRequest, threadingHTTPServer, type Methods,
} from "../src/compat/python-http.ts";
import { freePort } from "../../lib/testing/ports.ts";

interface HttpGolden {
  getResponse: string;
  notFoundResponse: string;
  unsupportedMethodResponse: string;
  teapotResponse: string;
}

const golden = JSON.parse(
  readFileSync(join(import.meta.dir, "fixtures/python-compat/http-golden.json"), "utf8"),
) as HttpGolden;

function rendered(template: string): string {
  return template.replace("{{SERVER}}", `BaseHTTP/0.6 Bun/${Bun.version}`);
}

function normalized(raw: string): string {
  return raw.replace(/^Date: .*$/m, "Date: {{DATE}}");
}

async function rawExchange(port: number, request: string): Promise<string> {
  return await new Promise<string>((resolve, reject) => {
    const socket = netConnect(port, "127.0.0.1", () => socket.write(request));
    let data = "";
    socket.on("data", (chunk) => {
      data += chunk.toString("latin1");
    });
    socket.on("close", () => resolve(data));
    socket.on("error", reject);
  });
}

async function rawServer(
  handler: (socket: import("node:net").Socket) => void,
): Promise<{ port: number; close: () => Promise<void> }> {
  const sockets = new Set<import("node:net").Socket>();
  const server: Server = netCreateServer((socket) => {
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
    handler(socket);
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  const port = (server.address() as { port: number }).port;
  return {
    port,
    close: () => {
      for (const socket of sockets) socket.destroy();
      return new Promise<void>((resolve) => server.close(() => resolve()));
    },
  };
}

async function failure(promise: Promise<unknown>): Promise<Error> {
  try {
    await promise;
  } catch (error) {
    return error as Error;
  }
  throw new Error("expected a rejection");
}

describe("python-http golden parity", () => {
  const methods: Methods = {
    GET: (h) => {
      h.sendResponse(200);
      h.sendHeader("Content-Type", "text/plain");
      h.endHeaders();
      h.wfile.write("hi");
      h.wfile.flush();
    },
    NOTFOUND: (h) => h.sendError(404),
    TEAPOT: (h) => h.sendError(418),
  };

  test("BaseHTTPRequestHandler responses match the golden bytes", async () => {
    const server = await threadingHTTPServer("127.0.0.1", 0, methods, "HTTP/1.0");
    try {
      const get = await rawExchange(server.serverPort, "GET /hello HTTP/1.0\r\nHost: x\r\n\r\n");
      expect(normalized(get)).toBe(rendered(golden.getResponse));
      const notFound = await rawExchange(server.serverPort, "NOTFOUND /x HTTP/1.0\r\nHost: x\r\n\r\n");
      expect(normalized(notFound)).toBe(rendered(golden.notFoundResponse));
      const unsupported = await rawExchange(server.serverPort, "PUT /x HTTP/1.0\r\nHost: x\r\n\r\n");
      expect(normalized(unsupported)).toBe(rendered(golden.unsupportedMethodResponse));
      const teapot = await rawExchange(server.serverPort, "TEAPOT /x HTTP/1.0\r\nHost: x\r\n\r\n");
      expect(normalized(teapot)).toBe(rendered(golden.teapotResponse));
    } finally {
      await server.serverClose();
    }
  });

  test("httpRequest reads Content-Length, sends defaults and echoes a POST body", async () => {
    let observed: Record<string, string | null> = {};
    const echo: Methods = {
      POST: async (h) => {
        observed = {
          host: h.headers.get("Host"),
          acceptEncoding: h.headers.get("Accept-Encoding"),
          contentLength: h.headers.get("Content-Length"),
          custom: h.headers.get("X-Test"),
          connection: h.headers.get("Connection"),
        };
        const length = Number(h.headers.get("Content-Length"));
        const body = await h.rfile.read(length);
        h.sendResponse(201);
        h.sendHeader("Content-Type", "text/plain");
        h.sendHeader("Content-Length", String(body.length));
        h.endHeaders();
        h.wfile.write(body);
      },
    };
    const server = await threadingHTTPServer("127.0.0.1", 0, echo, "HTTP/1.0");
    try {
      const request = httpRequest(
        "127.0.0.1", server.serverPort, "POST", "/echo", new TextEncoder().encode("abc"),
        [["X-Test", "1"]], 5,
      );
      const { response, close } = await request;
      expect(response.status).toBe(201);
      expect(response.getheader("content-type")).toBe("text/plain");
      expect(response.getheader("Content-Type")).toBe("text/plain");
      expect(response.getheader("Missing", "fallback")).toBe("fallback");
      expect(Buffer.from(await response.read(100)).toString("utf8")).toBe("abc");
      expect(await response.read1(10)).toEqual(new Uint8Array(0));
      close();
      expect(observed).toEqual({
        host: `127.0.0.1:${server.serverPort}`,
        acceptEncoding: "identity",
        contentLength: "3",
        custom: "1",
        connection: null,
      });
    } finally {
      await server.serverClose();
    }
  });

  test("httpRequest parses a chunked response", async () => {
    const server = await rawServer((socket) => {
      socket.once("data", () => {
        socket.write(
          "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n5\r\npedia\r\n0\r\n\r\n",
        );
        socket.end();
      });
    });
    try {
      const { response, close } = await httpRequest("127.0.0.1", server.port, "GET", "/", null, [], 5);
      expect(response.status).toBe(200);
      expect(Buffer.from(await response.read(100)).toString("utf8")).toBe("Wikipedia");
      close();
    } finally {
      await server.close();
    }
  });

  test("httpRequest parses a close-delimited response", async () => {
    const server = await rawServer((socket) => {
      socket.once("data", () => socket.end("HTTP/1.1 200 OK\r\n\r\nbody"));
    });
    try {
      const { response, close } = await httpRequest("127.0.0.1", server.port, "GET", "/", null, [], 5);
      expect(response.status).toBe(200);
      expect(bufferText(await response.read(100))).toBe("body");
      expect(bufferText(await response.read1(10))).toBe("");
      close();
    } finally {
      await server.close();
    }
  });

  test("httpRequest raises http.client exception classes for broken peers", async () => {
    const closed = await rawServer((socket) => socket.end());
    try {
      const error = await failure(httpRequest("127.0.0.1", closed.port, "GET", "/", null, [], 5));
      expect(error).toBeInstanceOf(RemoteDisconnected);
      expect(error.name).toBe("RemoteDisconnected");
    } finally {
      await closed.close();
    }

    const badStatus = await rawServer((socket) => {
      socket.once("data", () => socket.end("garbage\r\n\r\n"));
    });
    try {
      const error = await failure(httpRequest("127.0.0.1", badStatus.port, "GET", "/", null, [], 5));
      expect(error).toBeInstanceOf(BadStatusLine);
      expect(error.name).toBe("BadStatusLine");
    } finally {
      await badStatus.close();
    }

    const truncated = await rawServer((socket) => {
      socket.once("data", () => socket.end("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab"));
    });
    try {
      const { response, close } = await httpRequest("127.0.0.1", truncated.port, "GET", "/", null, [], 5);
      const error = await failure(response.read(5));
      expect(error).toBeInstanceOf(IncompleteRead);
      expect(error.name).toBe("IncompleteRead");
      expect(error.message).toBe("IncompleteRead(0 bytes read, 3 more expected)");
      close();
    } finally {
      await truncated.close();
    }

    const silent = await rawServer(() => {});
    try {
      const error = await failure(httpRequest("127.0.0.1", silent.port, "GET", "/", null, [], 0.05));
      expect(error).toBeInstanceOf(TimeoutError);
      expect(error.name).toBe("TimeoutError");
      expect(error.message).toBe("timed out");
    } finally {
      await silent.close();
    }

    const refused = await failure(httpRequest("127.0.0.1", await freePort(), "GET", "/", null, [], 5));
    expect(refused.name).toBe("ConnectionRefusedError");
    expect(refused.message).toBe("[Errno 111] Connection refused");
  });

  test("HTTP/1.1 keeps a connection alive across two requests", async () => {
    let calls = 0;
    const keepAlive: Methods = {
      GET: (h) => {
        calls++;
        h.sendResponse(200);
        h.sendHeader("Content-Type", "text/plain");
        h.endHeaders();
        h.wfile.write(`hi${calls}`);
        h.wfile.flush();
      },
    };
    const server = await threadingHTTPServer("127.0.0.1", 0, keepAlive, "HTTP/1.1");
    try {
      const data = await new Promise<string>((resolve, reject) => {
        const socket = netConnect(server.serverPort, "127.0.0.1", () => {
          socket.write("GET /1 HTTP/1.1\r\nHost: x\r\n\r\n");
        });
        let collected = "";
        let askedAgain = false;
        const timer = setTimeout(() => {
          socket.destroy();
          reject(new Error("keep-alive timeout"));
        }, 2000);
        socket.on("data", (chunk) => {
          collected += chunk.toString("latin1");
          // Once: the second answer's headers can arrive before its body.
          if (collected.includes("hi1") && !askedAgain) {
            askedAgain = true;
            socket.write("GET /2 HTTP/1.1\r\nHost: x\r\n\r\n");
          }
          if (collected.includes("hi2")) {
            clearTimeout(timer);
            socket.destroy();
            resolve(collected);
          }
        });
        socket.on("error", reject);
      });
      expect(data.match(/HTTP\/1\.1 200 OK/g)?.length).toBe(2);
      expect(data).toContain("hi1");
      expect(data).toContain("hi2");
      expect(calls).toBe(2);
    } finally {
      await server.serverClose();
    }
  });

  test("Headers are case-insensitive on get, preserve wire order on items", async () => {
    let headers = new Headers([]);
    const received: Methods = {
      GET: (h) => {
        headers = new Headers(h.headers.items());
        h.sendResponse(200);
        h.endHeaders();
      },
    };
    const server = await threadingHTTPServer("127.0.0.1", 0, received, "HTTP/1.0");
    try {
      await rawExchange(server.serverPort, "GET / HTTP/1.0\r\nX-A: 1\r\nx-a: 2\r\nB: 3\r\n\r\n");
    } finally {
      await server.serverClose();
    }
    expect(headers.get("x-a")).toBe("1");
    expect(headers.get("X-A")).toBe("1");
    expect(headers.get("missing", "d")).toBe("d");
    expect(headers.get("missing")).toBeNull();
    expect(headers.items()).toEqual([["X-A", "1"], ["x-a", "2"], ["B", "3"]]);
  });
});

function bufferText(bytes: Uint8Array): string {
  return Buffer.from(bytes).toString("utf8");
}
