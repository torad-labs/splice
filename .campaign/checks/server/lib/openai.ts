// The request the OpenAI-route checks send a server.

import { COMMAND, MODEL, type Server } from "./server.ts";

/** A chat completion on `srv` with `key`; `body` is added to its model and its one message. */
export function completion(srv: Server, key: string, body: Record<string, unknown>): Request {
  return new Request(`${srv.base}/${COMMAND}/v1/chat/completions`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${key}` },
    body: JSON.stringify({ model: MODEL, messages: [{ role: "user", content: "hi" }], ...body }),
  });
}
