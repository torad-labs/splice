// The checks read the door's model list as Desktop's discovery pages it. An answer that is no list, or that says there
// are more rows and not where they start, stops the check that asked: it is never read as a short list.

import { afterAll, expect, test } from "bun:test";
import { allModels } from "./lib/full.ts";

const answers: Record<string, unknown> = {
  "/no-list": {},
  "/no-cursor": { data: [{ id: "claude-splice-000000000001" }], has_more: true },
  "/last-page": { data: [{ id: "claude-splice-000000000001" }], has_more: false },
};
const door = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: (req) => Response.json(answers[new URL(req.url).pathname.replace("/v1/models", "")]) });

afterAll(() => void door.stop(true));

test("a list that is missing or cut short is refused, and a last page ends it", async () => {
  await expect(allModels(`${door.url}no-list`, "key")).rejects.toThrow("answered 200 with no list");
  await expect(allModels(`${door.url}no-cursor`, "key")).rejects.toThrow("names no last_id");
  expect((await allModels(`${door.url}last-page`, "key")).map((r) => r.id)).toEqual(["claude-splice-000000000001"]);
});
