import { expect, test } from "bun:test";
import { audioFixtures } from "./current-audio-fixtures";
import { currentCoreFixtures } from "./current-core";
import { coreCaseIdentity } from "./current-witness";

test("every clip is priced on its own, and all clips once together", () => {
  const cases = audioFixtures(), single = cases.filter(input => (input.content as unknown[]).length === 1), planned = new Set(currentCoreFixtures().map(input => input.id));
  const urls = new Set(single.map(input => (input.content as Array<{ audio_url: string }>)[0]!.audio_url));
  expect([...urls].map(url => url.slice("data:".length, url.indexOf(";")))).toEqual(["audio/wav", "audio/x-wav", "audio/mpeg", "audio/ogg", "audio/webm", "audio/webm", "audio/mp4", "audio/m4a", "audio/x-m4a"]);
  expect(cases.length - single.length).toBe(1);
  expect((cases.at(-1)!.content as Array<{ audio_url: string }>).map(item => item.audio_url)).toEqual([...urls]);
  for (const url of urls) {
    const bySize = Math.ceil(url.length / 4), priced = single.filter(input => (input.content as Array<{ audio_url: string }>)[0]!.audio_url === url);
    expect(priced.map(input => input.max_output_tokens)).toEqual([0, 1, 2, 3, 4, 5, 6, 7, 8, 9, bySize - 1, bySize]);
  }
  for (const input of cases) expect(planned.has(coreCaseIdentity(input).caseId)).toBe(true);
});
