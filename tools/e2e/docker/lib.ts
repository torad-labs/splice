#!/usr/bin/env bun
/** The structured half of tools/e2e/docker/lib.sh and upgrade.sh: every check that reads JSON or
 *  compares bytes, as one bun entry with a verb per check. The shell keeps the flow (steps, order,
 *  processes); this keeps the parsing, so the scenarios run no Python (the no-python wall).
 *
 *  Contract: a check prints its evidence to stdout and exits 0, or prints why and exits 1 — the
 *  calling step() captures both. Keys are read from their files and compared here, never passed on
 *  argv (a process listing would show them) and never printed.
 */
import { appendFileSync, existsSync, readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";

type Json = Record<string, unknown>;

export class CheckFailed extends Error {}

export function check(condition: unknown, message: string): asserts condition {
  if (!condition) throw new CheckFailed(message);
}

export type Verbs = Record<string, (argv: readonly string[]) => void | Promise<void>>;

/** The one entry of the Docker verb scripts: run the verb named on argv. A failed check prints why and exits 1,
 *  a name that is not one of the script's own verbs exits 2. */
export async function runVerb(script: string, verbs: Verbs): Promise<void> {
  const [verb = "", ...rest] = process.argv.slice(2);
  const run = Object.hasOwn(verbs, verb) ? verbs[verb] : undefined;
  if (run === undefined) {
    console.log(`${script}: unknown verb '${verb}' (${Object.keys(verbs).join(", ")})`);
    process.exit(2);
  }
  try {
    await run(rest);
  } catch (e) {
    console.log(e instanceof CheckFailed ? e.message : `${script} ${verb}: ${String(e)}`);
    process.exit(1);
  }
}

function arg(argv: readonly string[], index: number, name: string): string {
  const value = argv[index];
  check(value !== undefined, `missing argument <${name}>`);
  return value;
}

function readJson(path: string): Json {
  const text = path === "-" ? readFileSync(0, "utf8") : readFileSync(path, "utf8");
  return JSON.parse(text) as Json;
}

/** The bearer of a turn-auth-header file ("Authorization: Bearer <key>\n"), or "" when it holds none. */
function bearerIn(path: string): string {
  return /^Authorization: Bearer (\S+)\n$/.exec(readFileSync(path, "utf8"))?.[1] ?? "";
}

/** What an apiKeyHelper command prints, run the way Claude Code runs it: through a shell. */
function helperPrints(command: string): string {
  return Bun.spawnSync(["sh", "-c", command], { stdout: "pipe", stderr: "pipe" }).stdout.toString().trim();
}

function obj(value: unknown): Json {
  return value !== null && typeof value === "object" && !Array.isArray(value) ? (value as Json) : {};
}

function str(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function strings(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((v): v is string => typeof v === "string") : [];
}

function mode(path: string): number {
  return statSync(path).mode & 0o777;
}

/** shlex.split for the one shape the status line takes: words, single- or double-quoted. */
function splitWords(command: string): string[] {
  const words: string[] = [];
  const pattern = /'([^']*)'|"((?:[^"\\]|\\.)*)"|(\S+)/g;
  for (const m of command.matchAll(pattern)) words.push(m[1] ?? m[2]?.replace(/\\(.)/g, "$1") ?? m[3] ?? "");
  return words;
}

