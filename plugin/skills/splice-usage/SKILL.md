---
name: splice-usage
description: Operate, inspect, configure, and troubleshoot a Splice gateway installation using the `splice` CLI and loopback control plane `/api/*`. Use whenever checking Splice status, diagnosing failed turns or missing keys, inspecting sessions/usage/perf/logs, editing `splice.toml` or runtime knobs, switching `claude` door vs head lanes, managing providers and logins, or troubleshooting daemon restarts and config layering.
---
<!-- splice-managed: splice-plugin -->

# Using, Inspecting, and Troubleshooting Splice

Splice runs a single Kotlin JVM daemon (`spliced`) between Claude Code (or Claude Desktop) and your configured model providers (ChatGPT/Codex, Claude, Grok, Kimi, Muse, DeepSeek, OpenRouter, local runtimes, or generic OpenAI-compatible APIs).

Detailed CLI reference, control plane `curl` recipes, and troubleshooting table: [references/cli-and-api.md](references/cli-and-api.md).

---

## 1. Mental Model & Key Paths

- **One JVM daemon (`spliced`):** Binds loopback `127.0.0.1:3096` (`[daemon] control_port`) for the control API (`/api/*`), web console (`/`), and the unified gateway door (`/door/v1/*`, `/desktop/v1/*`). Legacy per-head listeners bind their configured loopback ports (starting at `3099`).
- **One launcher (`splice-launch`):** Installed commands (`splice`, `claude-splice`, and any configured head commands in `~/.local/bin/`) are symlinks to `~/.local/share/splice/splice-launch`, which cold-starts `spliced` if needed and asks `/launch/<head>` for an exec recipe.
- **No per-head `/mgmt` routes:** Heads serve only `/health`, `/v1/models`, `/wire`, `/v1/messages`, and `/v1/messages/count_tokens`. All inspection and management lives on `127.0.0.1:3096/api/*`.

| Location | Purpose |
| --- | --- |
| `~/.config/splice/splice.toml` | Topology: providers, heads, modes, capabilities, projects, daemon settings |
| `~/.config/splice/keys.toml` | Stored API keys (0600, re-read on every request — no restart needed) |
| `~/.config/splice/auth/` | Subscription OAuth tokens (0600) |
| `~/.splice/state/` | `mgmt-key`, `desktop-key`, `terminal-key`, runtime `config.json`, `desktop-policy-overrides.json`, traces, sessions, mods state (pre-0.4 installs may keep `~/.claude-codex/state`; override via `[daemon] state_dir` or `SPLICE_STATE_DIR`) |
| `~/.splice/logs/` | `daemon.log` (rotated at 64 MiB), `daemon-boot.log`, and `mods/<name>.log` |

---

## 2. Launching Sessions & Connecting Providers

### Recommended gateway launchers

- **`claude` on the door:** Run `splice claude door [--model <selector>]` so plain `claude` starts in gateway mode through `/door` and `/model` lists every served model. Check with `splice claude` or `splice claude check [--json]`; return to a head lane with `splice claude head`.
- **Side-by-side terminal launch:** `splice launch claude [--profile <name>] [args...]` (also linked as `claude-splice`) leaves your normal `claude` untouched.
- **Claude Desktop:** `splice desktop on [--model <id>] [--yes]` switches Desktop to 3P gateway mode, or `splice launch claude-desktop` opens an isolated **Claude (Splice)** profile. (See the `splice-desktop-policy` skill for Desktop policy details.)
- **Legacy custom head commands** (`claudex`, `claude-grok`, `claude-openrouter`, etc.) still launch through the gateway with a deprecation notice; use `splice claude retire` / `splice claude restore` to migrate on your own schedule.

### Adding providers, keys, and sign-ins

```bash
splice setup                                    # guided setup (or `splice setup --update` after upgrade)
splice add <profile> [--yes]                    # profiles: codex, grok, kimi, muse, deepseek, openrouter, claude, local, api-key
splice add-model                                # interactive catalog model picker
splice models [provider] [--all]                # compare endpoint roster vs declared rows
splice login [<head> [--label <name>]]          # bare opens Console Accounts; head starts OAuth/API-key sign-in
splice key set <ENV_NAME> --stdin < key.txt     # store API key in keys.toml (no restart needed)
splice key list                                 # list stored key names (never prints values)
```

---

## 3. Everyday Inspection & Operation

