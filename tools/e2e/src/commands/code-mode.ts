/**
 * `e2e code-mode <probe|mock|compare> [flags]` — THE CODE-MODE BRIDGE'S OWN HARNESSES.
 *
 *   probe     Bounded, opt-in code-mode A/B probe. Fake client tools never touch files or run
 *             commands. `--proxy-port` runs the budget proxy; the comparison arm points BOTH
 *             isolated heads at that loopback upstream, with WebSocket and request compression
 *             disabled. The proxy caps actual vendor requests, including discovery/retry rounds;
 *             comparison mode reads its counters between synthetic tasks. No credential, prompt,
 *             source, or tool-output content is written to the receipt.
 *   mock      Exercise the PACKAGED bridge through an isolated daemon and loopback upstream. No
 *             real credentials or vendor calls; client tools use the probe's in-memory workspace.
 *   guidance  The frozen synthetic repository and evidence oracles for the prompt-only A/B. It is
 *             data plus its oracles: `--selftest` is its only arm.
 *   compare   The explicitly approved bounded comparison in one disposable, isolated daemon. Uses
 *             an existing ChatGPT auth file without modifying it. THIS CONSUMES SUBSCRIPTION
 *             QUOTA: never add it to the default gate.
 *
 * `--selftest` on an arm runs that arm's bun test file and returns its status; the suites live in
 * tools/e2e/test/code-mode*.test.ts. No command here ever calls process.exit — the verb returns a
 * status to tools/e2e/index.ts, and a signalled child reports as a shell would (128+signum,
 * tools/gate/src/lib/status.ts).
 *
 * V4-145 (carried): converted from the code_mode_*.py harnesses. Adaptations, each forced by the
 * runtime:
 *
 *   SEAMS FOR mock.patch. The suites patched module globals (request_json, run_case,
 *   http.client.HTTPSConnection, subprocess.Popen, ThreadingHTTPServer, run_comparison,
 *   time.monotonic, Budget). ESM bindings are read-only, so those are reached through
 *   `probeSeams` / `mockSeams` / `compareSeams` and the tests swap entries on them, restoring them
 *   in `finally`. A caller that imported one BY NAME in Python holds the original function,
 *   exactly as it did there.
 *
 *   THE PROXY HANDLER IS ASYNC. do_POST awaits the upstream instead of blocking a thread; every
 *   budget mutation is synchronous between awaits, which is what the Budget lock guaranteed.
 *
 *   The receipt identifies the full harness, including the guidance data and each split module.
 *
 *   The guidance section, its frozen fixture repository, shlexSplit and the ast.walk scan live in
 *   code-mode-guidance.ts. An unlisted Python fixture fails closed rather than silently producing a
 *   wrong reference list.
 */

import { existsSync } from "node:fs";
import { threadingHTTPServer } from "../compat/python-http.ts";
import { argparse, argparseError } from "../compat/python-values.ts";
import { Budget, proxyHandler } from "./code-mode/proxy.ts";
import { type ComparisonArgs, runComparison } from "./code-mode/receipts.ts";
import { runMock, type RunArgs, runCompare } from "./code-mode/driver.ts";

export { MAX_REQUESTS, INPUT_BUDGET, OUTPUT_BUDGET, MAX_BODY, EXEC_TOOL } from "./code-mode/protocol.ts";
export { PROBE_TOOLS, PROBE_CASES, ProbeWorkspace, requestJson, runCase, probeSeams } from "./code-mode/probe.ts";
export { Budget, type ProxyRequest, proxyHandler } from "./code-mode/proxy.ts";
export {
  SCRIPTS, EXPECTED, EXPECTED_ROUNDS, PREFACE, CALLER_SYSTEM, TOGGLE_SYSTEM, TOGGLE_PROMPT, TOGGLE_RESPONSE,
  assertGuidance, type MockState, mockHandler,
} from "./code-mode/assertions.ts";
export {
  availablePorts, mockConfigure, startDaemon, stopDaemon, mockSeams, compareConfigure, stopProcess, stopServer,
} from "./code-mode/daemon.ts";
export {
  zipNames, type ComparisonArgs, validatePromptExperiment, runComparison, finalizeReceipt,
} from "./code-mode/receipts.ts";
export { runToggleProbe, runToggleBoots, runMock, type RunArgs, runCompare, compareSeams } from "./code-mode/driver.ts";

export * from "./code-mode-guidance.ts";

// =============================================================================================
// CLI — one verb, four arms. Every arm keeps the argparse flags its script declared, so a gate
// leg or a runbook line only changes its PREFIX. Nothing here calls process.exit: the status goes
// back to tools/e2e/index.ts. (`argparse` itself still exits 2 on a bad flag, which is CPython's
// parser.error contract and the behaviour these arms were proven against.)
// =============================================================================================

export const usage =
  "code-mode <probe|mock|compare> [flags]   " +
  "the code-mode bridge's harnesses: budget-proxy A/B probe, packaged-bridge mock, billed comparison";

/** The exit status for a harness failure — a fact about the RUN, never a verdict about the bridge.
 *  Same vocabulary as `e2e oracle`. */
export const HARNESS_EXIT = 2;

/** The fat jar is an INPUT to the mock and comparison arms, never built from here.
 *
 *  The gate builds it (clean check runs :app:shadowJar) and HOLDS THE GRADLE SLOT while these legs
 *  run, so a nested gradle from inside the command is the deadlock-or-double-build the slot exists
 *  to prevent. A missing jar therefore refuses BEFORE anything is spawned, read or written, with a
 *  message that names its producer — the same contract, word for word, as oracle.ts:505.
 */
