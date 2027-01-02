// One row, from a clean machine to its receipt: a published release installed by its own installer, an install
// shaped and used as a person would, the upgrade to the build under test, and what is true afterwards.
//
// A row's receipt carries a verdict on everything the matrix says the row must show. What the harness cannot lay
// down or look at yet is a failure that says so: a row is never skipped, and never passes on what was not looked at.
import { randomUUID } from "node:crypto";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { CLAUDE_MODEL, ClaudeStandIn, signIn } from "./claude.ts";
import type { Host } from "./host.ts";
import type { Golden } from "./image.ts";
import { inventory } from "./inventory.ts";
import { Machine } from "./machine.ts";
import {
  CLAUDE, CONFIGS, historyOf, idOf, NETWORKS, ORDERS, PLATFORMS, QUESTIONS, ROOTS, type Row, RUNNING, seesOf, SHAPES, type ShapeId, worksOf,
} from "./matrix.ts";
import { Providers, type Seen } from "./providers.ts";
import { type Assertion, type Build, type Inventory, plain, type Receipt, RECEIPT_KIND, RECEIPT_SCHEMA, verdictOf, writeReceipt } from "./receipt.ts";
import { type Assets, type Candidate, ReleaseServer } from "./releases.ts";
import { Scene } from "./scene.ts";

/** Everything rows share in one run of the harness. */
export interface Bench {
  /** The build under test, and the same build stamped for a row whose release has its version. */
  readonly candidate: Candidate;
  readonly stamped: () => Candidate & { readonly stampedFrom: string };
  /** This computer's emulator and the baked image. Asked for by the first row that starts a machine. */
  readonly machines: () => Promise<{ readonly host: Host; readonly golden: Golden }>;
  readonly release: (tag: string) => Promise<Assets>;
  /** Where receipts and each row's evidence are written. */
  readonly out: string;
  readonly say: (line: string) => void;
}

/** Loopback ports on the machine that reach the harness: the release server and the chat provider. */
const RELEASES = 39000;
const CHAT = 39001;
const CLAUDE_PORT = 39002;
const OLD_TABLES = /^(heads|share|remote|server|door)(\.|$)/;
/** What `splice upgrade` prints when it has put a version in place; `{to}` is that version. */
const ACTIVATED = ["activated\\s+{to}", "daemon\\s+restarted, serving {to}"];
const NOT_CHECKED = "the harness does not look at this yet";

/** What a shape leaves for the rest of the row to use. */
interface Laid {
  /** A model the install serves, under the name the person picks it by. */
  readonly model: string;
  /** The head command the person ran it with before the upgrade, where the install has heads. */
  readonly head?: string;
}

interface Stage {
  readonly machine: Machine;
  readonly scene: Scene;
  /** The key the row made for its provider stand-in. */
  readonly key: string;
  /** Claude Code is signed in on the machine, and the person has Claude in Splice on that sign-in. */
  readonly claude: boolean;
  readonly fail: (what: string, output: string) => never;
}

const gatewayConfig = `[providers.acme]
dialect = "openai-chat"
base_url = "http://127.0.0.1:${CHAT}"
auth = { kind = "api-key", env = "ACME_API_KEY" }

[[providers.acme.models]]
id = "mock-chat"
label = "mock-chat"
context_window = 200000
`;

/** How each install shape is laid down on a machine that has just had the old release installed. */
const LAYS: { [S in ShapeId]?: (stage: Stage) => Promise<Laid> } = {
  "gateway": async ({ machine, scene, key, claude, fail }) => {
    scene.during("set up a gateway with one provider on an API key");
    await machine.put("person", "/home/person/.config/splice/splice.toml", gatewayConfig);
    const stored = await machine.run("person", "splice key set ACME_API_KEY --stdin", { input: key });
    if (stored.code !== 0) fail("splice key set failed", stored.out + stored.err);
    if (claude) {
      // The person's own command for Claude: a provider on their Claude Code sign-in, and no account added to Splice.
      const added = await scene.person(machine, "splice add claude --yes");
      if (added.code !== 0) fail("splice add claude failed", added.out);
    }
    const started = await scene.person(machine, "splice restart");
    if (started.code !== 0) fail("the old daemon did not start", started.out);
    return { model: "claude-acme--mock-chat" };
  },
};

