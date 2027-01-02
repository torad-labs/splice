// The scenario matrix, as data: what kinds of Splice install exist, what can be true of one when it is upgraded,
// and what every row of the proof must show. A row is one value on each axis; what the person must see and what
// must still work follow from those values, so a row never states less than its shape demands.
//
// Adding an install shape is adding a value here and rows in rows.ts. `problemsOf` says why a combination cannot
// exist, and `uncovered` says which pairs of values no row has together yet.

export const RELEASES = ["v0.3.2", "v0.6.4", "v0.7.3", "v0.8.1", "v0.9.0", "main"] as const;
export type Release = (typeof RELEASES)[number];

/** One thing a row must show. `id` is the assertion in the receipt that carries its verdict. */
export interface Claim {
  readonly id: string;
  readonly claim: string;
}

interface Value {
  /** What this value is, in the words of the person who has it. */
  readonly is: string;
  /** What the person must be shown by the upgrade when this is true of their install. */
  readonly sees?: readonly Claim[];
  /** What must still work afterwards. */
  readonly works?: readonly Claim[];
  /** The upgrade must leave the machine on the version it had, working, and say why. */
  readonly staysOld?: true;
}

interface Shape extends Value {
  /** The first release of RELEASES in which a person could have this. */
  readonly since: Release;
  /** The machines the row needs. The first is the one whose upgrade the row is about. */
  readonly machines: readonly string[];
  /** The install has head tables. */
  readonly heads?: true;
  /** The install has Claude (Splice) for Desktop, which only macOS rows can run. */
  readonly desktop?: true;
  /** The shape was last made by this release; a later row reaches it by upgrading from there first. */
  readonly madeBy?: Release;
}

const c = (id: string, claim: string): Claim => ({ id, claim });

const HEAD_CLAIMS = {
  sees: [c("sees-head-commands", "Each head command that was removed is listed with the `claude-splice` line that replaces it")],
  works: [
    c("head-settings-moved", "Each head's settings are its provider's now: the tiers' models, context window, system prompt, rates and overrides answer a turn as before"),
    c("old-names-resolve", "Every model name a head gave still resolves, through `[gateway.selector_aliases]`"),
    c("head-sessions-resume", "A session made under a head's own folder is in the person's Claude folder and resumes under `claude-splice`"),
  ],
} as const;

const HOST_CLAIMS = {
  sees: [
    c("sees-gateway-on", "Told that gateway mode is on at the address and port share used, and how many providers it serves"),
    c("sees-served-machines", "Told which machines it had served, and that each is given a key by itself for 30 days"),
  ],
  works: [
    c("gateway-same-address", "The gateway answers on the address and port share used, with every provider share served"),
    c("no-key-no-entry", "A request with no key is a 401, from the other machine and from a third"),
    c("old-client-told", "A machine still on the old version is answered in the conversation with a message that says to run `splice upgrade` there, and is served nothing else"),
  ],
} as const;

const CLIENT_CLAIMS = {
  sees: [c("sees-joined", "Told that it joined the gateway it had used and holds a device key, with nothing to type")],
  works: [
    c("turn-through-host", "A turn runs through the other machine's gateway under the model name it had"),
    c("old-tables-only", "Only the old tables are gone from splice.toml; nothing else in it was dropped"),
    c("sessions-both-ways", "Each machine lists the other's sessions, and a message sent each way arrives exactly once"),
  ],
} as const;

