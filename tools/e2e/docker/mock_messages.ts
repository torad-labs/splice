/** One finished Anthropic Messages reply, streamed or whole: the fixture mock_anthropic.ts and mock_subs.ts serve. Each
 *  mock keeps its own ids, text, counts and rate-limit headers. */
export type MockMessage = { id: string; model: string; text: string; inputTokens: number; outputTokens: number };

export function messageSse({ id, model, text, inputTokens, outputTokens }: MockMessage): string {
  const events: [string, unknown][] = [
    ["message_start", {
      type: "message_start",
      message: {
        id, type: "message", role: "assistant", model, content: [],
        stop_reason: null, stop_sequence: null, usage: { input_tokens: inputTokens, output_tokens: 1 },
      },
    }],
    ["content_block_start", { type: "content_block_start", index: 0, content_block: { type: "text", text: "" } }],
    ["content_block_delta", { type: "content_block_delta", index: 0, delta: { type: "text_delta", text } }],
    ["content_block_stop", { type: "content_block_stop", index: 0 }],
    ["message_delta", {
      type: "message_delta", delta: { stop_reason: "end_turn", stop_sequence: null }, usage: { output_tokens: outputTokens },
    }],
    ["message_stop", { type: "message_stop" }],
  ];
  return events.map(([event, data]) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`).join("");
}

export function messageJson({ id, model, text, inputTokens, outputTokens }: MockMessage): string {
  return JSON.stringify({
    id, type: "message", role: "assistant", model,
    content: [{ type: "text", text }],
    stop_reason: "end_turn", stop_sequence: null, usage: { input_tokens: inputTokens, output_tokens: outputTokens },
  });
}
