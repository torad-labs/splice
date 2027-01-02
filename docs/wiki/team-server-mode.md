[README](../../README.md) · [Wiki Home](README.md)

# Team Server Mode, Identity & Observability

Serve a team's models from one machine: give splice a `[server]` table and it serves the commands you list on an address of its own, to anyone holding a key it issued, and to nobody else. This page is the operator's guide: how a request is admitted, how to configure and restart the server without cutting turns, keys and sign-in, caps and budgets, the team door, the dashboard auth check, client distribution, audit and backups, and the telemetry, metrics and cost meters an operator reads.

> [!WARNING]
> **Don't use your subscriptions with a hosted Splice server.** If you run Splice server in a data center, on AWS, or on any other hosted machine, use API keys, not Claude/ChatGPT/Gemini subscriptions. Using subscriptions from data-center servers can get your accounts banned, and we are not responsible for what happens to your account.

[Admission](#how-a-request-is-admitted) · [Configure](#configure-a-server) · [From the console](#set-up-a-server-from-the-console) · [Restarts](#restarting-without-cutting-turns) · [Keys](#give-each-person-a-key) · [Sign-in](#sign-in-with-your-identity-provider) · [Laptops](#the-laptop-side) · [Team door](#the-team-door) · [Dashboards](#forward-auth-for-your-dashboards) · [Upstreams](#several-model-servers-behind-one-provider) · [OpenAI clients](#openai-compatible-clients) · [Commands](#the-splice-server-commands) · [Operations](#operations-audit-backups-and-the-console) · [Observability](#observability)

The server listener is the one way another machine reaches this gateway: a team's keys, or a [device key](#a-key-for-your-own-other-machine) for your own. Share mode is removed.

## How a request is admitted

```mermaid
flowchart TD
  L[Laptop: Claude Code via a linked command<br/>or any Anthropic/OpenAI client] -->|x-api-key or Authorization: Bearer| S[splice server listener]
  S -->|GET /health, sign-in, install, forward-auth| OPEN[answered without a key]
  S --> K{live key?}
  K -->|missing, unknown, revoked, expired| R401[401, key never repeated]
  K -->|yes| D{server draining at stop?}
  D -->|yes| RD[503 + Retry-After]
  D -->|no| A{command allowed?}
  A -->|no| R403[403 naming the command]
  A -->|yes| U{upstream up and ready?}
  U -->|no| R503[503 + Retry-After]
  U -->|yes| M{client at or above the minimum?}
  M -->|no| UP[answered in the conversation:<br/>run splice upgrade]
  M -->|yes| B{within a blocking budget?}
  B -->|no| RB[400 naming the budget]
  B -->|yes| C{under the server's and the person's caps?}
  C -->|no| R429[429 or busy_status + Retry-After naming the cap]
  C -->|yes| P[provider or upstream pool]
  P -->|ledger row, metrics| LG[(ledger.jsonl)]
```

A key is sent as `x-api-key` or as `Authorization: Bearer`; the first takes precedence. A turn meets these checks in this order, and the first that refuses answers it. Every refusal is in the shape the client reads: Anthropic's for Claude Code and the door, OpenAI's for a chat completion.

| Step | Check | Refusal |
| --- | --- | --- |
| 1 | The key is live | 401 saying which of missing, unknown, revoked or expired it was, never repeating the key. The caller's address is counted among the refused and named once in the daemon log |
| 2 | The server is not stopping | 503 with `Retry-After` set to `busy_retry_after`; see [Drain at stop](#drain-at-stop) |
| 3 | The person may use the command | 403 `permission_error` naming the command and whose setting (their own or their team's) refused it |
| 4 | The command's head is running, and splice can write its ledger | A head that is down, or a ledger splice cannot write (a 500), is splice's failure, never the upstream's, and is recorded as `splice_error` |
| 5 | `[server.state]` says `up` | 503 with `Retry-After` and the source's words ([External upstream state and readiness](#external-upstream-state-and-readiness)) |
| 6 | At least one server of the provider is up | 503 naming the provider and each upstream, with `Retry-After` set to the seconds until they are next checked |
| 7 | The laptop's splice is at or above `[server.client] minimum` | The notice replaces the turn: a 200 in the conversation by default, or the 400 or 426 you set. It reaches no upstream and takes no cap |
| 8 | No budget that blocks is spent | 400 naming the budget (a `warn` budget serves and reads over) |
| 9 | `tpm_per_person`, then `inflight_total` and `inflight_per_upstream`, then the person's `inflight_per_person` and `rpm_per_person` | A 429 with `Retry-After` for a person's caps; `busy_status` (429 or 503) with `Retry-After: busy_retry_after` for the server's. Each names the cap, and a refused turn holds nothing |

Every turn that reaches step 2 leaves one row in the ledger however it ends, refused ones included, and a person's next turn waits for the row of the one before, so a budget or token cap is never read without it. A chat completion and a turn at the door meet the same steps.

### Routes the listener answers

| Route | Key | What it is |
| --- | --- | --- |
| `GET /health` | none | `200 {"status":"ok"}`, or `503 {"status":"draining"}` while the server stops |
| `GET /server/signin`, `POST /server/signin/token` | none | The sign-in a laptop starts from and completes ([Sign in](#sign-in-with-your-identity-provider)). 404 without `[server.signin]` |
| `GET /server/install` | none | The client bootstrap script ([Client distribution](#client-distribution)) |
| `GET`/`HEAD /server/forward-auth` and its `login` and `callback` | its own check | The dashboard auth check ([Forward auth](#forward-auth-for-your-dashboards)) |
| `GET /` | any live key | The commands this server offers, each with its head, models and whether it runs |
| `GET /server/profile` | any live key | What a laptop builds its commands from |
| `POST /server/client/checkin` | any live key | A launcher reports its version; only with `[server.client] checkin = true` |
| `POST /server/otlp/v1/{logs,metrics,traces}` | any live key | The telemetry relay; only with `[server.telemetry]` |
| `GET /<command>/launch`, `ANY /<command>/v1/...` | any live key | A served command: Claude Code's turns, and OpenAI-style requests for a provider that speaks `openai-chat` |
| `POST /door/v1/messages`, `.../count_tokens`, `GET /door/v1/models` | any live key | [The team door](#the-team-door) |
| `ANY /server/mod/<name>/...` | any live key | [Mode routes](#mode-routes) |
| `/server/api/...`, `GET /server/metrics` | an admin's key | [Admin routes](#admin-routes-over-the-listener) |

Any other first path segment is a 404 naming the commands the server offers. The listener speaks HTTP/1.1. The [CLI reference](cli-reference.md#remote-server-mode-listener) lists every route with the code that serves it.

## Configure a server

You can write the `[server]` table by hand, as below, or fill in a form on the console's Server page, which writes the same table and can start the listener without restarting splice ([Set up a server from the console](#set-up-a-server-from-the-console)).

```toml
[server]
listen = "0.0.0.0:3443"
commands = ["claude-team"]
tls_cert = "/etc/splice/tls/fullchain.pem"   # both, or neither when a proxy in front of it speaks TLS
tls_key = "/etc/splice/tls/privkey.pem"
trusted_proxies = ["192.0.2.10"]             # replace with your proxy's address; omit without a proxy
admins = ["ops@team.example"]
keepalive_seconds = 10                       # keeps a streamed turn's connection alive through a long prefill

[server.limits]
inflight_per_person = 3                      # 0, or no line, is no cap
rpm_per_person = 30
tpm_per_person = 200000                       # tokens of a person's turns that ended in the last minute
inflight_total = 8                           # the whole server's turns in flight at once

[server.client]
minimum = "0.6.0"                            # an older splice is told, in the conversation, to run `splice upgrade`

[server.telemetry]
forward_to = "http://otel.team.example:4318" # your OTLP/HTTP collector; each person's Claude Code telemetry goes there
```

| `[server]` key | Default | Meaning |
| --- | --- | --- |
| `listen` | `""` (off) | `host:port`, such as `0.0.0.0:3443`, `[::]:3443` or `gateway.team.example:443`; there is no implicit port |
| `commands` | empty | What key holders may use: a head's command or key, or a provider key |
| `tls_cert`, `tls_key` | unset | PEM certificate chain and unencrypted PKCS#8 PEM private key, both or neither; relative to the config folder |
| `trusted_proxies` | empty | Addresses or CIDRs whose `X-Forwarded-*` headers are trusted |
| `admins` | empty | Admin owner IDs (emails or plain IDs) |
| `admin_cidrs` | empty (unrestricted) | Where admin routes may be reached from ([below](#admin-addresses-and-the-audit-log)) |
| `keepalive_seconds` | 0 | SSE keepalive for streamed turns ([below](#keepalive-through-a-long-prefill)) |
| `stream_idle_seconds` | 0 | End a streamed answer that falls silent this long after its first word ([below](#pool-limits-draining-and-stalled-streams)) |
| `drain_seconds` | 0 | At stop, give the answers in flight this long to reach their clients ([below](#drain-at-stop)) |
| `drain_max_seconds` | 900 | The most `drain_seconds` may be, 1 to 3600 |
| `key_prefix` | `spk_` | The mark on newly minted keys ([below](#key-format-and-import)) |
| `metrics_prefix` | `splice_server_` | Prefix of every Prometheus series ([below](#prometheus-metrics)) |

Every key, including `[server.limits]`, `[server.budgets]`, `[server.teams]`, `[server.reference]` and `[server.export]`, is in the [Configuration Reference](configuration-reference.md#server-mode). A command is a head's command or key, or the key of a provider served at the [team door](#the-team-door) with no head. A server serves only heads and providers that sign with an API key or run on your own hardware.

If your existing TLS key is in another format, convert it to an unencrypted PKCS#8 PEM in a new, owner-only file, then point `tls_key` at that file:

```bash
(umask 077; openssl pkcs8 -topk8 -nocrypt -in original.pem -out splice-key.pem)
```

Run `splice check-config` before you restart: it prints every finding at once and starts nothing. `splice listeners` prints the address the daemon will listen on for the server ([below](#checking-the-handover)).

### Set up a server from the console

Open the console's **Server** page (`server.html`; see [The console's Server page](#the-consoles-server-page)). On a daemon that is not serving, the page shows a setup flow instead of the dashboard. It needs no edit of `splice.toml` by hand and no restart of splice.

The page has three parts, top to bottom:

1. **A hero** that says where you are: **Serve a team from one Splice gateway** when `splice.toml` has no `[server]`, or **Team server is configured and stopped** when it has one. The sentence under the title is the daemon's own reason: `Team server mode is not configured yet. Choose a listen address and one or more servable commands to start.` before any `[server]` exists, and afterward what stopped it (`server mode is stopped` after a stop, `server mode did not start on <listen>: <why>` after a failed start, or `this daemon runs no server: splice.toml has no [server]` when the daemon booted without one and you only saved). When a `[server]` exists, a **Start Server** button sits beside it.
2. **Two readiness cards.** **Configuration file** shows the path of `splice.toml` and, when the file cannot be read, why. **Servable commands** counts the commands in `splice.toml` that can be served to a team, and lists each one that cannot with its reason (each row carries a **Personal plan** badge, whatever the reason). With none servable it offers an **Open Providers** link: add an API-key or self-hosted provider there first.
3. **The setup card**, titled **Configure & start Team Server** (or **Server configuration** once a `[server]` exists), with a live preview of the TOML it will write.

| Field | Default | What it sets |
| --- | --- | --- |
| **Listen address** | `0.0.0.0:3443`, or the configured `listen` | `listen`. Two presets fill it in: `0.0.0.0:3443 · LAN / proxy` and `127.0.0.1:3443 · Loopback proxy`. A blank field is refused (see below) |
| **Commands to serve** | The configured commands that are servable, else the first servable one | `commands`. One checkbox per servable command, labelled with its provider, dialect and auth kind. A command that cannot be served to a team (a personal plan login, a name two heads share, a name that is also another provider's key) has no checkbox |
| **Admin emails (optional)** | The configured `admins` | `admins`: emails, comma-separated, who may call `/server/api/*` and scrape `/server/metrics` |
| **Drain timeout (seconds)** | The configured `drain_seconds`, or 60 when it is 0 | `drain_seconds`, from 0 to the server's `drain_max_seconds` (900 unless you set it). How long a stop lets answers in flight finish ([Drain at stop](#drain-at-stop)) |
| **Direct TLS** (collapsed unless set) | The configured pair | `tls_cert` (certificate chain, PEM) and `tls_key` (unencrypted PKCS#8 PEM). Leave both empty when a proxy in front speaks TLS. Relative paths are read from the config folder |

The **Live [server] TOML preview** redraws on every keystroke, with a **Copy TOML** button. It shows the `[server]` keys the form edits: `listen`, `commands`, `admins` when you list any, `drain_seconds` when above 0, and the two TLS paths when filled in. It is a preview of those keys, not of the whole table: every other `[server]` key you already have stays as it is.

Two buttons apply the form. **Configure & Start Server** saves and then starts the listener. **Save config only** saves and leaves the listener as it was. Both send the form to `POST /api/server/configure` ([below](#lifecycle-routes-on-the-control-plane)). The result is written under the card: `Configured and serving on <listen>`, `Configuration saved to splice.toml.`, the reason a start failed, or the list of findings (`server.commands: …`) that refused the save.

What **configure** does to `splice.toml`:

- It reads the file as it is on disk and changes only the keys the form owns: `listen`, `commands`, `admins`, `tls_cert`, `tls_key` and `drain_seconds`. Every other `[server]` key and sub-table (`[server.limits]`, `[server.signin]`, `[server.budgets]` and the rest), every other table, every comment, blank line and your ordering are kept byte for byte. The write is a key-by-key edit, not a regeneration.
- `admins` is replaced by what you send, so an emptied field clears the list. `tls_cert` and `tls_key` are replaced the same way, so emptying both turns direct TLS off. A `drain_seconds` the form leaves out keeps its current value.
- A key whose new value is its default (`drain_seconds = 0`, `admins = []`) is removed from the file rather than written.
- The old file is first copied to `~/.splice/state/config-backups/` as `splice.toml.bak-<UTC second>-<hash>` (the newest 10 are kept, owner-only), the new text is checked by the same loader the daemon boots with, and the swap is atomic. A save that finds the file changed since it read it writes nothing and says so. A file that is a symlink stays a symlink, and the edit lands at its target.

A configure that would leave `[server]` with any boot finding writes nothing: splice.toml is byte-identical afterward, and the reply is a 400 with every finding. The whole `[server]` table is checked, so a finding already in a hand-written `[server.signin]` refuses a configure too. The ones the form can cause:

| You sent | The finding (`path: message`) |
| --- | --- |
| No `listen`, or no host and port | `server.listen: must be an address and a port to listen on, as in "0.0.0.0:3443"` |
| A port outside 1 to 65535 | `server.listen: its port is outside 1-65535` |
| No commands | `server.commands: list at least one command to serve; the commands here are <every head command and provider key>` |
| A command nothing runs | `server.commands: '<name>' is no command a head or provider here runs; the commands here are …` |
| A command on a personal plan login | `server.commands: '<name>' signs with a personal plan login (<login>), and such a plan's terms are for one person, so it is not served to a team's keys; serve a command on an API-key or self-hosted provider` |
| A command two heads share, or a head's command that is another provider's key | `server.commands: '<name>' names more than one head (…); name one`, or `… rename one so that the name means one provider` |
| The command `server` | `server.commands: no served command may be named 'server': that path on the listener is the server's own API` |
| Only one of the TLS pair | `server.tls_key` or `server.tls_cert`: `tls_cert and tls_key go together: set both to serve HTTPS, or neither behind a proxy that does` |
| A PEM file that cannot be read | `this file cannot be read; fix the path (a relative one is under splice.toml's directory) or the file's permissions` |
| A key that is not unencrypted PKCS#8 | `server.tls_key: must be an unencrypted PKCS#8 key …` (convert it as shown under [Configure a server](#configure-a-server)) |
| An admin that is no email | `server.admins: each entry must be a person's email` |
| `drain_seconds` above `drain_max_seconds`, or negative | `server.drain_seconds: must be 0 (no drain) or a number of seconds up to <drain_max_seconds>, which a stop waits out` |

A body that is not a JSON object, or whose fields have the wrong type, is refused before any of this with a one-line 400 (`commands must be a JSON array of command names`, `admins must be a JSON array of emails`, `tls_cert must be a string path or null`, `drain_seconds must be a whole number of seconds`, `start must be true or false`). A `splice.toml` that no longer parses is a 500 saying so: `splice.toml on disk does not parse, so [server] cannot be edited: …`. Fix the file first (`splice check-config` lists what is wrong).

Serving `claude-team` on loopback with one admin and a 90-second drain, a configure adds this to a file that had no `[server]`:

```toml
[server]
listen = "127.0.0.1:3443"
commands = ["claude-team"]
admins = ["ops@team.example"]
drain_seconds = 90
```

#### Starting and stopping without a restart

Starting and stopping the listener happens inside the running daemon, on the control plane, with no restart of splice and no change to the heads. The daemon serves the new `[server]` as soon as the reply says `started`.

- **Start** (the **Start Server** button, `POST /api/server/start`; **Configure & Start Server** does the same after its save) reads `splice.toml` again, checks `[server]` as boot does, and opens the listener on `listen` with the daemon's running heads. If a server is already running, it is stopped first, the same way a stop is (it drains), and started again from the file. That is what **Restart server** does, and it is how a hand edit to a `[server]` key, such as `[server.limits]` or `[server.budgets]`, takes effect without restarting splice. Two are read only when splice boots: `[server.probe]`, and a `[server.upstreams.<provider>]` table added or removed. Run `splice restart` after you change either: a start that finds one changed since the daemon booted serves, and its reply says so with `restart_required` true.
- **Stop** (**Stop server**, `POST /api/server/stop`) closes the listener the way the daemon's own stop does: new keyed requests get the drain's 503, `GET /health` says `draining`, and answers already begun get up to `drain_seconds` to finish ([Drain at stop](#drain-at-stop)). The reply comes after the listener is closed. The rest of the daemon keeps running. A stop is not saved: `[server]` stays in `splice.toml`, so the next time the daemon boots, it serves again. To keep it off, remove `[server]` (or set `[share]`, which a server cannot run beside).
- A live start binds `listen` itself. It does not take over a systemd socket and it does not lay one. The zero-cut arrangement in [Restarting without cutting turns](#restarting-without-cutting-turns) comes from `splice restart` as before.
- A live start reuses the heads the daemon is already running. After you add or change a head or provider, run `splice restart` before you serve it.
- In the moments of the daemon's own boot, before its heads are up, a start answers `restart splice to start team server mode` with `restart_required` true.
- If the listener cannot open (the address is in use, a PEM is unreadable), the reply says `server mode did not start on <listen>: <why>`, the daemon log carries `[server] not serving on <listen>: <why>`, and the rest of the daemon keeps serving ([What refuses to start](#what-refuses-to-start)). The form's save has already happened by then; fix the cause and press **Start Server**.

#### Lifecycle routes on the control plane

The console, and any script, use these routes on the loopback control plane (`http://127.0.0.1:<control_port>`, 3096 by default). They answer only requests whose `Host` is a loopback name (`127.0.0.1`, `localhost` or `[::1]`); any other name is a 403 `splice serves loopback names only (127.0.0.1, localhost, [::1])`. Each needs the management key as `Authorization: Bearer <key>` (the console sends its own console key, which opens the same routes). A missing or wrong key is a 401 `{"error":"unauthorized"}`. See [Local daemon: control and console](cli-reference.md#local-daemon-control-and-console) for the key and the rest of the control plane. Errors are `{"error": "<sentence>"}`.

| Route | Body | Answer |
| --- | --- | --- |
| `GET /api/server/status` | none | Always 200, whether or not server mode is on. See below |
| `POST /api/server/configure` | `{"listen", "commands", "admins"?, "tls_cert"?, "tls_key"?, "drain_seconds"?, "start"?}` | 200 `{"configured": true, "started", "running", "restart_required", "reason", "listen"}`; 400 with `error` and `findings: [{"path","message"}]` for every finding, or a one-line `error` for a malformed body; 500 when splice.toml does not parse; 503 on a build with no config writer |
| `POST /api/server/start` | none (`{}`) | 200 `{"started", "running", "restart_required", "reason", "listen"}`; 400 when `splice.toml` has no `[server]` `listen` (`splice.toml has no [server] listen address configured`) or has findings (as above); 409 `{"started": false, …, "error": "<reason>"}` when the listener would not open; 500 when splice.toml does not parse |
| `POST /api/server/stop` | none (`{}`) | 200 `{"stopped": true, "running": false, "reason"}`, where `reason` is `server mode is not running` when nothing was running; 409 `{"stopped": false, "running": true, "error"}` if it did not stop |
| `POST /api/server/keys/import` | `{"person", "prefix", "hash", "expires_at"?, "revoked_at"?, "team"?, "device"?, "name"?}` | 201 with the key's row (never the hash) and `team` when given; 400 saying what to send; 409 `that key hash or prefix already exists`; 409 with the reason server mode is off when it is not running |

`configure`'s `listen` and `commands` are required. `admins`, `tls_cert`, `tls_key` and `drain_seconds` are optional, and a field you leave out keeps its value in the file (`tls_cert` or `tls_key` set to `null` or `""` clears it). `start` defaults to `true`: send `"start": false` to save only. The reply to a save with `start: false` is `{"configured": true, "started": false, "running": <whether it was already running>, "restart_required": false, "reason": null, "listen": …}`, and a running listener keeps serving the configuration it started with until you start it again. A configure that saved but whose start failed is still a 200, with `started: false`, `running: false` and the failure in `reason`.

`GET /api/server/status` reads `splice.toml` from disk on every call, so a hand edit shows at once, and takes `running` from the live listener:

```json
{"enabled": true, "running": false,
 "reason": "server mode is stopped",
 "listen": "0.0.0.0:3443", "tls": false, "tls_cert": null, "tls_key": null,
 "commands": ["claude-team"], "admins": ["ops@team.example"],
 "drain_seconds": 60, "drain_max_seconds": 900, "key_prefix": "spk_",
 "backup_configured": false,
 "eligible_commands": [{"name": "claude-team", "provider": "teambox", "dialect": "openai-chat", "kind": "head", "auth_kind": "api-key"}],
 "ineligible_commands": [{"name": "codex", "provider": "codex", "dialect": "openai-responses", "kind": "head", "auth_kind": "chatgpt-oauth",
   "reason": "Uses a personal plan login (Codex (ChatGPT)), which is licensed for one person and cannot be served to a team. Add an API-key or self-hosted provider to serve a team."}],
 "state": null, "dynamic_upstreams": [], "config_path": "~/.config/splice/splice.toml"}
```

| Field | Meaning |
| --- | --- |
| `enabled` | `splice.toml` has a `[server]` table with anything in it |
| `running` | The listener is open now |
| `reason` | Why it is not running, in words to act on; null while running. `Team server mode is not configured yet. …` when `splice.toml` has no `[server]`; otherwise the daemon's own words (`server mode is stopped`, `server mode did not start on <listen>: <why>`, `this daemon runs no server: splice.toml has no [server]`). `splice.toml does not parse: …`, when the file is unreadable, takes precedence |
| `listen`, `tls`, `tls_cert`, `tls_key`, `commands`, `admins`, `drain_seconds`, `drain_max_seconds`, `key_prefix` | The table as `splice.toml` declares it. `listen` is null when blank, and `tls` is true when both PEM paths are set |
| `backup_configured` | `[server.backup]` names a `to` |
| `eligible_commands` | Every head command and every provider with no head that can be served to a team: `name`, `provider`, `dialect`, `kind` (`head` or `provider`) and `auth_kind` |
| `ineligible_commands` | The same shape plus `reason`, for each that cannot: a personal plan login, a name two heads share, a head command that is also another provider's key, a head whose provider is not declared, or the reserved name `server` |
| `state` | The live `[server.state]` reading (`state`, `until`, `message`, `last_error`, `last_checked`) while running with `[server.state]` set, else null |
| `dynamic_upstreams` | The providers that have a `[server.upstreams.<provider>]` source |
| `config_path` | The `splice.toml` the daemon edits |

The other control-plane routes a server has (`/api/server/keys`, `/people`, `/teams`, `/upstreams`, `/budgets`, `/usage`, `/audit` and `/backup`) answer 409 with the reason from `status` while server mode is not running. They are listed in the [CLI reference](cli-reference.md#local-daemon-control-and-console).

#### Importing a key from the page

The **Keys** panel's **Import key** switch swaps the mint form for one that posts to `POST /api/server/keys/import`: **person** email, **prefix**, **SHA-256 hex** (64 characters), and optional **team** and **device**. Paste the hash, never the key; the page does not hash for you ([Key format and import](#key-format-and-import) shows how to compute it). On success it says `Imported key <prefix> for <person>` and returns to the mint form; a duplicate or a bad field shows the daemon's sentence. The page does not offer `expires_at`, `revoked_at` or `name`; send those through the route. An import is audited as `key.import`, with `control` as the actor.

### What refuses to start

A finding anywhere in `[server]` keeps the team listener off, including an unknown key that might restrict access. A leftover `[share]` table is reported and left out; the server listener opens beside it. Other parts of the daemon can still run. `splice doctor` lists what is off and why, without printing setting values.

The boot findings for `[server]` are:

| Where | Refused |
| --- | --- |
| `listen` | Not a host and a port, or a port outside 1 to 65535 |
| `commands` | None listed; a command no head or provider here runs; a command named `server`; a name that matches more than one head; a head's command that is also another provider's key (rename one so the name means one provider); a command whose provider signs in with a person's plan login (a Claude or ChatGPT subscription, for example), since a plan's terms are for one person |
| `tls_cert`, `tls_key` | Only one of the two; a file that cannot be read; a key that is not unencrypted PKCS#8 |
| `trusted_proxies`, `admin_cidrs`, `admins` | An entry that is not an address or prefix, or not an email |
| `[server.limits]`, waits | A negative cap or wait; `busy_status` other than 429 or 503; `drain_max_seconds` outside 1 to 3600; `drain_seconds` above `drain_max_seconds` |
| `[server.client]` | A `minimum` that is no version; a `download_url` that is not http(s); a `version_header` that is no header name; an `outdated_status` other than 200, 400 or 426 |
| `[server.aliases]` | A key that is not one path segment after a `/`; the same alias written twice; an alias that takes `/server`, `/health`, `/door` or a served head's key or command; a target that is neither `door` nor a served head |
| `[server.signin]` | An issuer that is not https (off this machine); a blank `client_id`; a blank `client_secret_env`; `domains` empty or malformed; `key_days` below 1; a negative `rate_per_minute`; a `hosted_domain` that is not a domain name |
| `[server.forward_auth]` | See [the table below](#forward-auth-for-your-dashboards) |
| `[server.telemetry]` | A `forward_to` that is no http(s) URL; identity attribute names that are blank or not three different names |
| `key_prefix`, `metrics_prefix` | A mark that does not fit the [key format](#key-format-and-import); a Prometheus prefix that is not a valid name or starts with `__` |
| `[server.state]`, `[server.probe]` | See [External upstream state and readiness](#external-upstream-state-and-readiness) |
| `[server.cost_meters.<name>]`, `[server.export]`, `[server.backup]`, `[server.budgets]`, `[server.reference]`, `[server.teams]` | See their sections below; a bucket target with no `access_key_env` or `secret_key_env`, an `every` that is no duration, a budget that is not above 0 |
| `[[providers.<p>.upstreams]]` | See [Several model servers behind one provider](#several-model-servers-behind-one-provider) |
| `[modes.<name>] server_routes` | A mode named `server`, `door` or `health`, or one of the `[server] commands` |

`splice check-config --fix` offers an interactive fix session for these. The failures that leave the daemon running without server mode are:

- the address cannot be bound, or the PEM files cannot be read when the listener opens;
- `[server.forward_auth] client_secret_env` names a variable that is unset or empty;
- `[server.backup]` is set, the disk holds none of the state files, and the backup store cannot be reached or holds a corrupt snapshot ([Durable state snapshots](#durable-state-snapshots)).

The daemon log then carries `[server] not serving on <listen>: <why>`, and every `splice server` verb answers `server mode did not start on <listen>: <why>` (exit 1). With no `[server]` at all the answer is `this daemon runs no server: splice.toml has no [server]`.

### Where the secrets come from

`client_secret_env`, `access_key_env`, `secret_key_env` and the other `*_env` keys name environment variables, never hold the secret. The daemon reads them from its own environment, which under `splice.service` is the unit's and not your shell's. Put them in a drop-in that points at an owner-only file:

```ini
# systemctl --user edit splice.service
[Service]
EnvironmentFile=%h/.config/splice/server.env
```

A variable named in `[server.signin]` that is unset logs `[server] sign-in: <NAME> is not set, so the identity provider will refuse every code` and the server still starts. See [Architecture and troubleshooting](architecture-and-troubleshooting.md#logs-and-records) for where the daemon log is.

## Restarting without cutting turns

A turn can run for minutes. Two settings and one systemd socket decide whether a restart, an upgrade or a stop cuts the turns in flight.

```toml
[server]
listen = "0.0.0.0:3443"
commands = ["claude-team"]
drain_seconds = 300         # at stop, answers already begun get up to this long to reach their clients
drain_max_seconds = 900     # the most drain_seconds may be set to (1 to 3600; 900 when left out)
stream_idle_seconds = 120   # separate: end a streamed answer that goes silent mid-answer
```

### Drain at stop

When the daemon starts to stop, from its first moment:

- every new turn, and every other request a key makes except the read-only checks below, is a 503 with `Retry-After` set to `[server.limits] busy_retry_after` (5 seconds by default), in the shape its client reads;
- [`GET /server/people/{person}/status`](#check-key-status-and-watch-revocations) and the [forward-auth check](#forward-auth-for-your-dashboards) keep answering while the listener drains. A worker that is handing over to its successor (a restart or an upgrade) refuses them with the same 503;
- `GET /health` answers `503 {"status":"draining"}`, so a load balancer sends the server no more;
- every answer the listener has already begun, a turn's or any other (a download, a mode's long poll, the drain's own 503s), gets up to `drain_seconds` to reach its client, and at least one second; then the listener closes.

A stream still unwritten when the time is up is cut, the log says `[server] stop: N answer(s) still unwritten after the drain, M of them turns; they are cut`, and the client's Claude Code retries the turn as it retries any cut turn. With `drain_seconds` at 0 the listener gives answers only its one second.

`drain_seconds` may not exceed `drain_max_seconds`, which defaults to 900 and may be set from 1 to 3600. A positive `drain_seconds` widens the daemon's whole cooperative stop by the drain plus 5 seconds of listener teardown, so the server gets its full drain and the heads still keep their own stop budget afterward. `splice restart` widens its wait the same way and prints `splice: waiting up to Ns for in-flight turns to finish before the daemon stops`, so it does not escalate to SIGTERM in the middle of a drain.

The unit splice lays gives a stop 75 seconds (`TimeoutStopSec=75`). If a stop under systemd (`systemctl --user stop splice.service`, a reboot) should wait out a long drain, raise the timeout above the daemon's own stop (55 seconds, plus `drain_seconds`, plus 5 seconds, plus 2 seconds of halt grace), in a drop-in:

```ini
# systemctl --user edit splice.service
[Service]
TimeoutStopSec=370
```

That value suits `drain_seconds = 300`: 55 + 300 + 5 + 2 = 362 seconds, with a margin. A restart that goes through `systemctl --user reload` is not bound by this timeout; see below.

### Zero-cut restarts with systemd socket activation

Without socket activation the team listener is a port the old daemon holds. At a restart the old daemon drains up to `drain_seconds` and closes it, and only then can the next daemon bind: connections in that stretch are refused. The next daemon waits for the old one's daemon lock for about 57 seconds, so a drain longer than that does not fit this arrangement.

With socket activation systemd holds the port, so there is never a moment with nobody listening. The team server listener adopts a socket named `server` (`FileDescriptorName=server`) on its configured address. Unlike `control` and `head-*`, which must be loopback, the `server` socket may be on any IPv4 or IPv6 address, including `0.0.0.0` and `[::]`, and a dual-stack socket that `ListenStream=3443` opens satisfies `listen = "0.0.0.0:3443"`.

You do not write the unit. Under `splice.service`, `splice restart` lays one socket unit per listener from `splice.toml`, in splice's own unit folder (`$XDG_DATA_HOME/systemd/user`, `~/.local/share/systemd/user` by default), when `[server] listen` is an IP literal:

```ini
# ~/.local/share/systemd/user/splice-server.socket (laid by splice restart; the file starts with a splice-owned comment)
[Unit]
Description=Splice's server port, held across daemon restarts so a request waits for the next daemon

[Socket]
ListenStream=0.0.0.0:3443
FileDescriptorName=server
Service=splice.service

[Install]
WantedBy=sockets.target
```

For `listen = "[::]:3443"` the line is `ListenStream=[::]:3443`. A `listen` written as a host name gets no socket unit and binds its own port, since systemd's `ListenStream=` takes an address. The daemon's unit carries the other half: `ExecReload=/bin/kill -HUP $MAINPID` tells its launcher to start the next daemon beside the running one on the same sockets, and `KillMode=mixed` leaves a stopping daemon its drain. `splice restart`, `splice upgrade` and the console's Restart take this road, and so does `systemctl --user reload splice.service`.

The first `splice restart` after you add or move `[server] listen` hands the ports to systemd, and that restart stops the daemon first, so it cuts the turns in flight once. It waits for running compactions before it does:

```text
splice: handing splice's ports to systemd, so a restart's requests wait for the next daemon; this restart stops the daemon first
```

Every restart after it is zero-cut. Run that first restart from a terminal: one started inside `splice.service` leaves the ports to the daemon and says so. A unit of the same name in `~/.config/systemd/user` overrides splice's laid unit, and splice names the override when it lays.

If you manage the units yourself, the daemon matches a handed socket by name, never by position, and it refuses to boot unless `control` is among them. A hand-written pair for the default control port:

```ini
# ~/.config/systemd/user/splice-control.socket
[Unit]
Description=Splice control port

[Socket]
ListenStream=127.0.0.1:3096
FileDescriptorName=control
Service=splice.service

[Install]
WantedBy=sockets.target
```

```ini
# ~/.config/systemd/user/splice-server.socket
[Unit]
Description=Splice team server port

[Socket]
ListenStream=0.0.0.0:3443
FileDescriptorName=server
Service=splice.service

[Install]
WantedBy=sockets.target
```

The control port is `[daemon] control_port` (3096 by default) and must match the socket. A head's socket is named `head-<key>`; a head with no socket binds its own port. A socket whose name `splice.toml` no longer has, or whose port it moved, stays with systemd and the listener binds the port the file names. The daemon refuses to boot on a hand-off it cannot trust (a name passed twice, a descriptor that is no listening TCP socket, a `server` socket on another address than `[server] listen`), listing every reason and binding nothing. It checks the hand-off before it asks a running daemon to hand over, so a refused start leaves that daemon serving. After you move `[server] listen` to another address, the console's Restart, the restart after a console save, `splice upgrade` and a `splice restart` started inside `splice.service` are refused until `splice restart` in a terminal has laid the socket again; a reboot before that finds the old socket, and no daemon starts until you run it.

### How the old and new daemon hand over

1. `systemctl --user reload splice.service` (or `splice restart`) signals the unit's launcher, which starts the next daemon beside the running one, on the same sockets.
2. The next daemon asks the running one to hand over (`POST /api/daemon/retire` on the control port, with the management key) and waits for the daemon lock.
3. The running daemon retires. For the server it stops accepting on the `server` socket, so new connections wait in the socket for the next daemon, and closes idle keep-alive connections so those clients reconnect. A request that arrives on a connection still open is refused with the drain's 503 and `Retry-After`, and `/health` of that process says draining. It also stops its background work (the cost meters, the ledger export, the backup timer), writes each key's last-used time, and then releases the lock.
4. The next daemon takes the lock, boots, adopts the same `server` socket by name, and serves new requests at once.
5. The old daemon keeps serving the answers it had begun, including each stream, until each reaches its client, for up to the larger of 15 minutes and `drain_seconds`. Then it closes its listener, writes the ledger rows of the last turns, and exits. Whatever is still unwritten at the end is cut, and its client retries.

A stop signal during step 5 ends the wait and cuts what is left. How the heads' own turns finish across the same hand-over is in [Architecture and troubleshooting](architecture-and-troubleshooting.md#long-session-reliability).

### Checking the handover

```bash
splice listeners                           # one line of JSON; the server row appears when [server] listen is set
systemctl --user status splice-server.socket
splice restart
```

```json
{"listeners": [
  {"role": "control", "name": "control", "bind": "127.0.0.1", "port": 3096},
  {"role": "server", "name": "server", "bind": "0.0.0.0", "port": 3443}
]}
```

`splice listeners` exits 3 with the findings on stderr when boot would refuse the file. It exits 0 and lists only active listeners when one is off. The daemon log says which sockets it adopted:

```text
[daemon] socket-activation: inherited=2 self-bound=0
```

`inherited` counts the listeners served from a handed socket and `self-bound` the ones that opened their own port. A hand-off the daemon refused is logged as `[daemon] socket activation refused; nothing was bound:` with each reason, and the daemon exits 78, which the launcher does not count as a crash of the release.

## Give each person a key

```bash
splice server key create --person ann@team.example --name laptop --expires 90d   # prints the key, once
splice server key list --person ann@team.example
splice server key revoke spk_ab12cd34                # one key, by the prefix the list shows
splice server key revoke-person ann@team.example     # every key of someone who left
splice server person set ann@team.example --inflight 5 --rpm 60 --tpm 400000 --upstream gpu-2
splice server team set core --commands claude-team             # the commands a team's people may use
splice server person set ann@team.example --commands all       # a person's own setting wins over their team's
```

A person runs Claude Code against a command with their key, as against any Anthropic-compatible gateway:

```bash
ANTHROPIC_BASE_URL=https://gateway.team.example:3443/claude-team ANTHROPIC_API_KEY=spk_… claude
```

| Situation | Answer |
| --- | --- |
| `GET /health` | Open |
| Missing, unknown, revoked or expired key | 401 that never repeats the key; nothing reaches the model |
| A revoke | Holds from the key's next request |
| Past a cap | 429 with `Retry-After` naming the cap; everyone else is still served |
| A command the person may not use | 403 naming it. Someone neither a team nor their own setting names may use every command |
| A splice older than `[server.client] minimum` | Answered in the conversation with the version it runs, the minimum and `splice upgrade`; reaches no model. A chat completion and a turn at the door meet the same minimum |

The server keeps each key only as its SHA-256, bound to the owner ID (see [Disk and privacy](disk-and-privacy.md#credentials-and-keys)). A key's name is one line of at most 64 characters; `--expires` takes a whole number and `s`, `m`, `h`, `d` or `w`. The caps `person set` takes are whole numbers: `--inflight` and `--rpm` at 0 are no cap, and `--tpm` is above 0. `default` in place of a cap or of `--commands` takes the person's own setting back. They hold from the person's next turn. An admin's key also manages keys over the listener at `/server/api/keys`.

A team whose own launcher wraps Claude Code can point the minimum at that launcher instead:

```toml
[server.client]
minimum = "0.10.0"
version_header = "x-team-launcher"     # read the version from this header ("team-launcher/0.10.2" reads as 0.10.2); x-splice-client when left out
outdated_status = 426                   # 200 (the default) tells it in the conversation; 400 or 426 (Upgrade Required) refuses the turn
outdated_message = "Run team-update: {version} is older than {minimum}."   # splice's own words when left out
checkin = true                          # take POST /server/client/checkin {"version": "0.10.2"} under a person's key
```

With `checkin`, a launcher that sends no version on each turn reports it once at `POST /server/client/checkin`; the server keeps each person's latest report in memory (a restart forgets it) and judges their turns by it while a turn names no version itself. The answer says the version kept, the minimum and whether it is served. A body past 4 KiB is a 413 and one that is anything but `{"version": "<version>"}` is a 400. A request that names no version and has no check-in is served, as a script's always was.

A client that cannot change its base path, such as an OpenAI tool fixed on `/v1`, reaches a command through a path alias:

```toml
[server.aliases]
"/v1" = "claude-team"   # /v1/chat/completions, /v1/models, /v1/messages and /v1/messages/count_tokens are claude-team's
```

An alias uses the target route's key checks, command grants, caps and client minimum. Its name is one path segment after `/` and cannot take `/server`, `/health`, `/door` or a served command's name. Target a served head by key or command, a served `openai-chat` provider by key for [native OpenAI routes](#openai-compatible-clients), or `"door"` for the team's Anthropic Messages, token counts and model discovery. The door does not serve OpenAI Chat Completions.

### Owners without an email

Use the same owner ID for keys, limits, budgets, and usage. Email owners keep their existing normalization. Plain IDs such as `docs-bot` are 1–64 ASCII characters, start and end with a letter or digit, may contain `-` and `_` in between, and are stored lowercase. Whitespace is not allowed.

```bash
splice server person set docs-bot --team docs
splice server key create --person docs-bot --name runner
splice server key list --person docs-bot
splice server usage rows --person docs-bot --since 1h
splice server budget set --person docs-bot --daily-usd 5
# To retire all of this owner's keys:
# splice server key revoke-person docs-bot
```

Set a plain owner's team explicitly; `[server.teams] by_domain` only applies to email owners without an explicit team. `person set <owner-id> --upstream ""` clears their preferred upstream. OpenID Connect sign-in and dashboard forward-auth require an email owner, even for a dashboard admin. A plain owner listed in `[server] admins` can still use the team listener's admin APIs from an allowed address.

```toml
[server.teams]
by_domain = { "team.example" = "core", "partner.example" = "partners" }
```

### Rotate and revoke keys

There is no rotate verb: a key is replaced by minting its successor and revoking the old one.

1. `splice server key create --person ann@team.example --name laptop-2026-12 --expires 90d` prints the new key once. Hand it over by a channel you trust, or let the person run `splice login <server> --key-stdin` with it.
2. `splice server key revoke <prefix>` retires the old one. The prefix is the first column of `splice server key list`; it names a key and is not a secret.
3. When someone leaves, `splice server key revoke-person <owner-id>` revokes every live key they hold, sign-in keys and browser sessions included, and answers how many (`revoked 3 keys of ann@team.example`, or `ann@team.example holds no live key, so none was revoked`). It does not stop their identity provider account from signing in again, so remove them there too.

A revoke replaces the set the listener reads before it returns, so the key is refused on its next request. A revoked key keeps the moment it was first revoked, and a key that is revoked or expired is refused with its own sentence, never the key. A key that signs a laptop in is replaced by signing in again from the same device ([The laptop side](#the-laptop-side)); sign-in keys also expire after `key_days`.

`splice server key list` prints `PREFIX`, `PERSON`, `NAME`, `SOURCE`, `CREATED`, `LAST USED` and `STATE`. The source is `operator` for a key you minted, `signin` for a laptop's sign-in, `browser` for a dashboard session and `import` for an imported one. The state reads `live`, `live until <time>`, `expired <time>` or `revoked <time>`. `--json` prints the daemon's answer whole.

### Key format and import

Keys minted by splice use `<key_prefix><8 lowercase letters or digits>_<secret>`, with a 40-character secret, as in `spk_ab12cd34_…`. The public prefix (`spk_ab12cd34`) is what lists, the audit log, the ledger's device column and revokes name. The server verifies any secret of 32 to 128 letters and digits, so a key from another issuer can keep working. Imported keys from another gateway may keep their original shape: any prefix of 4 to 64 ASCII letters, digits, `_` and `-` (for example `ri_Ab12Cd`), verified by the SHA-256 hash of the complete presented key (16 to 256 printable ASCII characters without whitespace).

| Setting | Rule |
| --- | --- |
| `[server] key_prefix` | Default `spk_`. A letter first, `_` last, at most 24 characters of ASCII letters, digits, `-` and `_`. Only new keys use it; stored keys keep working |
| Existing `spk_` keys | All keep working |
| Imported prefixes | 4 to 64 ASCII letters, digits, `_` and `-`; presented keys of 16 to 256 printable non-whitespace ASCII characters verify by whole-key SHA-256 hash |

To move keys from another server or gateway without moving secrets, an admin posts to `POST /server/api/keys/import` over the listener. The hash is the SHA-256 of the complete key as a person presents it, in lowercase hex:

```bash
printf %s "$THE_KEY" | sha256sum | cut -d' ' -f1
```

```json
{"person": "docs-bot", "prefix": "ri_Ab12Cd", "hash": "<64 hex: SHA-256 of the complete key>",
 "expires_at": "2027-03-01T00:00:00Z", "team": "docs", "device": "runner"}
```

`expires_at`, `revoked_at`, `team`, `device`, and `name` are optional. `expires_at` and `revoked_at` are UTC times (`2027-03-01T00:00:00Z`); a row imported with a `revoked_at` is stored revoked, so a repeat import cannot revive it. `device` and `name` are single-line labels stored on the key row (up to 64 characters), and `team` records the person's team in `people.json` while keeping any other settings already on that person. A success is a 201 whose body is the key's row (never the hash or the key), with `team` when one was given. A bad body is a 400 that says what to send. A duplicate hash or prefix, revoked rows included, is a 409. There is no `splice server` verb for import. The same import is on the loopback control plane as `POST /api/server/keys/import` ([Lifecycle routes](#lifecycle-routes-on-the-control-plane)), and the console's Server page has a form for it ([Importing a key from the page](#importing-a-key-from-the-page)). Each import is recorded in the audit log as `key.import`, with the admin's email as the actor over the listener and `control` over the control plane.

Without a mapping, `person` is the owner the key authenticates and is metered as. To map an external owner to an existing record instead, send `"person": "build-runner", "map_to_person": "docs-bot"` with the same required prefix and hash. Create the target first with `splice server person set docs-bot --team docs`. Omit `team` from a mapped import: the key uses the target's existing settings and cannot map to an admin. Only an admin can set this field on the HTTP import endpoint. There is no CLI verb or flag for the mapping, and the key holder cannot claim it on a request.

### Let a service act for specific owners

Issue a separate service key with JSON at `POST /api/server/keys` on the local control plane (management key), or `POST /server/api/keys` on the team listener (ordinary admin key, subject to `admin_cidrs`):

```json
{"person":"docs-bot","kind":"service","allowed_targets":["alice"],"expires":"30d"}
```

Supply 1–32 distinct canonical owner IDs. The grant is stored with the issued key; it is not inferred from the owner's name or supplied through TOML, a CLI flag, import, or sign-in. Keep the returned key in a secrets store, never in `splice.toml`.

Send the service key as a bearer token or `x-api-key` and exactly one `X-Splice-On-Behalf-Of: alice` header on a supported POST Messages or Chat Completions route. The target must still have at least one live ordinary inference key. Their command grants, caps, budget, team and usage apply. The server audit identifies the acting service with `actor_kind: service`; the actor key and delegation header are not forwarded to the provider. Service keys cannot make ordinary requests, administer the server or open a dashboard, even if their owner is an admin. See the [delegation contract](../specs/delegated-turns.md#listener-behavior) for refusals and audit details.

### Check key status and watch revocations

Use a live **ordinary admin key** in `Authorization: Bearer` or `x-api-key`, subject to the same client CIDR checks as other listener admin APIs. Both reads are non-consuming and return `Cache-Control: no-store`; they do not update last use or rotate a sign-in key. Never put a key in a URL.

- `GET /server/people/{person}/status` returns `live` (any live ordinary inference key), `active_generation` (its newest live key's generation, or `null`), and `revoked_at` (latest ordinary-key revocation in epoch milliseconds, or `null`). Browser sessions and service keys do not count. Expiry can make `live` false without a revocation.
- `GET /server/keys/events` opens a live SSE feed. The initial `resync` event means to read status for the owners you track. Subsequent `revoke` events carry `person` and `revoked_at`; use them to refresh that owner's status, not as proof they have no other live key. There is no historical replay. Re-read status after every reconnect; an expiry alone emits no revocation.

During an ordinary stop, status stays available while the draining listener can authorize read-only checks. A retiring worker hands key state to its successor and refuses protected requests. The feed closes on shutdown or retirement. This is separate from the [dashboard forward-auth setting](#forward-auth-for-your-dashboards).

### Keys never leave the server

A key is the server's secret on the way out too:

- A turn never forwards the caller's own `Authorization` or `x-api-key` to the provider.
- A head sends its provider the headers that provider's `forward_headers` names ([Headers for a gateway in front of a provider](configuration-reference.md#headers-for-a-gateway-in-front-of-a-provider)). One whose value holds a key the server issued, the person's own or anyone else's, anywhere in it, is not sent: the turn is answered without that header, streamed or not, and the daemon log names the header and never the key. The same holds for a browser forward-auth cookie.
- A query parameter carrying a key is dropped, and the log says so without repeating it. The same rule keeps a key out of a mode's headers and query ([Mode routes](#mode-routes)).
- The same scan covers every key a server issued, live or not, whatever its shape. For a key the server minted it looks for the `_<8 characters>_<secret>` anchor. For an imported key it looks for the stored public prefix and, wherever the prefix appears, takes the printable run that follows it (16 to 256 characters), hashes it and looks the hash up. Only a run whose hash is a stored key's is withheld, so text that merely resembles a key, or shares only a public prefix, is sent. The scan holds no key in memory, only hashes.

## Sign in with your identity provider

A team can sign in with its identity provider instead of being handed keys. Register the server as an OpenID Connect client there (Google, Okta, Entra ID or any other) with a loopback redirect, and add a `[server.signin]` table:

```toml
[server.signin]
issuer = "https://accounts.google.com"
client_id = "1234.apps.googleusercontent.com"
client_secret_env = "SPLICE_SIGNIN_SECRET"   # the variable the daemon reads the client secret from
domains = ["team.example"]                  # whose verified emails may sign in
key_days = 30                               # how long a signed-in key lives; 30 when left out
rate_per_minute = 20                        # sign-ins per address a minute; 0 is no cap, 20 when left out
hosted_domain = "team.example"              # optional: also require the ID token's hd claim to equal this
```

`hosted_domain` (for Google Workspace) requires the verified ID token's `hd` claim to match; a matching email suffix alone is then not enough. The server refuses a `redirect_uri` that is not a loopback `/callback`; `splice login` already uses one, `http://127.0.0.1:<a free port>/callback`, so register a loopback redirect the way your provider does for a desktop app.

How a sign-in runs: the laptop asks the server's open `GET /server/signin` for the issuer, client id, authorization endpoint, scopes (`openid email profile`), admitted domains and `key_days` (never the client secret). The browser signs the person in at the provider with PKCE, the code returns to the laptop's loopback listener, and the laptop posts it to `POST /server/signin/token`. The server alone holds the client secret: it trades the code, then checks the ID token before it mints anything: an RS256, RS384 or RS512 signature from a key the provider publishes, the issuer, the audience, the expiry, the nonce, a verified email (`email_verified`), the email's domain against `domains`, and the `hd` claim when `hosted_domain` is set. Every failure is a 401 that says which check refused and mints nothing. A trade past `rate_per_minute` for one client address (read through `trusted_proxies`) is a 429 with `Retry-After`, answered before the provider is asked anything.

## The laptop side

| Step | Command | What happens |
| --- | --- | --- |
| Sign in | `splice login https://gateway.team.example:3443` | Opens the provider's sign-in in the browser and prints its address too, for a browser on another machine. The server trades the code, checks the ID token and mints this device a key, which the laptop keeps in an owner-only file |
| Or keep an issued key | `splice login https://gateway.team.example:3443 --key-stdin` | Reads a key from `splice server key create` on stdin, checks it against the server, says whose it is, and keeps it in the same file. A key the server refuses is said in the server's words and none of it is kept |
| Link one command | `splice remote add https://gateway.team.example:3443/claude-team` | Claude Code gets the key from an `apiKeyHelper`, never from its environment |
| Link everything offered | `splice remote add https://gateway.team.example:3443` | Links every command the server's profile lists |
| Follow changes | `splice remote refresh https://gateway.team.example:3443` | Links new commands and unlinks dropped ones, naming each; your own commands and ones you removed with `splice remote remove` are left alone |
| Pin a window | `splice remote set claude-team --window 64000` | Kept as the command's `window` in `splice.toml` and listed by `splice remote`; `--window server` gives back the server's |
| Forget the key | `splice logout https://gateway.team.example:3443` | Forgets the local key (it does not revoke it on the server) |

- The keys a laptop holds are in `<state>/server-logins` (`~/.splice/state/server-logins` by default), one owner-only file per server and device, and are the only copy; the server keeps a hash.
- Signing in again from the same laptop replaces that device's key: the old one keeps working until the new one is first used, then it is revoked and its list row names the newer key in `superseded_by`. A running session gets the new one the next time Claude Code asks its helper.
- A sign-in the server refuses is a 401 that says why and mints nothing.
- A linked command launches with the context window the server declares for its model.
- Every launch of a linked command names the laptop's splice in an `x-splice-client: <version>` header, beside any `ANTHROPIC_CUSTOM_HEADERS` the shell already sets. That is how `[server.client] minimum` knows which laptops to tell to upgrade.
- `splice remote add <address> --as <command>` names a single link something other than the server's command name.

`GET /server/profile` tells any key holder what the server offers: the key's person, prefix and expiry, each head command with its models and each model's context window, the sign-in's issuer, client id and domains (never the secret), the telemetry relay, the minimum client and the client download URL, each null while the server has none. A provider served only at the team door has no command of its own and is not in the profile's command list.

### Client distribution

```toml
[server.client]
minimum = "0.7.0"
download_url = "https://releases.team.example/splice"
```

Set `download_url` to an HTTPS base hosting `install.sh`, `sha256sums.txt` and the release files. Serve `/server/install` over HTTPS as well, and require HTTPS at every redirect on both paths: the laptop executes the downloaded installer before checksums or attestation can protect it. A new laptop joins with one line:

```bash
curl -fsSL --proto "=https" --proto-redir "=https" https://gateway.team.example:3443/server/install | sh
```

`GET /server/install` returns a POSIX shell wrapper. It downloads the installer over HTTPS, runs it under Bash and checks the installed version against the server minimum before login. The mirror selects the release. The new binary runs `splice login <server>` before `splice remote add <server>`. With `SPLICE_NONINTERACTIVE=1` or by default without terminal output, it leaves enrollment pending and prints those steps. Without `download_url` the route returns 404. An HTTP mirror can be advertised but cannot supply an executable bootstrap (409).

If a reverse proxy terminates TLS, keep the plaintext listener reachable only by that proxy and list only the proxy in `trusted_proxies`. Have the proxy overwrite `X-Forwarded-Proto` with `https` and `X-Forwarded-Host` with the public hostname (and port if nonstandard). Otherwise the bootstrap can generate an `http://` origin for `splice remote add`.

## The team door

Besides each command's own routes, the server answers the same door every local caller has, with a person's key:

| Route | What it does |
| --- | --- |
| `POST /door/v1/messages`, `POST /door/v1/messages/count_tokens` | A turn, or a token count, on whatever provider the model names |
| `GET /door/v1/models` | The models this person may use |

The gateway resolves the model a request names (`claude-<provider>--<id>`, an old head-prefix selector, a `[door.selector_aliases]` entry, or a readable name) to the provider that serves it, and serves the turn on that provider directly; no head is read. The person's allowlist, caps, budget, ledger row and minimum client apply to that **resolved provider**, never to the selector string. A refused provider is a 403 naming it. The models listed are those of the providers `[server] commands` names, by key or by a head that runs one, that the person's allowlist lets them use. The `/<command>/...` routes of existing heads keep working beside the door. `keepalive_seconds` and `stream_idle_seconds` hold on the door as on a command's routes.

## Mode routes

To let a mode answer team requests on the same listener, enable `server_routes` for its manifest name in `splice.toml`. For a mode named `inventory`:

```toml
[modes.inventory]
server_routes = true
server_admin_only = true
```

Restart the daemon, then call `/server/mod/inventory/...` with a live personal key. Without a live key the listener returns 401. A missing or disabled mode returns 404 to an authenticated caller. With `server_admin_only`, callers must be listed in `[server].admins` and satisfy `admin_cidrs` if set; otherwise they get 403. Omit that setting to allow any authenticated key holder.

The mode receives the caller's owner ID, team and admin status, not their key. Of the request's headers it gets only `accept`, `content-type` and `user-agent`, and a header or query parameter that holds a server key is left out. A body is read up to 1 MiB (413 past that) and for at most 30 seconds. A mode that throws is a 500 naming its exception's class. A mode exposed here may not use `server`, `door`, `health`, or a name in `[server].commands` (including the key and command of any head named there). See the [mode route contract](../specs/server-mode.md#mode-routes) for forwarded request fields and limits, and [installing an external mode](modes-and-extensions.md#install-an-external-mode) if the mode is not built in.

## Forward auth for your dashboards

The server can be your reverse proxy's auth check (nginx `auth_request`, Traefik or Caddy `forward_auth`) for the team's dashboards, on the same identities. Admins are always admitted; everyone else must match `allow`.

```toml
[server.forward_auth]
allow = ["ada@team.example", "@team.example"]
browser_origin = "https://dash.team.example"   # turns on browser sign-in; needs [server.signin]
session_seconds = 3600
email_header = "X-Auth-Request-Email"
role_header = "X-Auth-Request-Role"            # optional; values are admin or user
record_key_use = false                         # optional; default true
# A distinct web OAuth registration is optional and uses the same issuer and sign-in policy:
# client_id = "dashboard-web-client"
# client_secret_env = "SPLICE_DASHBOARD_OIDC_SECRET"
```

| Key | Default | Rule |
| --- | --- | --- |
| `allow` | `[]` | Emails or `@domain` entries |
| `browser_origin` | none | HTTPS origin, no path, query or fragment; requires `[server.signin]` |
| `session_seconds` | 3600 | 1 to 86400 |
| `email_header` | `X-Auth-Request-Email` | Must start `X-` or `Remote-`, and not `X-Splice-`, `X-Accel-`, `X-Forwarded-` or `X-Sendfile` |
| `role_header` | none | Same rules, distinct from `email_header` |
| `record_key_use` | `true` | Whether header keys and legacy cookie keys checked here count as used |
| `client_id`, `client_secret_env` | none | A separate web client at the same issuer; if the named variable is unset or empty, the listener refuses to start |

Without the table, the endpoint is a 404.

```mermaid
sequenceDiagram
  participant B as Browser
  participant P as Your reverse proxy
  participant S as splice server
  participant I as Identity provider
  B->>P: GET dashboard
  P->>S: GET /server/forward-auth (cookie)
  S-->>P: 401
  P-->>B: redirect to /server/forward-auth/login?return_to=/
  B->>S: GET /server/forward-auth/login
  S-->>B: 303 to identity provider (PKCE)
  B->>I: sign in
  I-->>B: redirect to /server/forward-auth/callback
  B->>S: callback with code
  S->>S: verify, check domains and hosted_domain, then allow, then mint a browser key
  S-->>B: set __Host-splice-forward cookie, 303 to return_to
  B->>P: GET dashboard
  P->>S: GET /server/forward-auth (cookie)
  S-->>P: 200 + X-Splice-Person, X-Splice-Team, X-Splice-Admin, email/role headers
  P-->>B: dashboard
```

- **Check route:** `GET` or `HEAD /server/forward-auth`. It accepts a key as `x-api-key` or `Authorization: Bearer`; otherwise, without `browser_origin`, the `splice_forward_auth` cookie holding a splice key; with `browser_origin`, the signed session cookie instead. It answers 200 with `X-Splice-Person`, `X-Splice-Team` (when the person has one), `X-Splice-Admin` (`true`/`false`), the `email_header` and, if set, the `role_header`; 401 with no live key or session; 403 when not allowed; always `Cache-Control: no-store`.
- **Non-consuming checks:** Set `record_key_use = false` to verify header keys and legacy cookie keys without updating last use or triggering first-use rotation of older sign-in keys. Signed browser session checks never record a key use. Neither mode admits missing, expired, revoked or unauthorized callers; the setting does not change turn admission.
- **Graceful drain:** While the draining listener still serves checks, `GET` and `HEAD /server/forward-auth` keep applying the usual key and dashboard policy. New turns and browser login/callback routes are still refused during drain; a retiring listener can also stop answering auth checks.
- **Browser routes** (only with `browser_origin`): `GET /server/forward-auth/login?return_to=<same-origin path>` and `GET /server/forward-auth/callback`. Register `<browser_origin>/server/forward-auth/callback` with the identity provider. `return_to` must be a local path of at most 1024 characters.
- **Cookies:** a flow cookie `__Host-splice-forward-flow` (300 s) and a session cookie `__Host-splice-forward` (`Max-Age` = `session_seconds`), both `Path=/; Secure; HttpOnly; SameSite=Lax`, signed with a key held only in memory, so **restarting the server signs every browser out**.
- **Revoking:** browser sessions are in the key list with source `browser`; revoke one by prefix, or all of a person's with `key revoke-person`. Expired unrevoked browser rows are dropped the next time any key is minted.

Proxy setup: expose `/server/forward-auth/login` and `/server/forward-auth/callback` on the dashboard origin **without** the auth check, strip incoming identity and role headers and copy them only from a successful auth response, don't cache auth responses, and don't pass the splice cookie to the protected app. Keep your identity provider's account policy current so a revoked person cannot sign in again.

## Several model servers behind one provider

For a local provider that publishes a model list, see [Follow a provider's live model](providers-and-accounts.md#follow-a-providers-live-model) for opt-in discovery, `@first` defaults and Chat reasoning replay. These settings are independent of configuring a pool.

A team's model often runs on more than one machine. A provider that speaks `openai-chat` can list its servers in place of its one `base_url`:

```toml
[providers.box]
dialect = "openai-chat"
auth = { kind = "api-key", env = "BOX_KEY" }
health_seconds = 5                           # how often each server is asked /health; 5 when left out

[[providers.box.upstreams]]
name = "gpu-1"
url = "http://10.0.0.21:8080/v1"

[[providers.box.upstreams]]
name = "gpu-2"
url = "http://10.0.0.22:8080/v1"
```

A server's `name` starts with a letter or digit and continues with letters, digits, `.`, `_` or `-` (at most 64 characters), and each name is unique in its provider. Its `url` is the server's API root, `http` or `https`. An optional `health_path` (a path starting with `/`) names the path asked in place of `/health`. `base_url` is left out; if it is set it must be the first server's own url. `health_seconds` is 1 or more. A provider with upstreams whose dialect is not `openai-chat` stays off.

- By default, splice asks each server `GET /health` beside its API root (`http://10.0.0.21:8080/health`), where llama-server and vLLM answer it, with the headers and key a turn of that provider carries. A server that answers anything but a 2xx, or whose answer does not come back whole within 5 seconds, takes no turn until it does again.
- A turn goes to the healthy server with the fewest turns in flight, or to the one its person was set to with `--upstream` while that one is healthy.
- A Claude Code session's later turns (by its `X-Claude-Code-Session-Id`) go back to the server that served its last one while it is healthy, however busy, because that server holds the session's prompt in its cache. A session whose server goes down moves once and stays where it moved when the old one is back.
- A server that refuses a connection is left at once and the same turn goes to another.
- With none up, a turn is refused within seconds in words that name them: a 503 once a health check or an earlier turn has found them down, and an overloaded error from the turn that finds them down itself.
- `GET /api/server/upstreams` on the control plane lists each server's provider, name, address, health and turns in flight. The console's Server page shows the same list.

```json
{"upstreams": [
  {"provider": "box", "name": "gpu-1", "url": "http://10.0.0.21:8080/v1", "healthy": true, "inflight": 2},
  {"provider": "box", "name": "gpu-2", "url": "http://10.0.0.22:8080/v1", "healthy": false, "inflight": 0}
]}
```

### Upstream addresses that change while the server runs

When a model server comes up on a new address, for example a rented GPU host that gets a new private address each day, point `[server.upstreams.<provider>]` at a source that reports the provider's live servers. splice re-reads the source and applies a new list without a restart, so you edit neither `splice.toml` nor the unit.

```toml
[providers.box]
dialect = "openai-chat"
auth = { kind = "api-key", env = "BOX_KEY" }

[server.upstreams.box]
file = "/run/box/upstreams.json"
every_seconds = 5
```

| Key | Type / default | What it does |
| --- | --- | --- |
| `file` | string / unset | A file holding the server list as JSON. A relative path resolves beside `splice.toml`. |
| `url` | string / unset | An `http` or `https` URL that a `GET` reads the list from. It must answer 2xx. No credential of a caller is sent. |
| `command` | string array / unset | A command run as its argv stands: no shell, an empty environment, the folder of `splice.toml` as its working directory, its standard error discarded. Its standard output is the list. A non-zero exit is a failed read. |
| `every_seconds` | integer / 5 | How often the source is re-read, 1 or more. The first read happens at start, before the first wait. |

Set exactly one of `file`, `url` and `command`. The other two forms look like this in place of `file`:

```text
url = "http://box.lan:8080/upstreams"
command = ["/usr/local/bin/box-upstreams"]
```

The source returns the provider's servers in either of two shapes. Each entry has a `name` and a `url` under the same rules as a server listed in `splice.toml`, and may carry a `health_path` (a path starting with `/`) to ask in place of `/health`:

```json
[
  {"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"},
  {"name": "gpu-2", "url": "http://10.0.0.22:8080/v1", "health_path": "/healthz"}
]
```

```json
{"upstreams": [{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"}]}
```

- The provider must speak `openai-chat`. It may leave out both `base_url` and `[[providers.<p>.upstreams]]`; servers it does list in `splice.toml` serve until the first read of the source succeeds.
- A new list applies at once. Health checks of an address that left the list stop, a new address is checked immediately, a turn already in flight finishes on the address it started on, and a session's later turns follow its server's `name` to that server's new address.
- An empty list (`[]`) is valid: it empties the pool, and turns of that provider are refused with a 503 until a server appears. The refusal reads `no upstream of <provider> is available right now: its upstream source lists none; a turn is served as soon as one appears`.
- A provider with no `base_url` (and no `models_url`) has no endpoint splice can ask for its model list, so the models you declare for it in `splice.toml` are the ones it serves.
- A read is bounded: it fails after 5 seconds or past 64 KiB. A failed read, or a list that does not parse, keeps the servers splice already has. That covers text that is not the JSON above, a repeated name, an invalid name, or a `url` that is not `http(s)`, carries credentials, or has a query. The daemon log says so once, as `[<provider>] upstream source failed (<reason>); keeping current upstreams`, without quoting the source's text, and logs `upstream source recovered` when a read works again.
- Each applied change is logged as `[<provider>] upstreams updated (<n>): <name>=<url>, …`, and `GET /api/server/upstreams` shows the new addresses and their health straight away.

The team listener stays off for a `[server.upstreams.<provider>]` that names a provider `splice.toml` does not declare or one whose dialect is not `openai-chat`, that sets no source or more than one, whose `url` is not an http(s) URL, whose `command` is empty, or whose `every_seconds` is below 1. `[server.probe] single_url` may not name a provider that has an upstream source, because its servers are probed as a pool already.

### External upstream state and readiness

Use `[server.state]` when your own automation knows whether the upstream can take a turn, for example while a
model loads or during a scheduled GPU shutdown. It works for pooled providers and providers with a single
`base_url`.

```toml
[server.state]
file = "/run/box/state"
```

Choose exactly one source: a `file` (relative paths resolve beside `splice.toml`), a `url` read with GET,
or a `command` whose output is read without running a shell. The source reports `up`, `starting`, `off`,
or `off until <RFC3339>`, or a JSON object such as `{"state":"off","message":"Scheduled maintenance"}`.
`starting` and `off` refuse team-server turns with a 503 and `Retry-After` before the request reaches the
model. For an `off` signal with a future end time, the header gives the remaining seconds; otherwise it uses
`retry_after_starting`. Only a new `up` signal resumes service. The current signal and the last check appear
in the top-level `state` object at `GET /api/server/upstreams`, even without a pool.

```toml
[server.state]
url = "http://box.team.example:8080/state"      # or: file = "/run/box/state" · command = ["/usr/local/bin/box-state"]
every_seconds = 5                               # how often the source is read; 1 or more
message_starting = "The model is loading; retry shortly."
message_off = "The GPU box is off until {until}."   # {until} is the end time; "an unknown time" when the source gave none
retry_after_starting = 30                       # Retry-After while starting, and while off with no future end time
```

| `[server.state]` key | Default | Meaning |
| --- | --- | --- |
| `file`, `url`, `command` | none | Exactly one. Naming none, or two, keeps the listener off, tuning keys alone included |
| `every_seconds` | 5 | Seconds between reads, 1 or more |
| `message_starting` | `Upstream is starting; retry shortly.` | The refusal's words while starting |
| `message_off` | `Upstream is off until {until}.` | The refusal's words while off. A source's own `message` replaces either |
| `retry_after_starting` | 30 | The `Retry-After` seconds while starting, and while off with no end time or one that has passed; 0 or more |

The source speaks plain text (`up`, `starting`, `off`, `off until 2026-11-24T17:00:00Z`) or one JSON object with `state` and, optionally, `until` (RFC 3339) and `message`:

```json
{"state": "off", "until": "2026-11-24T17:00:00Z", "message": "Back at five."}
```

Each read is bounded: a file, URL answer or command output over 16 KiB, or a read that takes over 5 seconds, is a failed read. A URL must answer 2xx. A command runs as its argv stands, with no shell, an empty environment, the folder of `splice.toml` as its working directory, stdin closed and stderr discarded, and must exit 0. A failed or unrecognized read does not change the signal: the last good one stands, `GET /api/server/upstreams` reports `last_error` and `last_checked`, and until the first read lands the upstream counts as up. The reading is off the turn path, so a slow source delays no turn.

```json
{"upstreams": [], "state": {"state": "starting", "until": null, "message": "The model is loading; retry shortly.",
  "last_error": null, "last_checked": "2026-11-29T10:15:00Z"}}
```

Unless the provider opts out with `discovery = { exclude = ["*"] }`, the daemon asks each member for its ordered OpenAI model rows when it first passes a check, then waits 60 seconds between samples, or 5 seconds until the first list lands (each has a 5-second deadline). This runs in the background; model and readiness requests do not poll the upstream. A failed `/models` fetch keeps the last successful roster of that member's uninterrupted checked-healthy period, or stays unknown if none has succeeded. A successful empty list replaces it. Replacing a member's address or losing health invalidates that evidence; the replacement or recovered member needs a fresh successful fetch.

Use `[server.probe]` to check whether members of an `openai-chat` pool, or a provider on a single `base_url`, can
actually complete a request rather than just answer `/health`.

```toml
[server.probe]
kind = "completion"
model = "team-model"
timeout_seconds = 30
every_seconds = 60
at_start = true
single_url = ["solo"]   # optional: providers on one base_url to probe too
```

| `[server.probe]` key | Default | Meaning |
| --- | --- | --- |
| `kind` | `health` | `health` asks `/health`; `completion` asks the model to complete a minimal request in its provider's dialect, with the login a turn sends |
| `model` | none | Required for `completion` |
| `timeout_seconds` | 30 | How long a probe may take, whole answer included; 1 or more |
| `every_seconds` | 60 | Seconds between completion probes; a `health` probe keeps its provider's `health_seconds` |
| `at_start` | `true` | With `completion`, hold each member out until its first probe passes |
| `single_url` | empty | `openai-chat` providers on one `base_url` to probe like a pool member |

Each member must return a valid completion for the named model within `timeout_seconds`. With `at_start = true`
(the default), a member takes no team-server turns until its first probe passes. Set it to `false` to serve the
member immediately and take it out of rotation if a probe fails. Without a completion probe, each provider's
`health_seconds` still controls the interval for its `/health` checks, and a server whose `/health` answer does
not come back whole within 5 seconds counts as down until its next check. Both kinds of check trust what the
provider's turns trust, its `ca_file` included.

A provider that is one server gets no probe unless `single_url` names it. A named provider (it must speak
`openai-chat` and set `base_url`, and may not list upstreams) is probed exactly like a pool member: until its probe passes, every turn for it
is refused with a 503 naming it, and nothing is sent to its server. Whenever no server of a provider is up, the 503
carries `Retry-After` set to the probe's interval (`every_seconds`, or the provider's `health_seconds` under the
health probe), so Claude Code waits that long before it tries again. By then every server has usually been asked
again; one can come back sooner, and a client that retries early is only refused again.

See the [configuration reference](configuration-reference.md#server-mode) for defaults and the
[server mode spec](../specs/server-mode.md#external-upstream-state-serverstate) for signal formats, failure
handling and exact retry rules.

### Readiness for schedulers

Use `GET /server/readiness` on the team listener with a live admin key in `Authorization: Bearer` or `x-api-key`. Normal `admin_cidrs` and trusted-proxy rules apply. An invalid key gets 401; a live non-admin key or denied admin address gets 403. The response has `Cache-Control: no-store`. This check does not probe upstreams, admit turns, record key use or trigger first-use rotation.

For an authorized caller, the JSON gives `ready`, `draining` and `pools`. **200** means the listener is not draining and every registered pool is ready. When model discovery is on, a pool needs at least one checked-healthy member whose observed roster contains a model ID safe to display. This reports what the member listed, not which requests it can complete. An opted-out pool (`discovery.exclude = ["*"]`) needs only a checked-healthy member. An empty pool is never ready. With no registered pools, 200 only means the listener is not draining. **503** returns the same JSON shape with `ready: false`, including during drain while the listener can still reply. The aggregate does not guarantee capacity, external admission state, or any particular model.

- A pool includes its `provider`, its own `ready` flag and `members`, in current pool order.
- A member includes its `name`, process-local `generation`, `readiness`, `healthy` and `models`. Generation stays the same through reordering and checks, and changes if the member is replaced or removed and re-added.
- `readiness` is `not_checked`, `down`, or `ready` (checked healthy). Optimistic startup can show `healthy: true` before a check has passed. `models: null` means no reportable roster; `models: []` is a known empty answer. Nonempty lists show safe, distinct model IDs in upstream order, not raw model fields, URLs or credentials.

A health check alone does not prove a generation can run a model. Before scheduling work on a newly provisioned member, check that it has the intended generation, is `ready`, and lists the expected model IDs; if discovery is disabled, verify the models separately. Recheck after replacement or loss of health. Use a completion probe if you also need evidence that the member can complete a request for the configured probe model. The unauthenticated `GET /health` remains a liveness check. See the [readiness response example](../specs/server-readiness.md).

### Pool limits, draining and stalled streams

A small fixed pool of model servers takes only so many turns at once, whoever sends them. `[server.limits] inflight_total` caps the whole server's turns in flight, and `inflight_per_upstream` caps each server of a provider that lists `[[providers.<p>.upstreams]]` or that `[server.probe] single_url` names: a turn on such a provider is refused while every healthy server holds that many. A turn past either is refused at once, never queued, with `busy_status` (429, the default, which Claude Code and the OpenAI SDKs back off and retry on, or 503), `Retry-After: busy_retry_after` (5 seconds when left out) and `busy_message` or splice's own sentence naming the cap; it holds no slot of its person's and spends none of their turns a minute. With `inflight_per_upstream` a session's own server, or a person's preferred one, that is full hands the turn to a healthy server with room. A client that hangs up gives its place back at once, as it does its person's.

```toml
[server.limits]
inflight_total = 8
inflight_per_upstream = 2
busy_status = 503                                   # 429 when left out
busy_retry_after = 10                               # seconds; 5 when left out
busy_message = "The team's model servers are full; retry in a few seconds."
```

`[server] drain_seconds` makes a stop gentle: new keyed requests are refused with a 503, `/health` says draining, and the answers already begun get up to that many seconds to finish before the listener closes. The full behavior, the limits on the setting and how to restart without cutting a turn are in [Restarting without cutting turns](#restarting-without-cutting-turns).

`[server] stream_idle_seconds` ends a streamed answer whose model server goes silent partway through and stays silent: once that many seconds pass after the answer's last word, the model server is hung up on and the stream ends with an error event, which Claude Code retries, never with a quiet end. It holds on the team's door too. The wait for the first word is a prefill and is never timed, and a keepalive, a `ping`, splice's own wait notice or an OpenAI chunk that only names the role is no word. It is off by default, at 0, because a model may think in silence: set it above the longest silence your models keep mid-answer. A turn it ends is a 504 in the ledger.

### Keepalive through a long prefill

A model server prefilling a long prompt can say nothing for minutes, and a proxy in front of the server closes a connection that carries nothing for that long.

| Route | With `keepalive_seconds` set |
| --- | --- |
| `/<command>/...` and the OpenAI route | A streamed turn whose answer has not started within a second has its stream opened then, and gets an SSE comment (`: keepalive`) at least that often until the answer comes and whenever it falls silent after. Claude Code and every SSE client skip it |
| The team door (`/door/v1`) | The gateway pings its client every 2 s while the answer is silent; `keepalive_seconds` only shortens that when below 2 (`1` = every second). `0` or any value from 2 up adds nothing |

Tokens are relayed as the model server sends them. Such a turn has answered 200 before its model server did, so a failure after that arrives as the stream's `error` event. A turn that asks for no stream gets one JSON body and no keepalive, so give those the proxy's longer read timeout. Without the key, or at 0, a turn waits on its model server as before.

## OpenAI-compatible clients

OpenAI clients use a team server key on `POST /<command>/v1/chat/completions`, `GET /<command>/v1/models` and `GET /<command>/v1/models/<id>`. The served command can be a legacy head on an `openai-chat` provider or the provider itself. A completion with `stream: false` returns native OpenAI JSON; with `stream: true` it returns native OpenAI SSE. These routes don't translate the request to Anthropic Messages.

### Use a provider without a head

This loopback example has no `[heads]` table. `BOX_API_KEY` is the name of the upstream credential variable, not the team server key.

```toml
[providers.box]
dialect = "openai-chat"
base_url = "http://127.0.0.1:8080/v1"
local = false
auth = { kind = "api-key", env = "BOX_API_KEY" }

[[providers.box.models]]
id = "team-model"
context_window = 32768

[server]
listen = "127.0.0.1:3443"
commands = ["box"]

[server.aliases]
"/v1" = "box"
```

Set the OpenAI client's base URL to `http://127.0.0.1:3443/v1` and supply its team server key as a bearer token or `x-api-key`. Without the alias, use `http://127.0.0.1:3443/box/v1`. The same command grant covers completions and both model routes. This native provider command does not add `/v1/messages`; use the team door or a served head for Anthropic clients.

| What | Behavior |
| --- | --- |
| Request body | Speaks native OpenAI Chat to the provider, using its credentials and `extra_headers`. Non-streaming requests retain their body; streaming adds the usage request described below |
| Client headers | Only the ones the provider's `forward_headers` names ride on. The person's key stays on the server in whatever header it came (some tools send it as `api-key` beside `Authorization`), and so do cookies, the client's address and its `User-Agent`. A named header or query parameter holding one of the server's keys is not sent, and the log says so |
| Answer | Status, body, content type and, on a refusal, `Retry-After`, as the server gave them; a stream event by event. The server's other response headers (cookies, request ids, rate-limit counts) stay on the server |
| Usage | A streamed request always asks for usage (`stream_options.include_usage`); it reaches a client only when it asked, whether sent as its own chunk or on the finishing chunk. A stream the server ended whole ends with `data: [DONE]` |
| Broken-off answer | A stream ends, after the chunks already relayed, with one `data: {"error": {…}}` event and no `[DONE]` (the OpenAI SDKs raise it); a non-streamed answer is a 502 with an error body. The log names the server that broke off |
| Refusals | OpenAI's error shape: 401 without a live key, 429 with `Retry-After` at a cap, 503 naming the upstreams when none is up |
| Keepalive | With `keepalive_seconds`, as a streamed turn: when the answer hasn't started within a second the stream opens and gets SSE comments, which the OpenAI SDKs skip; it ends with `data: [DONE]`. A refusal or failure after that arrives as one error event, the model server's own where it gave one. A non-streamed completion gets one JSON body and no keepalive |
| Models | Read from the model catalog the door serves, never from the provider's own list: the provider's models after its declared rows, its `discovery` filter and its [serving mode](door-and-launchers.md#which-models-a-provider-lists-latest-all-none), each by the provider's own model ID, which is the ID a completion on this route sends on. A pool lists the ones a checked-healthy member lists now, as below. Requests carrying `anthropic-version` do not use these native model routes |
| Caps | A chat completion counts against its owner's caps like any turn. A pool applies capacity limits to the members eligible for that model |

### Native OpenAI models in a pool

The list is the catalog's rows of the pool's provider that a ready member lists now, in the catalog's order. If at least one ready member has a known roster, it returns those rows, an empty list when none is listed. If no ready member has a known roster, it returns 503 with `Retry-After`, as does a completion. An ID lookup returns that ID's row. An ID the list doesn't hold is a 404 when every ready member's roster is known, or a 503 with `Retry-After` while one isn't.

With authoritative model discovery, pooled Chat Completions require a model ID. Admission and retries can only choose checked-healthy members with a current roster listing that ID. An unknown roster is not evidence that a member serves a model. If all members that serve the model are full, the request is busy even when members for a different model have room. See [native OpenAI routes on a pool](../specs/server-readiness.md#native-openai-routes-on-a-pool) for details.

A command whose provider speaks another dialect answers no native Chat Completions.

## The splice server commands

Every `splice server` verb is a call on the running daemon's control plane with the management key, so it works on the machine that runs the server. Whatever it changes holds from the next request. [CLI reference](cli-reference.md#team-server-administration) has every flag with its source.

```bash
splice server key create --person ann@team.example --name laptop --expires 90d [--json]
splice server key create --person ann@team.example --device laptop [--expires 90d] [--json]
splice server key list [--person ann@team.example] [--json]
splice server key revoke <prefix>
splice server key revoke-person <owner-id>
splice server person set <email> [--inflight N|default] [--rpm N|default] [--tpm N|default] [--upstream NAME] [--team NAME] [--commands a,b|all|default]
splice server team set <team> --commands a,b|default
splice server budget set --person <email> | --team <name> [--daily-usd N|none] [--monthly-usd N|none] [--action block|warn]
splice server budget remove --person <email> | --team <name>
splice server budget list [--json]
splice server usage rows [--since 7d | --from T --to T] [--person <email>] [--json]
splice server usage report [--by person|team|current-team|day|model|command|device] [--since 7d | --from T --to T] [--format json|csv|md]
splice server usage export --now
splice server audit [--tail N] [--json]
splice server backup --now [--json]
```

`key create` prints the key alone on its first line, so a script can take it, then whose it is and that it is not shown again:

```text
spk_ab12cd34_N7kQ…                      (the full 40-character secret follows the second underscore)
for ann@team.example (laptop), expires 2027-03-01 10:15. This is the one time it is shown: splice keeps only its hash.
```

### A key for your own other machine

`--device <name>` issues a device key: a key for another machine that belongs to the same person who runs this
gateway.

- It is served every provider the gateway has, the ones left out of `[server] commands` included. That is how your
  own laptop uses the plan logins signed in on this machine, which a teammate's key never reaches.
- Everything else holds as for any key: your caps and budget, a ledger row per turn under your name, `--expires`,
  and `key revoke`.
- A device has one live key. Asking for a second is refused with the prefix of the one it holds; revoke that one
  first.
- Only this command issues one, on the machine that runs the gateway. The listener's own key API refuses a `device`,
  whoever asks.
- The key list shows it with the source `device` and the device's name.
- It opens the gateway's peer routes, which a teammate's key is refused with a 403. `GET /gateway/peers` lists the
  sessions on the gateway's machine and on each of your other machines, each with the `device` it runs on.
  `POST /gateway/peers/send` with `{"to": "<session>", "text": "…"}` sends a session on the gateway's machine a
  message, which arrives marked as from your device: the name on the key, never one the request claims.
- A machine says which sessions it runs with `PUT /gateway/peers/sessions` and is here while it holds
  `GET /gateway/peers/stream`, a stream of server-sent events the gateway keeps open. Its sessions are listed as
  `"alive": false` while it holds none, or has published nothing for 45 seconds. Revoking its key ends its stream
  and takes its sessions off the list.
- `POST /gateway/peers/send` with `{"to": "<session>@<device>", "text": "…"}` sends a session on another of your
  machines a message. The gateway hands it to the stream that machine holds, and answers what that machine said of
  the delivery. A plain `<session>` is a session on the gateway's machine first, and otherwise the one session on
  another machine with that name; when more than one machine has it, the answer is a 409 that lists each address.
- A machine that is away gets nothing: the answer is a 503 with `"status": "unavailable"` at once, and the gateway
  keeps no message for its return. Send it again when the machine is back. A machine that took a message and did
  not say how it went within 15 seconds is answered as a 502 that says the message may have arrived; a repeat under
  the same `id` reaches a session at most once.
- A machine reads each `message` event on its stream as `{"delivery", "device", "message"}`, delivers `message` to
  its own session as from `device`, and answers with `POST /gateway/peers/stream` and
  `{"delivery", "status", "body"}`.

A plan login is for one person. Give a device key only to a machine of your own.

On that machine, join this gateway with the key. It is read from standard input, so it stays out of your shell history:

```sh
splice join https://gateway.example:3443 --key-stdin
```

Splice checks that the gateway answers and takes the key before it writes anything. Then `splice.toml` names the
gateway's address in `[join.<name>]`, and the key is kept apart in an owner-only file. `splice join`,
`splice status` and `splice doctor` say whether the gateway still answers and takes the key. `splice join --leave
<name>` removes both; revoke the key here as well if the machine is gone.

The gateway's models are then in `/model` on that machine, under the names they have here. Where the machine has a
provider of its own with the same model, its own keeps the name and this gateway's is `<model>@<name>`. Its sessions
talk only to its own gateway, which holds the key. See
[Join another machine's gateway](cli-reference.md#join-another-machines-gateway).

| Exit | Meaning |
| --- | --- |
| 0 | Done |
| 1 | The daemon refused (a 4xx, including 409 when server mode is off or did not start), or the management key could not be read |
| 2 | Usage error: the words match no verb, and `usage: splice server ...` is printed |
| 3 | The daemon is unreachable, or stopped mid-call (the request may have run) |
| 4 | The daemon answered 429 |
| 5 | The daemon answered 502 or 503; for `backup --now`, a snapshot that could not be written |

`--json` prints the daemon's answer on one line, so `splice server key list --json | jq` never reads a refusal: errors go to stderr.

## Operations: audit, backups and the console

### Roll a Linux Compose service

Run one socket owner per state directory. The Linux `systemd-socket-activate` executable opens the sockets and
execs `splice-launch` on the first connection; no running systemd manager is needed. The launcher stays alive
with the listeners while it starts and retires JVM workers. Use a Linux image with JDK 21, the compatible
Splice launcher and Linux worker JAR, and the usual shell tools (including `ps` and `kill`). Run it as a
dedicated user with a private, writable state mount.

This head-free stage publishes only the team port on the host's loopback. Use your own compatible image in
place of the fictional name. Do not use `--accept`, `--inetd`, or a wrapper that intercepts the owner's signals.

```yaml
services:
  team:
    image: example.invalid/splice-linux:fixture
    entrypoint:
      - systemd-socket-activate
      - "-l"
      - "127.0.0.1:3096"
      - "-l"
      - "0.0.0.0:3443"
      - "--fdname=control:server"
      - "-E"
      - "HOME"
      - "-E"
      - "SPLICE_HEAD=splice"
      - "-E"
      - "SPLICE_CONTAINER_RELEASES=/releases"
      - "-E"
      - "SPLICE_STATE_DIR=/state"
      - "/opt/splice/splice-launch"
      - "daemon"
    ports:
      - "127.0.0.1:3443:3443"
    volumes:
      - "./releases:/releases:ro"
      - "./state:/state"
    stop_grace_period: 16m
```

Keep each `releases/<id>/splice.jar` and `splice.toml` immutable after staging. The release directory,
both files, and `releases/selected` must not be symlinks. `selected` is a regular file containing one release
ID, not a path. Add these settings to an otherwise complete [head-free configuration](#use-a-provider-without-a-head)
by setting the corresponding keys in the existing tables:

```toml
[daemon]
control_port = 3096
state_dir = "/state"

[server]
listen = "0.0.0.0:3443"
drain_seconds = 120
```

Keep the resolved state directory and all listening addresses and ports the same across releases. If you
configure heads, add one loopback listener per head, named `head-<key>`; list names in the same order as the
`-l` arguments. Relative TLS paths are resolved from the selected TOML's directory. Keep credentials out of
the release files and Compose arguments. If a provider reads an environment variable, inject it through
your secret setup and pass its name through the activator (for example, add `-E BOX_API_KEY`, without a value).

1. Point `selected` at the initial release, run `docker compose up -d team`, and connect to the published
   port to activate it. Wait for the owner to log that the release is ready. That mark describes the worker's
   listener, not GPU/model readiness; use [authenticated readiness](#readiness-for-schedulers) and a completion
   when you need those checks.
2. Stage the next complete release and leave the last-ready one intact. Publish the new selector by renaming
   it within the host's release directory, then signal the **same** owner:

   ```sh
   printf '%s\n' roll-002 > ./releases/.selected.next
   mv -f ./releases/.selected.next ./releases/selected
   docker compose kill -s SIGHUP team
   ```

   Wait for readiness or failure before selecting again. Replacing a file in a release already selected is
   not a roll. A candidate that fails preflight leaves the old worker serving. If it fails later, the owner
   can start a **fresh** worker from the last-ready release; it does not reactivate the retiring JVM.
   Restore the selector atomically after an unsuccessful roll so a later start won't select the failed one.
   A deliberate rollback is another selection and HUP, using compatible artifacts and state.
3. To stop the service, stop rolling, let retained answers finish if you need them, then run
   `docker compose stop team`. TERM/INT tells the owner to stop its workers and wait; set Compose's grace
   period above your configured drain and daemon shutdown time. The values above are illustrative.
   Stopping or recreating the container ends the socket owner; it is not a handover.

Unaccepted connections can wait in the shared listen queue, subject to its size and the client's deadline.
Accepted connections do not move: the old worker can finish retained answers, closes idle connections, and
refuses new protected requests it receives with **503** and `Retry-After`. Reconnect and honor that header
when present; a connection that times out or closes without a response has no such header. Do not blindly
replay a turn that might already have run.

The old worker flushes pending key use, seals key writes and closes its revocation feeds before transferring
state. The successor uses the same durable key and revocation data. Reconnect to the feed and re-read status;
there is no replay. A retained turn can commit usage after the new worker starts. The successor counts
committed rows for later budgets and token caps; the last SSE frame is not a journal receipt. See the
[worker handover contract](../specs/server-mode.md#linux-container-socket-owner-handover).

### Admin addresses and the audit log

```toml
[server]
admin_cidrs = ["192.0.2.0/24"]
```

With `admin_cidrs` set, every admin route on the listener (`/server/api/*` and `GET /server/metrics`) needs an admin key **and** a client address in one of the prefixes; it also decides whether a forward-auth caller gets the admin role. Behind a proxy, the client address comes from `X-Forwarded-For` only when the proxy is in `trusted_proxies`; a missing or invalid address is a 403. The loopback control plane is unaffected.

Every administrative action is appended to `~/.splice/state/server/audit.jsonl` as `{ts, actor, action, target, details?}`, never with a key secret. Actions: `key.create`, `key.import`, `key.revoke`, `key.revoke_person`, `person.set`, `team.set`, `budget.set`, `budget.remove`. The actor is the admin's owner ID over the listener, or `control` for the control plane and CLI. The file is never rolled. Turns a [service key](#let-a-service-act-for-specific-owners) ran for someone are recorded beside it, one row each with the action `turn.delegate`, in `delegated-turns.jsonl`; `splice server audit` does not list them.

```bash
splice server audit --tail 50          # ts  actor  action  target
splice server audit --json
```

The same comes from `GET /api/server/audit?tail=N` (control plane) and `GET /server/api/audit?tail=N` (admin over the listener); the default tail is 100, at most 2,000. A row reads `{"ts":"2026-11-29T10:15:00Z","actor":"control","action":"key.revoke","target":"ann@team.example","details":{"prefix":"spk_ab12cd34"}}`.

#### Admin routes over the listener

An admin's key (a person in `[server] admins`, from an allowed address) can run these from anywhere the listener is reachable. A member's key is a 403 on all of them. The control plane's `person set`, `team set`, `key revoke-person` and `budget` operations are not on the listener.

| Route | Does |
| --- | --- |
| `GET /server/api/keys[?person=<email>]`, `POST /server/api/keys`, `DELETE /server/api/keys/<prefix>` | List, mint (`{"person","name"?,"expires"?}`, answered 201 with the key once) or revoke |
| `POST /server/api/keys/import` | Import a key by its hash ([Key format and import](#key-format-and-import)) |
| `GET /server/api/usage` | The usage report: `by`, `since` or `from` and `to`, `format` |
| `GET /server/api/audit?tail=N` | The audit log |
| `POST /server/api/backup` | A state snapshot now |
| `GET /server/metrics` | Prometheus text ([Prometheus metrics](#prometheus-metrics)) |

```bash
curl -sS -H "x-api-key: $ADMIN_KEY" "https://gateway.team.example:3443/server/api/keys?person=ann@team.example"
curl -sS -X POST -H "x-api-key: $ADMIN_KEY" -H "content-type: application/json" \
  -d '{"person":"ann@team.example","name":"ci","expires":"30d"}' https://gateway.team.example:3443/server/api/keys
```

### Where the server keeps its state

The server's state is plain JSON and JSONL files in `~/.splice/state/server/`; there is no database.

| File | Holds |
| --- | --- |
| `keys.json` | Every key as its SHA-256 hash with its prefix, person, source, device, created, expiry, last-used and revoked times. No secret |
| `people.json` | Each person's own caps, upstream, team and commands, and each team's commands |
| `budgets.json` | The budgets set with `splice server budget set` |
| `ledger.jsonl` | One row per request |
| `audit.jsonl` | The admin audit log |
| `delegated-turns.jsonl` | Which service ran each delegated turn, and for whom |
| `cost-meters.jsonl` | Confirmed running intervals of the [external cost meters](#external-hourly-cost-meters) |

Each key's last-used time is held in memory and written with the next change or once a minute, and at every stop and hand-over, so a restart loses none of it.

### Usage ledger and export

Every request a key makes to a served route leaves one row in `ledger.jsonl`, whether it was served, refused or left by its client. A row is `at`, `person`, `team` (the person's team when it ran), `device` (the key's prefix), `command`, `model`, `route` (`messages` or `chat_completions`), `upstream`, `status`, `outcome`, `prompt_tokens`, `cached_tokens`, `completion_tokens`, `ttft_ms`, `duration_ms`, `prefill_tps`, `decode_tps`, `cost_usd`, `rounds`, `tool_calls`, `tool_ms` and `ended_by_limit`. It never holds a word of a prompt or an answer. Tokens are the provider's own counts. When Splice answers a tool inside a turn, that turn is several requests to the provider: `rounds` is how many, the tokens and the cost are the sum of all of them, `tool_calls` is the calls Splice answered and `tool_ms` how long the turn waited for them. An ordinary turn has `rounds` 1, and a request that reached no provider has 0. When a budget or the tokens-a-minute cap runs out between two of those requests, the turn ends there as an answer that says why, and `ended_by_limit` names it: `person_budget`, `team_budget`, `tokens_per_minute` or `provider_budget` (the provider's own daily budget). Its `outcome` is still `ok`. The field is `null` for every other turn. Rows written before these four fields read them as `null`. `outcome` is `ok`, `upstream_error` (502, or 504 for a stream ended for silence), `client_gone` (499), `refused` (the 4xx it was answered with), `cut_off` or `splice_error` (500). A cost is priced at the model's rate card.

`splice server usage rows` prints the rows of a window, oldest first, one line each (`AT PERSON DEVICE MODEL ROUTE STATUS OUTCOME TOKENS MS ROUNDS TOOL_CALLS TOOL_MS ENDED_BY_LIMIT`, tokens as prompt/cached/completion, `-` for a value the row does not have). `usage report` groups them. A window is `--since` (a duration such as `1h` or `7d`) or `--from` and/or `--to` (ISO-8601 instants such as `2026-11-01T00:00:00Z`); `--from` is included and `--to` is not, an omitted `--from` starts at the first row, and an omitted `--to` is now. Give `--since` or the bounds, not both. A `--by day` group is a day on the server's own clock and time zone. `--by command` groups by the served command (`(no command)` for a request refused before it named one), and `--by device` groups by key prefix.

A report carries requests, errors (every request that was not served, except those whose client left), clients gone, tokens and cost for each group, and, when `[server.reference]` is set, what the same tokens would have cost at a hosted model's rates:

```toml
[server.reference]
input_usd_per_mtok = 3.0
cached_usd_per_mtok = 0.3
output_usd_per_mtok = 15.0
```

`[server.export]` copies the ledger out, one JSONL file per UTC hour, to a folder or an S3-compatible bucket at `<prefix>/splice-usage/YYYY/MM/DD/HH.jsonl`. Each hour is written whole, so a file holds each row once; the timed export rewrites only hours whose rows changed, and `--now` writes every hour:

```toml
[server.export]
to = "s3://usage-bucket/gateway"      # or file:///var/lib/splice-usage
endpoint = "https://s3.us-east-1.amazonaws.com"
region = "us-east-1"
path_style = false
access_key_env = "USAGE_S3_KEY"       # names of variables in the daemon's environment, never the secrets
secret_key_env = "USAGE_S3_SECRET"
every = "1h"                          # <n> then s, m, h, d or w
```

`splice server usage export --now` writes now and prints `exported N rows in M hourly files to <to>`; it waits as long as a first export of many hours takes (up to 30 minutes).

### Durable state snapshots

```toml
[server.backup]
to = "s3://team-backups/gateway"     # or file:///var/backups/splice
endpoint = "https://s3.us-east-1.amazonaws.com"
region = "us-east-1"
path_style = false
access_key_env = "BACKUP_S3_KEY"     # names of variables, never the secrets
secret_key_env = "BACKUP_S3_SECRET"
every = "1h"                          # <n> then s, m, h, d or w
```

- A snapshot is one JSON bundle of the state files, `{version: 2, taken_at, files: {name: text}, segments: {name: [sha256]}}`. The files that only grow (the `.jsonl` ones) are cut into segments of about 8 MiB. Each segment is uploaded once, to `splice-state/segments/<sha256>.jsonl`, and the bundle names it and holds only the lines after the last one, so a snapshot stays small however long the server runs. Every snapshot needs its segments to restore: don't expire or delete that folder. Snapshots in the older `version: 1` form still restore.
- The first snapshot is taken as soon as the newest one in the target is `every` old, or at once when there is none, so restarts don't put backups off.
- Snapshots `keys.json`, `people.json`, `budgets.json`, `ledger.jsonl`, `audit.jsonl`, `delegated-turns.jsonl` and `cost-meters.jsonl` from `~/.splice/state/server/` to `splice-state/YYYY/MM/DD/HH.json` (UTC) and `splice-state/latest.json` under the target. Keys are stored only as hashes, so no secret is in a snapshot. A folder target (`file:///dir`) writes owner-only files; a bucket target is signed with SigV4.
- **Restore on a fresh disk:** when the server folder holds none of those files and `[server.backup]` is set, startup fetches `latest.json` and restores it. If the store can't be reached or authenticated, or the snapshot is corrupt, server mode refuses to start rather than start empty; the rest of the daemon keeps running. A store that has no snapshot yet starts fresh. A restore that was interrupted leaves a `.restore-in-progress` marker in the folder: the next start finishes it or refuses, and no snapshot is taken while the marker is there.
- `splice server backup --now` (or `POST /api/server/backup`, or `POST /server/api/backup` for an admin) takes one now and prints `backed up N state file(s) to <to> (<key>)`: 409 with no `to`, 502 when the write fails.

To move a server to a new machine: set `[server.backup]`, run `splice server backup --now` on the old one, and let the new one restore on first start.

### The console's Server page

The console has a **Server** page between **Activity** and **Settings** in the navigation. It reads `GET /api/server/status` every five seconds (it pauses while you type in a field, while the tab is hidden and while the console is locked) and shows one of two things.

**Not serving.** The setup flow described in [Set up a server from the console](#set-up-a-server-from-the-console). The header reads **Team server setup** with the status **Not configured**, or **Team server stopped** with the status **Stopped** when `splice.toml` already has a `[server]`. If splice itself does not answer, the header says **splice is not answering** with the status **Not answering**.

**Serving.** The status reads **Serving**, the header counts `N live keys · healthy/total upstreams`, and the page is the operator dashboard below. Everything on it goes through the loopback control-plane routes with the console's own key; nothing on it opens the listener to a browser.

The **control strip** at the top of the dashboard holds:

| Item | What it is |
| --- | --- |
| The server address and **Copy URL** | `http://` or `https://` (https when both `tls_cert` and `tls_key` are set) and your `listen` address, with `0.0.0.0` shown as `localhost`. Replace the host with the name your people reach |
| One pill per served command, then **Direct TLS** or **HTTP / proxy TLS**, then `Drain Ns` | The commands in `[server] commands`, whether splice itself serves TLS, and the configured drain (shown when above 0) |
| **Team onboarding** | Opens or hides a card with three copyable snippets built from that address, the first served command and your `key_prefix`: the laptop's `splice login <address> --key-stdin` and `splice remote add <address>`, Claude Code directly (`ANTHROPIC_BASE_URL=<address>/<command> ANTHROPIC_API_KEY=… claude`), and an OpenAI-compatible SDK (`OPENAI_BASE_URL=<address>/<command>/v1`). [The laptop side](#the-laptop-side) explains each |
| **Backup now** | `POST /api/server/backup` ([Durable state snapshots](#durable-state-snapshots)). The answer, `Backed up N files` or the daemon's reason (409 with no `[server.backup]`), shows at the top of the **Keys** panel |
| **Restart server** | `POST /api/server/start`: stops the listener (draining) and starts it again from the current `splice.toml` ([Starting and stopping without a restart](#starting-and-stopping-without-a-restart)) |
| **Stop server** | `POST /api/server/stop`. The page then shows the stopped setup flow, with the form filled from the file and a **Start Server** button. The result line reads `Server stopped.` or the daemon's reason |

Below it, four counts and six panels:

| Panel | What it shows | What you can do |
| --- | --- | --- |
| Counts | **Live keys** (keys not revoked), **Healthy upstreams** (`healthy/total` from `GET /api/server/upstreams`), **7d spend** and **Budgets over** | Read only |
| **Keys** | Every key: lamp, person, prefix, then its name, device, source, last use and `active` or `revoked`. The source is `operator`, `signin`, `browser` or `import` | **Mint key** (person email, optional label, optional expiry such as `90d`): the key appears once in a banner with **Copy** and **Dismiss**; it is never shown again. **Import key** swaps the form for the import form ([above](#importing-a-key-from-the-page)). **Revoke** on a live key |
| **People & Teams** | The people who hold keys, with how many are active | **Set person**: email plus any of team, upstream, in-flight, RPM and TPM; only filled fields are sent, so the others stay. **Set team**: a name and comma-separated commands. **Offboard** revokes every key of a person. Neither Revoke nor Offboard asks first; when splice refuses one, the panel says so with the reason |
| **Budgets** | Each budget with today's and this month's spend against its limits, its action and a meter, marked **Within** or **Over** | **Set budget**: scope (person or team), the email or team, daily and monthly USD (one is enough) and **block** or **warn** ([Budgets and usage](#budgets-and-usage)) |
| **Upstreams & Availability** | The external `[server.state]` reading (`up`, `starting` or `off`, with its end time and message or last error) when one is set, a `Dynamic: <providers>` badge for each `[server.upstreams.<provider>]` source, and each pooled upstream with its health lamp, `provider / name`, URL and requests in flight. With no pool the panel says `No pooled upstreams configured (serving single provider URLs directly).` | Read only |
| **Usage · 7 d** | The last seven days, grouped by the switch at the top: **person**, **team**, **model** or **command**. Each row names its group (the report's `key`), its requests, prompt plus completion tokens with the cached part, and its cost | Switch the grouping |
| **Admin audit log** | The last 50 entries, newest first: `action · target`, then actor and time | Read only |

How the numbers are made: **7d spend** adds up the `cost_usd` of the groups in the usage panel at the models' rate cards. It does not include the fixed hourly costs of [external cost meters](#external-hourly-cost-meters), which the `fixed_usd` and `actual_usd` totals of `splice server usage report --format json` do. A group with no priced turns shows `—`. **Budgets over** counts budgets whose state is `over`.

Without server mode the page does not call the key, budget, upstream, usage or audit routes: they would answer 409. A stopped server keeps all its state on disk, and the dashboard returns, unchanged, once you start it again. See [Console and sessions](console-and-sessions.md#server).

### Budgets and usage

```bash
splice server budget set --person ann@team.example --daily-usd 50 --action block   # or --team core; warn serves and reports over
splice server budget list
splice server usage report --by team --since 7d                                    # Markdown by default; --format json|csv|md
splice server usage rows --person ann@team.example --since 1h --json
splice server usage export --now                                                   # to [server.export] to
```

A budget has a daily limit, a monthly limit or both, in USD at the models' rate cards, and an action: `block` (the default) refuses the next turn once either limit is reached, `warn` serves it and only reads over. Setting one keeps the limit and action it already had where a flag is not given; a new budget needs at least one limit, and a limit must be above 0. The day and the month are on the server's own clock. A person is held to their own budget, or else the server's default, and to their team's besides. To give everyone a default:

```toml
[server.budgets]
person_daily_usd = 50
action = "warn"
```

A blocked budget refuses before the upstream with a 400 and a message naming the budget (`the daily budget of ann@team.example is spent: 50.00 of 50.00 USD at the models' rate cards; ask the server's operator to raise it, or wait for the next day`). `budget list` prints `SCOPE`, `NAME`, `DAILY`, `MONTHLY`, `ACTION`, `TODAY`, `MONTH` and `STATE` (`ok` or `over`). Report groups are `person` (default), `team` (the team each row ran under), `current-team` (each person's team today), `day`, `model`, `command` and `device`. Every verb is in the [CLI reference](cli-reference.md#team-server-administration).

## Observability

For the general picture of splice's own metrics, traces and exporters, see [Interpretability and observability](interpretability-and-observability.md). This section covers what is specific to a team server: each person's telemetry, per-person metrics and cost meters.

### Telemetry relay with identity attributes

On a server with `[server.telemetry]`, the profile names its relay, `<server>/server/otlp`, and a linked command launches Claude Code with its own telemetry on and its metrics and logs exported there over OTLP/HTTP.

- The person's key goes in an `otelHeadersHelper` that prints it from the owner-only key file, never in the session's environment.
- Prompts are never logged: splice sets no `OTEL_LOG_USER_PROMPTS` and clears one the shell sets, along with `OTEL_EXPORTER_OTLP_HEADERS` and any per-signal OTLP endpoint, protocol or headers, which would send the key elsewhere.
- The server takes JSON or protobuf, gzipped or not, on `POST /server/otlp/v1/{logs,metrics,traces}` (a body of 8 MiB at most, inflated; a content type that is neither is a 400); stamps the authenticated owner ID, email for email owners, and resolved team on every resource over whatever the client claimed; and posts it to `forward_to` under the same signal's path in the same encoding, without the person's key.
- A collector that fails or can't be reached is a 502, 503 or 504, which Claude Code's exporter retries: its 429 or 503 is a 503, any other non-2xx is a 502, a connection that fails is a 502 and one that takes over 10 seconds a 504. The log says once when the collector starts failing and once when it answers again.
- Where the organisation's managed settings set telemetry of their own, splice adds none. splice reads every place Claude Code takes managed settings from: the `remote-settings.json` in the command's config folder; a macOS configuration profile (the `com.anthropic.claudecode` managed preferences, the person's own or the device's); the Windows registry policy (the `Settings` value under `HKLM\SOFTWARE\Policies\ClaudeCode`, or under `HKCU` when nothing else is deployed); and the machine's `managed-settings.json` (`/etc/claude-code` on Linux, `/Library/Application Support/ClaudeCode` on macOS, `C:\Program Files\ClaudeCode` on Windows) with each `*.json` in the `managed-settings.d` folder beside it. A telemetry variable set in any of them counts, as Claude Code merges `env` across them. A document that is malformed or can't be read sets nothing, as Claude Code reads it.
- The relay is followed at `splice remote add` and `refresh`, and each says in one line where the commands' telemetry goes when it starts or changes. A server that stops relaying stops getting telemetry from the next launch after a refresh.
- Behind a proxy that speaks TLS, list it in `trusted_proxies` so its `X-Forwarded-Proto` and `X-Forwarded-Host` name the relay at the address laptops reach.

The attribute names default to `splice.person`, `user.email` and `splice.team`, and can be changed:

```toml
[server.telemetry]
forward_to = "http://otel.team.example:4318"

[server.telemetry.identity_attributes]
person = "splice.person"
email = "user.email"
team = "splice.team"
```

The three must be different, nonblank names. Client-supplied values under both the configured and the default names are stripped. See [OTLP telemetry](interpretability-and-observability.md#otlp-telemetry) for splice's own operator export.

### Group traces and logs by lane

For a collector that groups traces and logs by branch or worktree, opt in to specific request headers and values:

```toml
[server.telemetry]
forward_to = "https://otel.team.example"

[server.telemetry.lane_attributes]
X-Splice-Lane-Branch = { attribute = "work.branch", values = ["main", "release/stable"] }
```

The mapping is empty by default. An authenticated OTLP trace or log export that sends one `X-Splice-Lane-Branch: release/stable` header gets the resource attribute `work.branch = "release/stable"` in either JSON or protobuf. The relay sends the attribute, not the HTTP header. It ignores unconfigured headers and drops repeated, malformed, oversized, unlisted or recognized credential-like values. On traces and logs, configured targets are relay-owned: matching body-supplied resource attributes are stripped even when the header is absent or rejected. Lane settings do not change OTLP metrics or Prometheus series.

- Configure up to **8** headers. Names are case-insensitive and unique; each starts with `X-Splice-Lane-` followed by **1–48** ASCII letters, digits or hyphens, starting with a letter or digit.
- Each target is **1–64** ASCII letters, digits, dots, underscores or hyphens, starting with a letter. Targets are unique ignoring case and cannot overlap the configured or default person, email or team attributes, or `actor`, `splice.actor` and their dotted subkeys.
- Each target has **1–32** distinct values per configuration. Values match exactly, including case, and are **1–64** ASCII letters, digits, dots, underscores, slashes or hyphens, starting with a letter or digit.

Choose short, nonsecret labels for a bounded set of lanes. These labels are client-supplied metadata: they do not authenticate a person, grant access, change teams or decide who is billed.

### Prometheus metrics

An admin's key scrapes per-person series as Prometheus text from `GET /server/metrics` (401 without a key, 403 for anyone else): request and token counters by person, team and command, latency and throughput histograms, and in-flight gauges. The families are listed in [Server mode's per-person families](../observability/exporters.md#server-modes-per-person-families). Counts start at zero when the daemon starts, and a person with a live key has every series from startup. See also [Prometheus metrics](interpretability-and-observability.md#prometheus-metrics).

```bash
curl -sS -H "x-api-key: $ADMIN_KEY" https://gateway.team.example:3443/server/metrics
```

```toml
[server]
metrics_prefix = "team_gateway_"   # include your own separator
```

`metrics_prefix` replaces the literal `splice_server_` on that scrape, including HELP and TYPE lines and histogram series. It must be a valid Prometheus name and must not start with `__`. It does not rename the operator OTLP export or splice's identity-free metrics. When `[telemetry.operator]` exports `metrics`, the same per-person snapshot also goes to your OTLP collector every five seconds under the instrumentation scope `splice.server`, cumulative since the daemon started. For splice's own performance surfaces, see [Inspecting Splice performance](../observability/README.md).

### External hourly cost meters

A provider the team rents by the hour, such as a GPU box, says what it costs with `hourly_usd = 2.5` in its provider table. `splice server usage report --format json` then meters it over the report's window from the host's boot time as the kernel reports it, so a daemon restart does not restart the meter: `fixed` lists each such provider with its hours and cost, and `totals` carries `cost_usd` (the rate cards), `fixed_usd`, `actual_usd` (the two together) and `reference_cost_usd`.

For a separately billed resource that isn't up whenever the host is, add a named meter that bills only confirmed running time:

```toml
[server.cost_meters.gpu]
hourly_usd = 3.25
file = "/run/example/gpu-running"   # trimmed text "true" (at most 64 bytes)

[server.cost_meters.storage]
hourly_usd = 0.6
url = "http://127.0.0.1:8081/running"   # GET returning 2xx; body ignored

[server.cost_meters.worker]
hourly_usd = 1.25
argv = ["/usr/local/libexec/worker-running", "worker-1"]   # exit 0
poll_seconds = 30                                           # default: 60
```

| Rule | Detail |
| --- | --- |
| Name | Letters, digits, `_` and `-`, starting with a letter or digit; not a provider key |
| Signal | Exactly one of `file` (relative to `splice.toml`'s folder), `url` (http(s), no credentials, no redirects followed) or `argv` (absolute path, no shell, empty environment, closed stdin, run in the config folder) |
| Timeouts | 5 s for a URL's headers or a command's exit |
| Billing | Only time between consecutive affirmative polls no more than one interval plus 5 s apart; no backfill |
| Report | Each meter is in `fixed` with its name in `provider` and `"source": "external"`; it counts toward `fixed_usd` and `actual_usd`, not token charges or budgets |
| Storage | Confirmed intervals keep their original rate in `~/.splice/state/server/cost-meters.jsonl`, included in backups |

Meter settings take effect on daemon restart; with no table, no probes run. Full rules: [External hourly costs](../specs/server-mode.md#external-hourly-costs).

## Related pages

- [Peers and harnesses](peers-and-harnesses.md): seats and peer messages
- [The Door, Launchers & Terminal Profiles](door-and-launchers.md): the door the team door mirrors
- [Providers and accounts](providers-and-accounts.md): providers, selectors and `[door.selector_aliases]`
- [Configuration reference](configuration-reference.md#server-mode): every `[server]` key
- [CLI reference](cli-reference.md#team-server-administration): every `splice server` verb and listener route
- [Console and sessions](console-and-sessions.md)
- [Disk and privacy](disk-and-privacy.md): what the server keeps on disk
- [Interpretability and observability](interpretability-and-observability.md): splice's own metrics, traces and exporters
- [Architecture and troubleshooting](architecture-and-troubleshooting.md): how restarts hand over, and where the logs are
- Design and plan: [`docs/specs/server-mode.md`](../specs/server-mode.md); performance: [`docs/observability/README.md`](../observability/README.md)
