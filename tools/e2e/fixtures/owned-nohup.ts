// Sandbox cold starts go through nohup (both the shell launcher and the CLI restart path).
// Keep the child handle at that boundary: a health response or a pid file is not a process handle.
import { existsSync, mkdirSync, mkdtempSync, readdirSync, rmdirSync, watch, writeFileSync } from "node:fs";
import { join } from "node:path";
import { writeStub } from "../../release/src/lib/sandbox.ts";

export async function stopChild(proc: ReturnType<typeof Bun.spawn>): Promise<void> {
  if (proc.exitCode !== null || proc.signalCode !== null) return;
  proc.kill("SIGTERM");
  await Promise.race([proc.exited, Bun.sleep(5000)]);
  if (proc.exitCode === null && proc.signalCode === null) proc.kill("SIGKILL");
  await proc.exited;
}

export async function ownedNohup(dir: string, argv: string[]): Promise<void> {
  // Register before checking the stop marker. Either cleanup sees this lease and waits for
  // our child, or we see the marker (or the directory is already gone) and launch nothing.
  const lease = mkdtempSync(join(dir, "child-"));
  const stopped = join(dir, "stopped");
  let proc: ReturnType<typeof Bun.spawn> | undefined;
  const watcher = watch(dir, () => {
    if (proc && existsSync(stopped)) {
      watcher.close();
      void stopChild(proc);
    }
  });
  try {
    if (existsSync(stopped)) {
      process.exitCode = 1;
      return;
    }
    proc = Bun.spawn(argv, { stdin: "inherit", stdout: "inherit", stderr: "inherit" });
    process.exitCode = await proc.exited;
  } finally {
    watcher.close();
    rmdirSync(lease);
  }
}

export function installOwnedNohup(tools: string): () => Promise<void> {
  const dir = join(tools, "launches");
  mkdirSync(dir);
  const nohup = Bun.which("nohup");
  if (!nohup) throw new Error("nohup required for sandbox daemon launches");
  writeStub(join(tools, "nohup"),
    `import { ownedNohup } from ${JSON.stringify(import.meta.path)};\n` +
    `process.on("SIGHUP", () => {});\nawait ownedNohup(${JSON.stringify(dir)}, [${JSON.stringify(nohup)}, ...process.argv.slice(2)]);\n`);
  return async () => {
    writeFileSync(join(dir, "stopped"), "");
    const outstanding = () => readdirSync(dir).filter((name) => name.startsWith("child-"));
    const deadline = Date.now() + 15_000;
    while (outstanding().length) {
      if (Date.now() >= deadline) throw new Error(`detached child did not exit: ${dir}`);
      await Bun.sleep(30);
    }
  };
}
