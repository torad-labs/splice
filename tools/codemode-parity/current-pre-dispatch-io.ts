import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { mkdir, realpath, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { capturedCommand } from "./current-command";
import { sha256, type Artifact, type Identity } from "./qualification";

export async function preDispatchArtifact(path: string): Promise<Artifact> {
  const canonical = await realpath(path), digest = createHash("sha256"); let bytes = 0;
  for await (const chunk of createReadStream(canonical)) { digest.update(chunk); bytes += chunk.length; }
  return { path: canonical, bytes, sha256: digest.digest("hex") };
}
export async function preDispatchChecked(pin: Identity & { bytes?: number }, maxBytes = 128 * 1024 ** 2): Promise<Buffer> {
  // One read: the bytes that were hashed are the bytes the caller gets, whatever happens to the file meanwhile.
  const chunks: Buffer[] = []; for await (const chunk of createReadStream(await realpath(pin.path), { end: maxBytes })) chunks.push(chunk);
  const bytes = Buffer.concat(chunks);
  assert.ok(bytes.length <= maxBytes, `artifact exceeds bounded JSON/read allowance: ${pin.path}`);
  assert.equal(sha256(bytes), pin.sha256, `artifact hash differs: ${pin.path}`);
  if (pin.bytes !== undefined) assert.equal(bytes.length, pin.bytes);
  return bytes;
}
export async function preDispatchVerify(pin: Identity & { bytes?: number }): Promise<void> {
  const actual = await preDispatchArtifact(pin.path); assert.equal(actual.sha256, pin.sha256);
  if (pin.bytes !== undefined) assert.equal(actual.bytes, pin.bytes);
}
export async function preDispatchWrite(path: string, value: unknown): Promise<Artifact> {
  await writeFile(path, JSON.stringify(value, null, 2) + "\n"); return preDispatchArtifact(path);
}
export const preDispatchDriver = (name: string): string => resolve(import.meta.dir, "pre-dispatch", name);
export function preDispatchBoundedArgs(unit: string, command: string[], seconds = 180): string[] {
  assert.match(unit, /^splice-parity-pre-dispatch-[a-f0-9-]+$/);
  return ["systemd-run", "--user", "--scope", `--unit=${unit}`, "-p", "MemoryMax=4G", "-p", "MemorySwapMax=0", "-p", "CPUWeight=20",
    "nice", "-n", "5", "ionice", "-c", "3", "timeout", "--kill-after=5s", `${seconds}s`, ...command];
}
/** Runs one driver in its own bounded scope inside a new directory, and keeps its input and its command. */
export async function preDispatchLaunch(options: { directory: string; bun: Identity; runId: string }, scope: number, driverName: string, configName: string): Promise<{ config: Artifact; driver: Artifact; command: Artifact }> {
  await mkdir(options.directory);
  const config = await preDispatchWrite(resolve(options.directory, configName), options), driver = await preDispatchArtifact(preDispatchDriver(driverName));
  const argv = preDispatchBoundedArgs(`splice-parity-pre-dispatch-${options.runId}-${scope}`, [options.bun.path, driver.path, config.path]);
  const result = await capturedCommand(argv, options.directory, undefined, 195_000);
  const command = await preDispatchWrite(resolve(options.directory, "command.json"), result); assert.equal(result.exitCode, 0, result.stderr);
  return { config, driver, command };
}
