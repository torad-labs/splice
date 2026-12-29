import { writeFileSync } from "node:fs";
import { join } from "node:path";
import type { Terminal } from "@xterm/headless";
import type { NativeCompletion } from "./types";

/** The screen that the client runs in, and in which its recorded bytes are drawn again. */
export const clientScreen = { cols: 120, rows: 40, scrollback: 10000, allowProposedApi: true };

export interface WarningScreenRow { text: string; wrapped: boolean }
export interface TerminalWarningCapture {
  schema: 1; command: "/warnings"; pid: number; sessionId: string;
  frames: Array<{ index: number; count: number; rows: WarningScreenRow[] }>;
  kept: true;
}

export function visibleRows(terminal: Terminal): WarningScreenRow[] {
  const buffer = terminal.buffer.active;
  return Array.from({ length: clientScreen.rows }, (_, index) => {
    const line = buffer.getLine(buffer.baseY + index); return { text: line?.translateToString(true) ?? "", wrapped: line?.isWrapped ?? false };
  });
}

/** The page that the viewer shows, or page 0 of 0 when it says that there is no warning. */
export function warningPage(rows: WarningScreenRow[]): { index: number; count: number } | undefined {
  const text = rows.map(row => row.text).join("\n"), header = [...text.matchAll(/Warnings · (\d+) of (\d+) ·/g)].at(-1);
  if (header) return { index: Number(header[1]), count: Number(header[2]) };
  return /\bWarnings\b/.test(text) && text.includes("No warnings") ? { index: 0, count: 0 } : undefined;
}

/** The immutable TUI retains warning details in /warnings; its normal transcript may show only a footer notice. */
export async function captureTerminalWarnings(options: {
  directory: string; pid: number; completion: NativeCompletion;
  write(value: string): void; record(kind: string, value: string): void;
  rows(): WarningScreenRow[]; flush(): Promise<void>; alive(): boolean;
}): Promise<TerminalWarningCapture> {
  const send = (kind: string, value: string) => { options.record(kind, value); options.write(value); };
  send("open_availability_warning_view", "/warnings");
  // Submit separately so the real composer finishes its paste detection, as for a normal typed command.
  await Bun.sleep(250); send("submit_availability_warning_view", "\r");
  const frames: TerminalWarningCapture["frames"] = [];
  const wait = async (previous?: number) => {
    const deadline = Date.now() + 4000;
    while (options.alive() && Date.now() < deadline) {
      await options.flush(); const rows = options.rows(), page = warningPage(rows);
      if (page && page.index !== previous) return { ...page, rows };
      if (previous !== undefined && !rows.some(row => /\bWarnings\b/.test(row.text))) return undefined;
      await Bun.sleep(25);
    }
    throw Error("Actual TUI did not open or advance its warning viewer");
  };
  let frame = await wait();
  if (!frame) throw Error("Actual TUI warning viewer is absent");
  const count = frame.count;
  if (count > 32 || frame.index !== (count ? 1 : 0)) throw Error("Actual TUI warning list exceeds its isolated bound");
  while (frame) {
    if (frame.count !== count || frame.index !== (count ? frames.length + 1 : 0)) throw Error("Actual TUI warning list changed during capture");
    frames.push(frame); send("keep_availability_warning_and_advance", "k");
    if (!count || frame.index === count) {
      if (await wait(frame.index)) throw Error("Actual TUI warning list changed after its last page");
      break;
    }
    frame = await wait(frame.index);
    if (!frame) throw Error("Actual TUI closed before every retained warning was captured");
  }
  const capture: TerminalWarningCapture = { schema: 1, command: "/warnings", pid: options.pid,
    sessionId: options.completion.sessionId, frames, kept: true };
  writeFileSync(join(options.directory, "availability-warning-view.json"), JSON.stringify(capture, null, 2) + "\n", { mode: 0o600 });
  return capture;
}