/** One head of the person's own on the API-key provider: its command, its port and the names it gives its models. */
const HEAD = "claude-work";
const headsConfig = `${gatewayConfig}
[heads.${HEAD}]
provider = "acme"
port = 3099
discovery_prefix = "${HEAD}--"
pinned_model = "mock-chat"

[heads.${HEAD}.claude]
command = "${HEAD}"
`;

LAYS.heads = async ({ machine, scene, key, fail }) => {
  scene.during("set up one head on a provider with an API key");
  await machine.put("person", "/home/person/.config/splice/splice.toml", headsConfig);
  const stored = await machine.run("person", "splice key set ACME_API_KEY --stdin", { input: key });
  if (stored.code !== 0) fail("splice key set failed", stored.out + stored.err);
  const linked = await scene.person(machine, "splice install --all");
  if (linked.code !== 0) fail("splice install --all failed", linked.out);
  const started = await scene.person(machine, "splice restart");
  if (started.code !== 0) fail("the old daemon did not start", started.out);
  const there = await machine.run("person", `test -x ~/.local/bin/${HEAD}`);
  if (there.code !== 0) fail(`the old release did not link ${HEAD}`, linked.out);
  return { model: `${HEAD}--mock-chat`, head: HEAD };
};

/** What this row needs that the harness cannot lay down or do yet. A row that needs any of it is not run, and fails. */
export function unbuilt(row: Row): string[] {
  const not: string[] = [];
  const value = (axis: string, id: string, is: string) => not.push(`${axis} "${id}" (${is})`);
  if (!LAYS[row.shape]) value("shape", row.shape, SHAPES[row.shape].is);
  const history = historyOf(row);
  if (row.from === "main") not.push("an install of a build of main");
  else if (history.length > 1) not.push(`an install that began on ${history[0]} and was upgraded to ${row.from}`);
  if (row.platform !== "linux") value("platform", row.platform, PLATFORMS[row.platform].is);
  if (row.root !== "home") value("state root", row.root, ROOTS[row.root].is);
  if (row.config !== "plain") value("config", row.config, CONFIGS[row.config].is);
  if (row.running !== "nothing") value("running", row.running, RUNNING[row.running].is);
  if (row.order !== "once") value("order", row.order, ORDERS[row.order].is);
  if (row.network !== "none") value("network", row.network, NETWORKS[row.network].is);
  if (row.question !== "none") value("question", row.question, QUESTIONS[row.question].is);
  // A signed-in machine is laid down for a gateway only: a head on the session's own login is not, and neither is an account added to Splice.
  if (row.claude === "login-and-account" || (row.claude !== "none" && row.shape !== "gateway")) value("Claude Code login", row.claude, CLAUDE[row.claude].is);
  return not;
}

/** The row in words, for whoever reads its receipt without the matrix beside them. */
function scenarioOf(row: Row): Record<string, string> {
  return {
    from: row.from, history: historyOf(row).join(", then "),
    shape: `${row.shape}: ${SHAPES[row.shape].is}`, platform: `${row.platform}: ${PLATFORMS[row.platform].is}`,
    root: `${row.root}: ${ROOTS[row.root].is}`, config: `${row.config}: ${CONFIGS[row.config].is}`,
    running: `${row.running}: ${RUNNING[row.running].is}`, order: `${row.order}: ${ORDERS[row.order].is}`,
    network: `${row.network}: ${NETWORKS[row.network].is}`, question: `${row.question}: ${QUESTIONS[row.question].is}`,
    claude: `${row.claude}: ${CLAUDE[row.claude].is}`,
  };
}

/** Everything the row must show, by the id its verdict is kept under. */
function claimsOf(row: Row): Map<string, Pick<Assertion, "about" | "claim">> {
  const claims = new Map<string, Pick<Assertion, "about" | "claim">>();
  for (const claim of seesOf(row)) claims.set(claim.id, { about: "sees", claim: claim.claim });
  for (const claim of worksOf(row)) claims.set(claim.id, { about: "works", claim: claim.claim });
  return claims;
}

