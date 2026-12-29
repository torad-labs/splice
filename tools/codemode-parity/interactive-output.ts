import assert from "node:assert/strict";

export const originalPhoto = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==";
export const generatedPhoto = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGP4DwABAQEAsTj2FAAAAABJRU5ErkJggg==";

type ModelRequest = { nativeInput: any[] };

export function toolOutputs(requests: ModelRequest[]): any[] {
  const latest = new Map<string, any>();
  for (const request of requests) for (const item of request.nativeInput) {
    if (["custom_tool_call_output", "function_call_output"].includes(item.type)) latest.set(`${item.type}:${item.call_id}`, item);
  }
  return [...latest.values()];
}

/** Only protocol tool-result content arrays carry typed media. Text and metadata never do. */
export function assertNativeTypedMedia(requests: ModelRequest[]): void {
  const typed = toolOutputs(requests).flatMap(item => Array.isArray(item.output) ? item.output : []);
  assert.ok(typed.some(item => item?.type === "input_image" && item.image_url === originalPhoto && item.detail === "original"),
    "original image absent from protocol output content arrays");
  assert.ok(typed.some(item => item?.type === "input_audio" && item.audio_url === "data:audio/wav;base64,aGVsbG8="),
    "audio absent from protocol output content arrays");
  assert.ok(typed.some(item => item?.type === "input_image" && item.image_url === generatedPhoto && item.detail === "high"),
    "generated image absent from protocol output content arrays");
  assert.ok(typed.some(item => item?.type === "input_text" && item.text === "native-generated"),
    "generated image hint absent from protocol output content arrays");
}

/** The real wait's own typed output completes the source; the source text that names the suffix proves nothing. */
export function assertNativeWaitCompleted(requests: ModelRequest[]): void {
  const waited = toolOutputs(requests).filter(item => item.type === "function_call_output" && /^wait_call_/.test(item.call_id)).at(-1);
  assert.ok(Array.isArray(waited?.output), "real native wait never produced its typed model output");
  assert.match(waited.output[0]?.text ?? "", /^Script completed\n/, "native wait was steered/terminated instead of completed");
  assert.ok(waited.output.some((item: any) => item.type === "input_text" && item.text === "native-suffix"), "native suffix never executed after the callback");
  assert.equal(waited.output.some((item: any) => item.type === "input_text" && item.text === "native-prefix"), false, "wait repeated the already yielded prefix");
}

/** The callback's non-JSON stdout must stay text across Claude, the gateway, and native V8. */
export function assertAcceptedCallbackText(requests: ModelRequest[]): void {
  const completed = toolOutputs(requests).filter(item =>
    (item.call_id === "call_probe" || /^wait_call_/.test(item.call_id ?? "")) && Array.isArray(item.output) &&
    item.output[0]?.type === "input_text" && /^Script completed\n/.test(item.output[0].text ?? ""));
  assert.ok(completed.length > 0, "first callback source never produced a completed exec/wait output");
  for (const item of completed) assert.equal(item.output.filter((part: any) =>
    part?.type === "input_text" && part.text === "accepted").length, 1,
  "completed callback output lost or changed the literal accepted stdout");
}

/** The restart receipt preserves accepted client text without claiming the destroyed continuation completed. */
export function assertInterruptedCallbackText(requests: ModelRequest[]): void {
  const output = toolOutputs(requests).find(item => item.type === "custom_tool_call_output" && item.call_id === "call_probe")?.output;
  assert.equal(typeof output, "string", "restart must preserve the first source's explicit interruption receipt");
  assert.match(output, /^Script terminated\n/);
  const delimiter = "\nOutput:\n";
  assert.ok(output.includes(delimiter));
  const interrupted = JSON.parse(output.slice(output.indexOf(delimiter) + delimiter.length));
  assert.equal(interrupted.status, "interrupted");
  assert.equal(interrupted.sourceRerun, false);
  assert.equal(interrupted.results?.length, 1);
  assert.equal(interrupted.results[0].output, "accepted", "restart changed the accepted callback's plain text");
  assert.equal(interrupted.results[0].isError, false);
}
