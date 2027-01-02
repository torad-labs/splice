# Splice CLI, Control Plane API & Troubleshooting Reference

Authoritative quick reference for operating Splice from the shell or over its loopback control plane (`http://127.0.0.1:3096` by default; configured via `[daemon] control_port`, `SPLICE_CONTROL_PORT`, or `CONTROL_PROXY_PORT`).

## 1. CLI Quick Reference

### Setup, install, and daemon lifecycle

| Command | Effect |
| --- | --- |
| `splice version` / `splice shim-version` | Print installed JAR version or expected launch shim version. |
| `splice init` | Write starter `splice.toml` if absent, refresh `manager/`, and lay Linux MCP front env file. |
| `splice setup [--update]` | Interactive setup (`--update` offers only features added since your last setup). |
| `splice install` | Link `splice` and every command `splice.toml` names (door, remote, old commands not retired), and lay the bundled Splice plugin and, on Linux, the systemd user units. A provider gets no command of its own. |
| `splice uninstall` | Unlink `splice` and every old command an earlier release linked (also retires systemd units, Splice's `/login`, managed plugin files, and Desktop 3P config; leaves jar, `splice.toml`, and state). |
| `splice check-config [--fix]` | Run boot validation against `splice.toml` without starting the daemon (`--fix` opens an interactive fix session). |
| `splice restart [--wait\|--now]` | Restart daemon (under systemd, hands over active streams with zero-cut drain; `--wait` waits for compactions; `--now` skips compaction waits). |
| `splice upgrade [--check\|--report\|--to vX.Y.Z\|--rollback] [--wait\|--now]` | Check for, install, or roll back a release and run post-upgrade aftercare. `--check` also prints what upgrading would change; `--report` prints what the last upgrade changed. Both take `--json`. |
| `splice plugin install [--dir <path>]` | Offline. Install/refresh the bundled Splice Claude Code plugin (`~/.claude/skills/splice`) and standalone skills (`~/.agents/skills/{splice,splice-peer,splice-mods,splice-desktop-policy}`). |
| `splice plugin uninstall [--dir <path>]` | Offline. Remove Splice-managed plugin and skill files (never touches user-authored files). |
| `splice plugin status` / `splice plugin show [skill]` | Offline. Show install status or print a bundled skill (`splice`, `splice-peer`, `splice-mods`, `splice-desktop-policy`). |

### Providers, accounts, and launchers

| Command | Effect |
| --- | --- |
| `splice add <profile> [--name N] [--base-url URL] [--model ID[:WIN]]... [--live] [--yes]` | Add a provider/head (`codex`, `grok`, `kimi`, `muse`, `deepseek`, `openrouter`, `claude`, `local`, `api-key`). With the name of a provider already there, `--model` adds the model to it. |
| `splice add provider <file-or-URL> [--check]` | Install or validate a custom provider definition. |
| `splice models [provider] [--all]` | Compare live endpoint rosters against declared rows. |
| `splice accounts [--available] [--json]` | Show live availability of logged-in providers and ready models (`--available` filters to currently ready accounts). |
| `splice login [--no-browser \| <head> [--label <name> [--discard]] \| <server> [--key-stdin]]` | Bare opens Console Accounts; head starts provider sign-in or adds a labeled pool login. |
| `splice key set <ENV_NAME> [--value V \| --stdin]` / `list` / `unset <ENV_NAME>` | Manage `~/.config/splice/keys.toml` (0600, re-read on every request). |
| `splice rotate-key` | Rotate the local management key (run `splice sessions relaunch` afterward if any older sessions are stranded). |
| `splice launch claude [--profile <name>] [args...]` | Side-by-side Claude Code on the Splice gateway (`claude-splice`), leaving plain `claude` untouched. Supports `--name`, `--cwd`, `--model`, `--detach`, `--brief` for worker seats (see `splice-peer`). |
| `splice launch claude-desktop [args...]` | Side-by-side Claude Desktop in an isolated profile (`~/.config/claude-splice` or `~/Library/Application Support/claude-splice`). |
| `splice claude [--json]` / `door [--model <selector>]` / `head` / `check [--json]` | Inspect or switch plain `claude` between gateway door and head lane. |
| `splice claude retire <cmd\|key>...\|--all` / `restore ...` | Back up and retire legacy custom head launchers, or restore them. |
| `splice desktop [--json]` / `on [--model <id>] [--yes]` / `off` / `rotate-key` / `wrapper [--print\|--check\|--install]` | Manage Claude Desktop 3P gateway mode, key rotation, and managed `processWrapper` (see `splice-desktop-policy`). |

### Inspection, diagnostics, extensions, peers, and Team Server Mode

| Command | Effect |
| --- | --- |
| `splice status` | Live daemon status, heads, ports, accounts, modes, capabilities, and price table status. |
| `splice doctor [--live] [--json [--with-logs] [--out FILE]]` | Check prerequisites, config, daemon, auth, Desktop, and print exact fixes. |
| `splice logs [--provider <key>] [--tail N] [--follow\|-f]` | Read `~/.splice/logs/daemon.log` (default tail 50). |
| `splice sessions [--json \| relaunch]` | List live/stale/gone sessions or relaunch sessions holding a pre-rotation turn key. |
| `splice session list\|read\|screen\|stop\|resume ...` | Inspect or control `seatd`-backed sessions (see `splice-peer`). |
| `splice usage --json` | Print commands, logins, and plan quota windows as JSON. |
| `splice fallback [<session> <model>\|off]` | List, set, or clear per-session fallback model while logins are held. |
| `splice limit-reset <command> [<login> [fable\|weekly\|full\|5-hour]]` | List or spend a Claude quota reset. |
| `splice perf [--window 1h\|24h\|7d]` / `perf summary\|series\|diagnose\|export` | Latency, errors, cache hit ratio, concurrency, and runtime profiling (`perf profile ...`). |
| `splice wire <head> [--last N] [--json]` | Inspect in-memory upstream request ring (when `wireTap` is enabled on that head). |
| `splice trace <head\|provider> [--last N] [--session S] [--turn ID] [--json] [--purge]` | Inspect or purge on-disk request/response trace days; a provider with no head is read by its own name. |
| `splice console [--no-browser \| <action>]` | Open the browser console, or drive an open tab (`snapshot`, `read`, `tap`, `fill`, `select`, `press`, `scroll`, `highlight`, `goto`). |
| `splice mod install\|list\|enable\|disable\|remove ...` | Manage TypeScript Mods v2 on the running daemon (see `splice-mods`). |
| `splice peer register\|list\|send\|inbox\|status\|prune\|revoke\|rotate\|limit\|webhook\|codex ...` | Manage peer messaging between sessions and Codex threads (see `splice-peer`). |
| `splice server ...` | Manage Team Server Mode (people, keys, teams, usage ledger/export, backup, OTLP). |
| `splice remote [list\|add\|refresh\|set\|remove]` | Remote/team-server client commands. |

---

## 2. Control Plane HTTP API Recipes

### Authentication

The loopback control plane accepts `Authorization: Bearer <mgmt-key>` (or console key) on `/api/*`. Foreign `Host` headers are rejected even on open routes.

Resolve the state folder (default `~/.splice/state`; pre-0.4 installs may use `~/.claude-codex/state`; override with `SPLICE_STATE_DIR`):

```bash
splice_api() {
  local method="$1" path="$2" body="${3:-}"
  local port="${SPLICE_CONTROL_PORT:-3096}"
  local state="${SPLICE_STATE_DIR:-$HOME/.splice/state}"
  [ -f "$state/mgmt-key" ] || state="$HOME/.claude-codex/state"
  if [ -n "$body" ]; then
    curl -fsS -X "$method" \
      -H "Authorization: Bearer $(cat "$state/mgmt-key")" \
      -H "Content-Type: application/json" \
      -d "$body" "http://127.0.0.1:${port}${path}"
  else
    curl -fsS -X "$method" \
      -H "Authorization: Bearer $(cat "$state/mgmt-key")" \
      "http://127.0.0.1:${port}${path}"
  fi
}
```

Never print `mgmt-key` in commands or output.

### Common query & mutation routes

| Route | Purpose |
| --- | --- |
| `GET /health` | Open (no auth). Daemon version, PID, and head readiness. |
| `GET /api/status` | Managed head registry and metadata. |
| `GET /api/heads` | Every head and its live state (`POST /api/heads/<head>/{start,stop,restart}`). |
| `GET /api/config` | Effective knobs, layer breakdown, and each knob's `disposition` (`live` vs `restart`). |
| `PATCH /api/config` | Update runtime knobs (`?head=<key>` writes `[heads.<key>.overrides]` in `splice.toml`). Response lists `restart_required`. |
| `GET /api/accounts` | Live provider/account availability, quota state, and pins. |
| `GET /api/usage` | Per-head 5h/7d plan quota windows and soft-warn status (`POST /api/usage/probe` refreshes). |
| `GET /api/auth` | Per-head auth status (`POST /api/auth/<head>/refresh`). |
| `GET /api/sessions` | Live and gone sessions (`GET /api/sessions?kind=all` returns normalized `{ rows }`). |
| `GET /api/modes` | Loaded built-in and external JAR modes, tools, resources, hooks, `on`, `callers`, `server_taken`. |
| `PUT /api/modes/<name>` | Toggle mode live (`{"on": true}` or `{"heads": {"<head>": false}}`; `null` clears). |
| `GET /api/mods` | One catalog of every extension: installed TypeScript mods (live state, `dropped`, `lastError`, `served`, `refused`), then modes, served projects' archives and splice.toml capabilities. Every entry has `extension`, `runtime`, `runs` and `declared`. |
| `GET /api/compact` | Compaction statistics. |
| `GET /api/logs` · `GET /api/logs/<head>?tail=50` | Daemon log tail or head-filtered tail. |
| `GET /api/doctor` | Live doctor checks (`POST /api/doctor/fix/<id>` applies a fix). |
| `GET /api/desktop` · `GET /api/desktop/policy` | Desktop gateway status and Claude Code Desktop Policy snapshot (`PATCH /api/desktop/policy` updates overrides). |
| `GET /api/models` | Control-plane model/command roster. |
| `GET /api/perf/summary` · `GET /api/perf/turns` | Performance aggregates and recent turn rows (Desktop door turns carry `door: "desktop"`). |

---

## 3. Config Layering & Standing Prompts

### Knob precedence (lowest -> highest)

`defaults` -> `[defaults]` / `[daemon]` TOML -> `<state>/config.json` -> daemon env vars -> runtime `PATCH /api/config` -> `[heads.<key>.overrides]` TOML.

- Because all heads run inside one JVM and share one `ConfigService`, head-specific knobs (`maxInflight`, `maxQueued`, timeouts, `trace`) belong under `[heads.<key>.overrides]` (or `PATCH /api/config?head=<key>`).
- A global `PATCH /api/config` moves the shared effective value and persists best-effort to `<state>/config.json`, but any head whose `[heads.<key>.overrides]` sets the same key keeps its own override.

### Standing system prompts

Applied in order (each layer may append or replace):
1. `[heads.<key>]` (`system_prompt`, `system_prompt_file`, `system_prompt_mode`)
2. `[projects."<root>"]` (deepest configured root containing the session's `cwd`; relative file resolves against `<root>`)
3. `[projects."<root>".heads.<key>]`

Appends stack as trailing blocks; `replace` drops the client's system prompt and all earlier layers.

---

## 4. Common Troubleshooting

| Symptom | Likely cause | Resolution |
| --- | --- | --- |
| Exported API key works in shell, but turns fail with missing key | Daemon reads env vars from its own process (or systemd unit), not your interactive shell | Run `splice key set <ENV_NAME> --stdin` (writes `keys.toml`, re-read per request with no restart). |
| Daemon refuses to boot | Validation finding in `splice.toml` (fail-closed) | Run `splice check-config` to see every finding at once, or `splice check-config --fix`. |
| Edits to `splice.toml` seem ignored | Only window keys reload live; other TOML keys are read at boot, and head restarts do not reload TOML | Run `splice check-config` then `splice restart`. |
| Turns hit quota holds or fail to route | Provider account is rate-limited, held, or signed out | Run `splice accounts --available` and `splice usage --json` to pick an available model or re-authenticate via `splice login`. |
| Sessions fail after `splice rotate-key` | Older sessions launched without the key helper still hold the retired turn key | Run `splice sessions relaunch` repeatedly until none remain. |
| `POST /api/...` returns 401 or 403 | Wrong bearer key or non-loopback `Host` header | Use `<state>/mgmt-key` against `http://127.0.0.1:3096` (turn/desktop/team keys cannot call admin `/api/*`). |
| `splice doctor` warns about `wireTap` every run | `wireTap` override was left enabled on a head | Remove `wireTap` from `[heads.<key>.overrides]` and `splice restart`. |
| Claude Desktop does not show new models, modes, or policy changes | Desktop reads its 3P config and `claude_desktop_config.json` only at startup | Fully quit Claude Desktop (not just close the window) and reopen it. |
| Need to inspect raw upstream request/response | Debugging provider translation or refusals | Use `splice trace <head> --last 20` (on by default; disable per head with `[heads.<key>.overrides] trace = "false"` + restart). |