export const SHAPES = {
  "heads": {
    is: "Heads only (`claudex`, `claude-grok`, a custom head)",
    since: "v0.3.2", machines: ["solo"], heads: true, ...HEAD_CLAIMS,
  },
  "gateway": {
    is: "A gateway already, with no heads",
    since: "v0.7.3", machines: ["solo"],
    sees: [c("sees-nothing-to-move", "Told that nothing needed moving")],
  },
  "heads-door-commands": {
    is: "Heads and `[door.commands]` together",
    since: "v0.7.3", machines: ["solo"], heads: true,
    sees: [...HEAD_CLAIMS.sees, c("sees-door-commands", "Each `[door.commands]` command that was removed is listed, and its provider is said to be kept")],
    works: [...HEAD_CLAIMS.works, c("door-command-providers-kept", "The provider behind each removed command still answers a turn")],
  },
  "share-host": {
    is: "Share mode, the machine with the logins",
    since: "v0.6.4", machines: ["host", "old-client", "stranger"], ...HOST_CLAIMS,
  },
  "share-client-remote": {
    is: "Share mode, the other machine, by `[remote.*]`",
    since: "v0.6.4", machines: ["client", "host"], madeBy: "v0.6.4", ...CLIENT_CLAIMS,
  },
  "share-client-provider": {
    is: "Share mode, the other machine, by a provider pointed at a door",
    since: "v0.7.3", machines: ["client", "host"], ...CLIENT_CLAIMS,
  },
  "share-client-logins": {
    is: "Share mode, the other machine, which also keeps copied provider logins",
    since: "v0.7.3", machines: ["client", "host"],
    sees: [...CLIENT_CLAIMS.sees, c("sees-redundant-logins", "Told which local logins the gateway now makes redundant")],
    works: [...CLIENT_CLAIMS.works, c("local-logins-keep-plain-name", "The local logins stay local providers, and where the gateway serves the same model the local one keeps the plain name")],
  },
  "share-both": {
    is: "Two machines sharing each other",
    since: "v0.8.1", machines: ["client", "host"],
    sees: [...HOST_CLAIMS.sees, ...CLIENT_CLAIMS.sees],
    works: [...HOST_CLAIMS.works, ...CLIENT_CLAIMS.works],
  },
  "team-server": {
    is: "Server mode: a team server with members",
    since: "v0.6.4", machines: ["solo", "member"],
    sees: [c("sees-server-renamed", "Told that `[server]` became `[gateway]` key for key, and that keys, people, teams, budgets and the ledger were not touched")],
    works: [
      c("team-undisturbed", "Every member key still works, the ledger reads as one continuous record, and the metrics keep their names"),
      c("no-key-no-entry", "A request with no key is a 401, from the other machine and from a third"),
    ],
  },
  "team-laptop": {
    is: "A team member's laptop, linked to a team server",
    since: "v0.6.4", machines: ["client", "host"],
    sees: [c("sees-links-repointed", "Told that its links point at the renamed routes, with the key it already holds")],
    works: [c("member-link-works", "Each linked command's models answer a turn through the team's gateway with the key the laptop already held")],
  },
  "claude-on-door": {
    is: "Plain `claude` put on the door (`splice claude door`)",
    since: "v0.6.4", machines: ["solo"],
    sees: [c("sees-claude-address", "Told that the address in the Claude settings Splice wrote was rewritten")],
    works: [c("plain-claude-runs", "Plain `claude` still runs on the gateway and answers a turn, and settings Splice did not write are byte for byte what they were")],
  },
  "desktop-local": {
    is: "Claude (Splice) for Desktop on this machine's gateway",
    since: "v0.6.4", machines: ["solo"], desktop: true,
    sees: [c("sees-desktop-republished", "Told that Claude (Splice)'s configuration was written again, and that Desktop reads it when it starts")],
    works: [c("desktop-lists-models", "Claude (Splice) lists the gateway's models the next time it starts, and a Code session in it answers a turn")],
  },
  "desktop-remote": {
    is: "Claude (Splice) for Desktop on another machine's door",
    since: "v0.8.1", machines: ["client", "host"], desktop: true,
    sees: [...CLIENT_CLAIMS.sees, c("sees-desktop-republished", "Told that Claude (Splice)'s configuration was written again, and that Desktop reads it when it starts")],
    works: [...CLIENT_CLAIMS.works, c("desktop-lists-models", "Claude (Splice) lists the gateway's models the next time it starts, and a Code session in it answers a turn")],
  },
} as const satisfies Record<string, Shape>;
export type ShapeId = keyof typeof SHAPES;

export const PLATFORMS = {
  "linux": {
    is: "Linux with a systemd user service",
    works: [c("unit-serves", "The systemd user service runs the build under test, and comes back after a reboot")],
  },
  "linux-socket": {
    is: "Linux with a systemd user service and socket activation",
    works: [c("socket-activation-kept", "The socket unit still hands its sockets over: the first request after a reboot starts the build under test")],
  },
  "linux-bare": {
    is: "Linux with no service manager",
    works: [c("bare-daemon-starts", "With no service manager, the daemon the launcher starts is the build under test")],
  },
  "linux-container": {
    is: "A Linux container handing sockets over (the team compose setup)",
    works: [c("container-sockets-kept", "The container hands its sockets over across the upgrade, and no connection is refused while it does")],
  },
  "macos": {
    is: "macOS on Apple silicon",
    works: [c("launch-agent-serves", "The launch agent runs the build under test after a restart of the Mac, and the launcher in Applications opens it")],
  },
} as const satisfies Record<string, Value>;
export type PlatformId = keyof typeof PLATFORMS;

