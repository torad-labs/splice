import { createHash } from "node:crypto";
import { closeSync, existsSync, mkdirSync, mkdtempSync, openSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { dumps, dumpsIndent, isPyObj, obj, type PyObj, type PyValue } from "../../compat/python-json.ts";
import { threadingHTTPServer, type Methods, type PyServer } from "../../compat/python-http.ts";
import {
  get, isKeyError, isOSError, isTypeError, isValueError, iter, osError, popen, pyEq, setKey, sub,
  SubprocessError, truthy, ValueError, type Proc,
} from "../../compat/python-values.ts";
import { bootFailure, DAEMON_READY_SECONDS, readCredentialBootLog } from "../../daemon-startup.ts";
import { int, isExactInt } from "./protocol.ts";
import { PROBE_TOOLS, PROBE_CASES, requestJson, runCase } from "./probe.ts";
import { Budget, proxyHandler } from "./proxy.ts";
import {
  EXPECTED_ROUNDS, TOGGLE_SYSTEM, TOGGLE_PROMPT, TOGGLE_RESPONSE, type MockState, counter, mockHandler,
} from "./assertions.ts";
import {
  availablePorts, mockConfigure, startDaemon, stopDaemon, isOwnHealth, mockSeams, compareConfigure, stopProcess, stopServer,
} from "./daemon.ts";
import { validatePromptExperiment, runComparison, finalizeReceipt } from "./receipts.ts";

export async function runToggleProbe(head: number, bearer: string): Promise<void> {
  const response = await mockSeams.requestJson(head, "POST", "/v1/messages", obj([
    ["model", "gpt-6-astra"], ["max_tokens", int(100)], ["stream", false], ["system", TOGGLE_SYSTEM],
    ["output_config", obj([["effort", "high"]])], ["tools", PROBE_TOOLS],
    ["messages", [obj([["role", "user"], ["content", TOGGLE_PROMPT]])]],
  ]), [["Content-Type", "application/json"], ["Authorization", "Bearer " + bearer],
    ["x-claude-code-session-id", crypto.randomUUID()]]);
  if (!pyEq(get(response, "stop_reason"), "end_turn")
    || !iter(get(response, "content", [])).some((part) => pyEq(get(part, "text"), TOGGLE_RESPONSE))) {
    throw new ValueError("toggle probe did not receive its terminal loopback response");
  }
}

export async function runToggleBoots(root: string, artifact: string, upstream: number, state: MockState): Promise<void> {
  // v0.4.0 (V4-11): code mode is ON by default for the chatgpt-oauth + openai-responses shape,
  // so an omitted key means enabled; an explicit false still turns it off.
  const expectedStates: [boolean | null, boolean][] = [[null, true], [true, true], [false, false], [true, true]];
  for (const [index, [configured, expectedEnabled]] of expectedStates.entries()) {
    const boot = join(root, `toggle-${index}`);
    mkdirSync(boot);
    const [control, head, baseline] = (await availablePorts()) as [number, number, number];
    const env = mockConfigure(boot, upstream, control, head, baseline, configured);
    state.set("toggle_enabled", expectedEnabled);
    const [proc, log] = await startDaemon(boot, artifact, env, control);
    try {
      await runToggleProbe(head, env.SPLICE_PROBE_BEARER as string);
    } catch (error) {
      const said = state.get("error") as string | undefined;
      if (error instanceof Error && said) error.message += ` (toggle boot ${index}, code_mode = ${configured}: ${said})`;
      throw error;
    } finally {
      await stopDaemon(proc, log);
    }
  }
  const seen = (state.get("toggle_seen") as boolean[] | undefined) ?? null;
  const want = expectedStates.map(([, enabled]) => enabled);
  if (seen === null || seen.length !== want.length || seen.some((v, i) => v !== want[i])) {
    throw new ValueError("fresh TOML boots did not preserve the requested code-mode toggle sequence");
  }
}

/** Path.with_suffix(".daemon.log"): the last suffix replaced, or appended when there is none. */
function withSuffix(path: string, suffix: string): string {
  const name = basename(path);
  const dot = name.lastIndexOf(".");
  return join(dirname(path), (dot > 0 ? name.slice(0, dot) : name) + suffix);
}

export async function runMock(args: { artifact: string; receipt: string }): Promise<void> {
  const artifact = resolve(args.artifact);
  const receipt = args.receipt;
  if (existsSync(receipt)) throw new ValueError("refusing to overwrite a receipt");
  let bytes: Buffer;
  try {
    bytes = readFileSync(artifact);
  } catch (e) {
    throw osError(e, artifact);
  }
  const digest = createHash("sha256").update(bytes).digest("hex");
  process.stdout.write("Packaged mock bridge SHA-256: " + digest + "\n");
  const state: MockState = new Map();
  const rows: PyObj[] = [];
  let failure: string | null = null;
  const server = await threadingHTTPServer("127.0.0.1", 0, mockHandler(state), "HTTP/1.0");
  const loop = server.serveForever();
  try {
    const root = mkdtempSync(join(tmpdir(), "code-mode-mock-"));
    try {
      const [control, head, baseline] = (await availablePorts()) as [number, number, number];
      const env = mockConfigure(root, server.serverPort, control, head, baseline);
      const previous = process.env.SPLICE_PROBE_BEARER;
      process.env.SPLICE_PROBE_BEARER = env.SPLICE_PROBE_BEARER;
      try {
        const [proc, log] = await startDaemon(root, artifact, env, control);
        try {
          const preflight = await mockSeams.requestJson(baseline, "POST", "/v1/messages", obj([
            ["model", "gpt-6-astra"], ["max_tokens", int(100)], ["stream", false],
            ["messages", [obj([["role", "user"], ["content", "AUTH_PREFLIGHT"]])]],
          ]), [["Content-Type", "application/json"], ["Authorization", "Bearer " + env.SPLICE_PROBE_BEARER]]);
          if (!pyEq(get(preflight, "stop_reason"), "end_turn")
            || !iter(get(preflight, "content", [])).some((part) => pyEq(get(part, "text"), "AUTH_OK"))
            || counter(state, "auth-preflight") !== 1 || truthy((state.get("error") as string | undefined) ?? null)) {
            throw new ValueError("two-head auth preflight failed");
          }
          process.stdout.write("Two-head synthetic auth preflight: baseline passed\n");
          for (const [caseName, prompt] of PROBE_CASES) {
            const row = await runCase(head, "gpt-6-astra", caseName, prompt);
            setKey(row, "backend_requests", int(counter(state, caseName)));
            rows.push(row);
            process.stdout.write(dumps(row) + "\n");
            if (!truthy(sub(row, "passed")) || counter(state, caseName) !== EXPECTED_ROUNDS[caseName] || truthy((state.get("error") as string | undefined) ?? null)) {
              mkdirSync(dirname(receipt), { recursive: true });
              writeFileSync(withSuffix(receipt, ".daemon.log"), readFileSync(join(root, "daemon-output.log")));
              throw new ValueError("mock bridge correctness failure");
            }
          }
        } finally {
          await stopDaemon(proc, log);
        }
        await runToggleBoots(root, artifact, server.serverPort, state);
      } finally {
        if (previous === undefined) delete process.env.SPLICE_PROBE_BEARER;
        else process.env.SPLICE_PROBE_BEARER = previous;
      }
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  } catch (error) {
    if (isOSError(error) || isValueError(error) || error instanceof SubprocessError) failure = (error as Error).message;
    throw error;
  } finally {
    server.shutdown();
    await server.serverClose();
    await Promise.race([loop, Bun.sleep(5000)]);
    mkdirSync(dirname(receipt), { recursive: true });
    writeFileSync(receipt, dumpsIndent(obj([
      ["kind", "code-mode-packaged-mock"], ["artifact_sha256", digest],
      ["failure", failure], ["mock_error", (state.get("error") as string | undefined) ?? null],
      ["auth_preflight_requests", int(counter(state, "auth-preflight"))],
      ["toggle_probe_requests", int(counter(state, "toggle-probe"))],
      ["toggle_states", (state.get("toggle_seen") as boolean[] | undefined) ?? []],
      ["runs", rows],
    ]), 2) + "\n");
  }
}

// =============================================================================================
// COMPARE — the billed, opt-in runner for the bounded comparison.
// =============================================================================================

export interface RunArgs {
  artifact: string;
  auth_file: string;
  receipt: string;
  prompt_guidance?: boolean;
}

export async function runCompare(args: RunArgs): Promise<void> {
  const previous = process.env.SPLICE_PROBE_BEARER;
  try {
    await compareInDisposableDaemon(args);
  } finally {
    if (previous === undefined) delete process.env.SPLICE_PROBE_BEARER;
    else process.env.SPLICE_PROBE_BEARER = previous;
  }
}

async function compareInDisposableDaemon(args: RunArgs): Promise<void> {
  validatePromptExperiment(args);
  const artifact = resolve(args.artifact);
  const receipt = args.receipt;
  if (existsSync(receipt)) throw new ValueError("refusing to overwrite a receipt");
  let artifactBytes: Buffer;
  try {
    artifactBytes = readFileSync(artifact);
  } catch (e) {
    throw osError(e, artifact);
  }
  const artifactSha256 = createHash("sha256").update(artifactBytes).digest("hex");
  const budget = compareSeams.Budget();
  let server: PyServer | null = null;
  let loop: Promise<void> | null = null;
  let proc: Proc | null = null;
  let phase = "startup";
  let category = "configuration_failure";
  let exitStatus: number | null = null;
  let cleanupError: Error | null = null;
  let receiptError: Error | null = null;
  let primaryError: Error | null = null;
  let launchAttempted = false;
  try {
    server = await compareSeams.ThreadingHTTPServer(["127.0.0.1", 0], proxyHandler(budget));
    server.daemonThreads = false; // server_close must await every billed response's accounting.
    loop = Promise.resolve(server.serveForever());
    const root = mkdtempSync(join(tmpdir(), "code-mode-comparison-"));
    try {
      try {
        const promptGuidance = args.prompt_guidance ?? false;
        const [env, control, baseline, codeMode] = await compareConfigure(root, args.auth_file, server.serverPort, promptGuidance);
        process.env.SPLICE_PROBE_BEARER = env.SPLICE_PROBE_BEARER;
        const logPath = join(root, "daemon-output.log");
        const log = openSync(logPath, "w");
        try {
          launchAttempted = true;
          const started = compareSeams.monotonic();
          proc = compareSeams.Popen(["java", "-Xmx256m", `-Duser.home=${root}`, "-jar", artifact, "daemon"], { env, cwd: root, stdoutFd: log });
          const failure = (message: string): ValueError => new ValueError(bootFailure(
            message, compareSeams.monotonic() - started,
            readCredentialBootLog(logPath, join(root, "auth.json"), env.SPLICE_PROBE_BEARER as string),
          ));
          const deadline = started + DAEMON_READY_SECONDS;
          for (;;) {
            const status = proc.poll();
            if (status !== null) {
              exitStatus = Number.isInteger(status) ? status : null;
              category = "daemon_exit";
              throw failure(`isolated daemon exited during startup (exit ${status})`);
            }
            let health: PyValue = null;
            let answered = false;
            try {
              health = await compareSeams.requestJson(control, "GET", "/health", undefined, null, 1);
              answered = true;
            } catch (e) {
              if (!(isOSError(e) || isValueError(e))) throw e;
            }
            if (answered) {
              if (!(isPyObj(health) && typeof get(health, "ok") === "boolean" && isExactInt(get(health, "readyHeads")))) {
                category = "invalid_health_response";
                throw failure("isolated daemon returned invalid startup health");
              }
              if (!isOwnHealth(proc, health)) {
                category = "foreign_control_port";
                throw failure("the control port belongs to a different process");
              }
              if (get(health, "ok") === true && (get(health, "readyHeads") as { __pyNum: string }).__pyNum === "2") break;
            }
            if (compareSeams.monotonic() >= deadline) {
              category = "readiness_timeout";
              throw failure("isolated daemon did not become ready");
            }
            await compareSeams.sleep(0.1);
          }
          phase = "comparison";
          await compareSeams.runComparison({
            artifact, receipt, model: "gpt-6-astra",
            baseline_port: baseline, code_mode_port: codeMode, metrics_port: server.serverPort,
            prompt_guidance: promptGuidance,
          });
          phase = "complete";
          category = "complete";
        } finally {
          closeSync(log);
        }
      } finally {
        if (proc !== null) {
          // Prevent retries from starting while teardown drains existing work.
          budget.error = budget.error || "comparison ended";
          const [stoppedStatus, processCleanupError] = await stopProcess(proc);
          exitStatus = stoppedStatus !== null ? stoppedStatus : exitStatus;
          cleanupError = cleanupError ?? processCleanupError;
        }
      }
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  } catch (exc) {
    if (isOSError(exc) || isValueError(exc) || isKeyError(exc) || isTypeError(exc) || exc instanceof SubprocessError) {
      primaryError = exc as Error;
      if (phase === "startup" && category === "configuration_failure" && launchAttempted) category = "spawn_failure";
      else if (phase === "comparison") category = "comparison_failure";
    }
    throw exc;
  } finally {
    const serverCleanupError = await stopServer(server, loop);
    cleanupError = cleanupError ?? serverCleanupError;
    if (primaryError === null && cleanupError !== null) {
      phase = "cleanup";
      category = "cleanup_failure";
    }
    try {
      finalizeReceipt(receipt, artifactSha256, phase, category, exitStatus, budget);
    } catch (exc) {
      if (!(isOSError(exc) || isValueError(exc) || isTypeError(exc))) throw exc;
      receiptError = exc as Error;
    }
    if (primaryError === null) {
      // eslint-disable-next-line no-unsafe-finally
      if (cleanupError !== null) throw cleanupError;
      // eslint-disable-next-line no-unsafe-finally
      if (receiptError !== null) throw receiptError;
    }
  }
}

/** The names the comparison suite replaces (mock.patch targets in the original). */
export const compareSeams = {
  Popen: popen as (argv: string[], opts: { env: Record<string, string>; cwd: string; stdoutFd: number }) => Proc,
  ThreadingHTTPServer: ((address: [string, number], methods: Methods) =>
    threadingHTTPServer(address[0], address[1], methods, "HTTP/1.1")) as (address: [string, number], methods: Methods) =>
    Promise<PyServer> | PyServer,
  requestJson,
  runComparison: runComparison as (args: Parameters<typeof runComparison>[0]) => Promise<void>,
  monotonic: (): number => performance.now() / 1000,
  sleep: (s: number): Promise<void> => Bun.sleep(s * 1000),
  Budget: (): Budget => new Budget(),
};
