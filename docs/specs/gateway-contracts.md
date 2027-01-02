# Splice integration contracts

Paths are repository-relative. The following contracts are scoped to the interfaces they describe. Keep behavior and byte-exact compatibility, not historical implementation details.

## Startup with unavailable parts (0.8.0)

- The boot reader leaves out the smallest independently usable part: a setting, prompt, provider, head,
  listener, profile, project, capability or mod. It never writes the file. An unreadable file, unconfined
  error, invalid control port or state directory, or incompatible inherited sockets stops boot (78).
- Never run an invalid listener, bypass a failed certificate or pin, route a disabled default to another
  provider, or treat an unavailable provider as permanently removed.
- `check-config` reports findings with exit 3, including `splice: off:` lines. `check-boot` and `listeners`
  allow those parts to stay off. `GET /health` adds `switchedOff` and `switchedOffWarning` only when needed.
  `GET /api/gateway` lists `switched_off`. Off parts do not count as failed heads.
- A restart asks before newly disabling a part. Without a terminal it exits 4 and names
  `--leave-out-broken`. The API returns 422 with `would_switch_off` and the matching `leave_out` parameters.
  No consent applies to a part not listed.

## External contracts (must not change)

- State FILENAMES are byte-identical: `<state>/codex-usage.json`,
  `<state>/codex-ratelimit.json`, `<root>/claudex-compact-stats.jsonl`. The state ROOT is not a
  frozen contract any more — V4-177 moved it to `~/.splice/state` and adopts a pre-0.4
  `~/.claude-codex/state` in place when that is the only one on the box. Resolve it through
  `StatePaths`, never by spelling either root (ast-grep wall: kt-state-paths-single-source).
- Head CONFIG dirs keep their names, and are a different contract from the state root even where
  they collide: `~/.claude-<headKey>` — `~/.claude-codex`, `~/.claude-splice`.
- Ports: claudex 3099, control 3096. `/health` keeps `version`.
- Discovery prefix `claude-codex--`; the pinned model is excluded from
  `/v1/models` (it rides `ANTHROPIC_CUSTOM_MODEL_OPTION`).
- Effort precedence (v27): explicit body effort field, then the Claude
  `/effort` picker (`thinking.budget_tokens`), then config/env fallback, then
  `high`. Compact turns inherit the session's own model AND effort (a mismatch on
  either invalidates the prompt cache and re-reads the whole transcript cold), and
  are built EXACTLY like a turn — same tools, same code-mode declaration and
  guidance.
- Mirror wire format: `\n[reasoning summary]\n<text>\n` (`mirrorWireText`).
- Legacy reasoning replay envelope (`ReasoningReplay` in
  `core/src/main/kotlin/splice/core/reasoning/Replay.kt`): accept
  `redacted_thinking` blocks tagged `splice-reasoning` v1; encode/decode stay
  paired (a tag/version bump strands in-flight transcripts). New Responses
  turns retain encrypted reasoning in ordered server-owned history and emit
  only readable reasoning, so replay does not create empty client Thinking rows.
- `prompt_cache_key`: `splice-<sha256(first user message)[:32]>`, stable per
  conversation. Changing the derivation cold-starts every live session's cache.

## Management API

Kotlin owns the control server, SSE and mirror. The migration oracle’s byte-exact fixtures pin the wire.

There is NO `/mgmt` API any more. The Node proxies served `GET /mgmt/status`, `/mgmt/config` (and
`PATCH`), `/mgmt/usage`, `/mgmt/compact`, `/mgmt/auth` (and `POST /mgmt/auth/refresh`), `/mgmt/logs` and
`/mgmt/models` on every head; the Kotlin daemon registers none of them, so nothing answers them, and a tool or
doctor check built on one fails. What they showed is the control plane's `/api/*` (next section), which reads the
one JVM's state in process: `/api/status` and `/api/heads`, `/api/config`, `/api/usage`, `/api/compact`,
`/api/auth` and `POST /api/auth/{head}/refresh`, `/api/logs` and `/api/logs/{head}?tail=N`, `/api/models`.

A head is a loopback listener per `[heads.<key>]` and serves five routes (`features/turns/.../head/HeadEngine.kt`,
`routes`; the doors are `Door` in `ClientAuth.kt`):

| route | who may call | purpose |
|---|---|---|
| GET /health | anyone (open probe) | version and the head's state |
| GET /v1/models | a caller who may run inference here | the head's model list |
| GET /wire | the management key alone | the operator's view of what the head sent upstream; 404 naming the knob while capture is off |
| POST /v1/messages | a caller, plus a credential to forward on a head that only forwards | a turn |
| POST /v1/messages/count_tokens | a caller | a local token estimate |

