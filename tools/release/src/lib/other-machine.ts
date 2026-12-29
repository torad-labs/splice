// A JAR MADE FOR ANOTHER MACHINE — the Dec 15, 2026 outage, rehearsed over a release's own bytes.
//
// A jar built on a Mac without -Psplice.allPlatforms=true was installed on a Linux server. It held the code-mode
// host of the Mac alone; install.sh installed it, `splice doctor` passed every row, and from the next turn every tool
// call on the ChatGPT provider failed. A staged release holds exactly such a jar for every machine: another platform's
// own (`splice-darwin-aarch64.jar` on a Linux x86-64 runner). So acceptance installs one here, with the real
// install.sh and the real java, and reads what a person would:
//   1. over a working install whose splice.toml has a ChatGPT sign-in, the installer refuses it, says why and how
//      to fix it, and leaves the installed jar as it was;
//   2. on a machine with no provider yet, it installs and says what the jar lacks;
//   3. once that machine signs in to ChatGPT, `splice doctor` fails its `code mode` row with the same fix.
import { createHash } from "node:crypto";
import { appendFileSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { makeSandbox, platformJar, runInstall, runInstalled, sandboxEnv, type Sandbox } from "./sandbox.ts";

const NO_HOST = "no pinned native code-mode host for";
const FIX = "-Psplice.allPlatforms=true";

// A ChatGPT sign-in, which has code mode on unless splice.toml turns it off.
const CHATGPT = `
[providers.codex]
dialect = "openai-responses"
base_url = "https://chatgpt.com/backend-api/codex"
auth = { kind = "chatgpt-oauth" }
`;

/** A port nothing listens on, so nothing in the sandbox reads the operator's own daemon. */
function quietPort(): number {
  const held = Bun.listen({ hostname: "127.0.0.1", port: 0, socket: { data() {} } });
  const port = held.port;
  held.stop(true);
  return port;
}

function machine(sandbox: Sandbox, runtimeDir: string): { env: Record<string, string>; config: string } {
  const config = join(sandbox.home, ".config", "splice", "splice.toml");
  return {
    config,
    env: {
      ...sandboxEnv(sandbox),
      SPLICE_CONFIG: config,
      SPLICE_CONTROL_PORT: String(quietPort()),
      NO_COLOR: "1",
      PATH: `${sandbox.bin}:${runtimeDir}:${Bun.env.PATH ?? ""}`,
    },
  };
}

const sha256 = (path: string): string => createHash("sha256").update(readFileSync(path)).digest("hex");

/** Null when the three hold, or when this machine has no jar of its own to compare with (an Intel Mac) or the bundle
 *  lists no other platform's; the failure otherwise. */
export function otherMachineJarProblem(distDir: string, assets: readonly string[], runtimeDir: string): string | null {
  const own = platformJar();
  if (own === null || !assets.includes(own)) return null;
  const other = assets.find((asset) => /^splice-[a-z]+-[a-z0-9]+\.jar$/.test(asset) && asset !== own);
  if (other === undefined) return null;
  return overWorkingInstall(distDir, own, other, runtimeDir) ?? onFreshMachine(distDir, other, runtimeDir);
}

/** 1. Over a working install with a ChatGPT sign-in. */
function overWorkingInstall(distDir: string, own: string, other: string, runtimeDir: string): string | null {
  const named = `release accept: ${other} on this machine`;
  using working = makeSandbox();
  const first = machine(working, runtimeDir);
  const installed = runInstall(distDir, working, { ...first.env, SPLICE_JAR: join(distDir, own) });
  if (!installed.ok) return `release accept: ${own} did not install from SPLICE_JAR\n${installed.output}`;
  if (installed.output.includes(NO_HOST)) {
    return `release accept: ${own} was told it has no code-mode host for its own machine\n${installed.output}`;
  }
  appendFileSync(first.config, CHATGPT);
  const live = join(working.share, "splice.jar");
  const before = sha256(live);
  const refused = runInstall(distDir, working, { ...first.env, SPLICE_JAR: join(distDir, other) });
  if (refused.ok || refused.output.includes("splice: installed")) {
    return `${named} was installed over a splice.toml with code mode on\n${refused.output}`;
  }
  for (const said of [NO_HOST, FIX, "splice: nothing was installed"]) {
    if (!refused.output.includes(said)) return `${named} was refused without saying "${said}"\n${refused.output}`;
  }
  return sha256(live) === before ? null : `${named} was refused, and the installed jar changed all the same`;
}

/** 2. On a machine with no provider yet, and 3. once that machine has signed in to ChatGPT. */
function onFreshMachine(distDir: string, other: string, runtimeDir: string): string | null {
  const named = `release accept: ${other} on this machine`;
  using fresh = makeSandbox();
  const second = machine(fresh, runtimeDir);
  const told = runInstall(distDir, fresh, { ...second.env, SPLICE_JAR: join(distDir, other) });
  if (!told.ok) return `${named}, with no provider yet, did not install\n${told.output}`;
  if (!told.output.includes(`splice: note: This splice artifact has ${NO_HOST}`) || !told.output.includes(FIX)) {
    return `${named} installed without saying what it lacks\n${told.output}`;
  }

  // That machine signs in to ChatGPT: doctor's row.
  appendFileSync(second.config, CHATGPT);
  const doctor = runInstalled(fresh, ["doctor"], { ...second.env, SPLICE_JAR: join(fresh.share, "splice.jar") });
  for (const said of ["✗ code mode", NO_HOST, FIX]) {
    if (!doctor.stdout.includes(said)) return `${named}: splice doctor did not say "${said}"\n${doctor.stdout}`;
  }
  return doctor.code === 1 ? null : `${named}: splice doctor failed its code mode row and exited ${doctor.code}\n${doctor.stdout}`;
}
