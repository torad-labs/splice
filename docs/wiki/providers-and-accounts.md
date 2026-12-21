[README](../../README.md) · [Wiki Home](README.md)

# Providers, Accounts & Model Routing

Which backends splice serves, how you sign in to each, where those credentials live, and how a turn picks the account
and model it runs on, and what can serve right now. Start with [Provider support](#provider-support); come back to
[Credential locations](#credential-locations) before you back anything up or share a machine, and to [Live account
availability](#live-account-availability) when a turn waits or a launch warns.

## Provider support

| Route | Auth | Status |
| --- | --- | --- |
| Claude (`claude`) | `client` (Claude Code sign-in) | **Primary**: per-head Claude account pool; Claude Code signs in, splice reads Claude Code's own login without refreshing it and refreshes only added account folders |
| OpenRouter | `api-key` (`OPENROUTER_API_KEY`) | **Supported**: pay-per-token, any OpenAI-compatible vendor |
| Moonshot | `api-key` (`MOONSHOT_API_KEY`) | **Supported**: pay-per-token Anthropic base |
| DeepSeek | `api-key` (`DEEPSEEK_API_KEY`) | **Supported**: pay-per-token over DeepSeek's Anthropic-format endpoint |
| codex (ChatGPT) | `chatgpt-oauth` | **Primary**: what splice was built for |
| grok (xAI) | `grok-oauth` | **Primary** |
| kimi (Moonshot) | `kimi-oauth` | **Primary** |
| muse (Meta) | `muse-oauth` | **Primary** |
| Local runtimes (Ollama, LM Studio, vLLM) | `api-key` on a loopback `base_url` with the `openai-chat` dialect | **Supported**: user-managed; rows validated against what the runtime serves |
| Antigravity (`antigravity`, Gemini) | Google's `agy`, signed in with its own login (`agy acp --login`) | **Supported in Claude Desktop only**: Chat and the Code tab; see [Gemini through Antigravity](#gemini-through-antigravity) |

The **OAuth-identity** routes are the reason splice exists: they run Claude Code on the subscription you already pay
for, signing in through each provider's page. The **api-key** routes are ordinary pay-per-token API access and make the
best zero-config starter.

The door puts every provider's models in one list ([below](#models-without-a-head); Antigravity's in Claude Desktop's
alone), and each provider has a serving mode that decides which of its models the pickers show. The default, `latest`, shows the newest model of each family plus the models you configured; a model it
leaves out still runs when a request names it. See [Which models a provider
lists](door-and-launchers.md#which-models-a-provider-lists-latest-all-custom) to change it on the console's Gateway
page.

### Provider kinds and how each authenticates

A provider's `auth.kind` decides how splice gets a credential for it and where that credential lives:

| Kind | `auth.kind` | How you sign in | Where the credential lives |
| --- | --- | --- | --- |
| Subscription sign-in (OAuth) | `chatgpt-oauth`, `grok-oauth`, `kimi-oauth`, `muse-oauth` | Console Accounts or `splice login <head>`: a browser page (ChatGPT, Grok) or a device code (Kimi, Muse). splice refreshes the token itself. | A file of splice's own under `~/.config/splice/auth/`, or the file named in `auth.file`; extra accounts beside it ([Account pools](#account-pools)). |
| Claude sign-in | `client` | Claude Code's own `/login`, or **Add login** on Console Accounts for further subscriptions. | Claude Code's login in `~/.claude`, which splice reads and never refreshes; added accounts in folders splice owns. |
| API key | `api-key` (with `env`; without one, the provider key uppercased plus `_API_KEY`) | `splice key set <VARIABLE>`, Console Accounts, or the variable in the daemon's environment. | Read in order: the environment variable, the file in `auth.file`, then `~/.config/splice/keys.toml`. The store is read on every request, so a key set there needs no restart. |
| Command | `command` (with `credential_command`, optional `login_command`) | Your team's own command prints a key; `login_command` signs a person in. | splice's memory only. See [Custom providers](#custom-providers). |
| Local runtime | `api-key` on a loopback `base_url` | None needed: `splice add local` asks for no key. | Nothing, or the key the runtime wants. See [Local models](#local-models). |

### Models without a head

No head is needed to use any of them: declare the provider in `splice.toml` and the door serves it. Each model is
`claude-<provider>--<model id>` (`claude-xai--grok-4.7`), and a selector you already use under an old head prefix keeps
working:

| Selector prefix | Provider | Where it comes from |
| --- | --- | --- |
| `claude-<provider>--` | the provider named | every provider in `splice.toml` |
| `claude-codex--` | `codex` | built in, the old `claudex` head |
| `claude-grok--` | `xai` | built in, the old `claude-grok` head |
| `claude-kimi--`, `claude-muse--`, `claude-openrouter--`, `claude-fireworks--`, `claude-deepseek--` | `kimi`, `muse`, `openrouter`, `fireworks`, `deepseek` | built in |
| `claude--` | `anthropic` | built in |
| `zeta--` (any other `--` prefix) | the provider you name | `[door.selector_aliases]`, for a prefix of your own: `"zeta--" = "xai"` |

```toml
[door.selector_aliases]
"zeta--" = "xai"
```

A Claude model's own ID (`claude-opus-5-5`) runs on the Claude accounts added to splice when they serve it. Any other
ID is refused by name, and nothing is sent upstream. `splice status` lists every provider the door serves, with or
without a head.

New in 0.7.0: every list (terminal `/model`, Claude Desktop's picker, door discovery and `splice claude`) reads one
catalog, `model-catalog.json` in the state folder, rebuilt at daemon start and on sign-in, sign-out or a provider-list
change. `GET /door/v1/models` serves it. The catalog holds every model; the lists show each provider's models through
its [serving mode](door-and-launchers.md#which-models-a-provider-lists-latest-all-custom) (`latest`, `all` or
`custom`; `latest` by default), and routing ignores the mode, so an ID left out of the lists still runs. To let a provider's `claude-<tier>-*` IDs run on its own models, map the tiers
with `model_slots` on the provider table (`opus`, `sonnet`, `haiku`, `fable`); a named Claude model on an unmapped tier
is refused by name, except haiku, which Claude Code uses for side calls. See
[How the door works](door-and-launchers.md#how-the-door-works) for the routing rules and [configuration-reference.md](configuration-reference.md#providers-models-and-prices)
for every provider key.

### Gemini through Antigravity

Antigravity is a provider of Claude Desktop alone: the daemon asks Google's `agy` which models the signed-in account
offers, and lists them as `claude-antigravity--<model id>` rows in Desktop's Chat and Code-tab pickers, never in the
terminal, LAN or team lists. Setup, sign-in and the Code-tab bridge are in [Use Gemini through
Antigravity](claude-desktop.md#use-gemini-through-antigravity).

Each Gemini row carries a one-line description, which Claude Desktop shows in its picker and which `GET /api/models`
and `model-catalog.json` keep. splice takes the first of these that is not empty:

1. agy's own description of the model, on that model's entry in its model choices;
2. the description agy gives in its list of available models, for the model's ID or, failing that, for the first of its
   reasoning-level rows (`<model id>-<level>`);
3. splice's table of known Antigravity models, which describes `gemini-4-neon`, `gemini-4-carbon`, `gemini-4-argon`,
   `gemini-4-hydrogen`, `gemini-3.8-flash`, `gemini-pro-orchestrator`, `gemini-pro-orchestrator-neon`,
   `gemini-pro-orchestrator-argon` and `gpt-oss-120b-medium` (for example, "Flagship Gemini 4 model for complex coding,
   reasoning, and long-horizon agent work.");
4. a sentence built from what splice knows of the model: `Antigravity model with 1M context window and adjustable
   reasoning effort.`, naming the window in `K` below a million and leaving out the reasoning clause for a model with
   no reasoning levels, or `Antigravity model.` when it knows neither.

So a description agy sends always wins, and a model agy adds later still gets a factual line. Antigravity has a serving
mode like any provider, under the key `antigravity`; it applies to Desktop's picker.

### Custom providers

A provider splice does not ship is pure TOML: dialect, base URL, auth and models. 0.7.0 adds keys for team gateways and
self-hosted servers on `[providers.<key>]`:

| Key | What it does |
| --- | --- |
| `auth = { kind = "command", credential_command = "…", login_command = "…" }` | Runs a shell command (under `/bin/sh -c`, no sandbox) that prints a token or `{"token": …, "expires_at": …}`; re-run near expiry and once after a 401. The key is held in memory only. |
| `ca_file` | A PEM bundle trusted on top of the Java and OS roots. A missing, unreadable or non-PEM file refuses boot and names `providers.<key>.ca_file`. |
| `served_window = { url = "…", field = "…" }` | Reads the served context window once per daemon start; a failure is logged and shown in `splice doctor`, and the declared window stays. |
| `error_messages = "whole"` or `"filtered"` | `"filtered"` (default) or the provider's own error words, with IDs and keys still dropped. |
| `max_output_tokens` (on `[[providers.<key>.models]]`) | A positive cap on output tokens. |
| `picker` | `picker = true` on a local runtime lists every model the runtime serves in the picker, beside the declared rows; without it a local provider shows only its declared rows. A head's own `picker` wins. |

`splice add provider <file|https-url> [--check]` installs a published definition, checked exactly as boot checks
`splice.toml`; `--check` validates the schema and merge, not whether the definition is safe. Install a provider with
`auth.kind = "command"` only if you trust its command as a shell script: it runs with the daemon user's permissions.
This verb is not listed in `splice add --help`. A door command of your own is
`[door.commands.<name>]` with `provider = "<key>"`. The full grammar is in
[docs/specs/custom-provider.md](../specs/custom-provider.md).

### Local models

A provider that speaks the `openai-chat` dialect on a loopback `base_url` (Ollama at `http://localhost:11434/v1`, LM
Studio at `http://localhost:1234/v1`, vLLM at `http://localhost:8000/v1`) is treated as local. splice itself never
downloads a model or manages the runtime: start the runtime yourself, then add it with `splice add local`, which
finds Ollama, LM Studio or vLLM on their usual ports when no `--base-url` is given.

| Check | What happens |
| --- | --- |
| Boot and `splice doctor` | splice asks Ollama, LM Studio and vLLM what they serve and refuses an unlisted row, a context window larger than reported, or a model the runtime says cannot call tools, with the runtime's own words. Claude Code needs tools on every turn. |
| Generic OpenAI-compatible server | Its list is not authoritative, so its unlisted rows run; a window it does not report is trusted. |
| Runtime up and refusing a row | Boot stops; the refusal is listed with the file's other findings, with the fix session offered. |
| Runtime down | Boot is not blocked; its turns fail until it is up. |
| `splice doctor --live` | Sends one tiny streamed request with one tool for each configured model the runtime lists, so tool calling and streaming are proven before a session depends on them. |

Status labels these heads `local runtime (OpenAI-compatible)`, and doctor names each check after its provider and the
runtime it found. Neither implies subscription or quota state. Set `local = false` on a provider to opt out of the
loopback rule, `local = true` to force it elsewhere. A local head also asks its runtime for token counts, which is what
makes Claude Code's context meter move and its auto-compaction fire; a runtime that refuses that request field takes
`quirks = { stream_usage = false }`.

```toml
[providers.ollama]
dialect = "openai-chat"
base_url = "http://localhost:11434/v1"
auth = { kind = "api-key", env = "OLLAMA_API_KEY" }
quirks = { stream_usage = false }   # only if the runtime refuses the usage field
```

See [`tools/e2e/local-models/README.md`](../../tools/e2e/local-models/README.md) for what each runtime reports and how it
was tested. vLLM is documented, not tested, in 0.4.0: its tool calling needs `--enable-auto-tool-choice` and a
`--tool-call-parser` for the model on `vllm serve`.

### Follow a provider's live model

A local provider normally keeps its declared model list. If its `/models` publishes the IDs you want to
use, set `discovery = { local = true }`. An existing `picker = true` still opts in unless
`discovery.local = false` is explicit.

`exclude = ["*"]` keeps discovered rows out of the picker. It stops model-list probes for local
endpoints and dynamic pools. A static hosted provider still reads its list for runtime facts such
as Codex service tiers; those reads do not add picker rows.

```toml
[providers.box]
dialect = "openai-chat"
base_url = "http://127.0.0.1:8080/v1"
auth = { kind = "api-key", env = "BOX_API_KEY" }
discovery = { local = true }
pinned_model = "@first"
model_slots = { opus = "@first", sonnet = "@first" }
quirks = { replay_reasoning = true }
```

`"@first"` is a selector only in `pinned_model` and `model_slots`, on a provider or a head. It selects
the first usable ID in the live publication's order after the discovery filters and any head model
allowlist. A declared row or a list kept from a failed probe does not supply the default. After
refresh, the next launch or mapped tier turn uses the new ID; an explicit request for the old ID is not
rewritten. While no live model is known, an explicit dynamic default or tier remains unavailable.
For static endpoints, opted-in local discovery and eligible `@first` selectors use a 10-second
refresh interval. Other hosted rosters keep their hourly cadence.

`quirks.replay_reasoning` is separate from discovery and applies to translated Chat requests.
Set it to `true` on a non-local endpoint whose chat template accepts earlier assistant
`reasoning_content`, or `false` to disable it on a local one. Omit it to preserve the local or dialect default.

### A second provider of the same profile

`splice add <profile> --name <key>` adds a second provider beside one you already use, at the same address, for
example a second OpenRouter or DeepSeek key with its own models. It writes `[providers.<key>]` with
`[providers.<key>.discovery] family` set to the first provider's family, and it reads its own key variable,
`<KEY>_API_KEY` with dashes written as underscores. `--model <id>` sets its models in place of the profile's starter
ones; a model the first provider does not declare is dropped, unless it declares none.

A second ChatGPT, Grok, Kimi, Muse or Claude account is not a second provider: such a provider would read the same
login. `splice add` refuses it and points to splice's accounts page (`splice console`), where a second account is
added to the provider you have.

The key takes lowercase letters, digits and dashes and must be new. A key or a table that already exists is refused
with a sentence naming it, and a duplicated TOML table is reported by name and line, never by value.

## Signing in

### Claude

The `claude` head is a head like the others, and deprecated: while it is in `splice.toml` and no choice is made,
`claude` runs on it rather than on the door, and `splice claude door` moves it. The `claude` head routes Claude Code
through splice over Claude Code's own home, `~/.claude`: the same login, settings and sessions as plain `claude`,
whether or not `claude` itself goes through splice. There is one Claude Code login, not one per command; sign in with
`/login` inside either. A Claude head can also hold additional subscriptions in separate splice-owned folders and select
between its available logins per request ([More than one Claude login](#more-than-one-claude-login-on-claude)). Splice
reads Claude Code's live access token for selection but never refreshes its credential. It refreshes only the added
accounts whose folders it alone owns.

### One place to sign in: Console Accounts

In 0.7.0 every sign-in path leads to the console's Accounts page:

| You run | What happens |
| --- | --- |
| `splice login` (no target) | Opens the console's Accounts page through `splice console`. `--no-browser` prints the single-use launch page instead; on Linux with neither `DISPLAY` nor `WAYLAND_DISPLAY` set it prints rather than opening a browser. |
| `splice login <head> [--label <name>]` | The head's own sign-in, as before. On a Claude head without `--label` it runs the same Claude Code sign-in the console runs. |
| `/login` or `/splice:login` in a `claude` session on the door | Runs `splice console` and stops the turn before it reaches the model. |
| `/login` in an Antigravity session in Claude Desktop | Intercepted before agy; opens Console Accounts. |
| An API-key head with no key | The model is told to send you to Console Accounts (`/login` or `splice console`) and not to ask for a key in chat; a bare key pasted into the prompt is caught and blocked. |

A script that ran bare `splice login` expecting a terminal flow now names the head: `splice login <head>`.

### Sign in to a ChatGPT account from the console or the terminal

In the console's Accounts page, a ChatGPT head signs in through the same browser sign-in as `claudex login`. The page
opens OpenAI's sign-in and finishes by itself once you approve, with no code to type and nothing to turn on in your
ChatGPT settings. A sign-in not finished within five minutes leaves the login Not completed on the page, with Try again.
A Claude account signs in the same way: the page opens Claude's sign-in, which finishes by itself. Kimi and Muse sign-ins
are a page to approve when the provider sends one. Sign in opens the provider's page in a new tab on the first press.
When the running command does not hold the new login, splice restarts to pick it up; a splice that cannot restart says
to run `splice restart`.

Pick a label when you sign in, or leave it unnamed. A login is shown by the name you chose; with none, by the account's
e-mail address when its provider proves one; otherwise by its plan word ("Max"), then "Max 2" and so on, counted per
provider in the order splice first saw each. Signing in again to a head's first account replaces it in place under its
own label. **Add login** is different: it keeps an existing primary and adds another login beside it. The
Console sends `{"intent":"add"}` to the login route for this action. A targeted sign-in uses the existing
label; an empty body retains the default sign-in behavior. The provider's configured auth kind determines
whether it can add logins, sign in to a single account, or has no interactive login.

A login with a known reference has an opaque eight-character `ref`; the page never displays an account ID.
**Rename** and **Sign out** follow the login's separate permissions. For example, a shared primary file
can be named but must be signed out through the application that owns it.

To name a login, press **Rename** on its card, or send `PUT /api/accounts/names/<ref>` with `{"name": "..."}` and the
management key. A name is trimmed, at most 48 characters, and has no control character; a blank name sent
to the route clears your choice (on the page, a blank field keeps the old name). Chosen names live in
`account-names.json` in the state directory (`~/.splice/state/`, mode 0600) with the numbers given to unnamed logins,
and apply on the next request with no restart. For an editable login without a reference, the Console
sends `{"name":"..."}` to its edit target. OAuth slots keep the name beside the pool credentials, not
in the credential filename. A display name can contain spaces and capitals. It does not change the
selector, pin or order. An explicit `{"label":"..."}` to relabel a stored OAuth file still requires a
safe filename.

In a terminal, `splice login claudex [--label <name>]` opens the browser flow, as before. Kimi and Muse use the device
code in both places.

A Kimi sign-in opens Kimi's international page, `www.kimi.ai`. To approve it on `www.kimi.com`, the site for mainland
China, set `KIMI_OAUTH_HOST=https://auth.kimi.com` for the command that signs in (`splice login kimi`), and for the
daemon when you sign in from the console. The variable picks only the page: the token is polled for, stored and
refreshed the same way with either.

```bash
splice login                       # open Console Accounts
splice login claudex               # ChatGPT, browser flow, primary account
splice login claudex --label work  # add or select a named account
splice login --no-browser          # print the launch page address
```

### API keys on the Accounts page

An API-key head's key appears as an account: its variable name (for example `DEEPSEEK_API_KEY`) and the last four
characters of the key; once it has replaced an earlier key, the day splice first saw it too. Rotating a key keeps the
one card for that variable, with the key it replaced listed on it as Replaced, with its own day. The API reports a
fingerprint and first-seen day for every key. Only the first and last four characters of a long key appear on
`/api/auth`; the key itself is never logged. `splice key set|list|unset` or `PUT`/`DELETE /api/keys/<VARIABLE>` manage
the store. If the ledger (`key-ledger.json`) cannot be written, the list still answers, a key first seen at that moment
shows no day, and the daemon log says so once.

```bash
splice key set DEEPSEEK_API_KEY            # masked prompt
printf '%s' "$KEY" | splice key set OPENROUTER_API_KEY --stdin
splice key list                            # names only
splice key unset MOONSHOT_API_KEY
```

### The billing word in Claude Code's header

Claude Code's header prints a billing word beside the model. On `claude` signed in with a Claude subscription, it names
that plan, for example `Claude Max`. On every other head it reads `API Usage Billing`: Claude Code only has names for
Anthropic's plans and the clouds that sell Claude, so it prints that for any other service. It does not mean Anthropic is
billing you. Each head uses the plan, key or GPU you set it up with, and splice's status line shows an estimate at API
rates, never a charge, where splice has a rate card for the model.

## Credential locations

Each of these is a **password-equivalent secret**: anything that can read the file (or the environment variable) can
spend against your account. Keep files `600`, never commit them, never paste them.

Splice signs in on its own. Each OAuth head keeps its own credential file under `~/.config/splice/auth/`, written by
`splice login <head>`, and it may be a different account from the one the vendor's own CLI or desktop app uses. The
native apps' files (`~/.codex/auth.json`, `~/.grok/auth.json`, `~/.kimi/credentials/kimi-code.json`,
`~/.config/muse/auth.json`) are never read unless you name one in `auth.file` (the old `CODEX_AUTH_PATH` and
`GROK_AUTH_PATH` are retired, and splice refuses to start while either is set). Sharing a file lets both programs
rewrite the same credential, so a refresh or replacement can leave the other program using stale bytes. `splice doctor`
warns when a head still names one.

| Backend / route | Auth kind | Location | Notes |
| --- | --- | --- | --- |
| Claude (`claude`) | `client` | Claude Code's own login in `~/.claude`; additional accounts under `~/.splice/state/claude-accounts/<head>/<label>/` | Claude Code performs sign-in; splice never refreshes Claude Code's own credential and refreshes only the added folders it owns |
| codex (ChatGPT) | `chatgpt-oauth` | `~/.config/splice/auth/codex.json` | splice's own OAuth tokens (`splice login claudex`); `~/.codex/auth.json` only by explicit `auth.file` |
| grok (xAI) | `grok-oauth` | `~/.config/splice/auth/grok.json` | splice's own OAuth tokens (`claude-grok login`); `~/.grok/auth.json` only by explicit `auth.file` |
| kimi (Moonshot) | `kimi-oauth` | `~/.config/splice/auth/kimi.json` (+ `device_id` beside it) | splice's own device-flow token (`claude-kimi login`); the app's file only by explicit `auth.file` |
| muse (Meta) | `muse-oauth` | `~/.config/splice/auth/muse.json` | splice's own device-flow account token plus minted inference key (`claude-muse login`); the Muse Code CLI file only by explicit `auth.file` |
| OpenRouter | `api-key` | `$OPENROUTER_API_KEY` (env) or `~/.config/splice/keys.toml` | API key; password-equivalent |
| Moonshot (pay-per-token) | `api-key` | `$MOONSHOT_API_KEY` (env) or `~/.config/splice/keys.toml` | API key; password-equivalent |
| splice api-key store | - | `~/.config/splice/keys.toml` (0600) | env wins over the store; password-equivalent |
| splice control plane | - | `~/.splice/state/mgmt-key` (pre-0.4 installs: `~/.claude-codex/state/mgmt-key`) | control API key; password-equivalent |

Every other file splice writes, secrets included, is listed in
[disk-and-privacy.md](disk-and-privacy.md#what-splice-keeps-on-your-disk).

## Account pools

### More than one ChatGPT, Grok, Kimi or Muse account

An OAuth head (ChatGPT, Grok, Kimi or Muse) can hold several accounts of its kind and switch between them when one runs
out. Claude heads also have per-head pools, with different credential ownership and sign-in ([More than one Claude
login](#more-than-one-claude-login-on-claude)).

| Command | Where the account lands |
| --- | --- |
| `splice login <head>` | Always the primary account in the file above, so a revoked primary is replaced in place. |
| `splice login <head> --label <name>` | Beside it under `<primary directory>/<kind>/<primary file>/<name>.json`; for the default primary, `~/.config/splice/auth/chatgpt-oauth/codex.json/<name>.json`, with its quota state in `<name>-quota.json` next to it. A custom `auth.file` moves the pool beside that primary credential. |
| `splice login <head> --label auto` | The name is derived from nothing personal: the ChatGPT plan plus a short hash of the account id, or `grok-2`, `kimi-3` by ordinal. |
| `/login` / `/login --label <name>` inside a head | Signs in the primary, or adds an account the same way. A `/login` while an earlier sign-in is still waiting for its browser cancels one started by the hook and starts over. A terminal-started login is named and left alone. |

A file is only ever used by the provider whose kind it carries inside; a mislabeled file is refused at boot, never
silently used. A head holding one account has no pool and behaves exactly as before: nothing extra on the status line,
in `splice status` or in `splice doctor`.

A pool does not lift a plan's limits: it lets a session continue on another account you hold while one is exhausted.

**Selection is sticky per session.**

1. A pin goes first: the session's own pin, else the head's ([Pin a head or a session to an account](#pin-a-head-or-a-session-to-an-account)).
2. Then the account the session is already on, while it can serve.
3. When you saved an order, the accounts in that order, then the primary.
4. Then every other account, the one whose weekly window resets soonest first, the five-hour reset breaking ties, then
   the primary, then by label. An account with no current usage reading, or one that is unavailable, sorts last.

A free account whose current window already reads 100% is passed over while another is free. When none is free, the
account whose hold ends soonest is chosen. Set the saved order by dragging the lanes on the Accounts page, or with
`PUT /api/auth/<head>/order` and `{"order": ["work", "primary"]}`; `GET /api/auth/<head>/order` returns `order`,
`effective_order`, `next_target` and `following_target`. An unknown or repeated label is a 400, and a head with no pool
answers 409. The order is saved in `account-order.json` in the state folder.

The session changes accounts when its quota is exhausted, its credential is rejected or a provider hold makes it
unavailable; it does not return to the primary just because that account's window reset. When a login refuses a turn
with a limit that waiting cannot clear, and no output has reached the client yet, that same turn moves to a free login.
The first turn after a switch pays one cold prompt-cache read, and its perf row says so and names the account.

When every account is out before a turn starts, the turn is refused and names the earliest reset across the pool.

When every signed-in login is held for the model a session asks for, for more than ten minutes, and another model has
room, the turn goes on under that one: the session's own fallback model first, then the head's declared models in list
order, then the models its sessions ask for. The first turn a login can serve the session's own model goes back to it. A
shorter hold is waited out. `splice fallback` lists each session's fallback model, `splice fallback <session> <model>`
sets one (the session by id, or by name while it runs), and `splice fallback <session> off` removes it.

When the head holds more than one login, the status line names the one the session runs on. `splice status` and
`splice doctor` show the head's accounts and its last switch, a pinned one included, with its reason; the daemon log
records each switch once under `[<head>]`.

### Rate-limit holds

A **hold** marks a login, or one model on a login, as unable to serve until a time. It is what moves a session to
another login and what the availability states below report.

| What the provider says | What splice does |
| --- | --- |
| A limit with a stated reset: a 5-hour or 7-day plan window spent, or one model's week spent (Anthropic's rate-limit headers name these) | Holds the login, or only that model on it, until the reset the provider named, at most seven days. The hold survives a daemon restart. |
| A throttle with `Retry-After` | A lift of 15 seconds or less is waited out on the same login. On a login of a pool, a longer one marks the login unavailable for the stated time, so the next turns move to another login. |
| A limit with neither `Retry-After` nor a reset | The login is marked limited for 20 seconds, so a recovered login is chosen again quickly. |
| A usage reading at 100% for a current window | The login is passed over while another is free. |

A hold clears when its time passes, when the login answers a request (which ends a whole-login hold and that model's
hold), or when a fresh usage reading shows the held window below full before its stated reset. `POST /api/auth/<head>/ask` with
`{"label": "<label>"}` lets go of a login's credential refusal and wakes turns that wait; it never clears a limit the
login has read.

Some Claude plans come with limit resets you can spend. splice never spends one by itself:

```bash
splice limit-reset claude                    # every login of the command and the resets each has left
splice limit-reset claude work               # one login's
splice limit-reset claude work weekly        # spend one: fable, weekly, full or 5-hour
```

The Accounts page shows the same list under **Limit resets** on a Claude login's card, with a button to spend one.
Turns held for the limits a reset cleared go on at once.

### Pin a head or a session to an account

Selection is automatic (see above), and you can override it. On the Accounts page, **Use now** on a ready login of a pool pins the head to
that login. Releasing a pin, and pinning one session, are on the control API, with the management key as the bearer:

```sh
curl -X POST   -H "Authorization: Bearer $KEY" -d '{"label":"work"}' \
     http://127.0.0.1:<control port>/api/auth/codex/switch                    # the whole head
curl -X POST   -H "Authorization: Bearer $KEY" -d '{"label":"work","session":"<session id>"}' \
     http://127.0.0.1:<control port>/api/auth/codex/switch                    # one session only
curl -X DELETE -H "Authorization: Bearer $KEY" \
     "http://127.0.0.1:<control port>/api/auth/codex/switch?session=<session id>"
```

| Case | Answer |
| --- | --- |
| A session's pin vs the head's pin | The session's pin outranks the head's, for that session only. |
| `DELETE` without `session` | Drops the head's pin and answers `{"ok":true}` on a head with an account pool; a head with no pool answers 400. |
| A label the head does not hold | 400; nothing is pinned. |
| An account with no credential file | 409; nothing is pinned. |
| Use now on a login held for every model | 409, with the window and the time. |

A pin lets go at the first limit its login reads that it had not read when Use now was pressed: any new limit reading
from the provider (a short throttle included), the login's plan window spent, one of its models' weeks spent, the
provider holding the account, or a usage reading at 100%. A limit the login already read at the press keeps the pin.
Use now pins on its first press, even with requests in flight. While a pinned login cannot serve, the pin stays and its
card says why and which login the turns use instead.

To see a pin: `GET /api/auth` shows a head's pin as `<head>.account_pool.pinned_label`, and `splice sessions` and `GET /api/sessions` show
each session's account and, when it has one, its pin (`account` and `account_pin`). The pin takes effect on the next
turn, and a daemon restart keeps it, since pins are saved in `account-pins.json` in the state folder (a pin that has let
go stays gone). Without any pin, a session keeps its account until a limit, then moves to the next free login in your
saved order, then the primary; with no saved order, to the login whose weekly window resets soonest.

### More than one Claude login on `claude`

A Claude head can hold multiple subscriptions. `POST /api/auth/<head>/login` on the control plane adds one through Claude
Code's own browser sign-in into a new folder under `~/.splice/state/claude-accounts/<head>/<label>/`, never replacing
another login. Once filed, it can join a running head through membership publication. The pool is per head, and uses
the same pin, saved order, sticky default selection and same-turn hand-off on a refusal described above. Claude Code's
own login, the one in `~/.claude`, is one selectable login on `claude`, whichever command started the session: splice
reads its live access token without refreshing or replacing its credential during selection. It can refresh an added
folder's credential because no other program uses that folder.

When every login is at its limit for the model a turn asked for, the turn waits and the session says so, with the time
the first login comes back. It continues at that time, or sooner: when a login frees, when an account is added, when
Claude Code signs in to another account with `/login`, when a usage reading shows a held window reset early, or when
`POST /api/auth/<head>/ask` asks a login again. While it waits, it checks every minute whether another model has room. `splice status`
and the Accounts page name a model that is used up on a login while that login's week still has room. A Claude
account's card lists its limit resets.

Removing or renaming a Claude login requires its explicit target kind and stable id; a saved display name never chooses
between a command's own login and an added account with the same name. Removing a command's own login takes it out of
splice: splice stops serving turns on it and stops listing it, and leaves Claude Code's own login file as it is, so a
`claude` started outside splice stays signed in. The removal is kept by account, so the login stays removed when Claude
Code renews its token, and a different account signed in at that place shows as usual.

#### Labelled copies for a Claude command of your own

The labelled-copy CLI is separate from automatic pool selection, and it is for a second Claude command you declare
yourself: a head with `auth = "client"` under a name other than `claude`, which keeps a Claude Code config directory of
its own, `~/.claude-<head>/`, with one login at a time. `splice login <head> --label <name>` saves or switches copies of
that login. On `claude` it changes nothing and says where to sign in, since that command runs on Claude Code's own login
and its other accounts are added on the Accounts page.

- **Save.** With a login the label has never seen, it saves the head's live login under `<name>` and selects it. With
  the label the head already holds, it saves the newer copy over the old.
- **Switch.** With another saved label, it first saves the head's live login under its own label, then puts `<name>`'s
  copy in the head. The next session of that command signs in with it.
- **Add an account.** With a new label while the head's login is already saved under another, it saves that one and
  signs the head out. Start the command, `/login` with the new account, exit, and run the same command again.

A saved login can become stale after the head refreshes it. A launch never copies a saved login into the head, and
`splice login` changes the head's login only under four rules:

1. **Save before switching.** The login being replaced is saved under its own label first, so every saved copy is its
   account's newest. If that save fails, nothing is switched.
2. **Never under a running session.** While any session of the head runs, or while splice cannot tell, it changes
   nothing and names the session.
3. **Filed by account.** Each label records its account's id and email from the head's `.claude.json`, never a token;
   this labelled-copy operation copies the credential file byte for byte and never calls Anthropic with it. A login is
   filed only under the label of its own account. A `/login` to another account inside the head is refused under the
   selected label, which the refusal names without naming either account: save it under a new label, or add `--discard`
   to a switch to drop it.
4. **Fail closed.** If splice cannot read whose login the head holds, it changes nothing.

A saved copy that may be older than its account's last refresh is never put back. That covers a label whose login left
the head without being saved first (a `/login` to another account, or a `/logout`), and a copy saved before splice
recorded accounts. Re-save it from a live login: sign in to that account with `/login` in the command, then run
`splice login <head> --label <name>`.

## Live account availability

New in 0.7.0: one answer to "what can serve a turn right now?", by provider, login and model. The gateway reports the credentials it can select for the models in its picker.
A login can read 100% and still serve: the selector prefers another login with room, but only an actual hold
or credential exclusion takes a login out.

| Status | A provider is this when | A login is this when |
| --- | --- | --- |
| `available` | At least one login is open and none of its models is held. | Nothing holds it. |
| `partial` | Some of its models are held, and at least one model is ready on an open login. | Some models are held on it and others are not. |
| `exhausted` | No login is open, or every model it serves is held. | The pool holds it, or every model it serves is held. |
| `unknown` | The gateway lists the provider but cannot observe its accounts. Counts and quota are unknown, not zero. | - |
| `unauthenticated` | It has no signed-in login, or the door left it out (the reason is the door's, as `splice claude` prints it). | It has no credential, or its credential is expired, refused or blocked. |

`available` and `partial` count as usable. A window whose reset time has passed no longer counts against a login.

Availability comes only from the gateway: before its lineup is up, the route answers 503 and `splice accounts` says the
daemon gave no availability. In `GET /api/accounts`, read a login by `provider` and `gateway_labels` (the label each
provider's pool knows it by), and each pool from `provider_pools`. A credential the gateway selects has one row.

### `splice accounts`

```bash
splice accounts                  # every provider splice knows about
splice accounts --available      # only providers and logins that can serve now
splice accounts --json           # the same report as one line of JSON
splice accounts --available --json
```

The table has one row per gateway provider, in the gateway's order, with how many logins are
open, up to three ready models, and a note:

```text
PROVIDER            STATUS     ACCOUNTS  READY MODELS                NOTE
codex               AVAILABLE  1/2       claude-codex--gpt-6.2-astra 1 of 2 logins open (backup, 7d 100%)
anthropic           EXHAUSTED  0/2       -                           0 of 2 logins open · provider limit, resets Dec 1, 9:00 AM CST
ollama              AVAILABLE  1/1       claude-ollama--qwen3-coder  1 of 1 login open (primary)
```

A partial provider's note names up to two held models and when each comes back (`held: fable until Dec 2, 6:00 PM CST`).
Times are in the machine's local zone. With no provider configured, the command prints `no logged-in providers
configured (run 'splice setup' or 'splice console')`; with `--available` and nothing usable, `no providers currently
available (earliest reset: <time>)`.

`--available` keeps only usable providers and, inside each, only usable logins; `available_models` is recomputed and
`unavailable_providers` is empty. The command asks the running daemon over the control port with the management key and
waits at most 1.5 seconds. It exits 0 whenever the daemon answered, whatever the statuses. It exits 1 when there is no answer, saying that the
daemon gave no account availability and that `splice status` says whether it is running, and 2 on an
unknown or repeated option. A daemon without the route, or one whose gateway has not opened yet, gives no availability.

### `GET /api/accounts/availability`

The same report on the control plane, with the management key as the bearer (401 without it). `splice accounts --json`
prints exactly this document:

```json
{
  "version": 1,
  "default_model": "claude-codex--gpt-6.2-sol",
  "providers": [
    {
      "provider": "codex",
      "status": "available",
      "open_accounts": 1,
      "total_accounts": 1,
      "ready_models": ["claude-codex--gpt-6.2-sol"],
      "held_models": [],
      "earliest_reset_epoch_seconds": null,
      "reason": "1 of 1 login open (primary, 5h 12%, 7d 35%)",
      "accounts": [
        {
          "label": "primary",
          "name": null,
          "kind": "chatgpt-oauth",
          "plan": "pro",
          "available": true,
          "partial": false,
          "status": "available",
          "unavailable_reason": null,
          "available_models": ["claude-codex--gpt-6.2-sol"],
          "held_models": [],
          "five_hour_used_percent": 12.0,
          "seven_day_used_percent": 35.0,
          "earliest_reset_epoch_seconds": null
        }
      ]
    }
  ],
  "available_models": ["claude-codex--gpt-6.2-sol"],
  "unavailable_providers": [
    {
      "provider": "anthropic",
      "status": "exhausted",
      "earliest_reset_epoch_seconds": 1796137200,
      "reason": "0 of 2 logins open · provider limit, resets Dec 1, 9:00 AM CST"
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `version` | Schema version, `1`. |
| `default_model` | The model a new terminal session on the door starts on; absent when `claude` is not on the door. |
| `providers[].status`, `accounts[].status` | One of the statuses above. `accounts[].available` is true for `available` and `partial`. |
| `ready_models`, `available_models` | Selectors that can run now: per provider, per login, and across every usable provider (top level). |
| `held_models` | `{ "model", "resets_at_epoch_seconds" }` for each model that cannot run yet, with its reset when one is known. |
| `earliest_reset_epoch_seconds` | The soonest reset still ahead (Unix seconds), or `null`. |
| `five_hour_used_percent`, `seven_day_used_percent` | The current window's usage, or `null` when there is no current reading. |
| `reason`, `unavailable_reason` | A short sentence for a person or an agent. It can name a login by its shown name. |
| `unavailable_providers` | Providers known not to be usable, in short form. An unknown provider is not an exhausted one. |

### Where else availability shows

| Place | What you see |
| --- | --- |
| `splice sessions`, `splice session list` | A last line such as `Providers: available: codex (claude-codex--gpt-6.2-sol), ollama (claude-ollama--qwen3-coder) \| exhausted: anthropic (resets Dec 1, 9:00 AM CST) \| unavailable: kimi`; a partial provider is tagged `[partial]`. Nothing is added when the daemon doesn't answer. |
| `splice sessions --json`, `splice session list --json` | The whole report as a top-level `availability` object beside `sessions` (each session's own `availability` field stays its `live`, `stale` or `gone` state). |
| `splice usage --json` | Each provider gains `status`, `open_accounts`, `total_accounts` and `earliest_reset_epoch_seconds`, and each login `available` and `unavailable_reason`, computed by the same rules. |
| `splice launch claude` | A warning before a launch onto an exhausted model; see [Seat and availability options](door-and-launchers.md#seat-and-availability-options). |
| Console **Accounts** | Each login's lane reads **serving now**, **next up**, **ready**, **at a limit** (or **back** with its time) or **needs sign-in**, from the same `GET /api/accounts` rows. See [Accounts](console-and-sessions.md#accounts). |

## How a turn is shaped

These settings change what reaches the provider on each turn. Each has its full reference elsewhere; this is the map.

### Reasoning effort

A session starts at its head's configured effort, handed to Claude Code as `--effort` unless you passed `--effort`
yourself; `/effort` changes it. The configured value is read again at each launch, so a Settings change reaches the next
session at once. For `none` or `minimal`, which `--effort` has no word for, the launch sets
`CLAUDE_CODE_EFFORT_LEVEL=unset` instead. The words are `none`, `minimal`, `low`, `medium`, `high`, `xhigh` and `max`, in
any case; any other value is refused by name.

On each turn, the effort sent upstream is the first of these that has a value:

1. What Claude Code's request names: its effort (from `/effort` or `--effort`), or else a thinking budget, mapped to the
   nearest level. An explicit `none` ends the search.
2. A head override, then a provider override: `effort` in `[heads.<key>.overrides]`, then in
   `[providers.<key>.overrides]`.
3. The shared value, strongest first: a Settings change made since the daemon started, then `CLAUDEX_REASONING_EFFORT`
   (or the older `CODEX_REASONING_EFFORT`), then the saved Settings value, then `effort` under `[daemon]`, then under
   `[defaults]`.
4. `high`.

Steps 2 and 3 are read when the daemon starts, so a change to them reaches turns after `splice restart` (and new
launches at once, through `--effort`). An openai-chat provider reads only steps 1 and 4: it maps the request's level through its `chat_effort_vocabulary`
when it declares one, and otherwise sends `xhigh` or `max` as `xhigh` only where the model takes it, else `high`.

Each provider then puts the level on its own scale:

| Provider | What it does with the level |
| --- | --- |
| Kimi | The highest of its rungs `low`, `high`, `max` not above the level asked for, else `low`: `medium` becomes `low`, `xhigh` becomes `high`. |
| Grok | `none` and `minimal` become `low`, and `max` becomes `xhigh`; Grok has no `max`. |
| ChatGPT `mini` models | `max` becomes `xhigh`. |
| openai-chat with `[providers.<key>.quirks.chat_effort_vocabulary]` | `levels` maps each client level to the provider's word and `default` covers the rest. `model_pattern`, when set, limits the mapping to matching models. |
| openai-chat with `reasoning_effort = false` in its quirks | No effort is sent. |

Effort is part of the prompt-cache key, so splice never varies it by turn type, compaction included. Details:
[configuration-reference.md](configuration-reference.md#serving-knobs-in-defaults-and-override-tables).

### Prompt cache and compaction

A provider's prompt cache serves the part of a request that matches the previous one byte for byte, so the cheapest
session is one whose model, effort, system prompt and tools never change. splice keeps them identical on every turn of
a session:

- **Compaction is an ordinary turn.** splice recognises Claude Code's compaction request only by Claude Code's own
  summarizer wording, in the system prompt or the last user message. It sends that turn with the session's model,
  effort, system prompt, tools and tool choice, exactly as any other turn, so the summary reads the cached transcript.
  Moving compaction to a cheaper model or a lower effort would pay the whole transcript again, uncached.
- **One addition, on compaction turns only.** Your `[compaction]` instructions (global, `[[compaction.model]]` or
  `[[compaction.project]]`; the most specific match wins, and `instructions = ""` opts out) are appended after Claude
  Code's summarizer prompt. Ordinary turns carry no extra bytes. When a provider's format has no place for the text, the
  turn's record says it was not applied. See [Compaction instructions](configuration-reference.md#compaction-instructions).
- **A summary outlives a client that gives up.** A compaction keeps running when Claude Code stops waiting for it. Its
  answer is recorded on disk for two hours and replayed to a byte-identical retry, so a retry costs nothing upstream,
  even across a daemon restart.
- **The cache key stays put.** On OpenAI Responses providers splice sends a `prompt_cache_key`. `cache_key` under
  `[providers.<key>.quirks]` picks it: `"first-message-hash"` (the default: `splice-` plus a hash of the session's
  first user message), `"session-id"` (the provider and session id; Grok's default), or `"off"`. ChatGPT's session and thread
  ids come from the session id, so a compaction keeps its affinity.
- **A switch of account or model costs one cold read.** The first turn after an account switch is uncached, and its
  perf row says so.

`GET /api/compaction/instructions?head=<key>` shows which instructions apply, and `GET /api/compact` summarises
recent compactions (outcome, time, size, the instructions' source); see
[Compaction statistics](interpretability-and-observability.md#compaction-statistics).

### Reasoning and cache replay

splice never has, exposes or reconstructs a model's raw chain-of-thought; "reasoning" means provider summaries, readable
reasoning fields the backend supplies, or the backend's own encrypted reasoning items carried forward unread.
`replay_reasoning` ships on, `mirror_reasoning` stays off. See
[Reasoning](architecture-and-troubleshooting.md#reasoning) and [The cache-replay
experiment](architecture-and-troubleshooting.md#the-cache-replay-experiment).

### Gateway headers, standing prompts and compaction text

| Setting | Where it is documented |
| --- | --- |
| `extra_headers`, `forward_headers`, `send_version` for a gateway in front of a provider | [Headers for a gateway in front of a provider](configuration-reference.md#headers-for-a-gateway-in-front-of-a-provider) |
| `system_prompt`, `system_prompt_file`, `system_prompt_mode` per provider, head or project | [Standing system prompts](configuration-reference.md#standing-system-prompts) |
| `[compaction]` instructions, global, per model or per project | [Compaction instructions](configuration-reference.md#compaction-instructions) |

### Code mode and capabilities

Code mode is on by default for ChatGPT-shaped providers (`auth.kind = "chatgpt-oauth"`, `dialect = "openai-responses"`),
and `code_mode = false` under `[providers.<key>.quirks]` turns it off. Pre-turn capability workers and modes are covered in
[modes-and-extensions.md](modes-and-extensions.md).

| Provider | Auth | Dialect | Account pool | Usage polling | Code mode |
| --- | --- | --- | --- | --- | --- |
| codex (ChatGPT) | `chatgpt-oauth` | `openai-responses` | yes | usage endpoint | on by default |
| grok (xAI) | `grok-oauth` | `openai-responses` | yes | billing endpoint | — |
| kimi | `kimi-oauth` | `anthropic-passthrough` | yes | usages endpoint | — |
| muse | `muse-oauth` | `openai-responses` | yes | key-mint response | — |
| Claude (`claude`) | `client` | `anthropic-passthrough` | yes | Anthropic usage endpoint | — |
| OpenRouter, Fireworks | `api-key` | `openai-chat` | no | no | — |
| Moonshot, DeepSeek | `api-key` | Anthropic format | no | no | — |
| Local runtimes | `api-key` | `openai-chat` | no | no | — |

## Related pages

- [getting-started.md](getting-started.md): first install and the first provider.
- [door-and-launchers.md](door-and-launchers.md): `claude` on the door, door commands and the model picker.
- [claude-desktop.md](claude-desktop.md): the same catalog in Claude Desktop.
- [console-and-sessions.md](console-and-sessions.md): the Accounts page, plan usage and budgets.
- [configuration-reference.md](configuration-reference.md): every provider, head and quirk key.
- [cli-reference.md](cli-reference.md): `splice login`, `splice key`, `splice add` and the auth routes.
- [disk-and-privacy.md](disk-and-privacy.md): every credential file and what else splice keeps.
- [modes-and-extensions.md](modes-and-extensions.md): code mode and capabilities.
- [team-server-mode.md](team-server-mode.md): serving these providers to a team.
- [upgrading-to-0.7.0.md](upgrading-to-0.7.0.md): what changed in sign-in and providers.
- [interpretability-and-observability.md](interpretability-and-observability.md): perf rows, compaction statistics and plan-usage warnings.
