import { expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

test("the install gate requires the tested bytes, every resting and working case, and the keyboard back", () => {
  const root = mkdtempSync(join(tmpdir(), "mail-gate-"));
  try {
    const jar = join(root, "desktoppeers.jar");
    const gate = join(root, "gate.sh");
    writeFileSync(jar, "candidate");
    const hash = createHash("sha256").update("candidate").digest("hex");
    const tag = "jar " + hash.slice(0, 12);
    const rows = [
      "option at-rest other", "words at-rest other", "option at-rest same", "words at-rest same",
      "option ended other", "words ended other", "words working same", "option working same",
    ].map((row, i) => {
      const [action, state, shown] = row.split(" ");
      const program = state === "ended" ? "no program" : "program 123 runs";
      return `g${i + 1} PASS ${action}, chat ${state} (${program}), ${shown} chat shown: in after 2.3 s, afterwards TextEditor in use`;
    });
    const run = (lines: string[], copy = 'cp "$1" peers.jar') => {
      writeFileSync(gate, `${copy}
cat <<'REPORT'
${tag}
${lines.join("\n")}
${tag}: 8 of 8 passed
REPORT
`);
      return Bun.spawnSync([process.execPath, join(import.meta.dir, "../index.ts"), "desktop-mail", jar, gate], { cwd: root });
    };
    expect(run(rows.slice(1)).exitCode).not.toBe(0);
    expect(run(rows.map(row => row.replace("g2 PASS", "g2 FAIL"))).exitCode).not.toBe(0);
    expect(run(rows.map(row => row.replace("TextEditor", "Claude"))).exitCode).not.toBe(0);
    expect(run(rows.map(row => row.replace("no program", "program 3 runs"))).exitCode).not.toBe(0);
    expect(run(rows, "echo other > peers.jar").exitCode).not.toBe(0);
    const passed = run(rows);
    expect(passed.exitCode).toBe(0);
    expect(passed.stdout.toString()).toContain("Desktop phone gate passed for SHA-256 " + hash);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
