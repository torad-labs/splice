[README](../../README.md) · [Wiki Home](README.md)

# The Door, Launchers & Terminal Profiles

Use `splice launch claude` to run Claude Code on the Splice gateway alongside your usual `claude`, or move plain `claude` onto the gateway with `splice claude door`. Pick a model with `/model` without changing your Claude Code tools, permissions, terminal, hooks, skills, agents, commands, or CLAUDE.md.

## How the door works

splice runs as one JVM process, the daemon (`splice daemon`; `splice start` starts it through its service unit when one is installed). That one process holds the control plane, the console, every provider and every head. It listens on:

| Listener | Address | Configured by | What it serves |
| --- | --- | --- | --- |
| Control port | `127.0.0.1:3096` | `control_port` under `[daemon]`; the `SPLICE_CONTROL_PORT` variable wins over it | The control API (`/api/...`), the console, and the **door** at `/door` (the older `/desktop` path reaches the same routes). |
| Head listeners (legacy) | `127.0.0.1:<port>` for each head | the required `port` on each `[heads.<key>]` | One provider and one model list per head command, such as `claudex` or `claude-grok`. Deprecated: see [Retire custom heads](#clear-old-commands). |
| Team server | the `listen` address | `[server]`; off without `listen` | A keyed door for other people; see [Team server mode](team-server-mode.md). |

The control port, head ports and server address share one port space: a collision leaves the losing listener off, giving priority to the control port and then heads in file order.

The **door** is one listener with one model list for every provider splice serves. A head is a listener per provider, each with its own Claude Code folder and command. With the door, Claude Code talks to one address, and the model id on each request decides the provider:

1. A selector (`claude-<provider>--<model id>`, an older head prefix such as `claude-codex--`, or a prefix of your own from `[door.selector_aliases]`) runs on the provider it names. From then on, that session is on that provider. The prefixes are listed in [Models without a head](providers-and-accounts.md#models-without-a-head).
2. A Claude model id or tier (`claude-opus-5-5`, `opus`) runs where a provider serves that exact model. Otherwise it runs on the session's provider if that provider maps the tier with `model_slots`. A named Claude model that no provider serves or maps is refused by name. Haiku is the exception: Claude Code uses it for side calls such as titles, so it runs on the session's provider. Claude Code's own `anthropic.<model>` tier calls also always run, on the session's provider or the starting model.
3. Any other id is refused with HTTP 400, naming the model and pointing you to `splice claude` for the list it serves. Nothing is sent upstream.

Before a request leaves, splice strips a trailing window hint such as `[1m]` from the model id (see [Model ids, suffixes and the context window](#model-ids-suffixes-and-the-context-window)).

## `claude` on splice's door

The **door** is the gateway on the local control port (default `http://127.0.0.1:3096/door`). The selector on each turn tells splice which model and provider to use; you don't need a separate head for each provider. The terminal uses its own gateway key in splice's state folder. Claude Desktop has a separate key: `splice desktop off` or `splice desktop rotate-key` does not interrupt the terminal.

| Command | What it does |
| --- | --- |
| `splice claude` or `splice claude --json` | Show the lane, door address, starting model and why it was chosen, the model picker, and omitted providers with reasons. `splice status` and `splice doctor` also show the lane. |
| `splice claude door [--model <selector>]` | Link plain `claude` to splice if needed and put new sessions on the gateway. An explicit starting selector must be served by the door. With no `claude` in `~/.local/bin`, the Claude Code your shell's PATH runs (npm, Homebrew, a version manager) is linked there. It refuses, changing nothing, when there is no Claude Code on PATH or your shell would not reach `~/.local/bin/claude` (another `claude` earlier on PATH, or `~/.local/bin` not on PATH), and says what to change. |
| `splice claude check [--json]` | Check whether plain `claude` on the gateway is the one way Claude Code starts through splice, and whether those launches see one model list. Exits 0 only when both checks pass. |

The selected lane and starting model are saved in `~/.splice/state/claude-lane.json` by default and survive restarts and upgrades. Without an explicit lane, a configured local head or remote command named `claude` takes precedence; otherwise a splice-linked `claude` uses the door. **New in 0.7.0:** `splice setup` no longer wraps plain `claude`; it offers a side-by-side launcher instead. An existing wrap is not removed on upgrade. To unwrap plain `claude` and use Anthropic directly again, turn off **Send the claude command through splice** under **Providers → Anthropic** in the console. Switching to the head lane is not the same as unwrapping.

A launch with `--model` uses that selection for the session. Otherwise plain `claude` on the door uses its saved starting selector if still served. With no valid saved choice, it takes the pinned or first model of the first signed-in provider (Claude accounts added to splice first), then the first served provider if none uses a login. A terminal door turn appears in `/api/perf/turns` with `door: "terminal"`. With no usable provider, the door refuses a turn and points you to `/login`.

### One model list and tier aliases

On the local gateway, Claude Code discovers its list from `GET /door/v1/models`. Local gateway launches, including legacy head commands that use the gateway, don't install a picker list or tier variables. Signed-in providers (including ChatGPT, Grok, Kimi and Muse) offer their models under their provider's model names, with `splice · <provider>` at the end of each description. Sign-ins and sign-outs reach the next listing without a daemon restart. API-backed providers such as OpenRouter and local servers also appear: the picker shows their declared models, or their discovered models when none are declared. Of those, each provider's [serving mode](#which-models-a-provider-lists-latest-all-none) decides which the list shows; by default it is the newest model of each family. A served model need not be in the picker to be selected with `--model`.

What the terminal's `GET /door/v1/models` returns, in Anthropic's model-list shape and OpenAI's at once, so an Anthropic SDK and an OpenAI SDK pointed at the door both read it:

```json
{
  "object": "list",
  "data": [
    { "id": "claude-codex--gpt-6.2-sol", "display_name": "GPT-6.2 Sol",
      "description": "… · splice · codex", "type": "model", "object": "model",
      "created": 1795046400, "created_at": "2026-11-19T00:00:00Z", "owned_by": "codex" }
  ],
  "has_more": false,
  "first_id": "claude-codex--gpt-6.2-sol",
  "last_id": "claude-codex--gpt-6.2-sol"
}
```

Anthropic's clients read `data`, `has_more`, `first_id`, `last_id` and each row's `type`, `id`, `display_name` and `created_at`; OpenAI's read `object` and each row's `object`, `id`, `created` and `owned_by`. A row keeps the `created`, `created_at` and `owned_by` its provider published, and a date it published in one shape is the same instant in the other. A row whose provider published no date says `2026-11-19T00:00:00Z` (`1795046400`), a fixed placeholder rather than the model's release; one that published no owner names the provider that runs the model. Every list the door gives (Desktop's discovery, another machine's, a team's) has the same shape.

`limit` (1 to 1000, default 1000) and `after_id` page the list. A Claude model is listed by its own id (`claude-opus-5-5`) when the gateway would route that id to the same row; every other model is listed by its selector. Claude Code drops a listed id that names neither `claude` nor `anthropic`, so splice puts `claude-` in front of a selector that lacks both. Claude Desktop's key gets the same models from the same path with Desktop's extra fields (reasoning options, 1M support, family tier); see [Claude Desktop](claude-desktop.md).

Every list (terminal `/model`, Desktop's picker, `splice claude`, `GET /api/models` and the door) reads one catalog. The daemon builds it from each signed-in provider's live model list, fills a missing label, description or reasoning levels from splice's table of known models for that provider's host (for Antigravity, which has no host, by provider), and writes it to `model-catalog.json` in the state folder. It is rebuilt at daemon start, and again when a provider's credential or published model list changes: a sign-in, a sign-out, or an API key set or replaced. A context window that moves rebuilds it too, with no restart: an edit to the windows in `splice.toml`, or a local runtime that starts serving a model with another window. `model-catalog.json` and `GET /api/models` hold every model in the catalog; the pickers and the door's discovery show each provider's models through its serving mode, below.

An explicit selector picks its provider. A request for a Claude tier (`opus`, `sonnet`, `haiku` or `fable`) can use the session's current provider (the provider of the last selector it named), or the starting model's provider if the session hasn't picked one. Set `model_slots` **on the provider** to choose which model each tier means there. It maps tiers to model IDs, not to selectors, and does not change what's discoverable. One model can fill several tiers; a slot that names a model the provider neither declares nor lists is a configuration finding. On the session's provider, a tier runs the exact Claude model if that provider serves it, else the provider's model for the tier, else its pinned model. An exact Claude model that the gateway serves can still be selected by name; a named Claude model isn't silently replaced with a provider's pin just because the tier is unmapped.

For example, this is the tier map from the sample ChatGPT provider. Add the key inside your existing `[providers.codex]` table rather than declaring the table twice:

```toml
[providers.codex]
model_slots = { opus = "gpt-6-sol", sonnet = "gpt-5.6-terra", haiku = "gpt-6-luna", fable = "gpt-6-astra" }
```

On an older configuration, `splice check-config` warns about head-only tier settings; `splice check-config --fix` offers to move them to the provider. See the [configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-remote-commands) for door commands and selector aliases, and the [sample topology](../../app/src/main/resources/splice.example.toml) for complete provider definitions.

### Codex and other OpenAI Responses clients

The gateway also answers clients that speak OpenAI Responses, such as Codex, at `/gateway/v1` on the control port,
with the terminal's key or Claude Desktop's as the bearer token:

- `POST /gateway/v1/responses` sends the request to the provider of the model it names and returns that provider's
  own answer: its event stream, or the whole response as JSON for a request that asks for no stream. It serves a
  ChatGPT sign-in and an OpenAI-compatible API provider set up with `dialect = "openai-responses"`. A model of any
  other provider, xAI and Muse included, is refused by name.
- An error from the provider comes back with the provider's own status and error body. The exceptions are a 401 and
  a 403, which are about the login Splice holds and are told in Splice's words.
- `GET /gateway/v1/models?client_version=<version>` returns those models in the list shape Codex reads, and hides the
  models Codex ships with, so its picker shows the gateway's.

Splice does not set Codex up to use these routes yet. A request on them counts against the provider's plan and shows
on Activity like any other.

### OpenCode, Pi and other OpenAI Chat Completions clients

A program that speaks OpenAI Chat Completions uses the gateway at the same address, `http://127.0.0.1:<control
port>/gateway/v1`, with the terminal's key or Claude Desktop's as the bearer token. The ChatGPT app's key opens the
Responses route only and is refused here.

- `POST /gateway/v1/chat/completions` runs the request as a turn on the model it names, on any provider the gateway
  serves: a Claude login, a ChatGPT sign-in, Grok, a local model. Name a model by any id `splice claude` lists.
  The answer comes back in Chat Completions: chunks ending in `data: [DONE]` for `"stream": true`, one
  `chat.completion` object otherwise.
- Text, images (`image_url` parts), tools (`tools`, `tool_choice`, `tool_calls` and `tool` messages),
  `reasoning_effort`, `max_tokens` or `max_completion_tokens`, `temperature`, `top_p`, `stop` and a
  `json_schema` `response_format` are carried. A model's thinking arrives as `reasoning_content`.
  With `stream_options.include_usage` the stream ends on a usage chunk; `prompt_tokens` counts cached input too, and
  `prompt_tokens_details.cached_tokens` says how much of it was read from a cache.
- `n` above 1, a tool that is not a `function`, a content part that is neither `text` nor `image_url`, and a
  `json_object` `response_format` are refused with a 400 that names the field. `seed`, the penalties,
  `logit_bias`, `logprobs`, `store`, `metadata`, `user` and `service_tier` are accepted and not used.
- Every refusal is OpenAI's error object, `{"error":{"message","type","param","code"}}`, under the status the
  refusal has. A key the gateway does not hold is a 401 with `code: "invalid_api_key"`. An error after the stream
  has started is one `data: {"error":…}` event and the stream then ends with no `[DONE]`.
- `GET /gateway/v1/models` lists the models in OpenAI's list shape (`object: "list"`, each row an `object:
  "model"` with `id`, `created` and `owned_by`).

The conversation a request belongs to is read from the `x-session-id`, `session-id` or `x-session-affinity`
header, or the `prompt_cache_key` field, whichever the program sends.

### Which models a provider lists: latest, all, none

A signed-in provider can offer dozens of models, most of them older versions of the same few. Each provider in the door has a **serving mode** that decides which of its models the lists show. A provider you haven't set is in `latest` mode, whatever kind it is: a subscription sign-in, a Claude login, an API key, a command or a local runtime, and Antigravity in Claude Desktop.

| Mode | Which of the provider's models the lists show |
| --- | --- |
| `latest` (default) | The newest model of each model family, chosen as described below, plus the models you configured for the provider (see [What `latest` always keeps](#what-latest-always-keeps)). |
| `all` | Every model the provider offers the door: a signed-in provider's whole live list, or an API-key or local provider's declared models (its discovered ones when it declares none). This is what every list showed before serving modes. |
| `none` | None of the provider's models. |

On top of the mode you can switch single models: `enabled_ids` adds models to `latest`, and `disabled_ids` hides models from `latest` or `all`, configured ones included, and wins over `enabled_ids`. A new model the provider starts offering still joins the list by the mode's rule. An ID the provider doesn't offer is ignored.

The mode filters these lists:

- the terminal's `/model`, which Claude Code fills from `GET /door/v1/models` with the terminal's key;
- Claude Desktop's picker: the door's discovery with Desktop's key, and the `inferenceModels` splice writes into Desktop's configuration ([Claude Desktop](claude-desktop.md#the-model-catalog-and-reasoning-picker));
- the picker `splice claude` and `splice claude --json` print, and the list `splice desktop` prints;
- a [team server](team-server-mode.md)'s model list, for the providers each key may use.

It does not change `model-catalog.json` or `GET /api/models`, which keep every model, and it does not change routing.

#### A model left out still runs

The mode decides what is listed, never what runs. The door routes each request against the provider's whole model list, so a model the mode leaves out still runs when a request names it: `claude --model claude-codex--gpt-6.1`, a session that was already on the older model when you changed the mode, or a script that sends the ID. Requests are refused only by the rules in [How the door works](#how-the-door-works), as before.

#### How `latest` picks the newest model

`latest` reads only the provider's own list, its model IDs and the dates it publishes for them; it names no model of its own, so a new version a provider starts listing replaces the older one in the lists with no splice update. For each provider, splice:

1. Takes each ID without its window hint (`[1m]`, `[500k]`), compared in lowercase, and keeps one copy of each.
2. Keeps a vendor namespace before the first `/` as part of the family: `openai/gpt-6.2` and `gpt-6.2` are different families.
3. Splits the rest into words at `-` and `_`, and reads each word as one of these:

   | Word | Read as | Examples |
   | --- | --- | --- |
   | `latest` | a "latest" tag | `grok-build-latest` |
   | `preview`, `beta`, `alpha`, `exp`, `experimental` | a prerelease tag | `gemini-4-pro-preview` |
   | a year, month and day, joined or split | a date | `20251101`, `2024-11-20` |
   | a month and day, joined or split | a date with no year | the `0309` in `grok-4.20-0309-reasoning`, `02-15` |
   | a two-digit year and month, or a month and a four-digit year | a date with no day | the `2512` in `mistral-large-2512`, `08-2024` |
   | a number, with or without dots | a version part; several in a row make one version | `6.2`; `4-5` is version 4.5 |
   | one or two letters followed by a number | the letters join the family name, the number is the version | `o3`, `k3.1`, `v4` |
   | any other word | part of the family name | `opus`, `codex`, `mini`, `reasoning`, `256k`, `4o`, `qwen3` |

4. Groups the IDs whose family names match, and keeps one ID per family. Comparing two IDs of one family, the newer is the first that differs in:
   1. **Version**. An ID with a version is newer than one without. When the provider publishes a `created` date for every version in the family, the version that came out last is the newest, so OpenRouter's `grok-4.7` is newer than its earlier `grok-4.20`; a version came out when its first ID did. Otherwise, and between versions with the same date, the numbers are compared part by part with a missing part counting as 0, so 5.5 is newer than 5, and 5 newer than 4.8.
   2. When neither has a version, the one tagged `latest`.
   3. A stable ID over a prerelease of the same version. A prerelease of a higher version still wins.
   4. **Date**: an undated ID over a dated snapshot of the same version; between two dated ones, the later date, where a date with a year is later than one without.
   5. The one tagged `latest`.
   6. The one the provider listed first.

What that gives:

| A provider lists | `latest` lists |
| --- | --- |
| `claude-opus-5-5`, `claude-opus-5`, `claude-opus-4-5-20251101`, `claude-sonnet-5-5`, `claude-sonnet-4-6` | `claude-opus-5-5`, `claude-sonnet-5-5` |
| `gpt-6.2`, `gpt-6.1`, `gpt-6.2-codex`, `gpt-5.3-codex`, `gpt-6-mini`, `gpt-5.4-mini`, `o4-mini`, `o3-mini`, `o3`, `o1` | `gpt-6.2`, `gpt-6.2-codex`, `gpt-6-mini`, `o4-mini`, `o3` |
| `gemini-4-pro`, `gemini-4-pro-preview`, `gemini-3.5-pro`, `gemini-4-flash`, `gemini-2.5-flash` | `gemini-4-pro`, `gemini-4-flash` |
| `grok-4.7`, `grok-4.6`, `grok-build-latest` | `grok-4.7`, `grok-build-latest` |
| `k3.1-pro`, `k3-pro`, `k3`, `k2.5`, `k3-256k` | `k3.1-pro`, `k3`, `k3-256k` |
| `claude-opus-4-5-20250901`, `claude-opus-4-5-20251101` | `claude-opus-4-5-20251101` |
| `mistral-large-2411`, `mistral-large-2512`, `mistral-large-4-0` | `mistral-large-4-0` |
| `gpt-4o`, `gpt-4o-2024-08-06`, `gpt-4o-2024-11-20` | `gpt-4o` |

Because a family is its words, a variant word keeps a model in a family of its own (`gpt-6.2-codex` beside `gpt-6.2`), and a renamed line starts a new family: `qwen3-coder` and `qwen2.5-coder` are two families, since a word of three or more letters keeps its digits. When a family splits that way, both newest models are listed; hide the one you don't want.

#### What `latest` always keeps

Besides each family's newest model, `latest` lists these whenever the provider offers them:

- every model named in the provider's `model_slots`, so each tier you mapped stays pickable;
- the provider's `pinned_model`, when `splice.toml` sets one (the first-model fallback a provider uses without one is not kept);
- on a provider that doesn't use a sign-in (an API key, a command or a local runtime), every model declared in its `[[providers.<key>.models]]` rows. Such a provider's picker already shows only its declared rows when it has any, so `latest` trims only a provider that declares none and lists what it discovers.

`all` lists these anyway. Hide one with `disabled_ids`.

#### Change the mode

The choice is not a `splice.toml` key. splice keeps it in `<state>/gateway-models.json` (`~/.splice/state/gateway-models.json` by default, readable only by you), with an entry only for each provider not in plain `latest`:

```json
{
    "version": 1,
    "providers": {
        "claude": { "mode": "all" },
        "codex": { "mode": "latest", "enabled_ids": ["gpt-6.1"], "disabled_ids": ["gpt-6.2-codex"] }
    }
}
```

The daemon reads the file once, at start; a file it can't read is logged and treated as empty, so every provider is in `latest`. Change it through the console or the API rather than by hand while the daemon runs.

**In the console**, open **Gateway**. Each provider card shows how many of its models are served (`2 / 3 served`), a **Latest only** · **All** · **Off** switch and **Show models**, which lists every model with a **Latest** badge on the ones `latest` keeps and a switch to serve or hide it. Turning one model's switch adds or hides that one and leaves the mode; changing to another mode clears the provider's switched models, and pressing the mode it is already on does nothing. **Refresh models** asks every provider for its list again, **Reset all to Latest** and **Serve all models** set every provider at once, and **Preview /door/v1/models** shows the terminal's list as it stands. The page also sets the terminal's and Desktop's starting models and the reasoning defaults.

**Through the API**, on the control port with the management key or the console key ([keys](console-and-sessions.md#keys-and-the-control-plane)):

```bash
KEY=$(cat ~/.splice/state/mgmt-key)

# The overview: every provider's mode and models, served or not
curl -fsS -H "Authorization: Bearer $KEY" http://127.0.0.1:3096/api/gateway

# One provider
curl -fsS -X PATCH -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"provider": "codex", "mode": "latest", "enabled_ids": ["gpt-6.1"]}' \
  http://127.0.0.1:3096/api/gateway/models
```

`PATCH /api/gateway/models` takes one of these bodies:

| Body | What it sets |
| --- | --- |
| `{"provider": "<key>", "mode": "latest"}` (or `"all"` or `"none"`), optionally with `"enabled_ids": ["<model id>", …]` and `"disabled_ids": […]` | One provider: its mode and both lists, replacing what it had. |
| `{"providers": {"<key>": {"mode": "all"}, "<key>": {"mode": "latest", "disabled_ids": […]}}}` | Several providers; the rest keep theirs. |
| `{"preset": "all"}` or `{"preset": "latest"}`, optionally with `"provider_keys": ["<key>", …]` | Without `provider_keys`, every provider: `latest` empties the file, and `all` replaces it with `all` for each provider the door knows now (signed in, signed out and Desktop-only). With `provider_keys`, only those. `none` is not a preset. |

Both lists hold model IDs without a provider prefix, stored trimmed, without a window hint, de-duplicated and sorted. `enabled_ids` is kept only with `latest`, and `none` keeps neither. Setting a provider to `latest` with neither list removes its entry. A `custom` entry or request from splice 0.7.2 or older becomes `latest` with its models added, or `none` when its `enabled_ids` is empty; a `custom` request without `enabled_ids` answers 400. A provider key is taken as given, so a misspelled key sets nothing that is served. The answer is the overview below with `"applied": true` (200), or `{"error": "<reason>"}`: 400 for a body splice can't use (not a JSON object, no `provider`, `providers` or `preset`, an unknown mode, a list that isn't all strings), 401 without a key it accepts, 500 when the file can't be written (nothing changes), and 503 before the daemon's providers are up.

`GET /api/gateway` answers, with `Cache-Control: no-store`:

```json
{
  "door_url": "http://127.0.0.1:3096/door",
  "control_port": 3096,
  "total_discovered_models": 6,
  "total_served_models": 4,
  "terminal": { "lane": "door", "starting_model": "claude-opus-5-5", "starting_model_selector": "claude--claude-opus-5-5",
                "starting_model_label": "Claude Opus 5.5", "starting_from": "…", "door_available": true },
  "desktop": { "enabled": true, "mode": "app", "starting_model": "…", "seatd_installed": true, "restart_pending": false, "…": "…" },
  "defaults": { "effort": null, "reasoning_summary": "…", "show_reasoning": "…", "replay_reasoning": true, "mirror_reasoning": false, "…": "…" },
  "providers": [
    { "key": "codex", "label": "ChatGPT", "family": "openai", "auth_kind": "chatgpt-oauth",
      "account_status": "ready", "account_detail": "Ready", "desktop_only": false,
      "books_key": "codex",
      "health": { "localOriginErrors": 0, "providerErrors": 2, "provider_rate_limit_turns": 1, "cooldown_held_turns": 0 },
      "left_out_fields": [],
      "mode": "latest", "total_count": 3, "served_count": 2, "latest_ids": ["gpt-6.2", "gpt-6.2-codex"],
      "models": [
        { "id": "gpt-6.1", "label": "GPT-6.1", "selector": "claude-codex--gpt-6.1",
          "gateway_id": "claude-codex--gpt-6.1", "served": false, "is_latest": false, "context_window": 400000 }
      ] }
  ],
  "unbuilt_providers": [ { "key": "muse", "reason": "…" } ],
  "door_models_preview": [ { "id": "claude-codex--gpt-6.2", "display_name": "GPT-6.2", "description": "… · splice · codex" } ]
}
```

`account_status` is `ready`, `quota_full` (a plan window is full) or `needs_signin`; a signed-out provider is listed with no models, and its `account_detail` says why and what to do. `books_key` is the key its usage and logins are kept under (absent on a signed-out provider). `health` counts its gateway turns' errors since the daemon started, at the provider and inside splice, and the turns that met the provider's rate limit or that splice held while it cooled down, under the names an `/api/heads` entry uses (absent on a signed-out provider). `left_out_fields` lists each request field its turns ran without because splice does not know it, as `{ "field", "turns" }` (absent on a signed-out provider; see [Request fields splice does not know](configuration-reference.md#request-fields-splice-does-not-know)). `unbuilt_providers` names each provider `splice.toml` declares that the gateway could not start, with why. `splice status`, `splice doctor` and `splice usage --json` read this route. `is_latest` and `latest_ids` mark what `latest` would list, kept models included. `door_models_preview` is the terminal's `/door/v1/models` list. The starting models and reasoning defaults the page sets go through `PATCH /api/gateway/defaults`; see [Which models the gateway serves](configuration-reference.md#which-models-the-gateway-serves).

**When it takes effect.** A change is saved before it applies, and then reaches the next `GET /door/v1/models`, `splice claude` and team-server listing with no restart. splice also rewrites the model list in the configuration of each Claude Desktop that is on the door at once; Desktop reads it only at launch, so [quit and reopen Desktop](claude-desktop.md#quit-and-reopen-desktop-after-every-change) to see the new picker.

#### Upgrading: a shorter list

Before serving modes, every list showed every model each provider offered. With `latest` as the default, `/model`, Desktop's picker and `splice claude` now show one model per family, plus your slots, pins and declared models, so after upgrading you may not find an older version you used to pick. Nothing stops running: an older model you name still runs. To list it again, switch it on, or set its provider to `all`, on the Gateway page, or send `{"preset": "all"}` for the full lists you had before. A provider you add after that starts in `latest`.

### Model ids, suffixes and the context window

A model id is a selector: it chooses a row, and splice decides what reaches the provider. A trailing window hint, one bracketed number ending in `k` or `m` (`[1m]`, `[500k]`, any case), is stripped from the id before routing and before the request goes upstream, so `claude-codex--gpt-6.2-sol[1m]` and `claude-codex--gpt-6.2-sol` run the same model. Other brackets, such as `[preview]`, are part of the id. A `[1m]` in the id is the one hint Claude Code itself honours: it makes Claude Code hold a 1,000,000-token window for that session. Other hints only tell picker rows apart. Never spell a row past its real ceiling: `[1m]` on a 500k model lets Claude Code fill a context the provider refuses.

Claude Code decides when to compact from its own window and the token counts each reply reports. splice owns both:

- **The window Claude Code holds.** Every launch on the door sets `CLAUDE_CODE_MAX_CONTEXT_TOKENS` to one window for the terminal's sessions, sets `CLAUDE_CODE_AUTO_COMPACT_WINDOW` to the same value (at least 60,000) and sets `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=85`, so a window or percentage in your own settings never decides when a session compacts. The window is the starting model's context window, fixed the first time it is needed and saved as `window` in `claude-lane.json`; with no provider in the door it is 200,000.
- **The counts it sees.** On each reply splice scales the three input counts (uncached input, cache reads and cache writes) by the client window over the model's declared window, so a model with a 400k window reads as full when it is full, whatever window Claude Code holds. Output tokens are not scaled, and usage records keep the real counts. On ChatGPT rows with a calibrated compaction reserve, the scale aims Claude Code's compaction point at the model's window minus that reserve.

A model's declared window comes from, in order: its `context_window` on `[[providers.<key>.models]]`, then the provider's window rules and default, with a provider-level or head-level `context_window` overriding them. A provider with `served_window` reads it from the provider at daemon start. Window edits apply without a restart. See [Providers, models and prices](configuration-reference.md#providers-models-and-prices).

### Sign-in and speed commands

Plain `claude` on the door uses your usual `~/.claude` settings, MCP servers and history; splice does not set `CLAUDE_CONFIG_DIR`. It adds only its own `~/.claude/commands/login.md` if the file is absent and disables Claude Code's native `/login` and `/logout` for the door launch. Splice's `/login` opens the console's **Accounts** page in your browser, signed in, and its hook stops the turn before the model sees it. The hook also recognizes `/splice:login` when exposed. If you wrote your own `/login`, splice leaves it alone and `splice claude` reports the conflict; run `splice console` to reach Accounts.

Because the file lives in the usual Claude folder, an editor extension or another Claude Code not started by splice may offer the file alongside its native `/login` and resolve either entry to the file. Without the hook, the file gives you two commands: `splice console` for splice's accounts, and `claude auth login` for Claude Code's own Anthropic sign-in. `splice uninstall` removes splice's file, not yours.

| Hook or command | What to expect |
| --- | --- |
| `/fast [on\|off]` | On a door session that last ran a ChatGPT model, set Fast speed if the model offers it. Before a ChatGPT turn, or on another provider, leave Claude Code's own `/fast` alone. |
| `/ultrafast [on\|off]` | Set Ultrafast on a ChatGPT model that offers it. Before any model has run, the hook checks the pinned model of the first active ChatGPT provider. If the model doesn't offer the tier, speed stays unchanged. |
| Session start | The startup hook tells splice where the session started, so it can bind the session to a team using the working directory. |

Speed controls are per session: the bare command toggles that speed, `on` selects it, and `off` returns to Standard. The door stages the speed hook when a ChatGPT OAuth provider is in the lineup. A change is made by the hook rather than sent as a model prompt.

## Run Claude Code beside your usual launch

```bash
splice launch claude
```

`splice setup` and `splice setup --update` can link the optional `claude-splice` shortcut. Both forms go straight to the gateway regardless of plain `claude`'s lane, passing remaining arguments to Claude Code. Without a profile they use your usual Claude folder without installing anything in it. Sign-in hooks ride the launch's `--settings` overlay; without splice's `commands/login.md` already present, the unprofiled side-by-side launch leaves Claude Code's own `/login` available. Use `splice login` or `splice console` for splice's logins. For the graphical app, use [Claude (Splice)](claude-desktop.md).

The installed `splice` command is a link to the launch shim, which hands every `splice ...` command to splice's CLI program. `splice launch claude [args...]` therefore goes to the CLI's seat launcher: it reads the options below, and every word it does not know goes to Claude Code. The launcher checks for `seatd` and starts a seat by default. Without it, plain launches run directly; inside tmux the console can still drive the pane. Seat options need `splice setup --update`. The optional `claude-splice [args...]` command skips the CLI program: the shim starts Claude Code on the door itself, with no seat and no availability check, and every argument except one `--profile <name>` goes to Claude Code. `splice launch` alone prints the usage and exits 2.

### Seat and availability options

`splice launch claude` takes these options before `--`:

| Option | What it does |
| --- | --- |
| `--name <seat>` | Name the `seatd` seat (letters, digits, `.`, `_`, `-`, up to 64 characters). Without it the seat is named after the working directory plus six random hex characters. |
| `--cwd <dir>`, `--work-dir <dir>` | Start in that directory instead of the current one. |
| `--model <model>` | The starting selector, passed to Claude Code. |
| `--profile <name>` | A [filtered launch profile](#filtered-launch-profiles); an unknown name exits 1. |
| `--detach` | Start the seat in the background and print `seat=<name> peer=<name>(attached\|attaching\|unavailable) workDir=<dir> [model=…] [pid=…] [brief=…]`. |
| `--brief <text>` | An opening prompt. From a peer-bound session it is sent as a [peer message](peers-and-harnesses.md#named-peers) once the new session attaches. |
| `--json` | With `--detach` only: print the launch as one JSON object (`ok`, `seat`, `peer`, `peerAttached`, `workDir`, `model`, `profile`, `pid`, brief fields). |
| `--direct` | Run Claude Code directly, without a seat. Cannot be combined with `--name`, `--detach`, `--brief` or `--json`. |
| `--fail-if-exhausted` | Refuse the launch when the availability check below warns. |

Before it starts anything, the seat launcher reads [live account availability](providers-and-accounts.md#live-account-availability) from the daemon. It checks the `--model` you named, or with none, the door's starting model. When that model is held or its provider is exhausted, it prints one line to stderr and suggests a model that is ready:

```text
splice launch: warning: model 'claude-opus-5-5' (anthropic) is currently exhausted: 0 of 2 logins open · 7d at 100%, resets Dec 1, 9:00 AM CST; available: claude-codex--gpt-6.2-sol; try --model claude-codex--gpt-6.2-sol
```

With no model to check, it warns only when every provider is unavailable. Without `--fail-if-exhausted` the launch goes ahead, and a `--detach --json` launch adds `availabilityWarning` and `availableModels` to its JSON. With `--fail-if-exhausted` the launch exits 1 before any seat or process starts; with `--detach --json` it prints `{"ok":false,"error":"<warning>","availabilityWarning":"<warning>","availableModels":[...]}`. A daemon that doesn't answer within 1.5 seconds skips the check. An option given twice, a missing value or `--json` without `--detach` exits 2. Without `seatd` installed, a plain launch runs Claude Code directly with a notice, and a launch that needs a seat exits 1.

To check without launching, ask `splice accounts`:

```bash
splice accounts --available                         # what can serve right now
splice accounts --available --json | jq -r '.available_models[]'
```

### Filtered launch profiles

Use a profile to start Claude Code with a filtered copy of your settings and tools rather than all your usual customizations. Put a table like this in `splice.toml` and restart splice so it reads the profile:

```toml
[launch.profiles.work]
keep_hooks = "own"
drop_hooks = ["SessionStart", "notify.sh"]
drop_blocks = ["team-notes"]
drop_names = ["team-", "old"]
```

```bash
splice restart
splice launch claude --profile work
```

| Key | Default | What it controls |
| --- | --- | --- |
| `dir` | `~/.splice/launch-profiles/<name>` | Destination Claude folder. An explicit path must be absolute after expanding `~/`; it cannot be the same as, contain, or live inside the usual Claude or Gemini directory, or resolve to another profile's folder. |
| `claude_json` | Shell's `$CLAUDE_CONFIG_DIR/.claude.json` if eligible; otherwise `~/.claude.json` | Read-only source for the profile's `.claude.json` state, including MCP servers and project metadata. See the [configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-remote-commands) for allowed paths. |
| `keep_hooks` | `"own"` | `"own"` keeps your settings hooks, `"all"` also permits kept plugins' hooks, and `"none"` keeps neither. |
| `drop_hooks` | `[]` | Exact hook event names, or substrings in hook commands. |
| `keep_plugins` | `[]` | Keep installed plugins by name or `name@marketplace`. |
| `drop_blocks` | `[]` | Remove named blocks from the copied `CLAUDE.md`; see marker syntax below. |
| `drop_names` | `[]` | Omit skills, agents and commands whose names start with one of these prefixes. |

Put each `drop_blocks` marker on its own line. For `drop_blocks = ["team-notes"]`, use `<!-- team-notes -->`, `<!-- BEGIN team-notes -->`, or `# BEGIN team-notes` to open a block, and `<!-- /team-notes -->`, `<!-- END team-notes -->`, or `# END team-notes` to close it. XML blocks can open with attributes, such as `<team-notes audience="internal">`, and close only with `</team-notes>`. Matching XML tags can nest; a self-closing tag such as `<team-notes />` removes only its line. Splice keeps an unclosed block and reports it at launch.

Splice removes one `--profile <name>` or `--profile=<name>` before handing arguments to Claude Code; a `--` ends splice option parsing. A missing name, duplicate flag or unknown profile is an error. Before each launch, splice rebuilds its owned profile folder and sets `CLAUDE_CONFIG_DIR` to that folder for the child process. The source override applies only to `.claude.json`: settings and tools still come from `~/.claude`, and the project and session folders still link there so resume works. Splice strips Claude login and model-picker state and rebuilds MCP configuration from the selected source and its registry. It does not rewrite the source or take over a nonempty folder that it doesn't own.

## Clear old commands

Heads are no longer supported: type `claude` and choose a model with `/model`, for example `/model claude-codex--gpt-6.2-sol`, and every provider you connected is there. A command an earlier release linked, such as `claudex`, `claude-grok`, `claude-kimi` or `claude-muse`, is an old command. Splice makes no new one, and the `claude` lane has no head to switch to. Existing selectors keep working. These commands clear the old ones and check the machine:

| Command | Effect |
| --- | --- |
| `splice claude retire <command-or-key>...` | Move the named old commands' splice-owned links and settings into a dated backup. |
| `splice claude retire --all` | Clear every old command; upgrades do not clear them for you. |
| `splice claude restore <command-or-key>...` or `splice claude restore --all` | Restore from the latest matching backup, preserving backed-up files byte for byte. |
| `splice claude check [--json]` | Check the resulting launch paths and picker; neither form changes settings. |

Clearing an old command leaves its provider's `splice.toml` entry and credentials in place, so its models stay on the gateway. If you clear the command plain `claude` used, splice puts new `claude` sessions on the gateway.

## Use one machine's door from another

Share mode is removed: a machine no longer opens its door to other machines without a key. To use one machine's
logins from another of yours, turn on its [team server listener](team-server-mode.md) and make that machine a
[device key](team-server-mode.md#a-key-for-your-own-other-machine); the other side is [the laptop side](team-server-mode.md#the-laptop-side).

A machine still on an older build that shares its door answers at port 3097, and this one can still link it:

```bash
splice remote add http://devbox.lan:3097 --as claude-remote
claude-remote
```

That links `claude-remote` on the second machine to the first machine's door with one URL in `[remote.claude-remote]` in the second machine's `splice.toml`. It saves no login, key, token or model list; a launch fetches the current picker rows from the sharing machine. Each turn uses the first machine's credentials; `/model` lists its models and `/login` says where to sign in. Pick a free name with `--as`. Plain `claude` stays personal unless already wrapped. `claude-splice` is reserved for the local launcher. A remote command is for the terminal; for Claude Desktop, see [below](#claude-splice-on-another-machines-door). `splice remote` lists links and whether their machines answer; `splice remote remove <command>` removes one. An unreachable machine is reported before Claude Code starts. `splice remote set <command> --window <tokens>` pins the context window that command's sessions hold on this machine, and `--window server` gives the choice back to the serving machine; `splice remote refresh <server>` is for [a team server](team-server-mode.md).

Once that machine is upgraded, port 3097 no longer answers there.

An older sharing machine shares its door as a whole. `splice remote add` refuses LAN addresses that name a single provider command or ask for a particular login or model list. An older `[remote.<command>]` entry for a per-command share still loads, but its launch tells you to re-add the server's door address. This is separate from [a keyed team server](team-server-mode.md).

### Claude (Splice) on another machine's door

The isolated **Claude (Splice)** Desktop profile can use the door of a machine on an older build that still shares.
Your regular Claude Desktop stays on claude.ai:

```bash
splice desktop on --door devbox.lan       # or http://devbox.lan:3097, or http://devbox.lan:3097/door
splice desktop                            # Desktop: on: Claude (Splice) gateway mode on devbox's door at …
splice desktop on                         # back on this machine's own door
```

The address is read as `splice remote add` reads one. splice first asks that machine for its door (`GET /door/launch`) and its models. A machine that can't be reached, refuses, or has no door is named with the reason, and nothing changes. `--replace-default` is refused with `--door`.

Claude Desktop accepts a plain-http gateway only on loopback, so Claude (Splice) points at this machine's relay, `http://127.0.0.1:<control_port>/remote-door`. The relay checks Desktop's key as the door does, then sends each request on to the other machine's door with the bearer `splice-lan`, so the desktop key never leaves this machine. Code-tab launches on the relay get the key too, and nothing that names the other machine does. The other door's models are written into the profile when you run `on`. Discovery stays on, so Desktop follows that door at each launch. `<state>/desktop.json` records the door as `remote_door`, and `splice desktop`, `splice desktop --json` and `splice doctor` name the machine. `splice desktop off` forgets it. See [door-network, decision 6](../specs/door-network.md#6-claude-splice-on-another-machines-door-desktop-remote-door).

The first sharing build (October 22–24) wrote imported commands as local heads. Splice switches off these entries and names each one. Use `splice remote add` with the serving machine's door address to replace an old head with a remote door entry of the same name and remove its old key from `keys.toml`. If you imported more than one name, repeat with `--as <command>` for each name.

## What the launcher does

The installed command links invoke [`splice-launch`](../../app/src/main/dist/bin/splice-launch), the shared shell shim. It reads the invoked name, starts the daemon if needed, asks the loopback control plane for a launch recipe, and executes the real Claude Code with that recipe. A gateway launch uses `ANTHROPIC_BASE_URL`, `ANTHROPIC_AUTH_TOKEN` and `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, not a `CLAUDE_CODE_USE_*` provider switch. Splice applies the client timeouts and the context window (see [Model ids, suffixes and the context window](#model-ids-suffixes-and-the-context-window)), and preserves your `NO_PROXY` entries while adding the door's host. Non-secret settings also ride the per-launch overlay, so a stale provider switch, credential, tier or window in the regular settings environment can't redirect the launch. An explicit `--model` and a caller-supplied `statusLine` are kept. The key is never in the overlay.

The shim carries your shell's `ANTHROPIC_CUSTOM_HEADERS` to the client, replacing only splice's own launch headers with fresh values; it doesn't send your shell headers with the recipe request. The daemon, not the wrapper, talks to the provider.

## Related pages

- [Getting started](getting-started.md#launch)
- [Providers and accounts](providers-and-accounts.md)
- [Claude Desktop and Antigravity](claude-desktop.md)
- [Configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-remote-commands)
- [CLI and control plane API reference](cli-reference.md#accounts-launchers-and-remote-commands)
- [Peers and harnesses](peers-and-harnesses.md): seats and peer messages
- [Team server mode](team-server-mode.md): a keyed door for other people and your own other machines
- [Interpretability and observability](interpretability-and-observability.md): perf rows, traces and `splice doctor`
- [Disk and privacy](disk-and-privacy.md#what-splice-keeps-on-your-disk)
