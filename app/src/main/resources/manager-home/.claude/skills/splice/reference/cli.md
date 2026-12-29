Last read: 2026-11-10 against splice 0.4.0 on main, for the verb table, `sessions`, `doctor`, `install`, `uninstall`,
`rotate-key`, `share`, `remote`, `peer`, `mcp` and `console`'s grammar; the other sections were last read 2026-10-15,
when 0.4.0 was still the feat/v0.4.0 branch (merged to main 2026-10-31). `CommandParser.kt` is the verb table.

# The splice command line

Every `splice` verb, what it does, and what you may do with it. `splice <verb> --help` prints that verb's
usage and runs nothing (V4-309: help never reaches the verb). A verb you mistype prints the usage list and
exits 2.

Source: `app/src/main/kotlin/splice/app/cli/CommandParser.kt` (the verb table), `Cli.kt` (usage, exit 2),
`Command.kt` (what each verb calls), `app/src/main/kotlin/splice/app/Main.kt` (`daemon`, `start`).

## Read this first

- The CLI reads the management key itself when a verb needs the daemon. You never see it, pass it, or type it.
- You may run, without asking, the seven verbs in your CLAUDE.md: `status`, `logs`, `sessions`, `doctor`,
  `check-config`, `models`, `version`. Run `logs` with `--tail N`, never `--follow` (it never exits and blocks
  your pane).
- `splice console <action>` drives the console the person has open (section "console" below). Looking,
  reading, highlighting, scrolling and moving between pages are free. A tap, fill, select or key press that
  deletes, signs out, restarts, spends money, changes a setting or touches a running session needs the yes
  the same act would need anywhere else.
- Every other verb needs the person's yes first, and some you never run yourself (last section).
- A verb that handles a secret (`login`, `key`, `add`, `setup`) is run by the person in their own terminal.
  You give them the exact command and wait.
- Your own turns go through a splice head if the person picked one. `restart` and `upgrade` cut your turn too.
- Run `restart` and `upgrade` in the background (after the yes), and never `logs --follow`. Read nothing in the state
  folder directly: `status`, `doctor` and `logs` read it for you.

## The verb table

Columns. Daemon: whether the verb needs the daemon up (`no` means it works with the daemon stopped).
Key: whether the CLI uses the management key for you (`yes` means the CLI reads it, never you).
You: `free` (run it), `ask` (person's yes first), `person` (the person runs it in their terminal).

| Verb | What it does | Flags | Daemon | Key | You |
|---|---|---|---|---|---|
| `status` | Daemon up or down, one row per head (signed in, key present, runtime answering), accounts, config and jar paths | none | no (adds account rows when up) | optional | free |
| `logs` | Prints the tail of `daemon.log` | `--head <key>`, `--tail N` (default 50), `--follow` or `-f` | no | no | free (no `--follow`) |
| `sessions` | Claude Code sessions on this machine, joined to their head, LIVE/STALE/gone, the SendMessage line. `--json` prints the same registry as one JSON document for a program. `relaunch` ends and resumes each session holding a stranded key (after `rotate-key`) | `--json` or `relaunch`, one at most | no (adds account and model columns when up; `relaunch` needs it) | optional (`relaunch`: yes) | free (plain and `--json`); `relaunch`: ask |
| `doctor` | Seven-section health check; every failing check prints its fix command | `--live`, `--json`, `--with-logs`, `--out FILE` | no | optional | free (ask for `--out`) |
| `check-config` | Runs the boot findings pass on `splice.toml` and nothing else | none | no | no | free |
| `models` | Compares each provider's published model list with the rows in `splice.toml` | `[provider]`, `--all` | no | no | free |
| `version` | Prints `splice <version>` | none | no | no | free |
| `perf` | Per-head latency, failure share, retries, cache hit ratio from the perf files | `--window 1h\|24h\|7d` | no | no | ask (read-only, not on your free list) |
| `usage` | Every command's logins with their plan windows, as one JSON document for a program | `--json` | yes | yes | ask (read-only, not on your free list) |
| `trace` | A head's full request/response trace from day files | `<head>`, `--last N`, `--session S`, `--turn ID`, `--json`, `--purge` | no | no | ask (prints prompts; `--purge` deletes) |
| `wire` | Upstream request bodies a head sent, only if wireTap is on for that head | `<head>`, `--last N`, `--json` | yes | yes | ask (prints prompts) |
| `listeners` | The ports this build would listen on, for a socket manager | none | no | no | ask (read-only) |
| `capabilities` | What this build can do about inherited sockets | none | no | no | ask (read-only) |
| `shim-version` | Prints the launch-shim version this jar expects | none | no | no | ask (read-only) |
| `restart` | Restarts the daemon (hands over at once under systemd) | `--wait`, `--now` | starts it | yes | ask |
| `upgrade` | Fetches, verifies and activates a release, restarts, runs doctor | `--to vX.Y.Z`, `--wait`, `--now`, `--rollback`, `--check`, `--set-aside`, `--unchecked`, `--leave-out-broken` | no (restarts it) | yes | ask (`--check` is read-only) |
| `console` | Bare: starts the daemon if needed and opens the console in the person's browser, unlocked. With an action: drives the console the person has open | `<action> [words]`, `--note TEXT`, `--clear`, `--json` | yes (with an action) | yes | bare: person. Actions: free to look and point, ask before an act |
| `claude` | The lane the terminal's `claude` runs on: the Splice gateway (the door), or its head, which is deprecated. The gateway's address and window, the model a session starts on and why, the gateway's models (the one list every session's `/model` discovers) and each head left out. `door` puts `claude` on the gateway and links it to splice; `head` puts it back on its head and replaces the terminal's key. `retire` retires custom heads (deprecated and will be removed in a coming release) into a dated backup, `restore` brings them back exactly as they were, `check` says how Claude Code starts on this machine and what list each start gets | `[--json]`, `door [--model <selector>]`, `head`, `retire <command\|key>... \| --all`, `restore <command\|key>... \| --all`, `check [--json]` | yes | yes | bare and `check`: free. `door`, `head`, `retire`, `restore`: ask |
| `login` | Signs in to a head (browser or device flow, or a masked key prompt) | `<head>`, `--label <name>`, `--discard` | no | no | person |
| `key` | The API-key store (`keys.toml`) | `set <ENV_NAME> [--value V \| --stdin]`, `list`, `unset <ENV_NAME>` | no | no | person |
| `rotate-key` | Replaces the management key while the daemon runs (starts the daemon if none answers) | none | yes (starts it) | yes (the CLI reads it, never you) | ask; the person runs it |
| `add` | Adds a provider without editing TOML, or puts more `--model` rows on one already there; writes `splice.toml` | `<profile>`, `--name`, `--base-url`, `--model`, `--live`, `--yes`, `-y` | optional | yes | person |
| `setup` | Guided first-run flow; writes TOML, installs commands, may restart | none | no | yes | person, never you |
| `init` | Writes the starter `splice.toml` if absent, and the MCP hub env file on Linux | none | no | no | ask |
| `peer` | Named peers every Claude Code session can message: register, list, revoke, rotate, webhooks, per-peer send limits, send and read as one, and a Codex thread's hooks | `register <name>`, `list`, `revoke <name>`, `rotate <name>`, `webhook set\|clear\|test`, `limit <name> <per-minute> <burst>\|--default`, `send --as`, `inbox --as`, `status --as`, `codex attach\|detach` | yes | yes (`--as` verbs use the peer's own key file) | `list`: free. Every other verb: ask |
| `share` | LAN share, the server's side: offers this machine's heads to the person's other machines. `on` and `off` write `[share]` in `splice.toml` and restart a running daemon; `status` prints each command's address | `on [--port N]`, `off`, `status` (no word is `status`) | no (`status` asks the running daemon; a running daemon is restarted) | no | `on`, `off`: ask (they restart); `status`: ask (read-only) |
| `remote` | LAN share, a node's side: commands this machine runs on another machine's heads. `add` writes one `[remote.<command>]` line and links the command, `remove` takes both out, each restarting a running daemon; the bare verb lists them and whether each server answers | `[list]`, `add <address> [--as <command>]`, `remove <command>` | no (a running daemon is restarted) | no | `add`, `remove`: ask (they restart); `list`: ask (read-only) |
| `install` | Link free commands and name conflicts | `[--all] [--replace <name>]...` | no | no | ask |
| `uninstall` | Restore Claude and remove owned links and Linux user units | `[--all] [--keep-claude]` | no | no | ask |
| `daemon` | Runs the daemon in the foreground (default with no verb) | none | is the daemon | no | never |
| `start` | Starts the daemon through its systemd unit, else in the foreground | none | is the daemon | no | never |
| `record-launch` | Internal: the launch shim calls it | internal | no | no | never |