export const ROOTS = {
  "home": { is: "State under `~/.splice`" },
  "legacy": {
    is: "The pre-0.4 state root, `~/.claude-codex`",
    works: [c("legacy-root-in-place", "The pre-0.4 state root is read where it is: nothing moves to `~/.splice`, and the folders that were renamed are renamed there")],
  },
  "env": {
    is: "`SPLICE_STATE_DIR` set",
    works: [c("state-dir-honoured", "Everything is read and written under `SPLICE_STATE_DIR`, and nothing appears under `~/.splice`")],
  },
} as const satisfies Record<string, Value>;
export type RootId = keyof typeof ROOTS;

export const CONFIGS = {
  "plain": { is: "A splice.toml as the commands wrote it" },
  "comments": {
    is: "Comments and an odd layout",
    works: [c("comments-kept", "Comments and layout outside the tables that moved are byte for byte what they were")],
  },
  "unknown-keys": {
    is: "Keys Splice does not know",
    sees: [c("sees-unknown-keys", "Each key the upgrade does not know is named, and said to be left where it was")],
    works: [c("unknown-keys-kept", "Keys the upgrade does not know are where they were, with the values they had")],
  },
  "finding": {
    is: "A finding already present before the upgrade",
    sees: [c("sees-finding-again", "The finding that was there before is said again, in the words `splice check-config` used for it")],
    works: [c("finding-not-repaired", "Nothing repaired the finding silently: the lines it is about are what they were")],
  },
  "rich-head": {
    is: "A head with its own folder, isolated items, system prompt, rates and overrides",
    works: [c("rich-head-moved", "The head's folder, isolated items, system prompt, rates and overrides each moved, and a turn shows each one applied")],
  },
  "retired-heads": {
    is: "Heads already retired, with their backups",
    works: [c("retired-not-moved-twice", "A head that was already retired is not moved again, and its backups are where they were")],
  },
  "colliding-selectors": {
    is: "Two heads whose model names would collide",
    sees: [c("sees-collision", "Both heads are named, with the model name each one keeps")],
    works: [c("colliding-names-resolve", "Each head's old model names still reach the provider that head had")],
  },
  "read-only": {
    is: "A splice.toml that cannot be written",
    staysOld: true,
    sees: [c("sees-read-only", "Told that splice.toml cannot be written and that nothing was changed")],
  },
} as const satisfies Record<string, Value>;
export type ConfigId = keyof typeof CONFIGS;

export const RUNNING = {
  "nothing": { is: "Nothing running but the daemon" },
  "turn": {
    is: "A turn in flight",
    works: [c("turn-in-flight-answered", "The turn in flight when the upgrade started is answered in full, once")],
  },
  "idle-session": {
    is: "A session left open and idle",
    works: [c("running-session-survives", "A turn sent after the upgrade, from a session launched before it, is answered")],
  },
  "compaction": {
    is: "A compaction in flight",
    works: [c("compaction-survives", "The compaction finishes or the session says it stopped, and the session's next turn is answered with its transcript whole")],
  },
  "peers-unread": {
    is: "Peers with unread messages",
    works: [c("peers-delivered-once", "Every peer message that was unread arrives exactly once after the upgrade")],
  },
  "stopped": {
    is: "The daemon stopped",
    works: [c("stopped-daemon-upgrades", "With the daemon stopped the upgrade still finishes, and the next start serves the build under test")],
  },
  "frozen": {
    is: "The daemon frozen: running, and answering nothing",
    sees: [c("sees-frozen", "Told that the daemon was not answering and was replaced")],
    works: [c("frozen-daemon-replaced", "The frozen daemon is replaced inside the upgrade's deadline, and the new one answers")],
  },
} as const satisfies Record<string, Value>;
export type RunningId = keyof typeof RUNNING;

const SETTLES = (how: string): Claim =>
  c("accident-settles", `${how}, the next \`splice\` command finishes the migration or restores the snapshot, says which, and the machine is fully old and working or fully new and working`);

