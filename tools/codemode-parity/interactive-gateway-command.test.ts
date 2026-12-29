// The probe's own command, with a stand-in Java and Claude Code in an empty home: what it writes to a receipt another run
// already claimed, what it says when Java cannot start, and what its terminal answers a client.
import { expect, test } from "bun:test";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { CLIENT } from "./interactive-gateway";

// The daemon of the first scenario only: the others end at once.
const DAEMON = String.raw`#!${process.execPath}
import { readFileSync, writeFileSync } from "node:fs";
if (!process.env.HOME.endsWith("/success")) process.exit(1);
const toml = readFileSync(process.env.SPLICE_CONFIG, "utf8");
const serve = (port) => Bun.serve({ hostname: "127.0.0.1", port: Number(port.exec(toml)[1]), fetch: () => Response.json({ ok: true, pid: process.pid }) });
serve(/^control_port = (\d+)/m);
serve(/^port = (\d+)/m);
writeFileSync(process.env.SPLICE_STATE_DIR + "/mgmt-key", "synthetic-management-key");
`;

/** Runs the command to its end; [client] is the bash the stand-in Claude Code runs once it has named its version. */
async function probe(java: string, onVersion: string, client: string) {
  const dir = mkdtempSync(join(tmpdir(), "probe-command-"));
  const script = (path: string, text: string) => { mkdirSync(dirname(path), { recursive: true }); writeFileSync(path, text); chmodSync(path, 0o755); };
  const out = join(dir, "receipt.json");
  script(join(dir, "bin/java"), java);
  script(join(dir, ".local/share/claude/versions", basename(CLIENT)),
    `#!/bin/bash\nif [ "$1" = --version ]; then ${onVersion.replaceAll("$OUT", out)}\necho "${basename(CLIENT)} (stand-in)"; exit; fi\n${client}\n`);
  writeFileSync(join(dir, "candidate.jar"), "stand-in");
  try {
    const run = Bun.spawn([process.execPath, join(import.meta.dir, "interactive-gateway.ts"), "--jar", join(dir, "candidate.jar"), "--out", out],
      { env: { HOME: dir, TMPDIR: dir, PATH: `${join(dir, "bin")}:/usr/bin:/bin` }, stdout: "pipe", stderr: "pipe" });
    const [stderr, exitCode] = await Promise.all([new Response(run.stderr).text(), run.exited, new Response(run.stdout).text()]);
    const root = readdirSync(dir).find(name => name.startsWith("splice-client-probe-"))!;
    const reply = join(dir, root, "success/cursor-reply");
    return { exitCode, stderr, receipt: readFileSync(out, "utf8"), reply: existsSync(reply) ? readFileSync(reply, "utf8") : undefined };
  } finally { rmSync(dir, { recursive: true, force: true }); }
}

test("a receipt another run wrote after this one started is left as that run wrote it", async () => {
  const { exitCode, stderr, receipt } = await probe("#!/bin/sh\nexit 1\n", `echo other-run > "$OUT"`, "exit 1");
  expect(receipt).toBe("other-run\n");
  expect(stderr).toContain("EEXIST");
  expect(exitCode).not.toBe(0);
}, 60_000);

test("a Java that cannot be started is reported as that in every scenario, without waiting for its health", async () => {
  const started = performance.now();
  const { exitCode, receipt } = await probe("#!/no/such/interpreter\n", ":", "exit 1");
  const errors = JSON.parse(receipt).scenarios.map((scenario: { errors: string[] }) => scenario.errors);
  expect(errors).toHaveLength(8);
  for (const error of errors) expect(error).toEqual([expect.stringContaining("ENOENT")]);
  expect(performance.now() - started).toBeLessThan(30_000);
  expect(exitCode).toBe(1);
}, 60_000);

test("a terminal query that arrives in two pieces is answered, once", async () => {
  const { reply } = await probe(DAEMON, ":", [
    "stty raw -echo",
    String.raw`printf '\033[6'; sleep 0.3; printf 'n'; sleep 0.1; printf 'later text'`,
    `timeout --foreground 0.5 cat > "$HOME/cursor-reply"`,
  ].join("\n"));
  expect(reply).toBe("\x1b[1;1R");
}, 60_000);
