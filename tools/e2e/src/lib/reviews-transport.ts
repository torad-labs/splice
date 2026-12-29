// MCP over HTTP to the installed `reviews` example, as both of its clients speak it: the bare JSON-RPC reader
// (mods/apps.ts) and the MCP Apps browser host (reviews-client.ts). No Playwright here.
import assert from "node:assert/strict";
import { join } from "node:path";
import type { ModRun } from "../mods/run.ts";

export const BOARD = "ui://reviews/board";
export const BOARD_MIME = "text/html;profile=mcp-app";

type Content = { uri: string; text: string; mimeType: string };
export interface Hello {
  capabilities: object;
  clientInfo: { name: string; version: string };
}

export class ReviewsTransport {
  readonly hello: Hello & { protocolVersion: string };
  private id = 0;

  private constructor(
    private readonly url: string, readonly headers: Headers, hello: Hello, private readonly redirect: "follow" | "error",
  ) {
    this.hello = { protocolVersion: "2025-11-25", ...hello };
  }

  static async open(run: ModRun, hello: Hello, redirect: "follow" | "error" = "follow"): Promise<ReviewsTransport> {
    const key = (await Bun.file(join(run.home.state, "mcp-hub/access-key")).text()).trim();
    const transport = new ReviewsTransport(run.daemon.url + "/mcp/reviews", new Headers({
      authorization: `Bearer ${key}`, accept: "application/json", "content-type": "application/json",
    }), hello, redirect);
    const { protocolVersion } = await transport.rpc<{ protocolVersion: string }>("initialize", transport.hello);
    transport.headers.set("mcp-protocol-version", protocolVersion);
    const ack = await transport.post({ method: "notifications/initialized" });
    assert.equal(ack.status, 202);
    await ack.body?.cancel();
    return transport;
  }

  private post(message: object): Promise<Response> {
    return fetch(this.url, {
      method: "POST", headers: this.headers, redirect: this.redirect, body: JSON.stringify({ jsonrpc: "2.0", ...message }),
    });
  }

  /** One request and the id it was sent under. Other calls may be in flight, so the reply is compared with this id. */
  async send(method: string, params: object): Promise<{ id: number; response: Response }> {
    const id = ++this.id;
    return { id, response: await this.post({ id, method, params }) };
  }

  async rpc<T>(method: string, params: object, expectedError?: number): Promise<T> {
    const { id, response } = await this.send(method, params);
    assert.equal(response.status, 200, method);
    const session = response.headers.get("mcp-session-id");
    if (session) this.headers.set("mcp-session-id", session);
    const answer = await response.json() as { id: number; result: T; error?: { code: number; message: string } };
    assert.equal(answer.id, id);
    if (expectedError === undefined) assert.equal(answer.error, undefined, answer.error?.message ?? method);
    else assert.equal(answer.error?.code, expectedError, method);
    return answer.result;
  }

  /** The board's page. `pick` says which of the contents the client reads. */
  async board(pick: (contents: Content[]) => Content | undefined): Promise<string> {
    const { contents } = await this.rpc<{ contents: Content[] }>("resources/read", { uri: BOARD });
    const view = pick(contents);
    assert.equal(view?.uri, BOARD);
    assert.equal(view?.mimeType, BOARD_MIME);
    return view!.text;
  }
}