export const ORDERS = {
  "once": { is: "One machine, upgraded once" },
  "host-first": {
    is: "The machine with the logins upgrades first",
    sees: [c("sees-resume-list", "Every session that has to be resumed is listed with where it runs and the line that resumes it")],
    works: [
      c("resume-list-true", "Every session that needs resuming is in the report with its line, and none of them was resumed or written into"),
      c("old-client-told", "A machine still on the old version is answered in the conversation with a message that says to run `splice upgrade` there, and is served nothing else"),
    ],
  },
  "client-first": {
    is: "The other machine upgrades first",
    sees: [c("sees-waiting-for-host", "Told that it stays on the version it has because the machine it depends on still runs the old one")],
    works: [c("waits-then-upgrades", "It keeps working on the version it had, and upgrades by itself once the other machine has")],
  },
  "both-at-once": {
    is: "Both machines upgrade at the same moment",
    works: [c("both-settle", "Both machines end on the build under test, and a turn runs through the gateway")],
  },
  "killed": { is: "The upgrade is killed at each journaled step", works: [SETTLES("Killed at each journaled step")] },
  "power-cut": { is: "The power is cut at each journaled step", works: [SETTLES("With the power cut at each journaled step and the machine switched on again")] },
  "disk-full": {
    is: "The disk fills during the upgrade",
    staysOld: true,
    sees: [c("sees-disk-full", "Told that the disk is full, that the snapshot was restored, and that nothing was changed")],
  },
  "again": {
    is: "Upgraded, rolled back, upgraded again",
    works: [c("second-upgrade-same", "The second upgrade leaves the machine exactly as the first did")],
  },
} as const satisfies Record<string, Value>;
export type OrderId = keyof typeof ORDERS;

export const NETWORKS = {
  "none": { is: "No other machine" },
  "tailnet": {
    is: "Both machines on one owner's tailnet",
    works: [c("tailnet-key-untyped", "On one owner's tailnet the other machine is given its key with nothing typed on either")],
  },
  "lan-served": {
    is: "A plain-LAN machine the old daemon had served",
    works: [c("lan-served-keyed", "A LAN machine the old daemon had served is given a key by itself inside the 30 days, and is not after them")],
  },
  "lan-unserved": {
    is: "A plain-LAN machine the old daemon never served",
    sees: [c("sees-request-waiting", "Told that a machine is waiting for approval, with `splice gateway device approve`")],
    works: [c("lan-unserved-waits", "A LAN machine the old daemon never served has no key until the owner approves it, and works once approved")],
  },
  "host-unreachable": {
    is: "The machine with the logins cannot be reached during the other's upgrade",
    staysOld: true,
    sees: [c("sees-host-unreachable", "Told that the machine it depends on cannot be reached, and that it stays on the version it has")],
  },
  "address-changed": {
    is: "The machine with the logins has a new address",
    sees: [c("sees-address-changed", "Told that the address it used no longer answers, with the line that joins the new one")],
    works: [c("address-change-loses-nothing", "Nothing but the link is affected: local models, logins and sessions are as they were")],
  },
  "stranger": {
    is: "A third machine that is not the owner's asks too",
    works: [c("stranger-refused", "The third machine is never given a key: a 401 inside the 30 days and after them")],
  },
} as const satisfies Record<string, Value>;
export type NetworkId = keyof typeof NETWORKS;

const ASKED = c("sees-desktop-question", "Told that Claude (Splice) is open and how many Code sessions it has, and asked once whether to restart it now");

export const QUESTIONS = {
  "none": { is: "No Claude (Splice) for Desktop" },
  "yes": {
    is: "Claude (Splice) is open, and the person answers yes",
    sees: [ASKED],
    works: [c("desktop-restarted-on-yes", "On a yes the app is quit and reopened, and lists the gateway's models")],
  },
  "no": {
    is: "Claude (Splice) is open, and the person answers no",
    sees: [ASKED],
    works: [c("desktop-untouched", "The app is untouched, and the report and `splice doctor` say it is waiting for a restart")],
  },
  "nobody": {
    is: "Claude (Splice) is open and there is nobody to ask (auto-update, no terminal)",
    works: [
      c("desktop-not-asked", "No question is printed and nothing waits for an answer"),
      c("desktop-untouched", "The app is untouched, and the report and `splice doctor` say it is waiting for a restart"),
    ],
  },
  "closed": {
    is: "Claude (Splice) is not running",
    works: [c("desktop-not-asked", "No question is printed and nothing waits for an answer")],
  },
} as const satisfies Record<string, Value>;
export type QuestionId = keyof typeof QUESTIONS;

