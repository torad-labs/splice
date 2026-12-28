// The Projects rig drives the real phone page against a private Desktop and editor.
// Its gate prints a total even on failed cases, so zero exit alone is not evidence.
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";

const digest = (path: string) => createHash("sha256").update(readFileSync(path)).digest("hex");

const cases = [
  ["option", "at-rest", "other"],
  ["words", "at-rest", "other"],
  ["option", "at-rest", "same"],
  ["words", "at-rest", "same"],
  ["option", "ended", "other"],
  ["words", "ended", "other"],
  ["words", "working", "same"],
  ["option", "working", "same"],
] as const;

export const usage = "desktop-mail JAR [gate.sh]   check the exact Project mail JAR with a private Desktop (SPLICE_PHONE_GATE)";

export function desktopMail(argv: string[]): number {
  const [archive, gate = process.env.SPLICE_PHONE_GATE] = argv;
  if (!archive || !gate || argv.length > 2) {
    console.error("Usage: bun tools/release " + usage);
    return 2;
  }
  try {
    checkDesktopMail(archive, gate);
    return 0;
  } catch (error) {
    console.error(error instanceof Error ? error.message : String(error));
    return 1;
  }
}

function checkDesktopMail(archive: string, gate: string): void {
  const jar = resolve(archive);
  const hash = digest(jar);
  const result = Bun.spawnSync(["bash", resolve(gate), jar], { stderr: "inherit" });
  const report = result.stdout.toString().trim();
  console.log(report);
  if (result.exitCode !== 0) throw Error("The private Desktop phone check did not complete.");
  const rows = report.split("\n");
  const tag = "jar " + hash.slice(0, 12);
  if (rows[0] !== tag || rows.at(-1) !== tag + `: ${cases.length} of ${cases.length} passed` ||
      digest(jar) !== hash || digest(join(dirname(gate), "peers.jar")) !== hash) {
    throw Error("Run the complete private Desktop gate on the exact mail archive to install.");
  }
  const passed = rows.filter(row => /^g\d+ /.test(row));
  for (const [index, [answer, state, shown]] of cases.entries()) {
    const program = state === "ended" ? "no program" : "program [1-9][0-9]* runs";
    const expected = new RegExp(`^g${index + 1} PASS ${answer}, chat ${state} \\(${program}\\), ${shown} chat shown: in after [0-9]+(?:\\.[0-9]+)? s, afterwards TextEditor in use$`);
    if (!expected.test(passed[index] ?? "")) throw Error(`Missing delivery and editor proof: ${answer}, ${state}, ${shown}.`);
  }
  if (passed.length !== cases.length) throw Error("Unexpected extra Desktop case results.");
  console.log("Desktop phone gate passed for SHA-256 " + hash);
}
