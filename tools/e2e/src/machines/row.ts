// One row, from a clean machine to its receipt: a published release installed by its own installer, an install
// shaped and used as a person would, the upgrade to the build under test, and what is true afterwards.
import { randomUUID } from "node:crypto";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { Host } from "./host.ts";
import type { Golden } from "./image.ts";
import { inventory } from "./inventory.ts";
import { Machine } from "./machine.ts";
import { Providers } from "./providers.ts";
import { type Build, type Inventory, plain, type Receipt, RECEIPT_KIND, RECEIPT_SCHEMA, verdictOf, writeReceipt } from "./receipt.ts";
import { type Assets, type Candidate, ReleaseServer } from "./releases.ts";
import { Scene } from "./scene.ts";

export interface Row {
  readonly id: string;
  /** The published release the person has, as its tag. */
  readonly from: string;
  /** What the person sees printed by the upgrade, as patterns; `{to}` is the version they upgrade to. */
  readonly sees: readonly string[];
}

/** Everything rows share in one run of the harness. */
export interface Bench {
  readonly host: Host;
  readonly golden: Golden;
  /** The build under test, and the same build stamped for a row whose release has its version. */
  readonly candidate: Candidate;
  readonly stamped: () => Candidate & { readonly stampedFrom: string };
  readonly release: (tag: string) => Promise<Assets>;
  /** Where receipts and each row's evidence are written. */
  readonly out: string;
  readonly say: (line: string) => void;
}

/** Loopback ports on the machine that reach the harness: the release server and the chat provider. */
const RELEASES = 39000;
const CHAT = 39001;
const MODEL = "claude-acme--mock-chat";
const OLD_TABLES = /^(heads|share|remote|server|door)(\.|$)/;

const gatewayConfig = `[providers.acme]
dialect = "openai-chat"
base_url = "http://127.0.0.1:${CHAT}"
auth = { kind = "api-key", env = "ACME_API_KEY" }

[[providers.acme.models]]
id = "mock-chat"
label = "mock-chat"
context_window = 200000
`;

function missing(before: readonly string[], after: readonly string[], what: string): string[] {
  return before.filter((item) => !after.includes(item)).map((item) => `${what} ${item} is gone`);
}

function changed(before: Readonly<Record<string, string>>, after: Readonly<Record<string, string>>, what: string): string[] {
  return Object.entries(before).flatMap(([name, sum]) =>
    after[name] === undefined ? [`${what} ${name} is gone`] : after[name] === sum ? [] : [`${what} ${name} changed`]);
}

function planOf(output: string): unknown {
  const start = output.indexOf("{");
  if (start === -1) return undefined;
  try {
    return (JSON.parse(output.slice(start)) as { changes?: unknown }).changes;
  } catch (error) {
    if (error instanceof SyntaxError) return undefined;
    throw error;
  }
}