const NO_SIGN_IN = c("sees-no-claude-sign-in", "Nothing the upgrade printed, and nothing a turn printed after it, asks the person to sign in to Claude: no `/login`, no `splice login`, no link to open");
const ON_MACHINE_LOGIN = c("claude-on-machine-login", "A turn on one of Claude's own models is answered through `claude-splice` on the Claude login the machine already had, and still is once that login's token has run out; so is a Claude session from before the upgrade where the old release had answered one");
const LOGIN_INTACT = c("claude-code-login-intact", "Plain `claude`, outside Splice, still answers a turn on its own login: after the upgrade, after Splice has renewed the login it holds, and after a rollback");

/** Whether Claude Code itself is signed in on the machine. Installing or upgrading Splice never asks for that sign-in again. */
export const CLAUDE = {
  "none": { is: "Claude Code is not signed in on this machine" },
  "login": {
    is: "Claude Code is signed in, and no Claude account was added to Splice",
    sees: [NO_SIGN_IN],
    works: [ON_MACHINE_LOGIN, LOGIN_INTACT],
  },
  "login-and-account": {
    is: "Claude Code is signed in, and another Claude account was added to Splice",
    sees: [NO_SIGN_IN],
    works: [
      ON_MACHINE_LOGIN, LOGIN_INTACT,
      c("claude-accounts-pooled", "The Claude account added to Splice and the machine's own login are both in the pool, each listed once, and each answers a turn"),
    ],
  },
} as const satisfies Record<string, Value>;
export type ClaudeId = keyof typeof CLAUDE;

/** What every row must show when the upgrade is to go through. */
const MOVED: { readonly sees: readonly Claim[]; readonly works: readonly Claim[] } = {
  sees: [
    c("sees-activated", "Told which version was activated and that the daemon serves it"),
    c("sees-changes", "Every change the upgrade made is printed, with where the report is kept"),
  ],
  works: [
    c("upgraded", "The upgrade finishes, and the daemon and the command are the build under test"),
    c("config-valid", "`splice check-config` passes and `splice doctor` reports no failure"),
    c("models-kept", "Every model listed before is listed after under the same name, and answers a turn"),
    c("logins-kept", "Every login listed before is listed after, and no file that holds a key changed"),
    c("sessions-kept-bytes", "Every transcript is byte for byte what it was"),
    c("sessions-resume", "A session from before the upgrade resumes and is answered"),
    c("nothing-old-left", "No old table, no head command on PATH, no listener but loopback and the gateway's"),
    c("plan-and-report", "The new release's installer, run with `--check --json`, gave the plan and changed nothing, and `splice upgrade --report --json` lists exactly those changes"),
    c("rerun-no-change", "Running the upgrade again changes nothing"),
    c("rollback-exact", "`splice upgrade --rollback` puts the config back byte for byte, and the old version starts and answers a turn"),
    c("nothing-sent", "No provider was sent a turn by the install, the upgrade or the rollback: only by the person"),
    c("no-secret-leaks", "The keys seeded on the machines appear in nothing the person was shown and in no log"),
  ],
};

/** What every row must show when the right outcome is that the upgrade does not happen. */
const STAYED: typeof MOVED = {
  sees: [c("sees-why-not", "Told why the upgrade did not happen, and what to do about it")],
  works: [
    c("stays-old", "The machine goes on running the version it had, its splice.toml is byte for byte what it was, and a turn is answered"),
    ...MOVED.works.filter((claim) => ["models-kept", "logins-kept", "sessions-kept-bytes", "sessions-resume", "nothing-sent", "no-secret-leaks"].includes(claim.id)),
  ],
};

export interface Row {
  readonly from: Release;
  readonly platform: PlatformId;
  readonly root: RootId;
  readonly shape: ShapeId;
  readonly config: ConfigId;
  readonly running: RunningId;
  readonly order: OrderId;
  readonly network: NetworkId;
  readonly question: QuestionId;
  readonly claude: ClaudeId;
}

