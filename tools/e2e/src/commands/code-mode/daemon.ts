import { chmodSync, closeSync, mkdirSync, openSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { dumps, obj, type PyValue } from "../../compat/python-json.ts";
import { freePorts } from "../../../../lib/testing/ports.ts";
import { type PyServer } from "../../compat/python-http.ts";
import {
  get, isOSError, isValueError, osError, popen, pyEq, SubprocessError, TimeoutExpired, truthy, ValueError,
  type Proc,
} from "../../compat/python-values.ts";
import { DaemonStartError, waitForReady } from "../../../../lib/daemon.ts";
import { daemonEnv } from "../../daemon-env.ts";
import { bootFailure, DAEMON_READY_SECONDS, readBootLog } from "../../daemon-startup.ts";
import { int } from "./protocol.ts";
import { requestJson } from "./probe.ts";

export const availablePorts = (): Promise<number[]> => freePorts(3);

/** datetime.now(timezone.utc).isoformat(): microseconds (omitted when zero) and a +00:00 offset. */
function isoNowUtc(): string {
  const now = new Date();
  const micros = now.getUTCMilliseconds() * 1000;
  const base = now.toISOString().slice(0, 19);
  return micros === 0 ? `${base}+00:00` : `${base}.${String(micros).padStart(6, "0")}+00:00`;
}

export function mockConfigure(root: string, upstream: number, control: number, head: number, baseline: number,
  codeMode: boolean | null = true): Record<string, string> {
  const state = join(root, "state");
  try {
    mkdirSync(state);
  } catch (e) {
    throw osError(e, state);
  }
  const bearer = "synthetic-management-" + Buffer.from(crypto.getRandomValues(new Uint8Array(12))).toString("hex");
  writeFileSync(join(state, "mgmt-key"), bearer);
  chmodSync(join(state, "mgmt-key"), 0o600);
  const payload = Buffer.from(dumps(obj([["exp", int(Math.floor(Date.now() / 1000) + 3600)]])), "utf8")
    .toString("base64").replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
  const blocks = [`[daemon]\ncontrol_port = ${control}\n`];
  for (const [name, port, enabled] of [["baseline", baseline, false], ["code_mode", head, codeMode]] as const) {
    const syntheticToken = "e30." + payload + ".synthetic-" + name;
    const auth = join(root, `${name}-auth.json`);
    writeFileSync(auth, dumps(obj([
      ["tokens", obj([["access_token", syntheticToken], ["refresh_token", "mock-refresh"], ["account_id", name]])],
      ["last_refresh", isoNowUtc()],
    ])));
    chmodSync(auth, 0o600);
    const codeModeField = enabled === null ? "" : `code_mode = ${enabled ? "true" : "false"}, `;
    blocks.push(`[providers.${name}]
dialect = "openai-responses"
base_url = "http://127.0.0.1:${upstream}"
auth = { kind = "chatgpt-oauth", file = "${auth}" }
quirks = { ${codeModeField}account_id_header = true, websocket = false, zstd_request_body = false, tool_surface = { enabled = true } }
[[providers.${name}.models]]
id = "gpt-6-astra"
context_window = 400000
[heads.${name}]
provider = "${name}"
port = ${port}
discovery_prefix = "claude-${name}--"
pinned_model = "gpt-6-astra"
[heads.${name}.claude]
command = "claude-${name}"
`);
  }
  const config = join(root, "splice.toml");
  writeFileSync(config, blocks.join("\n"));
  return daemonEnv({
    SPLICE_CONFIG: config, CLAUDEX_STATE_DIR: state, CLAUDEX_QUOTA_POLL: "off",
    CODEX_OAUTH_TOKEN_URL: `http://127.0.0.1:${upstream}/oauth/token`, SPLICE_PROBE_BEARER: bearer,
  });
}

/** Whether [health] is [proc]'s own answer. The ports are picked and released before Java binds them, so another process
 *  may answer there, and what follows carries a bearer. Our daemon counts a head ready only while it holds that head's
 *  port, so its own readyHeads vouches for the heads too. */
export const isOwnHealth = (proc: Proc, health: PyValue): boolean => pyEq(get(health, "pid"), int(proc.pid));

export async function startDaemon(
  root: string, artifact: string, env: Record<string, string>, control: number, timeoutSeconds = DAEMON_READY_SECONDS,
): Promise<[Proc, number]> {
  const logPath = join(root, "daemon-output.log");
  const log = openSync(logPath, "w");
  const started = performance.now() / 1000;
  let proc: Proc;
  try {
    proc = mockSeams.Popen(["java", "-Xmx256m", `-Duser.home=${root}`, "-jar", artifact, "daemon"], { env, cwd: root, stdoutFd: log });
  } catch (error) {
    closeSync(log);
    throw error;
  }
  const failure = (message: string): ValueError => new ValueError(
    bootFailure(message, performance.now() / 1000 - started, readBootLog(logPath)),
  );
  try {
    await waitForReady({
      timeoutMs: timeoutSeconds * 1000,
      pollIntervalMs: 100,
      checkExited: () => {
        const status = proc.poll();
        return status !== null ? `exit ${status}` : null;
      },
      isReady: async () => {
        let health: PyValue;
        try {
          health = await mockSeams.requestJson(control, "GET", "/health", undefined, null, 1);
        } catch (e) {
          if (!(isOSError(e) || isValueError(e))) throw e;
          return false;
        }
        if (!isOwnHealth(proc, health)) throw failure("the control port belongs to a different process");
        return truthy(get(health, "ok")) && pyEq(get(health, "readyHeads"), int(2));
      },
    });
    return [proc, log];
  } catch (e) {
    const wrapped = e instanceof DaemonStartError
      ? failure(
        e.reason === "early_exit"
          ? `isolated daemon exited during startup (${proc.poll() !== null ? `exit ${proc.poll()}` : e.message})`
          : "isolated daemon did not become ready",
      )
      : e;
    try {
      await stopDaemon(proc, log);
    } catch (cleanupError) {
      if (wrapped instanceof Error) wrapped.message += "\nStartup cleanup failed: " + (cleanupError as Error).message;
    }
    throw wrapped;
  }
}

export async function stopDaemon(proc: Proc, log: number): Promise<void> {
  try {
    try {
      proc.terminate();
    } catch (error) {
      proc.kill();
      await proc.wait(5);
      throw error;
    }
    try {
      await proc.wait(10);
    } catch (e) {
      if (!(e instanceof TimeoutExpired)) throw e;
      proc.kill();
      await proc.wait(5);
    }
  } finally {
    closeSync(log);
  }
}

/** The one global the mock suite replaced (mock.patch target in the original). */
export const mockSeams = { requestJson, Popen: popen };

/** The isolated daemon's config, state dir and credentials, and the environment that points at them. */
export async function compareConfigure(root: string, authFile: string, proxyPort: number, promptGuidance = false):
  Promise<[Record<string, string>, number, number, number]> {
  const state = join(root, "state");
  try {
    mkdirSync(state, { mode: 0o700 });
  } catch (e) {
    throw osError(e, state);
  }
  const bearer = "probe-management-" + Buffer.from(crypto.getRandomValues(new Uint8Array(24))).toString("hex");
  writeFileSync(join(state, "mgmt-key"), bearer);
  chmodSync(join(state, "mgmt-key"), 0o600);
  // Refresh is deliberately unavailable in this experiment. A stale credential
  // fails locally rather than mutating the operator's token or expanding spend.
  const auth = join(root, "auth.json");
  closeSync(openSync(auth, "a", 0o600));
  let source: Buffer;
  try {
    source = readFileSync(authFile);
  } catch (e) {
    throw osError(e, authFile);
  }
  writeFileSync(auth, source);
  const [control, baseline, codeMode] = (await freePorts(3)) as [number, number, number];
  const lines = ["[daemon]", `control_port = ${control}`, 'effort = "high"'];
  for (const [variant, port, enabled] of [["baseline", baseline, promptGuidance ? "true" : "false"], ["code_mode", codeMode, "true"]] as const) {
    lines.push(
      `[providers.${variant}]`, 'dialect = "openai-responses"',
      `base_url = "http://127.0.0.1:${proxyPort}"`,
      `auth = { kind = "chatgpt-oauth", file = ${dumps(auth)} }`,
      `quirks = { code_mode = ${enabled}, account_id_header = true, websocket = false, zstd_request_body = false, ` +
        "tool_surface = { enabled = true } }",
      `[[providers.${variant}.models]]`, 'id = "gpt-6-astra"', "context_window = 400000",
      `[heads.${variant}]`, `provider = "${variant}"`, `port = ${port}`,
      `discovery_prefix = "claude-probe-${variant}--"`, 'pinned_model = "gpt-6-astra"',
      `[heads.${variant}.claude]`, `command = "claude-probe-${variant}"`,
    );
  }
  const config = join(root, "splice.toml");
  writeFileSync(config, lines.join("\n") + "\n");
  const env = daemonEnv({
    SPLICE_CONFIG: config, CLAUDEX_STATE_DIR: state, CLAUDEX_QUOTA_POLL: "off",
    CODEX_OAUTH_TOKEN_URL: `http://127.0.0.1:${proxyPort}/oauth/token`, SPLICE_PROBE_BEARER: bearer,
  });
  return [env, control, baseline, codeMode];
}

const isProcessError = (e: unknown) => isOSError(e) || e instanceof SubprocessError;

export async function stopProcess(proc: Proc | null): Promise<[number | null, Error | null]> {
  if (proc === null) return [null, null];
  let cleanupError: Error | null = null;
  let status: number | null;
  try {
    status = proc.poll();
  } catch (exc) {
    if (!isProcessError(exc)) throw exc;
    status = null;
    cleanupError = exc as Error;
  }
  if (status === null) {
    try {
      proc.terminate();
      try {
        await proc.wait(10);
      } catch (exc) {
        if (!(exc instanceof TimeoutExpired)) throw exc;
        proc.kill();
        await proc.wait(5);
      }
    } catch (exc) {
      if (!isProcessError(exc)) throw exc;
      cleanupError = cleanupError ?? (exc as Error);
    }
  }
  try {
    status = proc.poll();
  } catch (exc) {
    if (!isProcessError(exc)) throw exc;
    cleanupError = cleanupError ?? (exc as Error);
    status = null;
  }
  return [Number.isInteger(status) ? status : null, cleanupError];
}

export async function stopServer(server: PyServer | null, loop: Promise<void> | null): Promise<Error | null> {
  let cleanupError: Error | null = null;
  if (server !== null) {
    for (const operation of [() => server.shutdown(), () => server.serverClose()]) {
      try {
        await operation();
      } catch (exc) {
        if (!isOSError(exc)) throw exc;
        cleanupError = cleanupError ?? (exc as Error);
      }
    }
  }
  // thread.join(timeout=5): the serve loop has five seconds to return.
  if (loop !== null) await Promise.race([loop, Bun.sleep(5000)]);
  return cleanupError;
}