Config layering, lowest to highest (`core/.../config/ConfigService.kt`, `buildSnapshot`): defaults ←
`[defaults]` and `[daemon]` TOML ← state/config.json ← env (each knob's own names) ← runtime PATCH ←
`[heads.<key>.overrides]` TOML, which `getConfig(headKey)` folds in for that head. The per-head layer is the
MOST specific and beats every shared layer, a runtime PATCH included: a console PATCH answers `applied` and moves
the global `effective` view while a head whose overrides set the same key keeps its own value. A knob only the
daemon-wide value reaches ignores a per-head value, and a global PATCH rejects a head-only knob. A PATCH beats
every shared layer until restart, persists best-effort to state/config.json (the answer says `persisted`, or
`not_persisted` with why), and that copy sits below env at the next boot. `PATCH /api/config?head=<key>` writes
that head's overrides into splice.toml instead.

Which keys need a restart is NOT a hand list here — a hand list is wrong the day a knob is added,
and this one had been wrong for a long time (V4-109: it named four, while nearly every knob is
snapshotted at `Daemon.start` and only the hot few apply live). Ask the machine instead:
`restartRequiredKnobKeys` in `core/.../config/KnobKind.kt`, derived from the `Knob` enum's
own flag. On the wire each knob in `GET /api/config`'s `knobs` carries `disposition` (`restart` or
`live`), and a PATCH answers `restart_required` with the applied keys that wait for a restart.
Everything else hot-applies on the next request.

All heads share ONE `ConfigService` (one JVM — unlike the Node lineage's
process-per-head), so a knob read via `getConfig()` governs EVERY head. Anything
that belongs to a single upstream account — `maxInflight`, `maxQueued`, the
timeouts — must be read via `getConfig(headKey)` and set under
`[heads.<key>.overrides]`. NB `ConfigService(headOverrides = …)` is NOT that: it
is the flat GLOBAL layer sourced from the topology file. The per-head map is
`perHeadOverrides`.

Standing system prompts are NOT knobs; they are three topology LAYERS, applied in this order:
head (`[heads.<key>]` system_prompt / system_prompt_file / system_prompt_mode), project
(`[projects."<root>"]`, same keys, a relative file resolves against the root) and project-head
(`[projects."<root>".heads.<key>]`). The project is the deepest configured root containing the
session's cwd (`SessionProject`). Appends stack as trailing blocks; a replace drops the client's
field and every earlier layer. No projects table = V4-36's bytes. Resolver:
`core/.../prompt/SystemPromptLayers.kt`; applied in `TurnPrompts.applySystemPrompt`.

## How splice is used: `claude` on the door (door-default, Nov 17, 2026)