Source: the verb table in `CommandParser.kt`; flags are each verb's own parser:
`features/diagnostics/.../doctor/report/DoctorReportOptions.kt` (doctor), `features/diagnostics/.../logs/LogsCommand.kt`
(logs), `features/models/.../ModelsCommand.kt`, `features/usage/.../PerfCommand.kt`,
`features/diagnostics/.../wire/WireArgs.kt`, `features/turns/.../trace/TraceCommand.kt`,
`features/onboarding/src/main/kotlin/splice/onboarding/AddArgs.kt`, `features/lifecycle/.../upgrade/UpgradeArgs.kt`,
`app/.../cli/auth/KeyCommand.kt`. The "Daemon" and "Key" columns are read from each verb's code; `add`'s
daemon use is the restart and probe it offers at the end (`AddCommand.kt`). `start` and `daemon` are in
`Main.kt`, not in the verb table, so `splice start --help` is not a documented form (unverified beyond Main.kt).
`app/.../cli/share/ShareCommand.kt` and `RemoteCommand.kt` (share, remote), `app/.../cli/auth/RotateKeyCommand.kt`,
`app/.../cli/sessions/SessionsRelaunchCommand.kt`, `features/sessions/.../list/SessionsJson.kt`, `app/.../cli/peer/PeerArgs.kt`
(`PEER_USAGE`), `app/.../cli/mcp/McpServiceCommand.kt` (`MCP_SERVICE_USAGE`).

## Exit codes

| Code | Meaning |
|---|---|
| 0 | The verb succeeded. `--help` also exits 0 |
| 1 | The verb ran and failed or refused. A verb that refuses prints one line starting `splice:` |
| 2 | The verb is unknown or its words are not a verb's: usage printed |
| 3 | `check-config`: splice would refuse to boot on this `splice.toml`; every finding is printed. `peer`: the daemon is not answering |
| 4 | An answer is needed before the verb can finish, and it prints the options. `install`: a command was left out because its name is taken. `upgrade` and `restart`: a choice about the config is open. `peer`: rate limited (429) |
| 5 | `peer` only: the transport failed (502 or 503), such as a peer whose helper is not running |