/** What a row needs of the Claude stand-in: the stand-in, and every request any stand-in has seen so far. */
interface ClaudeSide {
  readonly standIn: ClaudeStandIn;
  readonly seen: readonly Seen[];
}

/** Whether Claude answered a turn signed with the machine's login, among the requests seen since `from`. */
function onLogin(side: ClaudeSide, from: number): boolean {
  return side.seen.slice(from).some((seen) => seen.provider === "claude" && seen.path === "/v1/messages" && seen.status === 200 && seen.auth === "login");
}

/** Words that send a person to sign in to Claude: "Sign claude in again", "run /login", "not signed in", a link to authorize. */
const SIGN_IN = /\/login\b|splice login|\b(?:sign|log) (?:(?:claude|it|yourself|back) )?in\b|\bnot (?:signed|logged) in\b|\b(?:signed|logged) out\b|claude\.ai\/oauth|oauth\/authorize/i;

function missing(before: readonly string[], after: readonly string[], what: string): string[] {
  return before.filter((item) => !after.includes(item)).map((item) => `${what} ${item} is gone`);
}

function changed(before: Readonly<Record<string, string>>, after: Readonly<Record<string, string>>, what: string): string[] {
  return Object.entries(before).flatMap(([name, sum]) =>
    after[name] === undefined ? [`${what} ${name} is gone`] : after[name] === sum ? [] : [`${what} ${name} changed`]);
}

/** The plan the new release's installer prints for `--check --json` and the report `--report --json` prints have one shape: where it is kept, and each change with the line the person is shown for it. */
interface Report {
  readonly path?: string;
  readonly changes: readonly { readonly says?: string }[];
}

function reportOf(output: string): Report | undefined {
  const start = output.indexOf("{");
  if (start === -1) return undefined;
  try {
    const parsed = JSON.parse(output.slice(start)) as Partial<Report>;
    return Array.isArray(parsed.changes) ? { ...parsed, changes: parsed.changes } : undefined;
  } catch (error) {
    if (error instanceof SyntaxError) return undefined;
    throw error;
  }
}

