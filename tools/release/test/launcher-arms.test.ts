// The launcher rehearsal is what `release verify` trusts for the launch shim, so an arm must turn red on the mistake it
// is there for. Each launcher here makes one such mistake that leaves everything else looking right: the exit code, the
// requests or the words the arm reads.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { ARM_NAMES, HEAP_BOUNDS_ARM } from "../src/lib/launcher.ts";
import { shimMarkers, shimPath } from "../src/lib/shim.ts";

const { repoRoot } = layout();
const SHIPPED = shimPath(repoRoot);
const MINUTE = 60_000;
const dirs: string[] = [];
afterAll(() => {
  for (const dir of dirs) rmSync(dir, { recursive: true, force: true });
});

function program(name: string, text: string): { dir: string; path: string } {
  const dir = mkdtempSync(join(tmpdir(), "launcher-arms-"));
  dirs.push(dir);
  const path = join(dir, name);
  writeFileSync(path, text);
  chmodSync(path, 0o755);
  return { dir, path };
}

/** A launcher that says it is the shipped one and then runs [body]. */
function launcher(body: string): string {
  const markers = shimMarkers(SHIPPED);
  if (markers instanceof Error) throw markers;
  return program("splice-launch", `#!/bin/sh\nSPLICE_GATEWAY_VERSION="${markers.gateway}"\nSPLICE_SHIM_VERSION="${markers.shim}"\n${body}\n`).path;
}
const thenShipped = `exec ${JSON.stringify(SHIPPED)} "$@"`;

/** The rehearsal of one arm against [shim], in a process whose PATH starts with [tools]: the problem it finds, or "". */
async function rehearse(arm: string, shim: string, options: { tools?: string; memoryMax?: string } = {}): Promise<string> {
  const script =
    `import { launcherRehearsal } from ${JSON.stringify(join(repoRoot, "tools/release/src/lib/launcher.ts"))};\n` +
    `const problem = await launcherRehearsal(${JSON.stringify(shim)}, ${JSON.stringify({ arms: [arm], memoryMax: options.memoryMax })});\n` +
    "process.stdout.write(problem ?? '');\n";
  const run = Bun.spawn([process.execPath, "-e", script], {
    env: { ...process.env, PATH: [options.tools, process.env.PATH].filter(Boolean).join(delimiter) },
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr, code] = await Promise.all([run.stdout.text(), run.stderr.text(), run.exited]);
  expect(code, stderr).toBe(0);
  return stdout;
}
const armNamed = (start: string): string => {
  const [arm, ...rest] = ARM_NAMES.filter((name) => name.startsWith(start));
  if (arm === undefined || rest.length > 0) throw new Error(`one arm must start with "${start}"`);
  return arm;
};

describe("a launcher arm turns red on", () => {
  test.concurrent("a padded port that reaches lifecycle respelled", async () => {
    const respelled = launcher(`case "\${SPLICE_CONTROL_PORT-}" in 0*) export SPLICE_CONTROL_PORT="\${SPLICE_CONTROL_PORT#0}" ;; esac\n${thenShipped}`);
    const problem = await rehearse(armNamed("V4-218 another HOME never borrows"), respelled);
    expect(problem).toContain("must reach lifecycle as it is");
    expect(problem).toContain("changed selector: SPLICE_CONTROL_PORT");
  }, MINUTE);

  test.concurrent("chunked launches that happen to arrive one after another", async () => {
    // A curl that sends the launch chunked and holds the next one back until it has its answer. The lock is a file the
    // shell creates only when there is none: not every mkdir fails for the second of two that run at once.
    const curl = program("curl", `#!/bin/sh
case "$*" in
  */launch/*)
    until (set -C; : > "$0.busy") 2>/dev/null; do sleep 0.05; done
    "${Bun.which("curl")}" "$@" -H 'Transfer-Encoding: chunked'
    code=$?
    rm "$0.busy"
    exit $code ;;
esac
exec "${Bun.which("curl")}" "$@"
`);
    const problem = await rehearse(armNamed("concurrent launches"), SHIPPED, { tools: curl.dir });
    expect(problem).toContain(`every launch must state its body's length, got ${JSON.stringify(Array(6).fill(""))}`);
  }, MINUTE);

  test.concurrent("a command that never runs, behind a helper java with the right flag", async () => {
    const arm = armNamed("the CLI's java runs with");
    const helper = "java -Djdk.console=java.base -jar splice.jar target --lines >/dev/null";
    expect(await rehearse(arm, launcher(`${helper}\nexit 1`))).toContain("splice status failed");
    expect(await rehearse(arm, launcher(`${helper}\nexit 0`))).toContain("splice status: java never ran the command");
  }, MINUTE);

  test.concurrent("a stale-topology warning with no launch after it", async () => {
    const warns = launcher("echo 'splice: the running topology is stale; run splice restart' >&2\nexit 0");
    expect(await rehearse(armNamed("JW-04"), warns)).toContain("did not delegate to ensure-launch");
  }, MINUTE);

  test.concurrent("a java that does not start when the class archive is absent or old", async () => {
    const needsArchive = launcher(`share="$HOME/.local/share/splice"\n[ "$share/splice.jsa" -nt "$share/splice.jar" ] || exit 1\n${thenShipped}`);
    expect(await rehearse(armNamed("java starts on the class archive"), needsArchive)).toContain("splice daemon did not start java");
  }, MINUTE);

  test.concurrent("a JVM that prints its heap sizes and then fails", async () => {
    // Stands in for systemd's memory scope: it runs the command, and fails the JVM asked for its flags.
    const scope = program("systemd-run", `#!/bin/sh
while [ "$1" != -- ]; do shift; done
shift
"$@"
code=$?
case "$*" in *PrintFlagsFinal*) echo "the scope ended the JVM" >&2; exit 1 ;; esac
exit $code
`);
    const problem = await rehearse(HEAP_BOUNDS_ARM, SHIPPED, { tools: scope.dir, memoryMax: "8G" });
    expect(problem).toContain("the JVM asked for its heap sizes exited 1");
    expect(problem).toContain("the scope ended the JVM");
  }, MINUTE);
});

test.skipIf(process.platform !== "darwin")("a macOS home folder with a space in its path is read whole", async () => {
  const home = "/Volumes/Work Disk/person";
  const source = readFileSync(SHIPPED, "utf8");
  const moved = source.replace(`eval "printf '%s' ~$user"`, () => `printf '%s' '${home}'`);
  expect(moved).not.toBe(source);
  const dscl = program("dscl", `#!/bin/sh\necho 'NFSHomeDirectory: ${home}'\n`);
  const problem = await rehearse(armNamed("V4-218 an unset or blank HOME"), program("splice-launch", moved).path, { tools: dscl.dir });
  expect(problem).toBe("");
}, MINUTE);