export const AXES = {
  from: RELEASES, platform: keysOf(PLATFORMS), root: keysOf(ROOTS), shape: keysOf(SHAPES), config: keysOf(CONFIGS),
  running: keysOf(RUNNING), order: keysOf(ORDERS), network: keysOf(NETWORKS), question: keysOf(QUESTIONS), claude: keysOf(CLAUDE),
} as const satisfies { readonly [K in keyof Row]: readonly Row[K][] };
export type Axis = keyof Row;

function keysOf<T extends object>(table: T): (keyof T & string)[] {
  return Object.keys(table) as (keyof T & string)[];
}

const shapeOf = (row: Pick<Row, "shape">): Shape => SHAPES[row.shape];
const since = (row: Pick<Row, "from">, release: Release): boolean => RELEASES.indexOf(row.from) >= RELEASES.indexOf(release);
/** Whether the row's shape has a second machine whose own upgrade, order and network matter. */
export const twoMachines = (row: Pick<Row, "shape">): boolean => shapeOf(row).machines[0] === "client";

/** Shapes a machine on `main` can still have: the removals on `main` take heads and per-command share first. */
const ON_MAIN: readonly ShapeId[] = ["gateway", "share-host", "share-client-provider", "team-server"];
/** What a team member's laptop depends on is a key it holds, so only the other machine's reachability varies. */
const LAPTOP_NETWORKS: readonly NetworkId[] = ["tailnet", "host-unreachable", "address-changed"];

/** Why these values cannot be true of one install together. Empty when they can. */
export function problemsOf(row: Partial<Row>): string[] {
  const problems: string[] = [];
  const no = (when: boolean | undefined, why: string) => {
    if (when) problems.push(why);
  };
  const { from, platform, root, shape, config, running, order, network, question, claude } = row;
  const kind = shape === undefined ? undefined : SHAPES[shape] as Shape;
  const two = shape === undefined ? undefined : twoMachines({ shape });
  if (from && kind) no(!since({ from }, kind.since), `${shape} did not exist in ${from}`);
  if (from && shape) no(from === "main" && !ON_MAIN.includes(shape), `${shape} is not a shape an install on main has`);
  // SPLICE_STATE_DIR and ~/.splice both came with 0.4.0.
  if (from && root) no(from === "v0.3.2" && root !== "legacy", "0.3.2 kept its state under ~/.claude-codex and nowhere else");
  if (kind && platform) {
    no(Boolean(kind.desktop) && platform !== "macos", "Claude (Splice) for Desktop rows run on macOS");
    no(platform === "linux-container" && shape !== "team-server", "the container setup is the team server's");
  }
  if (kind && question) {
    no(Boolean(kind.desktop) && question === "none", "a Desktop shape says what happens with the question");
    no(!kind.desktop && question !== "none", "the question is only asked where Claude (Splice) for Desktop is set up");
  }
  if (two !== undefined && order) {
    no(two && order === "once", "a two-machine row says which machine upgrades first");
    no(!two && ["host-first", "client-first", "both-at-once"].includes(order), "an order between machines needs two machines that both upgrade");
  }
  if (two !== undefined && network) {
    no(two && network === "none", "a two-machine row says what network joins them");
    no(!two && network !== "none", "one machine has no network between machines");
  }
  if (shape && network) no(shape === "team-laptop" && !LAPTOP_NETWORKS.includes(network) && network !== "none", "a team laptop holds a member key; no device key is issued to it");
  if (kind && config) no(!kind.heads && ["rich-head", "retired-heads", "colliding-selectors"].includes(config), `${config} needs an install with heads`);
  if (from && config) no(config === "retired-heads" && !since({ from }, "v0.7.3"), "heads could not be retired before 0.7");
  if (from && claude) no(claude === "login-and-account" && from === "v0.3.2", "0.3.2 held no Claude account of its own: a head forwarded the session's login");
  if (from && running) no(running === "peers-unread" && !since({ from }, "v0.8.1"), "peers between sessions are read from 0.8 on");
  // One reason at a time for an upgrade that must not happen, and no accident laid over one.
  const stays = [config && CONFIGS[config], order && ORDERS[order], network && NETWORKS[network]].filter((value) => value && "staysOld" in value);
  no(stays.length > 1, "two reasons for the upgrade not to happen in one row");
  if (order && (config || network)) {
    no(stays.length > 0 && ["killed", "power-cut", "again"].includes(order), "an accident during an upgrade that must not happen");
  }
  if (order && network) {
    no(network === "host-unreachable" && ["client-first", "both-at-once"].includes(order), "the other machine must be reachable to upgrade before or with this one");
  }
  return problems;
}

