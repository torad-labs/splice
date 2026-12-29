import assert from "node:assert/strict";
import { expect, type Page } from "@playwright/test";
import type { ToolResult } from "../../../../mods/contract/index.ts";
import type { ModRun } from "../mods/run.ts";
import { BOARD, BOARD_MIME, ReviewsTransport } from "./reviews-transport.ts";

// The transport belongs to the host, not the framed app. Neither the MCP nor the Console
// credential is available in the page that runs the returned resource.
export async function connectReviews(run: ModRun) {
  const transport = await ReviewsTransport.open(run, {
    clientInfo: { name: "review-browser", version: "1" },
    capabilities: { extensions: { "io.modelcontextprotocol/ui": { mimeTypes: [BOARD_MIME] } } },
  }, "error");
  assert.ok(transport.headers.has("mcp-session-id"));
  const board = await transport.rpc<ToolResult>("tools/call", { name: "board", arguments: {} });
  const link = board.content.find(item => item.type === "resource_link");
  assert.ok(link && link.uri === BOARD && link.mimeType === BOARD_MIME);
  return {
    // The app-only action must not work as a model tool, even with valid arguments.
    refuseApproval: (review: string) => transport.rpc("tools/call", {
      name: "resolve", arguments: { review, verdict: "approved" },
    }, -32602),
    read: () => transport.board(contents => contents.find(item => item.uri === BOARD)),
    async expectDisconnected() {
      async function refused(method: string, params: object) {
        const { id, response } = await transport.send(method, params);
        assert.ok(response.status === 404 || response.status === 503, `disabled board answered ${response.status}`);
        const answer = await response.json() as { id: number; error?: { code: number } };
        assert.equal(answer.id, id);
        assert.ok(typeof answer.error?.code === "number");
      }
      await refused("resources/read", { uri: BOARD });
      transport.headers.delete("mcp-session-id");
      transport.headers.delete("mcp-protocol-version");
      await refused("initialize", transport.hello);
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
  const heading = `${reviews.length} open review${reviews.length === 1 ? "" : "s"}`;
  await expect(frame.getByRole("heading", { name: heading, exact: true })).toBeVisible();
  await expect(frame.getByRole("listitem")).toHaveText(reviews);
}