`doctor` exits 1 only on a real failure (a stopped daemon or an unused unsigned head is not one). `models`
exits 1 when a declared row is over a published ceiling or no longer served. `install` exits 4 when it linked
the free names and left a taken one out, and 1 when it refused. `upgrade` exits 4 when it needs an answer (see
upgrade below), and 1 when it refused with nothing to choose or the wait expired.

Source: `Cli.kt` (2 and the `guarded` failure boundary), `ConfigPreflight.kt:22-56` (`CONFIG_REFUSED_EXIT = 3`),
`DoctorCommand.kt` (verdict), `ModelsCommand.kt:46` (true when providers agree), `Command.kt:60-72` (install).

## The verbs you run most

### status

```
splice status
```

Prints one wordmark line (`daemon running on <port>` or `daemon stopped`), a table with one row per head,
account pool rows when the daemon is up, then the config path and the jar path. It works with the daemon
stopped. It parses `splice.toml` with `loadOrMaterialize`, so on a machine with NO `splice.toml` it writes the
starter file. On an installed machine that never happens.

A stopped daemon is normal: it starts on the first head launch.

Source: `app/.../cli/status/StatusCommand.kt:46-84`.

### logs

```
splice logs --tail 100
splice logs --provider claudex --tail 200
```

Reads `daemon.log` from the state's logs directory. It needs no daemon and no key, so it is the first thing to
run when the daemon will not start. `--head <key>` keeps lines tagged `[<key>]`. A missing file prints
`[logs unavailable: <path> does not exist yet; the daemon creates it when it starts]` and exits 0.
The verb reads the last 4 MiB of the current file only; the rolled `daemon.log.1` is not read. `--tail` must be a
positive integer. Never run `--follow`.

Source: `features/diagnostics/.../logs/LogsCommand.kt:22-31, 118-167` (default tail 50), `LogFileSource.kt:41-47,161`
(absent-file line, 4 MiB read), `Main.kt:294` (one rolled generation at 64 MB). `LogsCommand.kt:1-6` says a missing file
is empty output; the code prints the bracketed line (the code wins).

### sessions

```
splice sessions
splice sessions --json
splice sessions relaunch
```

Lists the Claude Code sessions registered in `~/.claude/sessions`, one line each: name, head, model, status,
availability, age and folder. LIVE sessions also get the copyable SendMessage line. Words: `live` is a running
process, `stale` is a live process with no registry update for 30 minutes, `gone` is an exited process.
`direct` in the head column means the session never went through splice. `unknown head` means splice cannot
place it. Headless `claude -p` runs never register and never appear.

`--json` prints the same registry as one JSON document on one line (`sessions` and `error`), each session with its
id, name, pid, status, availability, route and head, for a program to read; registry text is passed through as
written. It exits 1 when the registry could not be listed, and the `error` field says why.

`relaunch` belongs after `splice rotate-key`. A session launched before the key helper holds its turn key in its
environment, which a rotated key strands. The daemon relaunches each such session still running on a splice head, one
at a time: ended in its terminal and resumed by its own id on the same command and model. It leaves a session that is
working, waiting on an answer, holding words the person has not sent or holding an unsent feedback draft, and it
does not relaunch the session it runs in; each one left is named with why, and the verb exits 1 while any is left, so
it is run again until it passes. It cuts those sessions, so ask first, and run it from the person's terminal, not your
own pane. Claude Code's permission fence for this folder allows any `splice sessions` command without a prompt, so
for `relaunch` the asking is yours: say what it will do in plain text and wait for the yes.

Source: `features/sessions/.../list/SessionsCommand.kt:60-110`, `.../registry/SessionRegistry.kt:23,243`
(`STALE_AFTER_MS` = 30 minutes), `.../list/SessionsJson.kt`, `app/.../cli/sessions/SessionsRelaunchCommand.kt`.
The console's Sessions page uses "ended" for what this verb calls `gone` (see accounts-sessions-console.md).

### usage

```
splice usage --json
```

Prints every provider's logins and their plan windows as one JSON document on one line, for a program that reads
them when it needs them (a menu that opens, a window that comes back). It asks the running daemon once; it keeps
nothing and watches nothing. The shape:

```
{"version":2,"providers":[{"provider":"<provider key>","label":"<name>","served":true|false,"left_out":"<why>"|null,
  "next":"<label>"|null,"next_model":"<model>"|null,
  "status":"<STATUS>","open_accounts":N,"total_accounts":N,"earliest_reset_epoch_seconds":N|null,
  "accounts":[{"label":"<label>"|null,"name":"<display name>","kind":"<kind>","plan":"<plan>"|null,
    "five_hour":{"used_percent":N,"resets_at_epoch_seconds":N,"current":true|false}|null,
    "seven_day":{"used_percent":N,"resets_at_epoch_seconds":N,"current":true|false}|null,
    "models":[{"model":"<model>","used_percent":N,"resets_at_epoch_seconds":N}],
    "held":[{"model":"<model>","until_epoch_seconds":N}],
    "observed_at_epoch_seconds":N|null,"available":true|false,"unavailable_reason":"<why>"|null}]}]}
```

There is one entry per provider that has a login, whether or not a command of its own runs it. `served` says whether the
gateway serves the provider, and `left_out` why not. `status` sums its logins up: `available`, `partial`,
`exhausted`, `unknown`, `unauthenticated`, `not_ready` (its runtime is down or loading) or `no_models`.
`open_accounts` of `total_accounts` can take a request now, and `earliest_reset_epoch_seconds` is when the first
used-up window resets. On a login, `available` and `unavailable_reason` say the same for it alone. Version 1, before 0.7.0, had
`commands`, one entry per command; a program that reads it finds no such list now.