splice is used through its **door** (docs/specs/door-default.md): the terminal's plain `claude`, launched through
splice, talks to `/door` on the control port with a terminal key of its own (`TerminalCaller`), and Claude Desktop's
Code tab talks to the same door with Desktop's key (`DesktopCaller`); `/desktop`, the path before 0.6.4, still answers.
Each caller starts on a model of its own: the terminal's `claude` on the lane's (`ClaudeLane.starting`), Claude Desktop
on the one `splice desktop on --model` names, which its picker lists first (`DesktopSwitch`). The model a turn names
picks the head
(`DoorRouting`); `/model` lists the gateway's models (`GET /door/v1/models`). A launch on the door starts Claude
Code in its gateway mode (`ANTHROPIC_BASE_URL` at the Splice gateway, the terminal key as `ANTHROPIC_AUTH_TOKEN`,
`CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, `CLAUDE_CODE_GATEWAY_HINT_HEADERS=1`, no `CLAUDE_CODE_USE_*` switch),
sets `ANTHROPIC_MODEL` and
`DISABLE_LOGIN_COMMAND`/`DISABLE_LOGOUT_COMMAND`, sets the client's timers, windows and `NO_PROXY` as a head's launch
does (`LaunchClientTimers`, `LaunchModelEnvironment`, `LaunchAmbient`), lays a `--settings` overlay carrying the hook
that answers `/login`, no model list, and in its `env` every non-secret value of the launch with each provider switch
`0` and every other credential, tier and model option empty (so a settings file cannot outrank them; the key never
goes in it), and sets no `CLAUDE_CONFIG_DIR`. The one file it lays in `~/.claude` is its bare `/login`,
`commands/login.md` (`DoorLogin`), which opens the accounts page
through `splice console`: laid where it is missing, never over a `/login` the person wrote, and taken out by
`splice claude head` and `splice uninstall`.

- **Custom heads are deprecated and will be removed in a coming release** (head-catalog, Nov 19, 2026). A custom head
  is a head's own command (`claudex`, `claude-grok`, `claude` on its head, every command `splice add` links) and its
  own Claude folder; `claude` through the Splice gateway, with `/model <selector>`, replaces them, and every model name
  of today keeps working. In this release they still launch: every head's command starts Claude Code through the Splice
  gateway in gateway mode, as `claude` does, but a head that forwards the person's own Claude login. Each head launch's
  warning carries one line built by `HeadsDeprecated` (`features/launch/.../recipe/ClaudeDoor.kt`): the coming
  removal and what to type; `claude` on the gateway carries none. `splice claude retire <command|key>... | --all`
  moves a head's command link and splice's settings in its folder into a dated backup, `splice claude restore` puts
  them back byte for byte, and `splice claude check [--json]` says whether one way and one list hold. Retiring is the
  person's act: an upgrade retires nothing.
- **One list.** Every session's `/model` is the Splice gateway's `/v1/models` answer (`GatewayModels`, from
  `DesktopLineup.picker`), which Claude Code discovers in gateway mode. No launch carries a model list of splice's:
  no `modelPicker`, `availableModels`, `enforceAvailableModels`, `modelOverrides`, `additionalModelOptionsCache` or
  tier variables, in the `--settings` overlay, the environment, or any Claude folder splice writes. A door launch's
  overlay names the tier variables empty, which clears a list a settings file lays and lays none.
- **The lane** is in `claude-lane.json` in the state folder (`ClaudeLaneRecords`): the one chosen with `splice claude
  door` or `head`, or with none chosen, the head while `splice.toml` has a head whose command is `claude` (or a
  `[remote.claude]`), and the door otherwise. `splice setup` links `claude` on the door and adds no head keyed
  `claude`.
- **Isolation holds.** The terminal key and Desktop's key are separate files; `splice desktop off` and
  `rotate-key` never touch the terminal's, and `splice claude head` replaces it.

## Clients that speak OpenAI Responses (Codex, the ChatGPT app)

The gateway answers a client that speaks OpenAI Responses on two routes under `/gateway` on the control port, behind
the keys the door holds (`ResponsesDoor`): the terminal's, Claude Desktop's, and the ChatGPT app's own
(`<state>/chatgpt-key`, `ChatGptCaller`), which `splice launch chatgpt-desktop` gives the app through the key command
its `config.toml` names. The app's key opens these two routes only: the routes Claude Code speaks refuse it by name
(`DoorCaller.notOverMessages`). It is never shut, so the app does not wait on Claude Desktop's switch. A key the
gateway does not hold is a 401 in OpenAI's error shape, which Codex answers by asking its key command again; every
other refusal is in that shape too.

- `POST /gateway/v1/responses` is a **relay**, not a translation. The model a request names picks the provider as it
  does for every caller (`DesktopLineup.find`: a selector, a readable name, or the id the provider runs the model as).
  For a provider that says how (`Provider.responsesRelay`), the request goes on as the client sent it with `model`
  rewritten to the provider's id, and the answer is the upstream's stream byte for byte (`ResponsesRelayTurns`,
  `ResponsesStreamPipe`). Splice writes no event of its own: a stream that breaks ends where it broke. Do not add an
  event to this stream.
- A provider relays only by saying so. The ChatGPT sign-in and the OpenAI-compatible API provider
  (`OpenAiResponsesProvider`) do. xAI and Muse speak Responses but route each conversation by a header of their own,
  which the relay does not apply, so their models are refused by name and left out of the list.
- A request that asks for no stream (`stream` false or absent) is answered with the upstream's whole response as
  JSON. The upstream's content type says which it sent: a JSON body goes on as `application/json`, and its `status`
  and `usage` are read once its last byte has passed (`ResponsesRelay.answered`). The ChatGPT backend takes streamed
  requests only, and its refusal of any other comes back as it sent it.
- A refusal of the upstream's own comes back with the upstream's status, its error body and the wait its
  `Retry-After` named (`RelayAnswers`), since a Responses client branches on the status and the `code`. Two are not
  passed on: a 401 and a 403 are about the login Splice holds, and a client told 401 would ask for its own key again.
  Those, and every refusal Splice makes itself, carry the status and words every client of Splice gets. The
  upstream's other reply headers do not come back with a refusal.
- A request that names its weights (`X-Torad-Requested-Model-SHA256`) is a 400 and nothing is sent, on every
  provider: a relayed answer goes on unread, so nothing could prove the weights.
- The request is sent by the sender every turn of the provider uses (`UpstreamClient.post`), on a login Splice holds,
  after it takes a place in the provider's inflight gate, the spend budget's answer and a pooled login for its
  conversation (`prompt_cache_key`). It leaves a Requests row, the hour's rollup and the day's spend from the tokens
  the stream's last event reports (`RelayBooks`), and the plan windows its reply headers carry.
- Which of the client's headers go upstream and which reply headers come back is the provider's to say
  (`ResponsesRelay.carries`, `returns`). Only the ChatGPT provider hands any on (`CodexResponsesRelay`): the
  `x-codex-*` family and the session, thread and request ids up; the `x-codex-*` family, `openai-model`,
  `x-reasoning-included` and `x-request-id` back. `x-models-etag` is not handed back: it names the backend's list,
  not the gateway's.
- A model whose provider does not speak Responses, and a name no provider serves, are each refused by name with
  nothing sent. No setting maps one model name onto another (`[door.selector_aliases]` maps an old selector prefix to
  a provider). One request is answered under a name nobody serves: the one Codex titles a thread with, which it
  makes for a small model it names itself (`turn_trigger: "thread_title"` in `x-codex-turn-metadata`, the header or
  its copy in the body's `client_metadata`). Where a provider serves that model it runs there. Where none does, the
  model the thread is using answers (`ThreadTitles`): the one the same installation asked for in the turn that began
  beside the title, which the gateway waits up to 5 s for since a title can arrive ahead of its thread's first turn;
  else the one that installation asked for last; else the first model the caller is listed. The request is otherwise
  sent as it came. Every other request for a name nobody serves is refused by name.
- A relayed request has no hold, no move to another login after a refusal, no continuation and no limit on the wait
  for its first output. The client retries. A client that hangs up ends the send, which gives the place in the gate
  back; one that hangs up after the response's last event was answered, and is recorded so.

`GET /gateway/v1/models` serves the door's list. With `client_version`, which Codex sends, it answers in Codex's
list shape, `{"models":[…]}` (`CodexModelList`), a projection of the same catalog (`DoorCatalog`):

- Only models the Responses route serves are listed, each under the one canonical id every list gives it.
- Codex drops a list whole when one entry lacks a required field or carries a value it does not know in a field of
  fixed values, and then shows only the models it ships, with no error. Every entry therefore carries all eleven
  required fields (`slug`, `display_name`, `supported_reasoning_levels`, `shell_type`, `visibility`,
  `supported_in_api`, `priority`, `support_verbosity`, `truncation_policy`, `experimental_supported_tools`,
  `base_instructions`).
- A provider whose own list is in this shape (the ChatGPT backend) has its row passed on, with its instructions; only
  the id, the name, the order and the visibility are the gateway's. Fill only what a row lacks.
- Splice asks the ChatGPT backend for its list as a client newer than any, so a row can carry what an installed
  Codex does not take. A passed row therefore loses the values that cost Codex 0.180.0 the list (`CodexRowValues`):
  an unknown value in `shell_type`, `default_reasoning_summary`, `default_verbosity`, `apply_patch_tool_type`,
  `web_search_tool_type` or `truncation_policy.mode`, an unreadable entry of `input_modalities` or `service_tiers`,
  and a required field of the wrong type. A reasoning level gets a description where it has none. The table is what
  0.180.0 answered to a list with one field changed at a time; add a value when Codex starts taking it.
- A reasoning level Codex has no name for is kept: 0.180.0 takes any level name, and the provider that listed it
  runs it.
- Codex merges a served list into the list it ships, by id. Each model it ships is therefore listed with
  `visibility: "hide"`: as the model's own entry where a provider serves it under another id, bare otherwise. The
  shipped ids are a snapshot (`CODEX_SHIPPED_SLUGS`, from `codex debug models` of 0.180.0); update it when Codex ships a
  model no signed-in ChatGPT login lists.

## Clients that speak OpenAI Chat Completions (OpenCode, Pi, OpenAI SDKs)

`POST /gateway/v1/chat/completions` on the control port, behind the same two keys as the door (`ChatCompletionsDoor`,
`GatewayKeys`). The ChatGPT app's key opens the Responses route alone and is refused here with a 403, as the routes
Claude Code speaks refuse it. Unlike the Responses route above it is a **translation, not a relay**:

- The request is read as the Messages request it asks for (`CompletionRequest`, `ChatMessages`) and takes the way every
  turn of the gateway takes (`DesktopDoor.turn`): the model it names picks the provider, whatever API that provider
  speaks, and the turn runs with its admission, logins, holds, modes and the tools Splice answers inside a turn. Do
  not give this route a sender of its own: a client of OpenAI's shapes must get what every other caller gets.
- The answer is said back in Chat Completions as the turn writes it (`ChatReplyCall`, `ChatReplyContent`): the call
  the turn answers into is the client's call with one difference, that every answer made into it, a stream, a whole
  message or an error with its status, is rewritten on its way out (`ChatChunks`, `ChatCompletion`, `ChatErrors`).
  The turn knows nothing of this client's language, so every refusal it can make reaches the client in OpenAI's shape.
- A chunk is written when its event is. A ping of the turn's is an SSE comment line. A stream ends on `finish_reason`,
  the usage chunk where `stream_options.include_usage` asked for one, and `data: [DONE]`, only after the turn's own
  clean stop: an answer that broke says no `finish_reason` and no `[DONE]`, and an error is one `data: {"error":…}`
  event with nothing after it. Never invent an ending here.
- `system` and `developer` messages are the system prompt. A `tool` message is the tool result of the call its
  `tool_call_id` names. An assistant's `tool_calls` are tool uses, with arguments that are not a JSON object carried
  under one `arguments` key so a replayed conversation still runs. Neighbouring messages of one role are one message.
- What a Messages request cannot carry is refused by name with a 400 (`n` above 1, a tool that is not a function, a
  content part that is neither text nor an image, a `json_object` format); sampling hints and bookkeeping fields no
  turn reads are left out.
- Thinking is `reasoning_content`. `prompt_tokens` is the input, cache reads and cache writes together, and
  `prompt_tokens_details.cached_tokens` the cache reads.
- The session is the first of the `x-session-id`, `session-id`, `session_id` and `x-session-affinity` headers, else
  `prompt_cache_key`; it rides to the turn as `metadata.user_id`.
- While a daemon is stopping, a Claude Code caller's connection is dropped so it sends the turn again; a call through
  this route is answered the stopping refusal as a 529 in OpenAI's shape, which OpenAI's SDKs retry.

`GET /gateway/v1/models` without `client_version` and without Anthropic's version header is an OpenAI client's: it is
admitted and refused as these routes are and given the gateway's one list, whose page both APIs' clients read
(`ModelListWire`).

## Control plane

The control plane is centralized. `spliced` (`ControlServer.kt`, loopback
`:3096`, `controlPort`) hosts a bearer-guarded `/api/*` that AGGREGATES every head
(same mgmt-key). The console returned on Oct 10, 2026 and is served only by this
central control plane through `ConsoleMount`; heads have no `/dashboard`.
Console assets use the same authenticated `/api/*` surface. Every head runs inside the
daemon's one JVM, so the control plane reads head state, config and file-based truth
(auth, usage, compact) in process, and a DOWN head is still visible. The table lists the
routes the old aggregate served; the full set is whatever the mounts under
`app/src/main/kotlin/splice/app/control/mount/` register.

| route | purpose |
|---|---|
| GET /api/heads · POST /api/heads/:head/{start,stop,restart} | live status + full lifecycle |
| GET \| PATCH /api/config | effective + layers; PATCH goes to the one `ConfigService` (`?head=<key>` writes that head's overrides) |
| GET /api/usage | per-head 5h usage + soft-warn (ok/warn/critical) |
| GET /api/auth · POST /api/auth/:head/{refresh,login} | per-head auth; codex browser login |
| GET /api/compact · GET /api/logs/:head | compact stats, per-head log tail |

- **Signed Project inbox.** The bridge uses the management key for `POST /api/desktop/project-inbox`
  and `GET /api/desktop/project-inbox/{id}`. Each POST carries string fields `action` (send, hurry, cancel),
  `space` (Project ID), `target` (full local session ID), `session` (CLI ID), `id`, `text` and `signature`.
  Sign the UTF-8 bytes of `JSON.stringify(["splice-project/v1",action,space,target,session,id,text])` with
  the bridge's pinned Ed25519 key; encode the signature in standard base64. Keep all original values,
  including whitespace, when signing another action. A replay returns the receipt; changed content under
  the same ID gives 409. Cancel before send also reserves the ID. Hurry moves queued input ahead of ordinary
  messages, in hurry order. Neither action changes an already claimed message.
  `queued` means saved, not entered. The existing session hook receives an attempt-specific ID and exact
  user text only while polling the matching Project session. The poll names its turn; the Linux loopback
  connection must belong to the live CLI registered in that chat's own folder. A shared hook key is not
  enough. `taken` means handed to this path. A confirmed miss returns to the queue for a different turn. No receipt after 30 seconds or an uncertain submit gives `unknown`, never an
  automatic resend. A late `entered` can settle it. Only pending records contain signed words, under
  owner-only `project-inbox` state. Terminal `entered` and `cancelled` receipts keep a digest, not the text.
  GET explains blocked queued messages with `reason`: `session_changed`, `archived`, `gone`, `unavailable`
  or `signing_key_changed`. The original binding never changes silently. Only after confirmed cancellation
  can the bridge sign a fresh ID for a different CLI. This is separate from active-only
  `/api/desktop/steer` and from peer messages.
- **Steering a live gateway exchange.** Send `POST /api/desktop/steer` with `target`, `session`, `id`,
  `text`, `priority`, `signature` and `gatewaySignature`. Sign the exact UTF-8 JSON arrays
  `["splice-cowork/v1",target,id,text]` and `["splice-cowork/v2",target,session,id,text,priority]`
  with the pinned Ed25519 key and encode both signatures in standard base64. Preserve whitespace.
  `next` waits for the prompt boundary. `now` promotes that ID and can interrupt the blocking prompt.
  `withdraw` cancels only input still pending before the provider claims it. Read `GET /api/desktop/steer/{id}`.
  A `gateway: true` claim stays with the provider. Only `entered` confirms delivery. Reconcile pending
  or uncertain writes by ID without submitting to another route. Multiple active owners return HTTP 409
  with `status: "ambiguous"` and `gateway: true`. No message is claimed. Keep the signed input pending
  until ownership resolves. No native poll may receive that input or a Stop during ambiguity.
  A v1 signature alone covers the native route. If even one gateway owns
  that session, v1 cannot select it. Retry the same ID when native delivery
  is available or supply the correctly bound gateway signature. An ID
  conflict is a separate 409 error. Consult the original receipt before a
  separate send. A restart never converts a conflict into a window paste.
  While Gemini waits for a Desktop tool, its gateway turn still owns input. The reader picks up the
  correction immediately on Send now. The original tool still belongs to Desktop. Its matching
  callback carries the answer back to Desktop. A partial callback cannot release the turn or replay
  the tool. A fresh turn-specific signature can interrupt a correction while the tool is still open.
  Session-only signatures stay bound to the original pause until Desktop returns.
  A steering POST can return an `effect` separately from the receipt. `now` means the interrupt was
  requested, `next` schedules delivery at the next prompt boundary, `claimed` means the reader already
  took that input and `unchanged` means the press changed nothing. None is proof of entry.

  For turn-specific force, capture `gatewayTurn` from project-control status at the time of the press.
  Include it in the POST and replace the v2 signature with a signature over
  `["splice-cowork/v3",target,session,id,text,priority,gatewayTurn]`. Keep the v1 signature.
  Retry the exact body. If the turn changed within the same chat before delivery, the words go next
  without interrupting the new reply. A fresh press can target the current turn with the same pending
  ID and a new signature. Without a gateway owner this version never hands the message to a native poll.
  Older v2 presses name the current session only and cannot identify a turn that ended before arrival.
  While that ID is pending, retries of a v2 force keep the target of the first force. They cannot
  interrupt a later correction that won the first interruption.

  With no gateway owner, the signed v2 fallback requires the exact CLI session and a poll from the registered
  process in the target chat. Its opaque `native:` receipt ID is specific to this handoff. Echo it unchanged
  on the receipt hook. Continue to use the original public ID for status and retries.
- **Native Stop for a Project or Cowork chat.** The bridge uses the management key for
  `POST /api/desktop/project-control` with `{"action":"status","chat":{"space":"…","target":"local_…","session":"…"}}`.
  Use the current Project ID (empty string only for ordinary Cowork), full Desktop ID and exact CLI UUID.
  Gateway-owned exchanges stay on their original delivery path. Never use a native Stop for a gateway claim.
  A single gateway input can supply `gatewayTurn` for signed steering. Never send it as a native Stop.
  Only an owned, interruptible native poll supplies a `turn`. Its absence is not proof of an idle chat.
  To interrupt, send `{action:"stop",chat,id,turn,signature}` to the same URL. Sign UTF-8 JSON of
  `["splice-project-control/v1","stop",chat.space,chat.target,chat.session,id,turn,"0","",""]`
  with the bridge's pinned Ed25519 key, standard base64. Never substitute a newer turn or a window action.
  Multiple presses while stopping share one native abort and deadline. Replay the original signed fields
  for each ID to recover its own receipt across later turns and restarts. Status shows the latest press.
  Reusing an accepted ID for another turn or chat returns `conflict`. `stopping` is pending. Read `stop` on status:
  only `stopped` with the matching ID and turn confirms native abort. `already_over`, `not_listening`,
  `failed` and `unknown` are not confirmation. A lost confirmation becomes unknown after 30 seconds;
  a late matching abort still settles it. Reconcile the message receipt separately: Stop is not a miss.
- **Native Project helper.** `POST /api/desktop/project-helper` requires the management key. Send
  `{"action":"status","main":{"space":"…","target":"local_…","session":"…"}}` with `status`, `enable` or
  `disable`. No helper starts on install, discovery, status or signed send. Enabling a current main reserves
  its next native turn to start **Phone messages (automatic)**. Disabling preserves `status: "disabled"` with
  `explicitlyOff: true` even before enrollment. An absent record also reports disabled but omits that flag.
  Neither state authorizes automatic enrollment. Off parks the helper without archiving Desktop history. Hide registered `threads` IDs, not titles, from the phone's work and conversation lists.
  At most two helper IDs alternate after Desktop automatically continues an interrupted turn; only one waits.
  A working helper consumes a native slot. A deliberate Stop leaves it stopped.
  Desktop owns the turn and sends its own end notice. The registered main can rearm only its own helper and
  relay an opaque wake to a thread of this same Project and account. Only the target CLI can take signed text.
  The gateway answers coordination steps locally with an offered tool lookup or an empty session listing;
  ordinary model requests retain their own history and tools. A pending permission question requires the
  computer, never a phone approval. That wait ends when its CLI exits or a new authenticated turn starts.
  On a crash the receipt keeps the words queued and tells the person how
  to open the helper once. No window automation runs. A `limited` helper reports `retryAt` (Unix milliseconds)
  for the next allowed wake. Only `entered` confirms delivery.
- **Signed Project decisions.** On the inbox endpoint, add `card: {id, revision, kind, choice?}`. The full
  Desktop `cmsg_` ID belongs to one Project, local chat and successful decision tool call. For this payload
  sign UTF-8 JSON of the following string array instead of the plain-message array:
  `["splice-project-card/v1",action,space,target,session,id,text,card.id,card.revision,card.kind,index]`.
  `index` is the zero-based choice as a decimal string or the empty string when omitted. Revision is the
  lowercase SHA-256 of UTF-8 JSON of `[question,context,...labelConsequencePairs,recommended,reason]`.
  Use the displayed strings with whitespace collapsed, empty strings for absent context and reason, each
  option's label then consequence in display order and the recommended index as a decimal string.
  For `choice` sign the exact user message and the chosen index. For `own` or `skip`, omit the index and
  sign the question as a Markdown block quote, a blank line and the exact reply or `Skip this question`.
  These replies never withdraw a card. Signed `own` text enters even if the question changed, disappeared,
  was withdrawn or was answered. The receipt reports the observed card state separately. A rejected
  choice on a withdrawn, changed or unavailable card can be sent as ordinary text under a fresh ID
  only if the person selects “Send as message”. No permission answers are accepted.
  The first read indexes native decision pairs outside the queue lock. Later checks follow appended
  transcript and audit rows. A replaced or truncated log cannot authorize a close from the old index.
  A native choice needs the destination's authenticated ready confirmation within three seconds, its own
  wake turn, and the same open decision at dispatch. A tardy confirmation can never authorize a close
  on a retry. Otherwise only the verified words can enter. `not_sent` leaves a desk answer untouched.
  A receipt's `card` is `open`, `answered_at_desk`, `answered`, `withdrawn`, `card_changed` or
  `card_unavailable`. For `entered` and `open`, show “Sent. The card in Claude Desktop is still open.”
- **Head lifecycle is shared** (`HeadLifecycle`, `features/turns/src/main/kotlin/splice/head/lifecycle/`):
  every head runs inside the daemon's one JVM, so start, drain, stop and restart exist once per head,
  serialized under one mutex, behind the `Head` contract in `core/.../head/Head.kt`. The console's
  `POST /api/heads/:head/{start,stop,restart}` (`FleetMount` → `HeadOperations`, `features/heads`) and
  the daemon's own drain-and-stop reach that same object, never a forked copy. The CLI launcher holds no
  head code: `app/src/main/dist/bin/splice-launch` cold-starts the daemon if it is down and POSTs
  `/launch`, and `LaunchService` (`features/launch/.../recipe/`) returns the exec recipe. No head is
  spawned as a child process, so there is no inherited environment to strip: a head reads config
  through the one `ConfigService`, where env sits below a runtime PATCH (see "Config layering").
- **Config PATCH needs no fan-out**: heads share the one `ConfigService`, so the PATCH
  lands in its runtime layer once and persists to state/config.json. A head whose
  `[heads.<key>.overrides]` sets the key keeps its own value (see "Config layering").
- **Soft-warn never blocks** (`core/.../usage/UsageWarn.kt`, `usageWarnPct` / `usageWarnTokens5h`):
  drives the statusline `⚠`.
- Heads serve no `/mgmt` and no `/dashboard`; a launch cold-starts the daemon when it is
  down (`splice-launch`).

## Enforcement tiers (#924: make drift not compile)

Each failure class this codebase hit is now stopped by the STRONGEST tier that can express it —
CLAUDE.md/review are the last resort, not the first. Measure the generator (agents keep writing
this), not the clean snapshot.

| failure class | tier that now stops it |
|---|---|
| illegal module dependency | T1 config-time `check{}` (`splice.module-law.gradle.kts`) — build error |
| `stream_options` / request-body gzip (vendor 400s) | T2 ast-grep walls, now **default-deny** across all modules (`kt-no-stream-options-request`, `kt-no-request-body-gzip`) + T2 transport-shape test (`UpstreamClientTransportTest` pins body == `UTF-8(json)`, no `Content-Encoding` — the CLASS, not just the `GZIPOutputStream` name) |
| non-atomic 0600 credential write (kimi world-readable window) | T1 single primitive `core/util/SecureFile.writeAtomic0600` — the only writer |
| duplicated percent-encoder / form body | T1 single `core/util/FormEncoding` |
| JSON null read as the literal `"null"` (null auth token → live-looking bearer `"null"`) | T1 `core/util/JsonScalars.str`/`str(key)` (JsonNull-filtering) + T2 wall `kt-json-scalars-single-source` (provider-scoped: a new provider re-deriving `?.jsonPrimitive?.content` fails the build) |
| duplicated JSONL append + tail reader (perf/compact drift; `:perf` reached into `:compact`) | T1 `core/util/JsonlSink.appendLine`/`readTail` + wall `kt-jsonl-sink-single-source` |
| `runCatching` swallowing cancellation → leaked turn (600% CPU) | T2 wall `kt-no-runcatching-in-coroutine` on the turn/stream path |
| god class suppressed instead of split | T2 detekt `ForbiddenSuppress` + wall `kt-no-quality-suppress` |
| config weakened to hide findings | T2 `bun tools/gate rules` config guard (no baseline, maxIssues:0, walls stay `severity:error`) |
| the tiers never running | T0 `gateway-gradle` CI job + `bun tools/gate run` — everything above actually executes |

The gate reads **real** exit codes (`bun tools/gate run` → `GATE: PASS/FAIL`); a filtered `gradle|grep`
exit masked BUILD FAILED twice — never trust one.

## Compaction doctrine

Detection is a POSITIVE marker only: the verbatim v2.1.207 summarizer prompt
("tasked with summarizing conversations"), tools-agnostic — real compaction
requests carry tools, and the builder keeps them: a compaction's upstream bytes
must match the preceding turn's prefix (cache law). Never add size/content
heuristics (the v13/v24 misfire class). The shadow classifier logs
`{has_marker, tool_count, sys_len}` on every request; the marker canary test
pins the sentence. On drift: update `compactMarkers` + fixture together.

The agy Desktop adapter projects the explicitly text-only summary at dispatch.
The canonical request and ordinary tool contract stay intact. See
[Desktop compaction](desktop-antigravity.md) for isolation and reuse rules.

A context overflow ends with a non-retryable 400 before streaming, or an error event when a stream
has already begun. On a later prompt, `prompt is too long` tells Claude Code to compact. On an
oversized compaction, the same words followed by `N tokens > M` tell it to drop oldest rounds and
retry the summary, not resend the same request. Use unscaled input tokens and a retry target that
leaves room for the summary. A first exchange has nothing to drop and keeps its own wording.
Where the size is known, the line's second sentence says the request's tokens beside the model's
window. On a gateway turn it then names up to three of the caller's other models that hold more than
both, largest first, by the ids that caller's model list shows. It names none where no size is known.
Splice does not shorten the transcript or retry the refusal itself. The one exception is agy's opening prompt
for a chat that was just compacted and still does not fit; see [Antigravity](desktop-antigravity.md).

## Claude Desktop gateway models and reasoning

Desktop's picker must follow the available providers' model catalog, including their names,
descriptions and reasoning options. `CatalogBuild` builds that catalog from provider listings;
`KnownModelMetadata` fills missing facts by provider host and model ID. The door and Desktop paths
share `DoorModelWire`, so preserve the provider's other properties and keep model IDs consistent
between discovery and Desktop's configuration. `GET /door/v1/models` and `/desktop/v1/models`
serve the same catalog; Desktop receives the descriptions through discovery.

For a model with named reasoning levels whose provider did not supply `thinking`, the gateway
builds it in this shape using the provider's actual levels and default when known. Preserve an
existing provider-supplied `thinking` value:

```json
{
  "thinking": {
    "type": "effort",
    "effort_options": [
      { "id": "low", "name": "Low" },
      { "id": "medium", "name": "Medium", "recommended": true },
      { "id": "high", "name": "High" }
    ]
  }
}
```

Desktop 6.28899.2 does not use discovery's `thinking` to build its reasoning
selector. It first takes its picker from the applied 3P configuration's `inferenceModels`, then
joins discovery rows by ID for descriptions and names without a `labelOverride`. Keep
`modelDiscoveryEnabled` on and generate `inferenceModels` from the same catalog:
`DesktopModelSettings` uses `behavesAs` with the
newest served Claude Opus and `maxEffort` to enable the control for other providers. Without a
served Opus, that projection does not provide their control. `DaemonDesktop` republishes the list
at startup and when credentials or provider rosters change; Desktop reads the configuration at
launch, so quit the whole app and reopen it when verifying a change.

Desktop's `maxEffort` caps its own low/medium/high/xhigh/max sequence; it cannot express gaps,
`minimal`, or `ultra`. The gateway still publishes the provider's exact options, but a visible
selector alone does not prove that Desktop shows precisely those options. See
`docs/specs/desktop-full.md` and `DoorPickerRowsTest` for the integration and its checks.