async function scenario(row: Row, scene: Scene, machine: Machine, key: string, to: Candidate, mount: string): Promise<{ before: Inventory; after: Inventory }> {
  const base = (name: string) => `SPLICE_RELEASE_BASE_URL=http://127.0.0.1:${RELEASES}/${name}`;
  const fail = (what: string, output: string): never => {
    throw new Error(`${what}: ${plain(output).trim().split("\n").slice(-6).join(" | ")}`);
  };

  scene.during(`install ${row.from} with its own installer`);
  const installed = await scene.person(machine, `curl -fsSL http://127.0.0.1:${RELEASES}/${row.from}/install.sh | ${base(row.from)} bash`, { timeoutS: 600 });
  if (installed.code !== 0) fail(`the ${row.from} installer exited ${installed.code}`, installed.out);

  scene.during("set up a gateway with one provider on an API key");
  await machine.put("person", "/home/person/.config/splice/splice.toml", gatewayConfig);
  const stored = await machine.run("person", "splice key set ACME_API_KEY --stdin", { input: key });
  if (stored.code !== 0) fail("splice key set failed", stored.out + stored.err);
  const started = await scene.person(machine, "splice restart");
  if (started.code !== 0) fail("the old daemon did not start", started.out);

  scene.during("use it: two sessions, one turn each");
  const sessions = [randomUUID(), randomUUID()];
  await machine.run("person", "mkdir -p ~/work");
  for (const session of sessions) {
    if (!await scene.turn(machine, { model: MODEL, session })) fail("a turn on the old install was not answered", scene.shown.at(-1)!.output);
  }

  scene.during("look at the machine before the upgrade");
  const before = await inventory(machine);
  const planned = await scene.person(machine, `${base(mount)} splice upgrade --check --json`);

  scene.during("upgrade");
  const upgraded = await scene.person(machine, `${base(mount)} splice upgrade --to v${to.version}`, { timeoutS: 900 });

  scene.during("look at the machine after the upgrade");
  const after = await inventory(machine);
  const checked = await scene.person(machine, "splice check-config");
  const doctor = await scene.person(machine, "splice doctor");
  const reported = await scene.person(machine, "splice upgrade --report --json");
  scene.check("upgraded", "The upgrade finishes, and the daemon and the command are the build under test", [
    ...(upgraded.code === 0 ? [] : [`splice upgrade exited ${upgraded.code}`]),
    ...(after.cli === to.version ? [] : [`splice version says ${after.cli || "nothing"}, not ${to.version}`]),
    ...(after.daemon === to.version ? [] : [`the daemon serves ${after.daemon || "nothing"}, not ${to.version}`]),
  ]);
  scene.check("person-sees", "The person is shown what the row says they must see", row.sees
    .map((pattern) => pattern.replaceAll("{to}", to.version.replaceAll(".", "\\.")))
    .filter((pattern) => !new RegExp(pattern).test(plain(upgraded.out)))
    .map((pattern) => `the upgrade did not print /${pattern}/`));
  scene.check("config-valid", "`splice check-config` passes and `splice doctor` reports no failure", [
    ...(checked.code === 0 ? [] : [`check-config exited ${checked.code}`]),
    ...(doctor.code === 0 ? [] : [`doctor exited ${doctor.code}`]),
  ]);
  scene.check("logins-kept", "Every login listed before is listed after, and no file that holds a key changed", [
    ...missing(before.accounts, after.accounts, "login"), ...changed(before.secrets, after.secrets, "file"),
  ]);
  scene.check("sessions-kept-bytes", "Every transcript is byte for byte what it was", changed(before.sessions, after.sessions, "transcript"));
  scene.check("nothing-old-left", "No old table, no command but `splice` and `claude-splice`, no listener beyond loopback", [
    ...after.config.tables.filter((table) => OLD_TABLES.test(table)).map((table) => `[${table}] is still in splice.toml`),
    ...after.commands.filter((name) => !["splice", "claude-splice", "seat", "seatd"].includes(name)).map((name) => `${name} is still on PATH`),
    ...after.listeners.filter((address) => !/^(127\.|\[::1\]|\[::ffff:127\.)/.test(address)).map((address) => `listening on ${address}`),
  ]);
  const plan = planOf(planned.out);
  const report = planOf(reported.out);
  scene.check("plan-and-report", "`splice upgrade --check --json` gave the plan, and `splice upgrade --report --json` lists exactly those changes", [
    ...(planned.code === 0 && plan !== undefined ? [] : [`--check --json gave no plan (exit ${planned.code})`]),
    ...(reported.code === 0 && report !== undefined ? [] : [`--report --json gave no report (exit ${reported.code})`]),
    ...(plan !== undefined && report !== undefined && JSON.stringify(plan) !== JSON.stringify(report) ? ["the report differs from the plan"] : []),
  ]);

  scene.during("use it after the upgrade");
  const resumed = await scene.turn(machine, { model: MODEL, session: sessions[0]!, resume: true });
  const fresh = await scene.turn(machine, { model: MODEL, session: randomUUID() });
  scene.check("models-kept", "Every model listed before is listed after under the same name, and answers a turn", [
    ...missing(before.models, after.models, "model"), ...(fresh ? [] : [`${MODEL} did not answer a new session`]),
  ]);
  scene.check("sessions-resume", "A session from before the upgrade resumes and is answered", resumed ? [] : ["the resumed turn was not answered"]);

  scene.during("run the upgrade again");
  const settled = await inventory(machine);
  const again = await scene.person(machine, `${base(mount)} splice upgrade --to v${to.version}`, { timeoutS: 900 });
  const afterAgain = await inventory(machine);
  scene.check("rerun-no-change", "Running the upgrade again changes nothing", [
    ...(again.code === 0 ? [] : [`the second upgrade exited ${again.code}`]),
    ...(afterAgain.config.sha256 === settled.config.sha256 ? [] : ["splice.toml changed"]),
    ...(afterAgain.daemon === to.version ? [] : [`the daemon serves ${afterAgain.daemon || "nothing"}`]),
    ...changed(settled.secrets, afterAgain.secrets, "file"), ...changed(settled.sessions, afterAgain.sessions, "transcript"),
    ...missing(settled.commands, afterAgain.commands, "command"), ...missing(afterAgain.commands, settled.commands, "new command"),
  ]);

  scene.during("roll back");
  const rolled = await scene.person(machine, "splice upgrade --rollback", { timeoutS: 900 });
  const back = await inventory(machine);
  scene.during("use the old version after the rollback");
  const oldTurn = rolled.code === 0 && await scene.turn(machine, { model: MODEL, session: sessions[1]!, resume: true });
  scene.check("rollback-exact", "`splice upgrade --rollback` puts the config back byte for byte, and the old version starts and answers a turn", [
    ...(rolled.code === 0 ? [] : [`rollback exited ${rolled.code}`]),
    ...(back.config.sha256 === before.config.sha256 ? [] : ["splice.toml is not what it was"]),
    ...(back.daemon === before.daemon ? [] : [`the daemon serves ${back.daemon || "nothing"}, not ${before.daemon}`]),
    ...missing(before.commands, back.commands, "command"), ...changed(before.secrets, back.secrets, "file"),
    ...(oldTurn ? [] : ["the old version did not answer a turn"]),
  ]);

  const quiet = ["install", "look at the machine", "upgrade", "run the upgrade again", "roll back"];
  const unasked = scene.providerTurns.filter((turn) => quiet.some((step) => turn.during === step || turn.during.startsWith(`${step} `)));
  scene.finish();
  scene.check("nothing-sent", "No provider was sent a turn by the install, the upgrade or the rollback: only by the person",
    unasked.map((turn) => `${turn.provider} was sent a turn during "${turn.during}"`));
  return { before, after };
}

/** Run `row` and write its receipt. The receipt is written whatever happens, and says so when the row was cut short. */
export async function runRow(row: Row, bench: Bench): Promise<Receipt> {
  const started = performance.now();
  const at = new Date().toISOString();
  const dir = join(bench.out, row.id);
  mkdirSync(dir, { recursive: true });
  const from = await bench.release(row.from);
  const needsStamp = from.version === bench.candidate.version;
  const to = needsStamp ? bench.stamped() : bench.candidate;
  // The one credential on the machine. It is made here, opens only the stand-in, and must appear in nothing kept.
  const key = `canary-${randomUUID()}`;
  const providers = await Providers.start(key);
  const releases = new ReleaseServer();
  releases.mount(row.from, from);
  releases.mount("candidate", to);
  const scene = new Scene(providers, (line) => bench.say(`[${row.id}] ${line}`));
  let machine: Machine | undefined;
  let aborted: string | undefined;
  let looked: { before: Inventory; after: Inventory } | undefined;
  let log = "";
  try {
    scene.during("boot a clean machine");
    machine = await Machine.boot(bench.host, bench.golden, "solo", dir);
    await machine.expose({ guest: RELEASES, host: releases.port }, { guest: CHAT, host: providers.ports.chat! });
    looked = await scenario(row, scene, machine, key, to, "candidate");
  } catch (error) {
    aborted = error instanceof Error ? error.message : String(error);
    bench.say(`[${row.id}] cut short: ${aborted}`);
  } finally {
    scene.finish();
    if (machine) {
      const pulled = await machine.run("person", "tail -c 400000 ~/.splice/logs/daemon.log 2>/dev/null; true", { timeoutS: 30 })
        .catch((error: unknown) => ({ out: `the daemon log could not be read: ${String(error)}` }));
      log = pulled.out;
      await machine.discard();
    }
    providers.stop();
    releases.stop();
  }
  const kept = { shown: scene.shown, log, served: releases.served };
  const spilled = ["shown", "log", "served"].filter((name) => JSON.stringify(kept[name as keyof typeof kept]).includes(key));
  scene.check("no-secret-leaks", "The key seeded on the machine appears in nothing the person was shown and in no log",
    spilled.map((name) => `the key is in ${name === "shown" ? "what the person was shown" : name === "log" ? "the daemon log" : "a release request"}`));
  // What is kept never holds the key, even when the assertion above has just failed because something printed it.
  const clean = <T>(value: T): T => JSON.parse(JSON.stringify(value).replaceAll(key, "<the seeded key>")) as T;
  writeFileSync(join(dir, "daemon.log"), log.replaceAll(key, "<the seeded key>"));
  const build: Build = {
    commit: bench.candidate.commit, tree: bench.candidate.tree, dirty: bench.candidate.dirty,
    jarSha256: bench.candidate.jarSha256, version: bench.candidate.version, ...(needsStamp ? { stampedAs: to.version } : {}),
  };
  const receipt: Receipt = {
    kind: RECEIPT_KIND, schema: RECEIPT_SCHEMA, row: row.id, at, seconds: Math.round((performance.now() - started) / 1000),
    build, from: { release: row.from, origin: from.origin ?? "" },
    host: {
      os: bench.host.os, arch: bench.host.arch, accel: bench.host.accel, qemu: bench.host.qemuVersion,
      image: bench.golden.base, baked: bench.golden.id, claudeCode: bench.golden.claudeCode,
    },
    before: looked ? { solo: looked.before } : {}, after: looked ? { solo: looked.after } : {},
    shown: clean(scene.shown), assertions: scene.assertions, providerTurns: scene.providerTurns,
    ...(aborted ? { aborted: clean(aborted) } : {}), verdict: verdictOf(scene.assertions, aborted),
  };
  writeReceipt(join(dir, "receipt.json"), receipt);
  bench.say(`[${row.id}] ${receipt.verdict.toUpperCase()} in ${receipt.seconds}s, receipt ${join(dir, "receipt.json")}`);
  return receipt;
}
