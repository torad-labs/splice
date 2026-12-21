import assert from "node:assert/strict";
import { join } from "node:path";
import { expect, type Page } from "@playwright/test";
import type { ToolResult } from "../../../../mods/contract/index.ts";
import type { ModRun } from "../mods/run.ts";

const mimeType = "text/html;profile=mcp-app";

// The transport belongs to the host, not the framed app. Neither the MCP nor the Console
// credential is available in the page that runs the returned resource.
export async function connectReviews(run: ModRun) {
  const key = (await Bun.file(join(run.home.state, "mcp-hub/access-key")).text()).trim();
  const headers = new Headers({
    authorization: `Bearer ${key}`, accept: "application/json, text/event-stream", "content-type": "application/json",
  });
  let id = 0;
  const post = (method: string, params: object, requestId?: number) =>
    fetch(run.daemon.url + "/mcp/reviews", {
      method: "POST", headers, redirect: "error",
      body: JSON.stringify({ jsonrpc: "2.0", id: requestId, method, params }),
    });
  async function rpc<T>(method: string, params: object, expectedError?: number): Promise<T> {
    const response = await post(method, params, ++id);
    assert.equal(response.status, 200, method);
    if (method === "initialize") {
      const session = response.headers.get("mcp-session-id");
      assert.ok(session);
      headers.set("mcp-session-id", session);
    }
    const answer = await response.json() as { id: number; result: T; error?: { code: number } };
    assert.equal(answer.id, id);
    assert.equal(answer.error?.code, expectedError, method);
    return answer.result;
  }

  const hello = {
    protocolVersion: "2025-11-25", clientInfo: { name: "review-browser", version: "1" },
    capabilities: { extensions: { "io.modelcontextprotocol/ui": { mimeTypes: [mimeType] } } },
  };
  const init = await rpc<{ protocolVersion: string }>("initialize", hello);
  headers.set("mcp-protocol-version", init.protocolVersion);
  const ack = await post("notifications/initialized", {});
  assert.equal(ack.status, 202);
  await ack.body?.cancel();
  const board = await rpc<ToolResult>("tools/call", { name: "board", arguments: {} });
  const link = board.content.find(item => item.type === "resource_link");
  assert.ok(link && link.uri === "ui://reviews/board" && link.mimeType === mimeType);
  const { uri } = link;
  return {
    // The app-only action must not work as a model tool, even with valid arguments.
    refuseApproval: (review: string) => rpc("tools/call", {
      name: "resolve", arguments: { review, verdict: "approved" },
    }, -32602),
    async read() {
      const result = await rpc<{ contents: { uri: string; text: string; mimeType: string }[] }>("resources/read", { uri });
      const view = result.contents.find(item => item.uri === uri);
      assert.ok(view && view.mimeType === mimeType);
      return view.text;
    },
    async expectDisconnected() {
      async function refused(method: string, params: object) {
        const response = await post(method, params, ++id);
        assert.ok(response.status === 404 || response.status === 503, `disabled board answered ${response.status}`);
        const answer = await response.json() as { id: number; error?: { code: number } };
        assert.equal(answer.id, id);
        assert.ok(typeof answer.error?.code === "number");
      }
      await refused("resources/read", { uri });
      headers.delete("mcp-session-id");
      headers.delete("mcp-protocol-version");
      await refused("initialize", hello);
    },
  };
}

// Stand in for an MCP Apps host. The shipped board starts in light mode; changing theme and
// completing the handshake prove that its own script ran, not just that markup was present.
export async function showBoard(host: Page, html: string, reviews: string[]): Promise<void> {
  await host.setContent(`<script>
    window.onmessage = ({source, origin, data}) => {
      const frame = document.querySelector("iframe");
      if (origin !== "null" || source !== frame.contentWindow || data?.jsonrpc !== "2.0") return;
      if (data.method === "ui/initialize" && data.params?.appInfo?.name === "reviews" &&
          data.params.protocolVersion === "2026-01-26") {
        frame.dataset.state = "connecting";
        source.postMessage({ jsonrpc: "2.0", id: data.id, result: {
          protocolVersion: data.params.protocolVersion, hostInfo: {name: "review-browser", version: "1"},
          hostCapabilities: {}, hostContext: {theme: "dark"}
        }}, "*");
      }
      if (data.method === "ui/notifications/initialized" && frame.dataset.state === "connecting") {
        frame.dataset.state = "ready";
      }
    };
  </script><iframe sandbox="allow-scripts" srcdoc="${Bun.escapeHTML(html)}"></iframe>`);
  await expect(host.locator("iframe")).toHaveAttribute("data-state", "ready");
  const frame = host.frameLocator("iframe");
  await expect(frame.locator("html")).toHaveAttribute("data-theme", "dark");
  await expect(frame.getByRole("heading", { name: reviews.length ? "1 open review" : "0 open reviews" })).toBeVisible();
  await expect(frame.getByRole("listitem")).toHaveText(reviews);
}
