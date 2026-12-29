import { expect, test } from "bun:test";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { assertTerminalWarnings } from "./terminal-warning-proof";
import { captureTerminalWarnings, type TerminalWarningCapture } from "./terminal-warnings";

const display = "Warnings · 1 of 1 · Startup\r\nA real retained warning";
const event = (kind: string, value: string) => ({ kind, at_ms: 0,
  raw_base64: Buffer.from(value).toString("base64"), bytes: Buffer.byteLength(value) });
const events = [event("open_availability_warning_view", "/warnings"), event("submit_availability_warning_view", "\r"),
  event("pty_output", display), event("keep_availability_warning_and_advance", "k")];
const capture = (): TerminalWarningCapture => ({ schema: 1, command: "/warnings", pid: 42, sessionId: "owned", kept: true,
  frames: [{ index: 1, count: 1, rows: Array.from({ length: 40 }, (_, index) => ({ wrapped: false,
    text: index === 0 ? "Warnings · 1 of 1 · Startup" : index === 1 ? "A real retained warning" : "" })) }] });

test("warning receipts must equal actual PTY rendering before each retained keep key", async () => {
  const directory = mkdtempSync(join(tmpdir(), "warning-pty-"));
  try {
    writeFileSync(join(directory, "terminal.raw"), display);
    writeFileSync(join(directory, "terminal-events.jsonl"), events.map(value => JSON.stringify(value)).join("\n") + "\n");
    await expect(assertTerminalWarnings(directory, capture())).resolves.toBeUndefined();
    const forged = capture(); forged.frames[0]!.rows[1]!.text = "An invented warning";
    await expect(assertTerminalWarnings(directory, forged)).rejects.toThrow("actual PTY rendering");
    const relabeled = display.replace("1 of 1", "1 of 2"), hidden = capture(); hidden.frames[0]!.rows[0]!.text = "Warnings · 1 of 2 · Startup";
    writeFileSync(join(directory, "terminal.raw"), relabeled);
    writeFileSync(join(directory, "terminal-events.jsonl"), events.with(2, event("pty_output", relabeled)).map(value => JSON.stringify(value)).join("\n") + "\n");
    await expect(assertTerminalWarnings(directory, hidden)).rejects.toThrow("rendered header");
    writeFileSync(join(directory, "terminal-events.jsonl"), events.map(value => JSON.stringify(value)).join("\n") + "\n");
    writeFileSync(join(directory, "terminal.raw"), display + "unrecorded output");
    await expect(assertTerminalWarnings(directory, capture())).rejects.toThrow("recorded PTY output");
  } finally { rmSync(directory, { recursive: true, force: true }); }
});

test("unsubmitted warning details and truncated event streams cannot prove a viewer", async () => {
  const directory = mkdtempSync(join(tmpdir(), "warning-control-"));
  try {
    writeFileSync(join(directory, "terminal.raw"), display);
    writeFileSync(join(directory, "terminal-events.jsonl"), events.slice(1).map(value => JSON.stringify(value)).join("\n") + "\n");
    await expect(assertTerminalWarnings(directory, capture())).rejects.toThrow("not submitted in order");
    writeFileSync(join(directory, "terminal-events.jsonl"), events.map(value => JSON.stringify(value)).join("\n"));
    await expect(assertTerminalWarnings(directory, capture())).rejects.toThrow("incomplete");
    const view = (screens: string[]) => { let kept = 0; return captureTerminalWarnings({ directory, pid: 42, completion: { sessionId: "owned", finalText: "", sourceFile: "owned.jsonl" },
      write: value => { if (value === "k") kept++; }, record: () => {}, flush: async () => {}, alive: () => true, rows: () => [{ text: screens[kept]!, wrapped: false }] }); };
    expect((await view(["Warnings · 1 of 2 · A", "Warnings · 2 of 2 · B", "prompt"])).frames.map(frame => frame.index)).toEqual([1, 2]);
    await expect(view(["Warnings · 1 of 1 · A", "Warnings · 2 of 2 · B"])).rejects.toThrow("after its last page");
  } finally { rmSync(directory, { recursive: true, force: true }); }
});