Start with `splice doctor` whenever something looks wrong — every failing check prints its exact fix command.

```bash
splice status                                   # daemon, heads, ports, accounts, modes, capabilities
splice doctor [--live]                          # full checkup (--live probes local runtimes)
splice doctor --json [--with-logs] [--out FILE] # redacted machine-readable support report
splice check-config [--fix]                     # validate splice.toml boot findings without starting daemon
splice sessions [--json | relaunch]             # list live/stale/gone sessions, or relaunch stranded ones
splice usage --json                             # per-command logins and plan quota windows
splice perf [--window 1h|24h|7d]                # latency, failure rates, cache hit ratio, concurrency
splice logs [--head <key>] [--tail 50] [-f]     # inspect daemon.log
splice console [--no-browser]                   # open web console (or drive an open tab with snapshot/read/goto/...)
splice restart [--wait | --now]                 # graceful handover restart (--wait waits for all compactions)
splice upgrade [--check | --to vX.Y.Z | --rollback]
splice plugin [install|uninstall|status|show]   # offline management of this bundled plugin
```

### Querying the control plane API directly

Health requires no auth:

```bash
curl -fsS http://127.0.0.1:3096/health
```

Authenticated `/api/*` reads use the loopback management key (`~/.splice/state/mgmt-key`). **Never print or echo the key to stdout or a session transcript**:

```bash
SPLICE_STATE="${SPLICE_STATE_DIR:-$HOME/.splice/state}"
curl -fsS -H "Authorization: Bearer $(cat "$SPLICE_STATE/mgmt-key")" \
  http://127.0.0.1:3096/api/status
```

Common read endpoints: `/api/status`, `/api/heads`, `/api/config`, `/api/usage`, `/api/accounts`, `/api/auth`, `/api/sessions` (or `?kind=all`), `/api/modes`, `/api/mods`, `/api/compact`, `/api/logs`, `/api/logs/<head>?tail=50`, `/api/doctor`, `/api/desktop`, `/api/desktop/policy`, `/api/perf/summary`, `/api/models`.

---

## 4. Config Layering & Restart Rules

### Serving knob precedence (lowest to highest)

1. Built-in defaults
2. `[defaults]` and `[daemon]` in `splice.toml`
3. `<state>/config.json` (best-effort persistence of runtime `PATCH /api/config`)
4. Daemon environment variables
5. Runtime `PATCH /api/config` (global in-memory layer until restart)
6. `[heads.<key>.overrides]` in `splice.toml` (**most specific** — beats global runtime PATCH; update per-head overrides with `PATCH /api/config?head=<key>`)

### What applies live vs requires `splice restart`

- **Never guess which knobs need a restart.** Check `GET /api/config`: every knob reports `"disposition": "live"` or `"restart"`, and `PATCH /api/config` returns `"restart_required": [...]` for keys waiting on a restart.
- **Live without restart:** `keys.toml` edits (`splice key set`), `context_window` / `extra_windows` / `window_rules` / `default_context_window` edits in `splice.toml`, `PUT /api/modes/<name>`, daily budgets (`budgets.json`), and `"disposition": "live"` knobs.
- **Needs `splice restart`:** Most `splice.toml` changes (adding/removing heads or providers, quirks like `code_mode`, `[[mods.jar]]` pins, `[daemon]` ports). A single-head restart (`POST /api/heads/<head>/restart`) does **not** reload `splice.toml`.
- **Standing system prompts** are topology layers (not knobs), applied in order: `[heads.<key>]` -> `[projects."<root>"]` -> `[projects."<root>".heads.<key>]`.

---

## 5. Security & Operational Rules

1. **Never print secrets.** Never echo `mgmt-key`, `desktop-key`, `terminal-key`, `turn-auth-header`, `keys.toml`, or `auth/*.json` values into terminal output, logs, or replies.
2. **Validate before restarting.** Run `splice check-config` after hand-editing `splice.toml`; boot fails closed on any config finding.
3. **Prefer `splice key set` over shell exports.** Especially under Linux `systemd --user`, exported shell variables never reach the daemon; `keys.toml` works everywhere and applies immediately.
4. **Never confuse `API Usage Billing` in Claude Code's header with Anthropic billing.** Claude Code prints that label for every non-Anthropic gateway provider; check `splice status` and `splice usage --json` for actual provider routing and quota.