`next` is the login the provider's next request goes to, where the provider has several; which login a running
session is on is that session's own fact and is not here. `next_model` is the model that answer is for: the one most
of the provider's recent turns asked for, null until a turn has named one. A login can be out of one model's week and
still serve the others, so a turn of another model may go to another login, and `held` says which models each login
cannot serve. `label` is the name the provider's pool knows a login by,
which is what `next` holds, and null for a provider with one login. A window is null where the provider gave no reading of it, and its
`current` is false once its reset has passed with no newer reading. `models` holds a plan's per-model weeks,
`held` the models a login cannot serve yet and until when, `observed_at_epoch_seconds` when the login was last
heard. A command with no login is left out. Within one `version`, fields are only added. When the daemon gave no
answer it prints nothing on stdout, one line on stderr, and exits 1.

Source: `app/.../cli/UsageJson.kt`.

### doctor

```
splice doctor
splice doctor --live
splice doctor --json
splice doctor --json --with-logs --out /tmp/splice-report.json
```

The "why is it not working" command. Seven sections: prerequisites, installation, configuration, daemon, auth,
accounts (which account each pooled head is on, and when every one is out) and runtime (what actually happened:
the daemon's health counters and the tail of the perf outcomes). A pass is one dim line. A failure prints a glyph, the check name and the exact fix command on its own line.
Secrets are reported by presence only.

| Flag | Effect |
|---|---|
| none | Text report. Exit 1 only on a real failure |
| `--live` | Also sends ONE tiny streamed request with one tool to each local-runtime model (Ollama, LM Studio, vLLM, generic OpenAI-compatible) so tool calling and streaming are proven. The only flag that sends a model turn, and only to local runtimes; cloud heads are not called. Plain `doctor` already makes read-only GETs of each local runtime's model list, and `models` calls every provider's list endpoint |
| `--json` | The same findings as a redacted JSON report (allowlisted fields; no credentials, account ids, emails or working directories) |
| `--with-logs` | With `--json` only: appends the last 500 daemon log lines through the same redaction |
| `--out FILE` | With `--json` only: writes the report to FILE instead of stdout. Ask first, it writes a file |

Anything else, or `--with-logs`/`--out` without `--json`, prints usage and writes nothing. Doctor also reports
`splice.toml` as stale after an edit that needs a restart.

Source: `features/diagnostics/.../doctor/DoctorCommand.kt` (`collect` lists the seven sections; flags, verdict),
`.../report/DoctorReportOptions.kt` (strict flag grammar, `DOCTOR_USAGE`), `.../report/DoctorJsonReport.kt:1-8`
(allowlist, nothing uploaded). `--live` scope: `DoctorCommand.kt` header comment and docs/wiki/providers-and-accounts.md "Local models".

### check-config

```
splice check-config
echo $?
```

Reads `splice.toml` and runs exactly the findings pass boot runs. It never writes, never starts a daemon and
never offers a fix. Output is empty and exit 0 when the file is clean, or when `splice.toml` does not exist yet
(a first run boots a starter). Exit 3 with every finding listed when boot would refuse. An unreadable file or a
dangling symlink is also exit 3. Run it after every edit of `splice.toml`, before you offer a restart.

Source: `app/.../cli/ConfigPreflight.kt:1-56`.

### models

```
splice models
splice models openrouter --all
```

For each provider in `splice.toml`: asks the provider what it serves (using the stored credential, the same call
the daemon makes), and marks each declared row served, capped (this row caps a larger ceiling), needs a decision
(declared but not served), or new (served, not declared). Undeclared models show eight at a time; `--all` shows
the rest. A provider that publishes no list prints a dash and counts as agreeing. One provider name limits the
report. Exit 1 if any provider that answered disagrees with `splice.toml`, or a name matches no provider (the
error lists the declared ones). It makes network calls to every provider it reports on.

Source: `features/models/.../list/ModelsCommand.kt:20-90`, `app/.../ModelsWiring.kt:21-34`.

### version

```
splice version
```

Prints `splice <GATEWAY_VERSION>`. This is the version of the jar that runs the CLI, which can differ from the
running daemon. `splice status` counts the daemon as running only when its version equals the CLI's, so a daemon left
running from an older jar reads as "daemon stopped" there. If status says stopped while heads still answer, run `splice doctor`
for the daemon section, then ask about a restart (the version match rule is the only cause this file verified).

Source: `Command.kt:36-38`, `app/../cli/status/StatusCommand.kt:46-48` (`up = health?.version == GATEWAY_VERSION`).

### claude retire, restore and check

Custom heads (a head's own command and its own Claude folder) are deprecated and will be removed in a coming
release. `claude` through the Splice gateway replaces them: type `claude`, then `/model <selector>` for the model a
head ran; every selector of today keeps working. Each head's launch says so on one line before Claude Code starts.

- `splice claude retire <command|key>...` or `splice claude retire --all`: for each head, moves its command link (only
  splice's own, in the install's bin folder) and every setting splice wrote in its own Claude folder (settings.json,
  splice's keys in .claude.json, the links, `/login` command and hook scripts it laid) into
  `<state dir>/head-backups/<key>/<local time>/` with a manifest, and removes them. Sessions, transcripts and every
  file splice did not write stay, each such file named. Retiring the head `claude` runs on puts `claude` on the
  Splice gateway. A head a live session runs on is refused, naming the session; nothing is killed. With `--all`, every
  head that can retire does, each refused head is named, and the exit status is 1. The head's login keeps serving the
  gateway, so its models stay in every session's list. Nothing brings a retired command back by itself, and a launch
  of it is refused, naming `splice claude restore`.
- `splice claude restore <command|key>...` or `--all`: puts back, from the newest backup, every link and file byte for
  byte, and the lane for `claude`'s head. A file the person changed since is named and that head stays retired
  (exit 1). The backup stays.
- `splice claude check [--json]`: read-only. Lists every way Claude Code starts here (`claude`, each head command
  splice wrote, each launcher on `PATH` that starts Claude Code), whether each goes through the Splice gateway and
  gets the gateway's list, and every model list found (in a head's folder, the person's `~/.claude/settings.json`, a
  launcher's `CLAUDE_CONFIG_DIR`, managed settings), then "one way, one list: `claude` on the Splice gateway" when
  that holds (exit 0), else what stands in the way (exit 1). It edits and runs nothing it reports; the person's files
  are theirs to change.

Ask before `retire` and `restore`: they move the person's commands. `check` is free.

## The verbs that need the person

### restart

```
splice restart
splice restart --wait
splice restart --now
```

Restarts the daemon. Under splice's systemd unit, it hands over at once: answers and compactions already arriving
finish on the running daemon (except on Muse or a local runtime with `slot_affinity`, whose running compactions are
waited on first); turns not yet answering end with the restart line and Claude Code sends them again. Outside the unit
(or on macOS), the daemon stops whole and waits first for running compactions. `--wait` waits for running compactions
on every command even under the unit; `--now` skips every compaction wait.

The new daemon reads its API-key environment variables from the shell that ran `restart` (or the unit's
environment). A restart run from your pane would carry YOUR environment, not the person's, so prefer the console's "Restart
splice" button or the person's own terminal; if you do run it after a yes, run it in the background. Keys in `keys.toml` are
re-read per request and need no restart.

Needs a restart: any provider or head change in `splice.toml`, tier mappings, ports. Needs none: a model's
`context_window`, `extra_windows`, `window_rules`, `default_context_window`, a head's `context_window`, a key
saved with `splice key set`, and budgets (a budget edit applies within a second). Doctor says when `splice.toml` is stale.

Source: `features/lifecycle/.../restart/RestartCommand.kt:46-130`, `docs/wiki/architecture-and-troubleshooting.md` "Long-session reliability" and
"Troubleshooting". Retry behaviour after a restart is in reliability-mcp-install.md.

### login

```
claudex login                       # the head's own command
splice login claudex
splice login claudex --label work   # a further account of the same kind
splice login claude --label work
```

`<head>` is a head key or its wrapper command; with no head and exactly one sign-in-capable head it picks that
one. The flow depends on the provider's auth kind:

| Auth kind | What happens |
|---|---|
| `chatgpt-oauth`, `grok-oauth` | Browser OAuth flow (loopback redirect) |
| `kimi-oauth`, `muse-oauth` | Device code flow: enter a code on the vendor's page |
| `api-key` | Masked terminal prompt, stored in `keys.toml`. `--label` is refused |
| `client` (Claude) | Claude Code signs in with its own `/login`. `--label <name>` saves or switches a named copy of that login; `--discard` lets a switch drop an unlabeled login |

`--label` adds an account beside the primary one. `--discard` only means something with `--label`. Without
`--label` the primary account is signed in again in place. The labelled-copy flow for Claude refuses to touch a
head while any of its sessions runs.

Source: `app/.../cli/auth/LoginCommand.kt:38-176`, `ClaudeLoginLabel.kt:30-45`, `CommandParser.kt` (login grammar),
`docs/wiki/providers-and-accounts.md#more-than-one-claude-login-on-claude`. Accounts and pools: accounts-sessions-console.md.

### key set | list | unset

```
splice key set OPENROUTER_API_KEY              # masked prompt; the person types the key
printf '%s' "$KEY" | splice key set NAME --stdin   # for scripts the person writes
splice key list                                # names only, "<NAME> = stored"
splice key unset OPENROUTER_API_KEY
```

The store is `keys.toml` beside `splice.toml`, mode 0600. `set` with no flag prompts masked and refuses without
a terminal. `--value V` works but shows in `ps` and shell history; `--stdin` does not. A saved key is used by
the next request, no restart. An environment variable of the same name in the daemon's environment wins over the
store. `list` prints variable names only, never values. You do not run any `key` form: you give the person the
command and the variable name from `splice.toml` (`auth.env`, or `<KEY>_API_KEY` by default).

Source: `app/.../cli/auth/KeyCommand.kt:60-170`, `docs/wiki/getting-started.md#api-key-starter-openrouter`.

### rotate-key

```
splice rotate-key
splice sessions relaunch
```

Replaces the management key in one command while the daemon runs, starting the daemon first when none answers. The
CLI asks the running daemon, with the key on disk; the daemon replaces the key, the turn key made from it, the
turn-key header file every launched session reads, the MCP access key bound to it and the console pages an older
splice left. It prints what changed in words and paths and never a key. The old key and the old turn key are refused
from then on. Sessions splice launched
with the key helper read the new turn key at their next request and carry on; a session launched before the helper
holds the old turn key in its environment and must be relaunched, which `splice sessions relaunch` does (see
"sessions"). A daemon older than the CLI, or one that refuses the key on disk, answers with `splice restart` as the
fix; then run `splice rotate-key` again. You never run it yourself: it changes a credential and strands sessions, so
the person decides and types it in their own terminal.

Source: `app/.../cli/auth/RotateKeyCommand.kt`.

### add (an api-key or OAuth provider)

```
splice add openrouter
splice add deepseek --yes
splice add api-key --name myvendor --base-url https://api.example.com/v1 --model some-model:128000
splice add openrouter --name or-two
splice add local --name ollama --model gemma3
splice add codex --live
```

Profiles: `codex`, `grok`, `kimi`, `muse`, `deepseek`, `openrouter`, `claude`, `local`, `api-key`.
It signs in through the `login` flow, checks the candidate before writing (the file parses,
the credential is present, the endpoint answers, models agree with published windows), saves with a temp file
and one rename, and offers the restart. A refusal before the save leaves `splice.toml`
byte-identical. `--live` runs one short real turn through the gateway. `--yes` or `-y` takes every default
and asks nothing, and it restarts the running daemon (`AddCommand.kt:finish`). A second provider from the same
profile needs `--name`. With the name of a provider already in the file, `--model` adds that model to it.
`--model ID[:WINDOW]` may repeat.

This verb is the quickest route for any provider a profile covers. For an endpoint with no profile, see
heads-and-backends.md. It changes `splice.toml`, so it is the person's, not yours.

Source: `features/onboarding/src/main/kotlin/splice/onboarding/AddArgs.kt`, `AddProfileCatalog.kt` (profile names), `AddCommand.kt:1-60`,
`docs/wiki/getting-started.md#subscription-setup-chatgpt-grok-kimi-or-muse` and
`docs/wiki/providers-and-accounts.md#a-second-head-on-the-same-provider`.

### install and uninstall

```
splice install
splice uninstall
```

`install` links the `splice` command and every command your `splice.toml` names (a door command, a remote command, and an old command an earlier release linked that is not retired) into `~/.local/bin`, pointing at the shared launch
shim. A provider gets no command of its own: type `claude` and pick the model with `/model`. Free names are linked first; use `splice install --replace <name>` to save and replace a command already
there. Exit 4 names any commands still left out. On Linux it also lays splice's own systemd user units in
`$XDG_DATA_HOME/systemd/user` (`~/.local/share/systemd/user` by default): `splice.service`, the daemon's unit, which
runs the `splice` link this install made on the JDK it ran on (when the JDK or link path holds a character a unit
cannot carry, no unit is laid and the verb says why), and the MCP hub's units when the hub front is installed beside
the jar. It enables, starts and restarts nothing. A file of the same name in `~/.config/systemd/user` overrides
splice's and wins until its owner removes it; splice never writes there.
`uninstall` removes `splice` and every command an earlier release linked, and never removes the jar, the shim,
`splice.toml` or credentials. On Linux it also stops, disables and removes the systemd user units splice laid
(sockets first), so neither the daemon nor the MCP hub starts again from the jar left on disk, and it names any
override of the user's own that it leaves running. Both accept `--all`. A wrapped `claude` is restored first unless you use `--keep-claude`. Both
`splice claude use [<path>]` (choose the executable) and `splice claude unwrap [<path>]` work offline.
Neither restarts anything, but `uninstall` stops the daemon when systemd is running it from `splice.service`, which
cuts every turn in flight in every session, yours included.


Source: `features/launch/.../install/InstallLinker.kt:44-70`, `UninstallCommand.kt:19-45`, `Command.kt:56-75`,
`app/src/main/kotlin/splice/app/InstallWiring.kt` (`layUnits`, `retireUnits`), `features/lifecycle/.../units/SpliceUnits.kt`,
`UninstallUnits.kt`, `DaemonUnit.kt`.

### upgrade

```
splice upgrade --check
splice upgrade
splice upgrade --to v0.4.0
splice upgrade --rollback
```

`--check` is read-only: it prints the installed and the newest release on the update channel, and stages nothing.
A plain `upgrade` fetches the release, verifies checksums against `sha256sums.txt`, stages it
under `~/.local/share/splice/releases/<version>`, checks the config with the target, then restarts. It waits for
in-flight turns only with `--wait`. A version that cannot serve goes back automatically. A newly red doctor row
asks at a terminal; without one the version stays. `--rollback` restores the previous release and takes no `--to`.
Exit 4 means an answer is needed. Get a yes before retrying with the named option: `--set-aside` comments
out listed settings after backing up the file, `--unchecked` proceeds without a config verdict and
`--leave-out-broken` switches off the listed parts. Never infer a yes from the original upgrade request.

`--auto` is the daemon's own updater, not for you. The usage line `splice upgrade --help` prints omits `--check`
(it is accepted; see `UpgradeArgs.kt:32`). Install and rollback detail: reliability-mcp-install.md.

Source: `features/lifecycle/.../upgrade/UpgradeCommand.kt:1-110`, `UpgradeArgs.kt`, `UpgradeCheckLine.kt`,
`docs/wiki/getting-started.md` "Install a release".

### console

```
splice console [--no-browser]
```

Starts the daemon if it is not running, asks it for a single-use sign-in code, writes a page in the state folder
(mode 0600) that redirects to the console with that code, and opens it in the person's browser. The page and its
address carry the code, never a key, and the console trades the code once for its own key. A spent code, or one
older than two minutes, opens nothing. If no browser opens, or with `--no-browser`, the verb prints the page's
`file://` path to open by hand within two minutes. It exits 1 if the daemon cannot start, if the daemon is older
than the CLI and hands out no code (then `splice restart`), or if the management key is unreadable or absent (then
`splice restart` creates it). You never need it: the person opens the console from their own terminal.

Source: `app/.../cli/status/ConsoleCommand.kt`, `app/.../control/mount/ConsoleKey.kt`.

```
splice console snapshot                          the page, and every control on it with a ref (e1, e2, ...)
splice console read [target]                     the words on the page, or in one part of it
splice console highlight <target>... [--note TEXT]   a ring around each target, the note beside the first
splice console highlight --clear                 puts the rings away
splice console goto <page|back>                  accounts, sessions, teams, requests, usage, models, compare, settings
splice console tap <target>                      presses it, as a person's click does
splice console fill <target> <text>              replaces a field's text and leaves it, so the page takes it
splice console select <target> <option>          picks a choice in a picker, by its words or value
splice console press <key> [target]             Enter, Escape, Tab, Shift+Tab, Space, ArrowDown, Ctrl+K, ...
splice console hover <target>                    rests the pointer on it and prints its tip, if it has one
splice console scroll <target|up|down|top|bottom>
splice console fill e7 -- --not-a-flag          words after -- are taken as typed, never as flags
```

With an action, the verb drives the console page the person has open: the daemon hands the order to the tab they
looked at last, and the page does it and answers with one plain sentence, which the verb prints. A hidden tab takes
no orders. Add `--json` to print the page's whole answer (a snapshot's answer lists each control's role, name,
place, row and state).

- **Targets.** A ref from the last `snapshot` (`e12`, surest; a ref survives the page redrawing it, but not a move
  to another page), the words a person reads on a control (`"Add account"`), or `css:<selector>`. Words that fit
  several things are refused with a ref for each, so you pick one. `highlight`, `read`, `scroll` and `hover` also
  match any text showing, so you can point at a figure or a sentence. `tap`, `fill`, `select` and `press` need a
  control: words that are only text lead to the control around them, or are refused.
- **What the person sees.** A tap, fill, select or hover flashes a ring on its target, and `highlight` draws one
  that stays until the person presses anywhere outside the composer or presses Escape, or you clear it or
  highlight something else. Each target is scrolled into the part of the screen above the composer.
- **What you never reach.** The composer itself is never listed, read or driven, a key press never lands in it,
  and an act never closes its sheet or takes its focus, so you never type over the person. A field's value is
  shown in a snapshot unless it is a password or its name says key, token, secret or credential.
- **After an act** the answer waits for the calls the act started (up to 4 s), then says what changed: the page
  you are now on, the control's new words or state, the controls now showing or no longer showing, new words on
  the page, a notice, or a dialog that opened. `Nothing on the page changed, so the act may not have taken` means
  just that: snapshot and look before you say it is done. A `fill` the field would not take as typed is refused and
  the field is left as it was.
- **When it did not run.** `no console tab has asked for orders in the last 30 s, so nothing was done`: no console
  is showing, or one is reconnecting after a restart; wait a few seconds and try once more. `no console tab took
  the order ... so nothing was done`: the tab closed or slept. `the daemon isn't running, so nothing was done`.
- **When it may have run.** `the console took the order but did not answer in 25 s, so it may have run`, and `the
  daemon dropped the connection after the order went up ... so it may have run`. Run `snapshot` before you try
  again, so an act is never done twice.
- **Exit codes.** 0 when the page did it. 1 for every refusal above and every refusal the page gives (the sentence
  says why). 2 for words no action takes (usage printed).

Source: `app/.../cli/status/ConsolePilotCommand.kt` (the words), `app/.../control/ConsolePilot.kt` (the relay),
`app/src/main/resources/console/pilot.js` (what each action does on the page).

### peer

```sh
splice peer register gary [--cwd DIR] [--send-to walk-a,walk-b] [--owner PID]
splice peer list [--json]
splice peer send --as gary walk-a "the text"
splice peer inbox --as gary [--after N] [--limit N] [--ack] [--json]
splice peer status --as gary <msgId>
splice peer webhook set gary https://example.com/hook [--bearer-file F]
splice peer webhook test gary
splice peer limit gary 60 10           # per-minute and burst (1-600 a minute, 1-100 burst); --default restores the default
splice peer codex attach [<thread>] [--cwd DIR] [--codex-home DIR] [--peer-name NAME] [--hook]
splice peer codex detach [<thread>] [--purge] [--hook]
splice peer rotate gary
splice peer revoke gary [--purge]
```

A peer is a name every Claude Code session sees in ListAgents and can SendMessage to, with no session behind
it. Splice runs one small helper process per peer, which journals what arrives and can push it to a webhook.
`send --as` writes the peer's name as the sender itself; nothing in the command can change it. A Claude Code
recipient reports back only when it holds, expires or drops a message, so `status` usually says `no problem
reported`. The person's guide is `docs/peers.md` in the splice repo.

`list` is free. Ask before every other verb: `register` writes into `~/.claude/sessions`, `revoke` and
`rotate` end a key someone may be using, `limit` changes how fast a peer may send, `codex attach` and `detach` register
and revoke the peer a Codex thread's hooks speak as, and `send` speaks to a session in the peer's name. Never read a
peer's `peer.key`, `webhook.secret` or `webhook.bearer`; the `--as` verbs read the key for you, and `inbox --follow`
never exits, so do not run it in your pane.

Source: `app/.../cli/peer/PeerCommand.kt`, `PeerArgs.kt` (`PEER_USAGE`), `app/.../control/mount/PeersMount.kt`,
`docs/specs/peer-messaging.md`, `docs/peers.md`.

### share and remote (one machine's door on another)

```
splice share on [--port N]       # on the machine that holds the logins
splice share status
splice share off
splice remote add http://devbox.lan:3097 [--as <command>]   # on the machine that runs them
splice remote
splice remote remove claude
```

`splice share on` writes `[share] enabled = true` (and `port`, default 3097) into `splice.toml`, restarts a running daemon so
its LAN listener opens, and prints the door: its address, how many models it serves, the one `splice remote add` line,
and the variables a Claude Code without splice runs on it with. Anyone on that LAN can then run that door with no
login, token or encryption, so it is the person's decision, and it refuses a port another program holds before it
changes the file. `splice share off` turns it off the same way; `splice share status` asks the running daemon. On the
other machine, `splice remote add <address>` checks the box's door, writes one `[remote.<command>] url = "..."` line
naming the door, links the command like any head's and restarts a running daemon. A remote command holds the address
and nothing else: no credential, no token, no copy of the server's models. A machine shares its door alone: an address
naming one of its commands, or one that picks a login or a list of models, is refused with the door's add. `splice
remote` lists them, each with whether the door answers now; `remove <command>` takes the line and the link out. All of
these edit `splice.toml` and restart the daemon, which cuts turns in flight, so ask first and say so.

Source: `app/.../cli/share/ShareCommand.kt`, `RemoteCommand.kt`, `ShareRestart.kt`, `core/.../topology/LanShareConfig.kt`,
`docs/specs/lan-share.md`, `app/src/main/resources/splice.example.toml` ("LAN share").

### init

```
splice init
```

Writes the starter `splice.toml` only when none exists. Then writes or refreshes the manager's files in the
`manager/` subfolder beside it from the jar (this `CLAUDE.md`, `.claude/settings.json` and this skill) and prints
`splice: the splice manager's folder is <path>`. On Linux it also writes the MCP hub front's environment file
(`mcp-front.env`). Prints `splice: topology already at <path>` when the file is there. `install.sh` runs it on
every install and upgrade, and every daemon start refreshes the manager's files too. A file the person edited is
kept as they left it. The record of what splice wrote is `<state>/manager-home/written.json`. It never refuses
boot or init (best effort).

Source: `app/src/main/kotlin/splice/app/InstallWiring.kt` (`init`), `app/src/main/kotlin/splice/app/manager/ManagerHome.kt`,
`docs/specs/v0.4.0.md` section 15.

### uninstall of splice itself

There is no verb that removes splice. `splice uninstall --all` removes the wrapper links and, on Linux, the systemd
user units splice laid. Removing the jar, `~/.local/share/splice`, state and config is manual and is the person's
decision.

## Never run these yourself

| Never | Why |
|---|---|
| `splice login`, `splice key set`, `splice add`, `splice setup` | They handle a credential or write `splice.toml`. Give the person the command; they run it |
| `splice setup` | With no terminal it takes every default and writes, installs commands, may restart and may wrap plain `claude`. A pane you drive is not a safe terminal for it |
| `splice add ... --yes` | Skips every question and restarts the running daemon, which cuts turns in flight |
| `splice restart`, `splice upgrade` without the person's yes | Cuts turns in flight, yours included |
| `splice rotate-key`, `splice sessions relaunch`, `splice share on\|off`, `splice remote add\|remove`, `splice uninstall --all` | They replace a credential, end and resume sessions, open the LAN or restart or stop the daemon. Say what happens and wait for the person's yes; they run it in their own terminal |
| `splice logs --follow` | Never exits; blocks your pane |
| `splice daemon`, `splice start` | Runs or starts the daemon in your shell; a second daemon is refused, and a foreground one ties up the pane |
| `splice trace --purge` | Deletes a head's trace files; not undoable |
| Bare `splice console` | Opens a browser on the person's desktop and signs it in with a single-use code. Its actions (`splice console snapshot`, ...) are yours |
| Anything that reads `keys.toml`, `auth/`, `key-ledger.json`, `mgmt-key` or a peer's `peers/<name>/` files | `cat`, `grep`, `cp`, a script: denied when the command names the file; a glob can still slip past (see operations.md, section 2). A key you meet in output is named by its setting, never repeated |

Source: manager-home `CLAUDE.md` (what you may do, secrets, ask first); `SetupCommand.kt:1-5` (non-TTY defaults);
`AddArgs.kt` (`--yes`); `LogsCommand.kt:27-31`; `TraceCommand.kt:47-56`.

## Recipes

### Is splice healthy?

1. `splice status` and read the head rows.
2. `splice doctor` and read each failing check's fix line.
3. `splice logs --tail 100` for the last errors.
4. Verify: `splice doctor` ends with "Everything checks out." or "No blockers".

### Did my edit of splice.toml break boot?

1. `splice check-config`; exit 0 and no output is clean.
2. Exit 3: read every finding listed (boot lists all at once). Fix them or put the `.bak` copy back.
3. Verify: `splice check-config` exits 0, then `splice doctor` shows no configuration failure.

### Why does a model say it is not served?

1. `splice models <provider>` and find the row marked "needs a decision".
2. Fix the row id or window in `splice.toml` (copy to `.bak-<date>` first), then `splice check-config`.
3. Verify: `splice models <provider>` shows the row served.

For TOML fields see toml-reference.md; for adding or reshaping heads see heads-and-backends.md; for retries,
MCP, install and upgrade see reliability-mcp-install.md; for safe working order see operations.md.