async function scenario(row: Row, scene: Scene, machine: Machine, key: string, to: Candidate, mount: string, claude?: ClaudeSide): Promise<{ before: Inventory; after: Inventory }> {
  const base = (name: string) => `SPLICE_RELEASE_BASE_URL=http://127.0.0.1:${RELEASES}/${name}`;
  const fail = (what: string, output: string): never => {
    throw new Error(`${what}: ${plain(output).trim().split("\n").slice(-6).join(" | ")}`);
  };

  scene.during(`install ${row.from} with its own installer`);
  const installed = await scene.person(machine, `curl -fsSL http://127.0.0.1:${RELEASES}/${row.from}/install.sh | ${base(row.from)} bash`, { timeoutS: 900 });
  if (installed.code !== 0) fail(`the ${row.from} installer exited ${installed.code}`, installed.out);

  const { model, head } = await LAYS[row.shape]!({ machine, scene, key, claude: claude !== undefined, fail });
  // On the old install the person runs the head's own command where there is one, and names a model where not.
  const old = head === undefined ? { model } : { command: head };

  scene.during("use it: two sessions, one turn each");
  const sessions = [randomUUID(), randomUUID()];
  await machine.run("person", "mkdir -p ~/work");
  for (const session of sessions) {
    if (!await scene.turn(machine, { ...old, session })) fail("a turn on the old install was not answered", scene.shown.at(-1)!.output);
  }

  // What Claude was on this machine before the upgrade: Claude Code's own turn, and a Claude model through Splice
  // where the old release answers one on the machine's login. 0.7.3 never did, and that is not held against it.
  const ownSession = randomUUID();
  const claudeSession = randomUUID();
  let claudeBefore = false;
  if (claude) {
    scene.during("use Claude: plain claude, then a Claude model through Splice");
    if (!await scene.turn(machine, { own: true, model: CLAUDE_MODEL, session: ownSession })) fail("plain claude was not answered on the login the row signed it in with", scene.shown.at(-1)!.output);
    const from = claude.seen.length;
    claudeBefore = await scene.turn(machine, { model: CLAUDE_MODEL, session: claudeSession }) && onLogin(claude, from);
    scene.say(`  ${row.from} ${claudeBefore ? "answered" : "did not answer"} a Claude model through claude-splice on the machine's login`);
  }

  scene.during("look at the machine before the upgrade");
  const before = await inventory(machine);
  // The release that is installed cannot print the plan of one it has never seen, so the plan is asked of the new
  // release, the way a person can before upgrading: its installer with --check, which installs nothing.
  const planned = await scene.person(machine, `curl -fsSL http://127.0.0.1:${RELEASES}/${mount}/install.sh | ${base(mount)} bash -s -- --check --json`, { timeoutS: 900 });
  const untouched = await inventory(machine);

  scene.during("upgrade");
  const upgraded = await scene.person(machine, `${base(mount)} splice upgrade --to v${to.version}`, { timeoutS: 900 });
  const printed = plain(upgraded.out);

  scene.during("look at the machine after the upgrade");
  const after = await inventory(machine);
  const checked = await scene.person(machine, "splice check-config");
  const doctor = await scene.person(machine, "splice doctor");
  const reported = await scene.person(machine, "splice upgrade --report --json");
  scene.check("upgraded", [
    ...(upgraded.code === 0 ? [] : [`splice upgrade exited ${upgraded.code}`]),
    ...(after.cli === to.version ? [] : [`splice version says ${after.cli || "nothing"}, not ${to.version}`]),
    ...(after.daemon === to.version ? [] : [`the daemon serves ${after.daemon || "nothing"}, not ${to.version}`]),
  ]);
  scene.check("sees-activated", ACTIVATED
    .map((pattern) => pattern.replaceAll("{to}", to.version.replaceAll(".", "\\.")))
    .filter((pattern) => !new RegExp(pattern).test(printed))
    .map((pattern) => `the upgrade did not print /${pattern}/`));
  scene.check("config-valid", [
    ...(checked.code === 0 ? [] : [`check-config exited ${checked.code}`]),
    ...(doctor.code === 0 ? [] : [`doctor exited ${doctor.code}`]),
  ]);
  scene.check("logins-kept", [...missing(before.accounts, after.accounts, "login"), ...changed(before.secrets, after.secrets, "file")]);
  scene.check("sessions-kept-bytes", changed(before.sessions, after.sessions, "transcript"));
  scene.check("nothing-old-left", [
    ...after.config.tables.filter((table) => OLD_TABLES.test(table)).map((table) => `[${table}] is still in splice.toml`),
    ...after.commands.filter((name) => !["splice", "claude-splice", "seat", "seatd"].includes(name)).map((name) => `${name} is still on PATH`),
    ...after.listeners.filter((address) => !/^(127\.|\[::1\]|\[::ffff:127\.)/.test(address)).map((address) => `listening on ${address}`),
  ]);
  const plan = reportOf(planned.out);
  const report = reportOf(reported.out);
  scene.check("plan-and-report", [
    ...(planned.code === 0 && plan !== undefined ? [] : [`the installer's --check --json gave no plan (exit ${planned.code})`]),
    ...(untouched.cli === before.cli && untouched.daemon === before.daemon && untouched.config.sha256 === before.config.sha256 ? [] : ["asking for the plan changed the machine"]),
    ...missing(before.commands, untouched.commands, "command"), ...missing(untouched.commands, before.commands, "new command"),
    ...(reported.code === 0 && report !== undefined ? [] : [`--report --json gave no report (exit ${reported.code})`]),
    ...(plan !== undefined && report !== undefined && JSON.stringify(plan.changes) !== JSON.stringify(report.changes) ? ["the report differs from the plan"] : []),
  ]);
  scene.check("sees-changes", report === undefined ? ["there is no report to hold what was printed against"] : [
    ...(report.path && printed.includes(report.path) ? [] : ["the upgrade did not print where the report is kept"]),
    ...report.changes.filter((change) => !change.says || !printed.includes(change.says)).map((change) => `not printed: ${change.says ?? "a change with no line"}`),
  ]);
  scene.check("sees-nothing-to-move", report === undefined ? ["there is no report to say whether anything moved"] : [
    ...(report.changes.length === 0 ? [] : [`the report lists ${report.changes.length} change(s) on a machine with nothing to move`]),
    ...(/nothing (needed moving|to move)/i.test(printed) ? [] : ["the upgrade did not say that nothing needed moving"]),
  ]);

  scene.during("use it after the upgrade");
  const resumed = await scene.turn(machine, { model, session: sessions[0]!, resume: true });
  const fresh = await scene.turn(machine, { model, session: randomUUID() });
  scene.check("models-kept", [...missing(before.models, after.models, "model"), ...(fresh ? [] : [`${model} did not answer a new session`])]);
  scene.check("sessions-resume", resumed ? [] : ["the resumed turn was not answered"]);
  if (head !== undefined) {
    // What the head gave, by the names it gave it, now under `claude-splice`.
    scene.check("head-sessions-resume", resumed ? [] : [`the session made with ${head} did not resume under claude-splice`]);
    scene.check("old-names-resolve", [
      ...(fresh ? [] : [`${model} did not answer under claude-splice`]),
      ...(after.config.tables.includes("gateway.selector_aliases") ? [] : ["splice.toml has no [gateway.selector_aliases]"]),
    ]);
    scene.check("sees-head-commands", new RegExp(`${head}\\b[^\\n]*claude-splice|claude-splice[^\\n]*\\b${head}\\b`).test(printed)
      ? [] : [`the upgrade did not list ${head} with the claude-splice line that replaces it`]);
  }

  const ownProblems: string[] = [];
  if (claude) {
    scene.during("use Claude after the upgrade");
    const from = claude.seen.length;
    const answered = await scene.turn(machine, { model: CLAUDE_MODEL, session: randomUUID() });
    const byClaude = onLogin(claude, from);
    const again = claude.seen.length;
    const resumedClaude = !claudeBefore || (await scene.turn(machine, { model: CLAUDE_MODEL, session: claudeSession, resume: true }) && onLogin(claude, again));
    if (!await scene.turn(machine, { own: true, model: CLAUDE_MODEL, session: ownSession, resume: true })) ownProblems.push("plain claude was not answered after the upgrade");
    // The login's hour passes. Whoever renews it, Splice or Claude Code, the other must still be signed in.
    scene.during("use Claude once the login's token has run out");
    claude.standIn.expire();
    const late = claude.seen.length;
    const lateAnswered = await scene.turn(machine, { model: CLAUDE_MODEL, session: randomUUID() }) && onLogin(claude, late);
    scene.check("claude-on-machine-login", [
      ...(answered ? [] : [`${CLAUDE_MODEL} was not answered through claude-splice`]),
      ...(answered && !byClaude ? ["the turn was answered, but not by Claude on the machine's login"] : []),
      ...(resumedClaude ? [] : ["the Claude session from before the upgrade did not resume on the machine's login"]),
      ...(lateAnswered ? [] : [`once the login's token had run out the turn was not answered (the login had been renewed ${claude.standIn.renewals.length} time(s))`]),
    ]);
    if (!await scene.turn(machine, { own: true, model: CLAUDE_MODEL, session: randomUUID() })) {
      ownProblems.push(`plain claude was not answered once the login's token had run out (renewed ${claude.standIn.renewals.length} time(s))`);
    }
  }

  scene.during("reboot the machine");
  const unit = (await machine.run("person", "systemctl --user is-active splice.service")).out.trim();
  await machine.reboot();
  let served = "";
  for (const until = performance.now() + 240_000; performance.now() < until && served !== to.version; await Bun.sleep(3000)) {
    served = (await inventory(machine)).daemon;
  }
  scene.check("unit-serves", [
    ...(unit === "active" ? [] : [`splice.service is ${unit || "not there"}`]),
    ...(served === to.version ? [] : [`after a reboot the daemon serves ${served || "nothing"}, not ${to.version}`]),
  ]);

  scene.during("run the upgrade again");
  const settled = await inventory(machine);
  const again = await scene.person(machine, `${base(mount)} splice upgrade --to v${to.version}`, { timeoutS: 900 });
  const afterAgain = await inventory(machine);
  scene.check("rerun-no-change", [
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
  const oldTurn = rolled.code === 0 && await scene.turn(machine, { ...old, session: sessions[1]!, resume: true });
  scene.check("rollback-exact", [
    ...(rolled.code === 0 ? [] : [`rollback exited ${rolled.code}`]),
    ...(back.config.sha256 === before.config.sha256 ? [] : ["splice.toml is not what it was"]),
    ...(back.daemon === before.daemon ? [] : [`the daemon serves ${back.daemon || "nothing"}, not ${before.daemon}`]),
    ...missing(before.commands, back.commands, "command"), ...changed(before.secrets, back.secrets, "file"),
    ...(oldTurn ? [] : ["the old version did not answer a turn"]),
  ]);

  if (claude) {
    scene.during("use plain claude after the rollback");
    if (!await scene.turn(machine, { own: true, model: CLAUDE_MODEL, session: randomUUID() })) ownProblems.push("plain claude was not answered after the rollback");
    scene.check("claude-code-login-intact", ownProblems);
    const asked = scene.shown.filter((shown) => shown.step === "upgrade" || shown.step.startsWith("use Claude after") || shown.step.startsWith("use Claude once"))
      .filter((shown) => SIGN_IN.test(shown.output) && !shown.command.includes("timeout 170 claude --"));
    scene.check("sees-no-claude-sign-in", asked.map((shown) => `"${shown.step}" printed: ${shown.output.split("\n").find((line) => SIGN_IN.test(line))?.trim().slice(0, 160)}`));
  }

  const quiet = ["install", "look at the machine", "upgrade", "reboot the machine", "run the upgrade again", "roll back"];
  const unasked = scene.providerTurns.filter((turn) => quiet.some((step) => turn.during === step || turn.during.startsWith(`${step} `)));
  scene.finish();
  scene.check("nothing-sent", unasked.map((turn) => `${turn.provider} was sent a turn during "${turn.during}"`));
  return { before, after };
}

/**
 * Run `row` and write its receipt. The receipt is written whatever happens: for a row the harness cannot lay down
 * yet, for a row that was cut short, and for a row that ran to its end.
 */
export async function runRow(row: Row, bench: Bench): Promise<Receipt> {
  const id = idOf(row);
  const started = performance.now();
  const at = new Date().toISOString();
  const dir = join(bench.out, id);
  mkdirSync(dir, { recursive: true });
  const claims = claimsOf(row);
  const say = (line: string) => bench.say(`[${id}] ${line}`);
  const build = (stampedAs?: string): Build => ({
    commit: bench.candidate.commit, tree: bench.candidate.tree, dirty: bench.candidate.dirty,
    jarSha256: bench.candidate.jarSha256, version: bench.candidate.version, ...(stampedAs ? { stampedAs } : {}),
  });
  const finish = (rest: Omit<Receipt, "kind" | "schema" | "row" | "scenario" | "at" | "seconds" | "verdict">): Receipt => {
    const receipt: Receipt = {
      kind: RECEIPT_KIND, schema: RECEIPT_SCHEMA, row: id, scenario: scenarioOf(row), at,
      seconds: Math.round((performance.now() - started) / 1000), ...rest, verdict: verdictOf(rest.assertions, rest.aborted),
    };
    writeReceipt(join(dir, "receipt.json"), receipt);
    say(`${receipt.verdict.toUpperCase()} in ${receipt.seconds}s, receipt ${join(dir, "receipt.json")}`);
    return receipt;
  };

  const not = unbuilt(row);
  if (not.length > 0) {
    const aborted = `not run: the harness cannot lay down ${not.join(", ")} yet`;
    say(aborted);
    return finish({
      build: build(), from: { release: row.from, origin: "" }, before: {}, after: {}, shown: [], providerTurns: [], aborted,
      assertions: [...claims].map(([claim, said]) => ({ id: claim, ...said, verdict: "fail" as const, detail: "not run" })),
    });
  }

  const { host, golden } = await bench.machines();
  const from = await bench.release(row.from);
  const needsStamp = from.version === bench.candidate.version;
  const to = needsStamp ? bench.stamped() : bench.candidate;
  // The one credential on the machine. It is made here, opens only the stand-in, and must appear in nothing kept.
  const key = `canary-${randomUUID()}`;
  const providers = await Providers.start(key);
  // The one login on the machine, where the row has Claude Code signed in: made here, and it opens only the stand-in.
  const login = row.claude === "none" ? undefined : ClaudeStandIn.login();
  const standIn = login && ClaudeStandIn.start(login, (seen) => providers.seen.push(seen));
  const releases = new ReleaseServer();
  releases.mount(row.from, from);
  releases.mount("candidate", to);
  const scene = new Scene(providers, say, claims);
  let machine: Machine | undefined;
  let aborted: string | undefined;
  let looked: { before: Inventory; after: Inventory } | undefined;
  let log = "";
  try {
    scene.during("boot a clean machine");
    machine = await Machine.boot(host, golden, "solo", dir);
    await machine.expose(
      { guest: RELEASES, host: releases.port }, { guest: CHAT, host: providers.ports.chat! },
      ...(standIn ? [{ guest: CLAUDE_PORT, host: standIn.port }] : []),
    );
    if (standIn && login) {
      scene.during("sign in to Claude Code, before Splice is there");
      await signIn(machine, standIn, login, CLAUDE_PORT);
    }
    looked = await scenario(row, scene, machine, key, to, "candidate", standIn && { standIn, seen: providers.seen });
  } catch (error) {
    aborted = error instanceof Error ? error.message : String(error);
    say(`cut short: ${aborted}`);
  } finally {
    scene.finish();
    if (machine) {
      const pulled = await machine.run("person", "tail -c 400000 ~/.splice/logs/daemon.log 2>/dev/null; true", { timeoutS: 30 })
        .catch((error: unknown) => ({ out: `the daemon log could not be read: ${String(error)}` }));
      log = pulled.out;
      await machine.discard();
    }
    providers.stop();
    standIn?.stop();
    releases.stop();
  }
  const kept = { shown: scene.shown, log, served: releases.served };
  // The key, and every token the Claude stand-in accepted or gave out.
  const secrets = [key, ...(standIn?.secrets ?? [])];
  const spilled = ["shown", "log", "served"].filter((name) => secrets.some((secret) => JSON.stringify(kept[name as keyof typeof kept]).includes(secret)));
  scene.check("no-secret-leaks", spilled.map((name) => `a key or a token is in ${name === "shown" ? "what the person was shown" : name === "log" ? "the daemon log" : "a release request"}`));
  scene.settle(aborted ? "not reached: the row was cut short" : NOT_CHECKED);
  // What is kept never holds the key, even when the assertion above has just failed because something printed it.
  const scrub = (text: string): string => secrets.reduce((kept, secret) => kept.replaceAll(secret, "<a seeded secret>"), text);
  const clean = <T>(value: T): T => JSON.parse(scrub(JSON.stringify(value))) as T;
  writeFileSync(join(dir, "daemon.log"), scrub(log));
  return finish({
    build: build(needsStamp ? to.version : undefined), from: { release: row.from, origin: from.origin ?? "" },
    host: {
      os: host.os, arch: host.arch, accel: host.accel, qemu: host.qemuVersion,
      image: golden.base, baked: golden.id, claudeCode: golden.claudeCode,
    },
    before: looked ? { solo: looked.before } : {}, after: looked ? { solo: looked.after } : {},
    shown: clean(scene.shown), assertions: scene.assertions, providerTurns: scene.providerTurns,
    ...(aborted ? { aborted: clean(aborted) } : {}),
  });
}