/** What a row has when nothing is said: one machine once, or two on a tailnet with the host first, and Claude Code not signed in. */
export function rowOf(given: Pick<Row, "from" | "shape"> & Partial<Row>): Row {
  const two = twoMachines(given);
  const desktop = Boolean(shapeOf(given).desktop);
  return {
    platform: desktop ? "macos" : "linux", root: given.from === "v0.3.2" ? "legacy" : "home", config: "plain", running: "nothing",
    order: two ? "host-first" : "once", network: two ? "tailnet" : "none", question: desktop ? "closed" : "none", claude: "none",
    ...given,
  };
}

/** A row's name: its platform, release and shape, then every value that is not what `rowOf` would give. */
export function idOf(row: Row): string {
  const plain = rowOf({ from: row.from, shape: row.shape });
  const extra = (["root", "config", "running", "order", "network", "question", "claude"] as const)
    .filter((axis) => row[axis] !== plain[axis]).map((axis) => row[axis]);
  return [row.platform, row.from.replace(/^v/, ""), row.shape, ...extra].join("-");
}

/** The releases an install went through to be this row, oldest first, ending with the one it is upgraded from. */
export function historyOf(row: Row): Release[] {
  const began: Release[] = [];
  if (row.root === "legacy") began.push("v0.3.2");
  const madeBy = shapeOf(row).madeBy;
  if (madeBy) began.push(madeBy);
  return RELEASES.filter((release) => release === row.from || (began.includes(release) && !since({ from: release }, row.from)));
}

/** Whether the right outcome for this row is that the upgrade does not happen. */
export function staysOld(row: Row): boolean {
  return [CONFIGS[row.config], ORDERS[row.order], NETWORKS[row.network]].some((value) => "staysOld" in value);
}

function gathered(row: Row, part: "sees" | "works"): Claim[] {
  const values: Value[] = [
    SHAPES[row.shape], PLATFORMS[row.platform], ROOTS[row.root], CONFIGS[row.config], RUNNING[row.running],
    ORDERS[row.order], NETWORKS[row.network], QUESTIONS[row.question], CLAUDE[row.claude],
  ];
  const base = staysOld(row) ? STAYED : MOVED;
  const all = [...base[part], ...values.flatMap((value) => value[part] ?? [])];
  // A machine that must stay as it was has nothing of the move to show: only what says why, and what still works.
  const kept = staysOld(row) ? all.filter((claim) => base[part].includes(claim) || values.some((value) => value.staysOld && value[part]?.includes(claim))) : all;
  return kept.filter((claim, at) => kept.findIndex((other) => other.id === claim.id) === at);
}

/** What the person must be shown by the upgrade in this row. */
export const seesOf = (row: Row): Claim[] => gathered(row, "sees");
/** What must still work after it. */
export const worksOf = (row: Row): Claim[] => gathered(row, "works");

export interface Pair {
  readonly a: string;
  readonly b: string;
}

/**
 * Every pair of values, from two different axes, that one install can have together and that no row in `rows` has.
 * The matrix covers the axes pairwise when this is empty.
 */
export function uncovered(rows: readonly Row[]): Pair[] {
  const axes = Object.keys(AXES) as Axis[];
  const seen = new Set<string>();
  for (const row of rows) {
    for (const first of axes) for (const second of axes) if (first < second) seen.add(`${first}=${row[first]} ${second}=${row[second]}`);
  }
  const missing: Pair[] = [];
  for (const first of axes) {
    for (const second of axes) {
      if (!(first < second)) continue;
      for (const a of AXES[first]) {
        for (const b of AXES[second]) {
          if (seen.has(`${first}=${a} ${second}=${b}`)) continue;
          if (completes({ [first]: a, [second]: b })) missing.push({ a: `${first}=${a}`, b: `${second}=${b}` });
        }
      }
    }
  }
  return missing;
}

/** Whether some whole row has these values: a pair no row can have is not a hole in the matrix. */
export function completes(part: Partial<Row>, axes: readonly Axis[] = Object.keys(AXES) as Axis[]): boolean {
  if (problemsOf(part).length > 0) return false;
  const next = axes.find((axis) => part[axis] === undefined);
  if (next === undefined) return true;
  return (AXES[next] as readonly string[]).some((value) => completes({ ...part, [next]: value }, axes));
}
