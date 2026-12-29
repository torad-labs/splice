import assert from "node:assert/strict";
import { resolve } from "node:path";
import type { RowAction, SessionsListResponse, ToolDefinition, ToolResult, UiRenderAnswer } from "../../../../mods/contract/index.ts";
import { BOARD, BOARD_MIME, ReviewsTransport } from "../lib/reviews-transport.ts";
import { type ModRun, until } from "./run.ts";

// Use the installed example end to end. The caller on the MCP side knows only JSON-RPC and MCP Apps.
export async function modApps(run: ModRun): Promise<void> {
  console.log("1c. Open a review through MCP Apps, approve it from its session row, then read the view again");
  await run.command("mod", "install", resolve(import.meta.dir, "../../../../mods/example"));
  await run.running("reviews");
  const session = "review-example";
  const title = "Check the export";
  const client = run.client(session, ["review"], { interactive: true, env: { SPLICE_LABEL_REVIEW: title } });
  try {
    await client.report;
    const rows = async () => {
      const response = await run.daemon.api("/api/sessions?kind=all&surface=console");
      assert.equal(response.status, 200);
      const { rows } = await response.json() as SessionsListResponse;
      assert.ok(Array.isArray(rows), "kind=all must return the normalized rows, not the legacy sessions list");
      return rows.find(row => row.mod === "reviews" && row.parent === session);
    };
    const row = await until("review under its session", rows);
    assert.equal(row.title, title);
    assert.ok(!(await run.sessions()).some(legacy => legacy.session_id === row.id));
    const actions: readonly RowAction[] = row.actions ?? [];
    const action = actions.find(a => a.label === "Approve");
    assert.ok(action?.confirm);

    const transport = await ReviewsTransport.open(run, { capabilities: {}, clientInfo: { name: "reviews-reader", version: "1" } });
    const list = await transport.rpc<{ tools: ToolDefinition[] }>("tools/list", {});
    assert.deepEqual(list.tools.map(tool => tool.name), ["board"], "resolve is for app actions only");
    const resources = await transport.rpc<{ resources: { uri: string; mimeType: string }[] }>("resources/list", {});
    assert.ok(resources.resources.some(r => r.uri === BOARD && r.mimeType === BOARD_MIME));
    const result = await transport.rpc<ToolResult>("tools/call", { name: "board", arguments: {} });
    assert.ok(result.content.some(item => item.type === "text" && item.text.trim().length > 0));
    const view = result.content.find(item => item.type === "resource_link");
    assert.ok(view && view.uri === BOARD);
    assert.equal(view.mimeType, BOARD_MIME);
    const read = () => transport.board(contents => contents[0]);
    assert.ok((await read()).includes(title));
    const page = await run.daemon.api("/api/mods/reviews/render", {
      method: "POST", body: JSON.stringify({ slot: { kind: "page", page: "queue" }, surface: "console", width: 640, theme: "dark" }),
    });
    assert.equal(page.status, 200);
    assert.ok((await page.json() as UiRenderAnswer).html.includes(title));
    const revision = async () => {
      const res = await run.daemon.api("/api/mods/ui/revision");
      assert.equal(res.status, 200);
      return (await res.json() as { revision: number }).revision;
    };
    const before = await revision();
    const approved = await run.daemon.api("/api/mods/reviews/action", {
      method: "POST", body: JSON.stringify({ tool: action.tool, arguments: action.arguments }),
    });
    assert.equal(approved.status, 200);
    assert.ok(!(await approved.json() as ToolResult).isError);
    assert.notEqual(await revision(), before, "a reader must learn that the review is gone");
    assert.equal(await rows(), undefined);
    assert.ok(!(await read()).includes(title));
  } finally {
    await client.close();
    await run.command("mod", "remove", "reviews");
  }
}
