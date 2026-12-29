// The pre-dispatch drivers as real processes: what they read, what they refuse and what they leave running.
import { afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { chmod, mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { resolve } from "node:path";
import { preDispatchChecked, preDispatchDriver } from "./current-pre-dispatch-io";
import { artifact, sha256 } from "./qualification";

setDefaultTimeout(30_000);
const cleanup: Array<() => unknown> = [];
afterEach(async () => { for (const step of cleanup.splice(0).reverse()) await step(); });
async function temporary(): Promise<string> {
  const directory = await mkdtemp(resolve(tmpdir(), "splice-pre-dispatch-process-")); cleanup.push(() => rm(directory, { recursive: true, force: true })); return directory;
}

test("a checked read returns the bytes it checked, though the next read of that path would give others", async () => {
  const directory = await temporary(), pipe = resolve(directory, "pipe"), large = resolve(directory, "large");
  expect(Bun.spawnSync(["mkfifo", pipe]).exitCode).toBe(0);
  const writer = Bun.spawn(["sh", "-c", 'printf good > "$0"; sleep 0.5; printf evil > "$0"', pipe]); cleanup.push(() => writer.kill());
  expect((await preDispatchChecked({ path: pipe, sha256: sha256("good"), bytes: 4 })).toString()).toBe("good");
  await writeFile(large, "12345");
  await expect(preDispatchChecked({ path: large, sha256: sha256("12345") }, 4)).rejects.toThrow("exceeds bounded");
});

// Stands in for Java: it answers the compiler's two calls, then plays a fixture that dies and leaves its native child behind.
const java = `#!/bin/sh
for last; do :; done
case "$*" in
  *-version*) echo "info: kotlinc-jvm 2.4.21 (JRE 21)" >&2 ;;
  *K2JVMCompiler*) while [ "$1" != "-d" ]; do shift; done; cp "$FIXTURE_ENTRIES" "$2" ;;
  *) sleep 300 >/dev/null 2>&1 &
    echo $! > "$NATIVE_PID"
    stat=$(cat /proc/$!/stat)
    [ "$FAULT" = exited ] && stat="1 (sleep) S${" 0".repeat(30)}"
    printf '{"kind":"native_process","value":{"pid":%s,"stat":"%s"}}\\n' "$!" "$stat" > "$last/events.jsonl"
    [ "$FAULT" = unsaved ] && mkdir "$last/process.json"
    [ "$FAULT" = unsaved ] || printf '{"kind":"native_pro' >> "$last/events.jsonl" ;;
esac
`;
/** Runs the packaged candidate driver; a jar here is the list of its entries, which the stand-in unzip prints. */
async function produce(fault: string, fixtureEntries: string): Promise<{ exitCode: number; stderr: string; directory: string; alive: () => Promise<boolean> }> {
  const root = await temporary(), directory = resolve(root, "candidate"), file = async (name: string, text: string, mode = 0o644) => { const path = resolve(root, name); await writeFile(path, text); await chmod(path, mode); return artifact(path); };
  await mkdir(directory); await file("unzip", '#!/bin/sh\ncat "$2"\n', 0o755);
  const options = { directory, runId: "a".repeat(32), java: await file("java", java, 0o755), jar: await file("candidate.jar", "splice/codemode/NativeCodeModeRuntime.class\n"),
    runner: await file("probes.jar", "splice/codemode/probes/CodeModeHttpInterruptProbe.class\n"), compiler: { compiler: await file("kotlinc.jar", "compiler"), dependencies: [], version: "2.4.21" } };
  const input = await file("input.json", JSON.stringify(options)), entries = await file("entries", fixtureEntries), nativePid = resolve(root, "native-pid");
  const driver = Bun.spawn([process.execPath, preDispatchDriver("candidate-driver.ts"), input.path], { stdout: "ignore", stderr: "pipe",
    env: { ...process.env, PATH: `${root}:${process.env.PATH}`, FAULT: fault, FIXTURE_ENTRIES: entries.path, NATIVE_PID: nativePid } });
  const [stderr, exitCode] = await Promise.all([new Response(driver.stderr).text(), driver.exited]);
  const pid = Number(await readFile(nativePid, "utf8").catch(() => "0"));
  const alive = async () => pid > 0 && (await readFile(`/proc/${pid}/cmdline`, "utf8").catch(() => "")).startsWith("sleep");
  cleanup.push(async () => { if (await alive()) process.kill(pid, "SIGKILL"); });
  return { exitCode, stderr, directory, alive };
}
const fixture = "splice/dispatchprototype/PendingDeliveryPrototype.class\nMETA-INF/main.kotlin_module\n";

test.skipIf(process.platform !== "linux")("the native child is retired when the run could not be recorded", async () => {
  const run = await produce("unsaved", fixture);
  expect(run.exitCode).not.toBe(0); expect(run.stderr).toContain("process.json");
  expect(await run.alive()).toBe(false);
});

test.skipIf(process.platform !== "linux")("a torn last event neither hides a leaked native child nor passes as complete evidence", async () => {
  const leaked = await produce("torn", fixture);
  expect(leaked.stderr).toContain("native process survived ordinary fixture shutdown"); expect(await leaked.alive()).toBe(false);
  const exited = await produce("exited", fixture);
  expect(exited.exitCode).not.toBe(0); expect(exited.stderr).toContain("candidate events hold a row that is not JSON");
  expect(await exited.alive()).toBe(true); // Another lifetime under the recorded number is not ours to end.
});

test.skipIf(process.platform !== "linux")("a fixture jar with a production class, or with no entry, is refused before it runs", async () => {
  for (const [entries, message] of [[fixture + "splice/codemode/NativeCodeModeRuntime.class\n", "fixture jar shadows production classes"], ["", "holds no entries"]] as const) {
    const run = await produce("torn", entries);
    expect(run.exitCode).not.toBe(0); expect(run.stderr).toContain(message); expect(await run.alive()).toBe(false);
  }
});