const verbs: Verbs = {
  /** record <steps-file> <name> <verdict> <seconds> <detail> — one receipt step as a JSON line. */
  record(argv) {
    const step = {
      step: arg(argv, 1, "name"),
      verdict: arg(argv, 2, "verdict"),
      seconds: Number(arg(argv, 3, "seconds")),
      detail: arg(argv, 4, "detail"),
    };
    appendFileSync(arg(argv, 0, "steps-file"), JSON.stringify(step) + "\n");
  },

  /** finish <steps-file> <receipt> <failed> <actual> <tested> <kind> <label> — the receipt file. */
  finish(argv) {
    const lines = readFileSync(arg(argv, 0, "steps-file"), "utf8").split("\n").filter((l) => l.trim() !== "");
    const steps = lines.map((l) => JSON.parse(l) as Json);
    const receipt = {
      kind: arg(argv, 5, "kind"),
      at: new Date().toISOString().replace(/\.\d{3}Z$/, "+00:00"),
      verdict: arg(argv, 2, "failed") === "1" ? "FAIL" : "PASS",
      claudeCodeVersion: arg(argv, 3, "actual"),
      testedClaudeCodeVersion: arg(argv, 4, "tested"),
      steps,
    };
    writeFileSync(arg(argv, 1, "receipt"), JSON.stringify(receipt, null, 1));
    const passed = steps.filter((s) => s["verdict"] === "PASS").length;
    console.log(`\n${arg(argv, 6, "label")}: ${receipt.verdict} (${passed}/${steps.length} steps)`);
  },

  /** field <file|-> <key> — one top-level field of a JSON document (a mock's first line, /health). */
  field(argv) {
    const path = arg(argv, 0, "file");
    const text = path === "-" ? readFileSync(0, "utf8") : readFileSync(path, "utf8").split("\n")[0] ?? "";
    const value = (JSON.parse(text) as Json)[arg(argv, 1, "key")];
    check(value !== undefined, `no field ${argv[1]}`);
    console.log(String(value));
  },

  /** health-ready <heads> < /health — exit 0 only when ok and exactly the scenario's heads are ready. */
  "health-ready"(argv) {
    const h = readJson("-");
    const heads = Number(arg(argv, 0, "heads"));
    check(h["ok"] === true && h["heads"] === heads && h["readyHeads"] === heads && h["failedHeads"] === 0,
      `not ${heads} ready head(s): ${JSON.stringify({ ok: h["ok"], heads: h["heads"], readyHeads: h["readyHeads"], failedHeads: h["failedHeads"] })}`);
  },

  /** api-heads [keys-csv] < /api/heads — exactly the scenario's heads, each running. The default is
   *  the fresh machine's three; the upgrade scenario seeds a 0.3.2 user's five and names them. */
  "api-heads"(argv) {
    const d = readJson("-");
    const heads = d["heads"] ?? d;
    const rows = (Array.isArray(heads) ? heads : Object.values(obj(heads))).map(obj);
    console.log("heads:", JSON.stringify(rows.map((h) => [h["key"], h["running"], h["healthy"]])));
    const named = (argv[0] ?? "").trim();
    const wanted = named === ""
      ? ["claudex", "mockchat", "mockchat2"]
      : named.split(",").map((k) => k.trim()).filter((k) => k !== "").sort();
    const keys = rows.map((h) => str(h["key"])).sort();
    check(JSON.stringify(keys) === JSON.stringify(wanted), `heads are ${keys.join(",")}, wanted ${wanted.join(",")}`);
    check(rows.every((h) => h["running"]), "a head is not running");
  },

  /** head-contract <head> <model> <window> <rows id:window,…> <home> <recipe> <control-port> <mgmt-key-file>
   *
   *  head-catalog: every head's command starts Claude Code in gateway mode at the Splice gateway, in the
   *  head's own folder, on the head's own model as the gateway lists it. The launch writes no model list
   *  and no picker (no availableModels, model, enforceAvailableModels, tier slots or the options cache),
   *  and the head's own window (its pinned row's, the one its turns name to the gateway) is planted; the
   *  session holds the terminal's key,
   *  never the management key. The launch still packages the head (status line, /login command, its
   *  hook), and the status line reads the turn-key header file. What this prints lands in a receipt that CI
   *  uploads, so every line and every failure goes through clean(). */
  "head-contract"(argv) {
    const head = arg(argv, 0, "head");
    const model = arg(argv, 1, "model");
    const window = Number(arg(argv, 2, "window"));
    const home = arg(argv, 4, "home");
    const recipe = readJson(arg(argv, 5, "recipe"));
    const env = obj(recipe["env"]);
    const control = arg(argv, 6, "control-port");
    const mgmtFile = arg(argv, 7, "mgmt-key-file");
    const mgmtKey = readFileSync(mgmtFile, "utf8").trim();
    const terminalKey = readFileSync(join(dirname(mgmtFile), "terminal-key"), "utf8").trim();
    const headerFile = join(dirname(mgmtFile), "turn-auth-header");
    const turnKey = bearerIn(headerFile);
    check(turnKey !== "" && turnKey !== mgmtKey && turnKey !== terminalKey,
      "the header file must carry the turn key, not the management key or the terminal's");
    const clean = (text: string): string => [mgmtKey, terminalKey, turnKey]
      .reduce((t, key) => t.replaceAll(key, "[redacted]"), text)
      .replace(/Bearer\s+[^\s'"\\]+/g, "Bearer [redacted]");
    const cfg = join(home, `.claude-${head}`);
    check(env["CLAUDE_CONFIG_DIR"] === cfg, clean(`CLAUDE_CONFIG_DIR is ${String(env["CLAUDE_CONFIG_DIR"])}, not ${cfg}`));
    const settings = readJson(join(cfg, "settings.json"));
    const cache = (obj(readJson(join(cfg, ".claude.json")))["additionalModelOptionsCache"] ?? []) as unknown[];
    const statusline = str(obj(settings["statusLine"])["command"]);
    const hooks = (obj(settings["hooks"])["UserPromptSubmit"] ?? []) as unknown[];
    const hookCmds = hooks.flatMap((entry) => ((obj(entry)["hooks"] ?? []) as unknown[]).map((h) => str(obj(h)["command"])));
    const loginMd = join(cfg, "commands", "login.md");
    const pick = (keys: string[]) => Object.fromEntries(keys.map((k) => [k, env[k]]));
    console.log("recipe:", clean(JSON.stringify(pick(["ANTHROPIC_BASE_URL", "ANTHROPIC_MODEL", "CLAUDE_CODE_MAX_CONTEXT_TOKENS", "CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY", "CLAUDE_CONFIG_DIR"]))));
    console.log("picker:", clean(JSON.stringify({ model: settings["model"], availableModels: settings["availableModels"],
      enforceAvailableModels: settings["enforceAvailableModels"], rows: cache.length })));
    console.log("packaging:", clean(JSON.stringify({ statusLine: statusline,
      "login.md": existsSync(loginMd), UserPromptSubmit: hookCmds })));
    check(env["ANTHROPIC_BASE_URL"] === `http://127.0.0.1:${control}/door`,
      clean(`ANTHROPIC_BASE_URL is ${String(env["ANTHROPIC_BASE_URL"])}`));
    check(env["CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY"] === "1", "model discovery is not on");
    check(env["ANTHROPIC_MODEL"] === model, clean(`ANTHROPIC_MODEL is ${String(env["ANTHROPIC_MODEL"])}`));
    check(env["CLAUDE_CODE_MAX_CONTEXT_TOKENS"] === String(window), clean(`CLAUDE_CODE_MAX_CONTEXT_TOKENS is ${String(env["CLAUDE_CODE_MAX_CONTEXT_TOKENS"])}`));
    check(env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"] === String(window), clean(`CLAUDE_CODE_AUTO_COMPACT_WINDOW is ${String(env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"])}`));
    check(env["ANTHROPIC_AUTH_TOKEN"] === terminalKey, "the session does not hold the terminal's key");
    check(terminalKey !== mgmtKey && !JSON.stringify(env).includes(mgmtKey), "the session env holds the management key");
    check(strings(recipe["unset"]).includes("ANTHROPIC_API_KEY"), "an outer ANTHROPIC_API_KEY is not scrubbed");
    check(settings["model"] === undefined && settings["availableModels"] === undefined &&
      settings["enforceAvailableModels"] === undefined, clean(`a model list is in settings.json: ${JSON.stringify(settings["availableModels"])}`));
    check(cache.length === 0, `a picker cache is in .claude.json: ${cache.length} row(s)`);
    const slots = Object.keys(env).sort().filter((k) => /^ANTHROPIC_DEFAULT_(OPUS|SONNET|HAIKU|FABLE)_MODEL$/.test(k));
    check(slots.length === 0, `the launch plants tier slots: ${JSON.stringify(slots)}`);
    check(clean(statusline) === statusline, "a key is inline in the status line command");
    const words = splitWords(statusline);
    check(JSON.stringify(words) === JSON.stringify(["curl", "-sS", "-H", `@${headerFile}`, "--data-binary", "@-",
      `http://127.0.0.1:${control}/statusline/${head}`]),
      `status line must post to this head with ${headerFile}: ${JSON.stringify(words)}`);
    check(mode(headerFile) === 0o600, "header file is owner-only");
    check(!JSON.stringify(settings).includes(turnKey) && !JSON.stringify(settings).includes(mgmtKey), "a key is written into settings.json");
    const helper = str(settings["apiKeyHelper"]);
    if (helper !== "") check(helperPrints(helper) === turnKey, clean(`the key helper must print the turn key from ${headerFile}: ${helper}`));
    check(existsSync(loginMd), "no in-session /login command materialized");
    check(hookCmds.some((c) => c.includes("splice-login-hook")), clean(`no /login hook on UserPromptSubmit: ${JSON.stringify(hookCmds)}`));
  },

  /** recipe-plants-mgmt <recipe> <mgmt-key-file> — the old release plants the management key. */
  "recipe-plants-mgmt"(argv) {
    const r = readJson(arg(argv, 0, "recipe"));
    const env = obj(r["env"]);
    const key = readFileSync(arg(argv, 1, "mgmt-key-file"), "utf8").trim();
    const argv0 = strings(r["argv"])[0] ?? "?";
    console.log("recipe env keys:", JSON.stringify(Object.keys(env).sort()), "unset:", JSON.stringify(strings(r["unset"])), "argv[0]:", argv0);
    check(strings(r["argv"]).length > 0, "empty argv");
    check(env["ANTHROPIC_AUTH_TOKEN"] === key, "the old release is expected to plant the management key");
    console.log("ANTHROPIC_AUTH_TOKEN is the management key (compared, not printed)");
  },

  /** replay <recipe> <expected> — run a kept launch recipe exactly as the shim would exec it: the
   *  env of a Claude Code process that was started before the upgrade, asking for its next turn. */
  replay(argv) {
    const r = readJson(arg(argv, 0, "recipe"));
    const expected = arg(argv, 1, "expected");
    const unset = new Set(strings(r["unset"]));
    const env: Record<string, string> = {};
    for (const [k, v] of Object.entries(process.env)) if (v !== undefined && !unset.has(k)) env[k] = v;
    for (const [k, v] of Object.entries(obj(r["env"]))) env[k] = str(v);
    Object.assign(env, { DISABLE_AUTOUPDATER: "1", DISABLE_TELEMETRY: "1", DISABLE_ERROR_REPORTING: "1",
      CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1" });
    const proc = Bun.spawnSync(["timeout", "120", ...strings(r["argv"])], { env, stdin: "ignore", stdout: "pipe", stderr: "pipe" });
    const out = proc.stdout.toString() + proc.stderr.toString();
    console.log(out.slice(-1500));
    check(proc.exitCode === 0, `the replayed turn exited ${proc.exitCode}`);
    check(out.includes(expected), `the replayed turn did not complete (no '${expected}')`);
  },

  /** turn-key-placement <recipe> <settings.json> <state-dir> — after a relaunch the session holds the
   *  terminal's key, never the management key or a turn key, and settings.json carries no model list;
   *  the status line reads <state>/turn-auth-header, which is 0600 and carries a turn key, not the
   *  management key. */
  "turn-key-placement"(argv) {
    const recipe = readJson(arg(argv, 0, "recipe"));
    const env = obj(recipe["env"]);
    const settingsText = readFileSync(arg(argv, 1, "settings"), "utf8");
    const state = arg(argv, 2, "state-dir");
    const mgmt = readFileSync(join(state, "mgmt-key"), "utf8").trim();
    const terminal = readFileSync(join(state, "terminal-key"), "utf8").trim();
    const settings = obj(JSON.parse(settingsText) as Json);
    const statusline = str(obj(settings["statusLine"])["command"]);
    const helper = str(settings["apiKeyHelper"]);
    const header = join(state, "turn-auth-header");
    const turn = existsSync(header) ? bearerIn(header) : "";
    console.log("session env holds:", env["ANTHROPIC_AUTH_TOKEN"] === terminal ? "the terminal's key" : "no key");
    console.log("header file:", header, existsSync(header) ? `0${mode(header).toString(8)}` : "missing",
      turn === "" ? "with no bearer" : turn === mgmt ? "carrying THE MANAGEMENT KEY" : "carrying a turn key");
    check(env["ANTHROPIC_AUTH_TOKEN"] === terminal, "the relaunched session does not hold the terminal's key");
    check(strings(recipe["unset"]).includes("ANTHROPIC_API_KEY"), "the relaunch keeps an outer ANTHROPIC_API_KEY");
    check(turn !== "" && turn !== mgmt && turn !== terminal, "turn-auth-header does not carry a turn key");
    check(!JSON.stringify(env).includes(mgmt) && !JSON.stringify(env).includes(turn), "a key is somewhere in the session env");
    check(!settingsText.includes(mgmt) && !settingsText.includes(turn), "a key is written into settings.json");
    check(settings["availableModels"] === undefined && settings["model"] === undefined,
      "a model list is written into settings.json");
    check(!statusline.includes(mgmt) && !statusline.includes(turn), "a key is in the status line argv");
    check(splitWords(statusline)[3] === `@${header}`, `the status line does not read ${header}: ${statusline}`);
    if (helper !== "") check(helperPrints(helper) === turn, `the key helper does not print the turn key from ${header}: ${helper}`);
    check(mode(header) === 0o600, "turn-auth-header is not 0600");
  },

  /** subs-seen <log> <skip-lines> <path> <field=value>... — the vendor mock (mock_subs.ts) answered one
   *  request for <path> with 200 that carried every named label, in the lines written AFTER <skip-lines>.
   *  The skip is what makes a post-upgrade claim a post-upgrade claim: the same line from the 0.3.2
   *  phase is already in the file, so the step records the count before the upgrade and passes it here. */
  "subs-seen"(argv) {
    const lines = readFileSync(arg(argv, 0, "log"), "utf8").split("\n").filter((l) => l.trim() !== "");
    const skip = Number(arg(argv, 1, "skip-lines"));
    const path = arg(argv, 2, "path");
    arg(argv, 3, "field=value");
    const labels = argv.slice(3).map((label) => label.split("=", 2) as [string, string]);
    const after = lines.slice(skip).map((l) => JSON.parse(l) as Json);
    const forPath = after.filter((r) => str(r["path"]) === path);
    console.log(`${after.length} request(s) after the upgrade, ${forPath.length} to ${path}:`);
    forPath.forEach((r) => console.log(" ", JSON.stringify(r)));
    check(forPath.length > 0, `the vendor mock served no ${path} after the upgrade`);
    check(
      forPath.some((r) => r["status"] === 200 && labels.every(([field, value]) => String(r[field]) === value)),
      `no ${path} answered 200 after the upgrade carried ${argv.slice(3).join(" ")}`,
    );
  },

  /** usage-head < /api/usage <head> <min-entries> <five-hour-used-pct> — the daemon reports <head>
   *  with at least <min-entries> usage entries (one-minute buckets, so two turns in one minute are one
   *  entry) and a five-hour window at <five-hour-used-pct>, with an optional `record:`/`above:` token check. WHICH
   *  reading that is, is decided by WHEN the step runs: the upgrade rehearsal asks before its first
   *  post-upgrade turn on the head, when the only reading in existence is the one the old release's
   *  turns left on disk, and then moves the vendor's utilization before asking again. */
  "usage-head"(argv) {
    // ONE read of stdin: a pipe cannot be read twice, and the second read would see an empty document.
    const payload = readJson("-");
    const rows: unknown[] = Array.isArray(payload["heads"]) ? payload["heads"] : [];
    console.log("usage rows:", JSON.stringify(rows.map((r) => obj(r)["key"])));
    const head = arg(argv, 0, "head");
    const minEntries = Number(arg(argv, 1, "min-entries"));
    const wantPct = Number(arg(argv, 2, "five-hour-used-pct"));
    const row = rows.map(obj).find((r) => str(r["key"]) === head);
    check(row !== undefined, `/api/usage does not list ${head}`);
    const usage = obj(row["usage"]);
    const quota = obj(usage["quota"]);
    const fiveHour = obj(quota["five_hour"]);
    console.log(`${head}: usage=${JSON.stringify(usage["entries"])} five_hour=${JSON.stringify(fiveHour)}`);
    check(Number(usage["entries"]) >= minEntries, `${head} reports ${usage["entries"]} usage entries`);
    // Optional 4th argument, `record:<file>` or `above:<file>`: the head's output tokens over the window. A turn
    // adds its output tokens whatever minute bucket it lands in, so a step that records the figure before the
    // candidate's turn and asks for more after it proves the candidate wrote its own turn, which a count of
    // one-minute buckets cannot.
    const tokens = Number(usage["output_tokens_5h"]);
    const mode = argv[3] ?? "";
    if (mode.startsWith("record:")) writeFileSync(mode.slice("record:".length), String(tokens));
    if (mode.startsWith("above:")) {
      const before = Number(readFileSync(mode.slice("above:".length), "utf8"));
      check(tokens > before, `${head}'s output tokens over the window are ${tokens}, not above the ${before} read before the turn`);
    }
    check(
      Number(fiveHour["used_pct"]) === wantPct,
      `${head}'s five-hour window reads ${fiveHour["used_pct"]}%, wanted ${wantPct}%`,
    );
  },

  /** perf-rows <file> <min> — the per-turn telemetry JSONL holds at least <min> rows, and the first
   *  one's keys are printed (a row is a turn the old release measured). */
  "perf-rows"(argv) {
    const path = arg(argv, 0, "file");
    const min = Number(arg(argv, 1, "min"));
    check(existsSync(path), `no perf rows at ${path}`);
    const lines = readFileSync(path, "utf8").split("\n").filter((l) => l.trim() !== "");
    const first = lines[0] === undefined ? {} : (JSON.parse(lines[0]) as Json);
    console.log(`${path}: ${lines.length} row(s); first row keys ${JSON.stringify(Object.keys(first).sort())}`);
    check(lines.length >= min, `${path} holds ${lines.length} rows, wanted ${min}`);
  },

  /** perf-served < /api/perf/summary <head> record:<file>|floor:<file> — how many turns the daemon serves for <head>:
   *  kept in <file>, or at least the number kept there. */
  "perf-served"(argv) {
    const head = arg(argv, 0, "head");
    const heads = readJson("-")["heads"];
    const row = (Array.isArray(heads) ? heads : []).map(obj).find((h) => h["key"] === head);
    check(row !== undefined, `/api/perf/summary does not list ${head}`);
    const count = Number(row["count"]);
    console.log(`the daemon serves ${count} ${head} turn(s)`);
    check(count > 0, `the daemon serves no ${head} turn`);
    const [mode, file] = arg(argv, 1, "record:|floor:").split(/:(.*)/s) as [string, string];
    if (mode === "record") return writeFileSync(file, String(count));
    const floor = Number(readFileSync(file, "utf8"));
    check(count >= floor, `the daemon serves ${count} ${head} turn(s), fewer than the ${floor} served before`);
  },

  /** code-mode-carried <legacy-file> <dir> <key> — the single file every pre-V4-340 daemon kept the
   *  whole head in is gone, and <key>'s records are in their own file in <dir>. */
  "code-mode-carried"(argv) {
    const legacy = arg(argv, 0, "legacy-file");
    const dir = arg(argv, 1, "dir");
    const key = arg(argv, 2, "key");
    check(existsSync(dir), `no code-mode directory at ${dir}`);
    const names = readdirSync(dir).sort();
    console.log(`${dir}: ${JSON.stringify(names)}; legacy ${legacy} ${existsSync(legacy) ? "STILL THERE" : "gone"}`);
    check(names.length > 0, `${dir} holds no conversation file`);
    const carried = names.filter((n) => readFileSync(join(dir, n), "utf8").includes(key));
    console.log(`files naming the 0.3.2 conversation: ${JSON.stringify(carried)}`);
    check(carried.length > 0, `no file in ${dir} holds the 0.3.2 conversation ${key}`);
    check(!existsSync(legacy), `the legacy whole-head file ${legacy} was not removed after the carry`);
  },

  /** appended <before> <after> — the resumed transcript begins with the pre-upgrade bytes and grew. */
  appended(argv) {
    const pre = readFileSync(arg(argv, 0, "before"));
    const now = readFileSync(arg(argv, 1, "after"));
    console.log(`transcript ${pre.length} -> ${now.length} bytes`);
    check(now.subarray(0, pre.length).equals(pre), "the resumed transcript does not begin with the pre-upgrade bytes");
    check(now.length > pre.length, "the resume appended nothing to the pre-upgrade session");
  },
};

if (import.meta.main) await runVerb("lib.ts", verbs);