function artifactPresent(artifact: string): boolean {
  if (existsSync(artifact)) return true;
  process.stderr.write(
    `HARNESS FAILURE: fat jar missing at ${artifact} — build it first ` +
      "(bun tools/gate slot <label> -- :app:shadowJar) or pass --artifact\n",
  );
  return false;
}

const PROBE_PROG = "e2e code-mode probe";
const PROBE_USAGE = `usage: ${PROBE_PROG} [-h] [--proxy-port PROXY_PORT]
                          [--baseline-port BASELINE_PORT]
                          [--code-mode-port CODE_MODE_PORT]
                          [--metrics-port METRICS_PORT] [--model MODEL]
                          [--artifact ARTIFACT] [--receipt RECEIPT]
`;
const PROBE_HELP = `${PROBE_USAGE}
Bounded, opt-in code-mode A/B probe. Fake client tools never touch files or
run commands. Run --proxy-port first and point BOTH isolated heads at that
loopback upstream, with WebSocket and request compression disabled. The proxy
caps actual vendor requests, including discovery/retry rounds; comparison mode
reads its counters between synthetic tasks. No credential, prompt, source, or
tool-output content is written to the receipt.

options:
  -h, --help            show this help message and exit
  --proxy-port PROXY_PORT
  --baseline-port BASELINE_PORT
  --code-mode-port CODE_MODE_PORT
  --metrics-port METRICS_PORT
  --model MODEL
  --artifact ARTIFACT
  --receipt RECEIPT
`;

async function probeArm(argv: string[]): Promise<number> {
  const a = argparse(argv, [
    { flag: "--proxy-port", kind: "int" },
    { flag: "--baseline-port", kind: "int" },
    { flag: "--code-mode-port", kind: "int" },
    { flag: "--metrics-port", kind: "int" },
    { flag: "--model", kind: "str", dflt: "gpt-6-astra" },
    { flag: "--artifact", kind: "str" },
    { flag: "--receipt", kind: "str" },
  ], PROBE_PROG, PROBE_USAGE, PROBE_HELP);
  if (a.proxy_port) {
    const server = await threadingHTTPServer("127.0.0.1", a.proxy_port as number, proxyHandler(new Budget()), "HTTP/1.1");
    process.stdout.write(`Budget proxy listening on loopback:${server.serverPort}\n`);
    try {
      await server.serveForever();
    } finally {
      await server.serverClose();
    }
    return 0;
  }
  if (a.baseline_port && a.code_mode_port && a.metrics_port && a.artifact && a.receipt) {
    await runComparison(a as unknown as ComparisonArgs);
    return 0;
  }
  argparseError(PROBE_PROG, PROBE_USAGE, "choose --proxy-port or all comparison arguments");
}

const MOCK_PROG = "e2e code-mode mock";
const MOCK_USAGE = `usage: ${MOCK_PROG} [-h] [--artifact ARTIFACT]
                         [--receipt RECEIPT]
`;
const MOCK_HELP = `${MOCK_USAGE}
Exercise the packaged code-mode bridge through an isolated daemon and loopback
upstream. No real credentials or vendor calls. Client tools use the probe's
in-memory workspace.

options:
  -h, --help           show this help message and exit
  --artifact ARTIFACT
  --receipt RECEIPT
`;

async function mockArm(argv: string[]): Promise<number> {
  const a = argparse(argv, [
    { flag: "--artifact", kind: "str" },
    { flag: "--receipt", kind: "str" },
  ], MOCK_PROG, MOCK_USAGE, MOCK_HELP);
  if (a.artifact && a.receipt) {
    if (!artifactPresent(a.artifact as string)) return HARNESS_EXIT;
    await runMock(a as unknown as { artifact: string; receipt: string });
    return 0;
  }
  argparseError(MOCK_PROG, MOCK_USAGE, "choose both --artifact and --receipt");
}

const COMPARE_PROG = "e2e code-mode compare";
const COMPARE_USAGE = `usage: ${COMPARE_PROG} [-h] --artifact ARTIFACT --auth-file AUTH_FILE
                            --receipt RECEIPT [--prompt-guidance]
`;
const COMPARE_HELP = `${COMPARE_USAGE}
Run the explicitly approved bounded comparison in one disposable, isolated
daemon. Uses an existing ChatGPT auth file without modifying it. Only the
budget proxy may contact the vendor; tools are in-memory fixtures and receipts
contain aggregates. This consumes subscription quota: never add this runner to
the default gate.

options:
  -h, --help            show this help message and exit
  --artifact ARTIFACT
  --auth-file AUTH_FILE
  --receipt RECEIPT
  --prompt-guidance     enable code mode in both heads and vary only an
                        appended instruction section
`;

async function compareArm(argv: string[]): Promise<number> {
  const a = argparse(argv, [
    { flag: "--artifact", kind: "str", required: true },
    { flag: "--auth-file", kind: "str", required: true },
    { flag: "--receipt", kind: "str", required: true },
    { flag: "--prompt-guidance", kind: "true" },
  ], COMPARE_PROG, COMPARE_USAGE, COMPARE_HELP);
  if (!artifactPresent(a.artifact as string)) return HARNESS_EXIT;
  await runCompare(a as unknown as RunArgs);
  return 0;
}

const ARMS: Record<string, (argv: string[]) => number | Promise<number>> = {
  probe: probeArm,
  mock: mockArm,
  compare: compareArm,
};

export async function codeMode(argv: readonly string[]): Promise<number> {
  const [arm, ...rest] = argv;
  const run = arm === undefined ? undefined : ARMS[arm];
  if (run === undefined) {
    process.stderr.write(
      `e2e code-mode: ${arm === undefined ? "no arm given" : `no such arm "${arm}"`} — ` +
        `expected one of ${Object.keys(ARMS).join(", ")}\n`,
    );
    return 2;
  }
  return await run(rest);
}
