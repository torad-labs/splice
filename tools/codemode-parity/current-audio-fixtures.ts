import { readFileSync } from "node:fs";
import { resolve } from "node:path";

/** Real clips, a quarter of a second to 0.7 seconds long, written once by ffmpeg in every container Codex measures. */
const clips: Array<{ name: string; url: string }> = JSON.parse(readFileSync(resolve(import.meta.dir, "current-audio-fixtures.json"), "utf8"));
/**
 * Budgets from nothing to above the longest clip's price, and the two around the price of a clip whose length
 * Codex cannot read, such as the live WebM. It then charges one token for every four bytes of the data URL.
 */
export function audioFixtures(): Array<Record<string, unknown>> {
  const budgets = (url: string) => { const bySize = Math.ceil(url.length / 4); return [...Array(10).keys(), bySize - 1, bySize]; };
  const format = { operation: "format", status: "result", cell_id: "audio", wall_millis: 0 };
  return [
    ...clips.flatMap(clip => budgets(clip.url).map(max_output_tokens => ({ ...format, max_output_tokens, content: [{ type: "input_audio", audio_url: clip.url }] }))),
    { ...format, max_output_tokens: 12, content: clips.map(clip => ({ type: "input_audio", audio_url: clip.url })) },
  ];
}
