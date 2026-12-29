import assert from "node:assert/strict";
import { candidateCommand } from "../candidate-command";
import type { Identity } from "../qualification";
import { recordHandledError } from "../../gate/src/lib/handled-error";
import { candidateOutcomesMatch } from "./compare";
import type { CliRun } from "./types";

/** The files that every run of a source client and of the packaged gateway leaves; a scenario can add its own. */
export const sourceRunFiles = ["case-input.json", "catalog.json", "launch.json", "requests.json", "frames.json", "observations.json", "native-events.jsonl", "client-state/config.toml", "terminal/terminal.raw", "terminal/terminal-events.jsonl", "terminal/terminal-screen.txt", "terminal/process.json"];
export const candidateRunFiles = ["scenario.json", "launch.json", "process.json", "stderr.txt", "comparison.json"];

/** The packaged gateway ran this source's exact input from the pinned files, in the process that its answer names. */
export async function assertCandidateLaunch(options: {
  source: CliRun; candidate: any; directory: string; input: string; jar: Identity; probeRunner: Identity; hostPath: string; read(name: string): Promise<Buffer>;
}): Promise<void> {
  const { source, candidate, jar, probeRunner } = options, json = async (name: string) => JSON.parse((await options.read(name)).toString());
  assert.equal((await options.read("scenario.json")).toString(), options.input);
  const launch = await json("launch.json"), processProof = await json("process.json");
  assert.deepEqual(launch.jar, { path: jar.path, sha256: jar.sha256 }); assert.deepEqual(launch.probeRunner, { path: probeRunner.path, sha256: probeRunner.sha256 }); assert.equal(launch.nonce, source.nonce);
  assert.deepEqual(launch.argv.slice(1), candidateCommand("java", jar.path, probeRunner, "--native-gateway-fixture", "runtime.current-scenario", source.nonce, options.directory, options.hostPath).slice(1));
  assert.equal(launch.argv[launch.argv.indexOf("-cp") + 1], `${jar.path}:${probeRunner.path}`, "gateway must load the unmodified candidate JAR beside the pinned probe runner");
  assert.equal(processProof.exitCode, 0); assert.equal(processProof.failure, undefined); assert.ok(Number.isSafeInteger(processProof.pid) && processProof.pid > 0); assert.equal(candidate.pid, processProof.pid);
  assert.equal(candidate.caseId, "runtime.current-scenario"); assert.equal(candidate.scope, source.scenario.availability ? "production-gateway-unavailable-provider" : "real-native-runtime-through-production-gateway");
  assert.ok(candidateOutcomesMatch(source, candidate));
  const identities = (await options.read("stderr.txt")).toString().split("\n").filter(line => line.startsWith("{")).flatMap(line => {
    try { const event = JSON.parse(line); return event.type === "parity/identity" ? [event] : []; } catch (err) { recordHandledError("parity.case-evidence.parse-stderr-line", err); return []; }
  });
  if (source.scenario.availability) assert.deepEqual(identities, [], "unavailable candidate launched a native host");
  else assert.ok(identities.some(event => Number.isSafeInteger(event.nativeHostPid) && event.nativeHostPid > 0), "packaged gateway did not launch its verified native host");
}
