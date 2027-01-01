# Gemini in Claude Desktop through Antigravity (`desktop-antigravity`)

The same Gemini selector has two transports. Desktop Code needs agy's native subagents and runs
`seatd-pipe --agy`. Gateway requests from Chat, Cowork and Projects run on Splice's ACP pool.
These are not fallback paths for one another.

## What a person gets

Antigravity's Gemini models show in Claude Desktop's picker, each with its reasoning levels, like any other
login provider's models. With seatd installed, pick one in the Code tab and the session runs on the user's Google AI subscription through
Google's own `agy` (via `seatd-pipe --agy` in the managed launcher, which drives it over its stream-JSON pipe and hooks
since seatd 0.3.0). It has streaming replies, tool cards, permission prompts,
Stop and history, keeps the running-session record any tool that lists Claude sessions reads, and takes turns from
Desktop's own paths. Pick one in Claude Desktop Chat and the turn runs through Splice's HTTP door
(`AntigravityDoorEngine`), backed by a pooled unmodified `agy acp` session in a private scratch folder with built-in
`agy` shell/filesystem tools denied.

Without seatd, ordinary Code models still start Claude Code directly. For Gemini the launcher searches
again and can repair the companion with a saved opt-in or `SPLICE_SEATD=yes`. Otherwise it shows the
setup steps. Neither a missing executable nor a native launcher setting changes Code into a gateway chat.

In Desktop Chat, if Google rate limits a generation, Splice shows one signed progress notice while agy
retries. A retry in progress never starts another prompt. Only after agy reports a terminal rate limit
does Splice schedule a continuation in the same chat and show the delay. Steering and Stop remain
available throughout. The notices stay out of the answer and the model's history. Splice holds a possible rate-limit
banner until the terminal frame. An individual quota warning with a reset duration can itself be the
entire reply, even with a clean ACP stop. In that case Desktop gets a limit with the reset time. Splice
does not retry it or use it to confirm a phone correction. A deliberate resend still goes through.
For a streaming request, a signed notice precedes the error so Desktop does not silently submit
the same turn twice more as whole requests. An answer quoting the warning keeps the quoted text.

One user prompt gets up to three automatic recoveries in total. A broken generation and a terminal
rate limit both spend that allowance. Rate-limit waits are 30 seconds, 2 minutes and 8 minutes.
A Desktop tool callback keeps the current allowance. Delivering another page of new input spends
no retry. A new correction gets its own allowance. When recovery runs out, Splice reports the
failure without inviting Claude Code to start another cycle. The person can still send again.
A request for a whole reply cannot show progress and ends at the first terminal rate limit.

For failures that allow Claude Code to resend, the ledger remembers the conversation and request
for up to an hour. Streaming and whole replies use the same identity. A successful retry retires
only the failure it observed. A second failure can end automatic retries without blocking a new send.

The gateway usage line counts ACP prompt submissions, rate-limit retries, model continuations,
input pages and submissions without measured input. It sums the latest observed counters once per
submission. Input includes cache reads. These counters cannot see Google's internal retries or
translate a turn into a subscription percentage.

Desktop's explicit text-only compactor can use a completed owner's last turn when
the authenticated chat, active dialogue, system instructions, model, effort and tools
match. The summary has no input mailbox, persistent tool journal or resume record.
The owner retires on every exit. A busy or mismatched owner stays separate. A cold
summary omits the generated skill menu only when its boundaries are unambiguous.
Both summary paths expose only the internal message reader through MCP. Ordinary
turns retain the full tool catalog and Project instructions. A warm session avoids
replaying the prefix. Google determines whether it counts as a cache hit.

A Project compaction can include the pending transcript results. Its summary alone
does not settle the tool callback. Splice keeps a digest on the paused owner for
that exact batch of reads. When the same Desktop session opens a new conversation
with that summary, Splice closes the superseded reader before starting the next
prompt. The continuation may retain the tool exchange. A separate callback,
queued input, or a correction keeps its original owner.

After compaction, DoorConversation separates speakers from environment entries once. User blocks
and tool results supply the input. An assistant prefix requests continuation. Only these speakers
contribute to the dialogue identity. Notes before or after the current input go through the system
hook, and only when changed. The same non-null input drives sizing, paging, recovery and delivery.
A tool result still answers its pending call. If Desktop retains an older note in the middle of the
chat, a cold start labels it as system history. Keeping or dropping that note on later turns does
not change the conversation or tool receipt identity. The opt-in `bun tools/probes/gemini-live.ts --only project`
checks both turns and the SSE ending on the installed gateway.

During thinking, Desktop can pack the interrupted request, a separate interruption notice and
the correction into one user record. Splice restores the two turns before selecting the owner.
The existing session receives the notice and correction once. A fresh session receives the
interrupted request as history. Tool payloads and text quoting a notice stay intact.

Desktop can also put a correction beside a tool result in the same record. The matching tool
receives only its answer and attachments. The session delivers the text once as a separate
user message on the next native invocation. A repeated callback must never redeliver either.
Use `bun tools/probes/gemini-live.ts --only callback` to require both the tool's unpredictable
marker and the user's revised instruction in the reply. Use `--only steer` for an interruption
during streaming. Both checks use the selected model and consume quota.

## Desktop identity and native agent boundaries

Two distinct paths run unmodified `agy`, and both uphold the same core boundary:

- **agy owns its session and tool decisions.**
  - **Code-tab translator:** for a Gemini row, the managed launcher runs `seatd-pipe --agy` *instead of*
    `claude`. The separate `splice desktop launch` command makes the same choice, including on `set_model`.
  - **Desktop Chat HTTP Door (`AntigravityDoorEngine` / `DoorAgyRequest.kt` via `DesktopDoor.desktopOnlyRoute`):**
    accepts requests authenticated with Desktop’s key (`DesktopCaller`), including project Chat’s host loop.
    Claude Code headers and file tools also occur in Desktop and cannot identify the caller. Terminal, unkeyed
    network and team callers do not gain access.
- **Google's unmodified binary handles sign-in.** Instruction delivery is transport-specific:
  - **Code:** seatd owns the stream-JSON conversation, hooks and subagent events. It does not use
    the local ACP harness bridge.
  - **Desktop Chat HTTP Door (`AntigravityDoorEngine` / `DoorAgyRequest.kt`):** delivers Desktop's and the project's
    `system` instructions and any fresh-session conversation history once as 40 KB-bounded conversation
    `<SYSTEM_MESSAGE>` steps through a private `.agents/hooks.json` `PreInvocation` hook served in-memory over the
    session's authenticated loopback bridge (`DoorSystemHook`), matching `seatd-pipe --agy` and never placing client
    instructions into `_meta.antigravity.systemPrompt.append`. When raw history exceeds agy's prompt budget, prior
    tool blocks stay indexed on demand via `DoorHistoryRecords` (`splice_read_message` with `record` and 32 KB `page`)
    while spoken turns and record references ride in `PreInvocation`, leaving `session/prompt` to carry only the latest
    user message. A resumed session receives no second copy. Older agy versions without `_meta.antigravity` capabilities
    get the original opening prefix. All built-in `agy`
    shell/filesystem permissions are denied by `DoorToolPermission`; only one-time (`allow_once`) calls to registered
    Desktop Chat tools (`mcp_chat_<tool>`) on the session's virtual loopback MCP bridge are allowed.
- **Peer messages:** Code's native session and managed peer tools handle delivery. They are not prompts
  sent to the gateway's `/door/v1/messages`. See [peer messaging](../peers.md) for the trust boundary
  and the separate inbox protocol for explicitly configured local ACP harnesses.

## Wiring

```
Desktop --stream-json--> <state>/desktop-launch --> seatd-pipe --program desktop --> seatd-pipe --agy --> agy
```

The managed `processWrapper` names `<state>/desktop-launch` and `parentSettingsBehavior` is `"merge"`
(`splice desktop wrapper` shows both). [The wrapper](../../features/desktop/src/main/resources/desktop-launch.sh)
passes the harness map to the installed companion. The [enabled v1 fixture](../../app/src/test/resources/contracts/desktop-harnesses.v1.json)
is byte-checked against `DesktopHarnesses.save` and consumed by seatd. The enabled `claude-antigravity--`
switch names the built-in Antigravity harness, not an ACP command. The companion owns the native
`--agy` mapping. `GeminiCodeRouteLawTest` guards the launchers against rebuilding an implicit ACP command.
The shared shell prelude bypasses translation for `CLAUDE_CODE_ENTRYPOINT=local-agent` (the project host).

### 1. The catalog: Antigravity is one more login provider

splice already builds Desktop's picker this way. `PublishedCatalog.publish` takes each signed-in provider's
`ModelCatalog` as a `CatalogSource`, `CatalogBuild` turns each model's `efforts` into reasoning levels, and
`DesktopModelSettings` writes the `inferenceModels` that Desktop loads at launch.

Antigravity is added as one more source:

- **Which agy:** Splice runs `agy acp` by name. On a socket-activated handover the launcher reads the
  user manager's current PATH and desktop session variables without replacing the unit's install settings.
- **Where the models come from:** splice asks agy what it offers, using ACP `initialize` and `session/new` (no prompt),
  then closes the session.
- **What goes in:** the `model` option's values become the catalog's entries, with prefix `claude-antigravity--`, and
  each model's level suffixes in `models.availableModels` become its `efforts` (see "What agy offers"). agy's Claude
  models are left out. Desktop reads a Claude id as Claude's own model and runs it on Claude Code, so such a row would
  stand in for the real Claude row and never run on agy.
- **When:** before opening the door, restore the last good ACP roster for this installation if Antigravity
  is enabled and no configured provider owns its key. Check agy in the background at startup, after 30 seconds
  and then two more minutes if the previous read failed. A missing executable or an authentication request can be temporary
  during login. Keep the roster, retry every 15 minutes and publish changes without a restart. A saved list
  isn't proof of a current login; turns still go through agy.
- **It's a provider only Desktop runs.** `AntigravityJoin` hands it to the door as `DesktopLineup.desktopOnly`, apart
  from the door's providers. Its models are in Desktop's lists (`inferenceModels`, discovery, `splice desktop --json`)
  and in nothing else: not the terminal's picker, another machine's, the team door's or a starting model. `DoorRouting`
  itself routes no turn to it; `DesktopDoor.desktopOnlyRoute` routes authenticated Desktop requests to
  `AntigravityDoorEngine` and refuses non-Desktop callers.

The code is in `integrations/providers/antigravity`: `AcpConnection` (the ACP client), `AgyModels`, `AgyRoster`,
`AntigravityCatalog`, and `door/` (`AntigravityDoorEngine`, `DoorAgyRequest`, `DoorAgySession`, `DoorToolBridge`). App
side: `app/.../provider/AntigravityProvider.kt` (`AntigravityJoin`, `AntigravityProvider`) and
`app/.../desktop/AntigravityDoorAdapter.kt`.

### 2. The separate Splice launcher

For launchers that explicitly call `splice desktop launch`, `DesktopLaunch` and `PipeLegs` start
`seatd-pipe --agy --stands-in-for=<claude> <Desktop's arguments>` for a Gemini Code selection.
Both spellings of `--model` take priority over `ANTHROPIC_MODEL`. Only a Claude leg receives Splice's
gateway key. A project host stays on that leg regardless of model.
On Linux, a launch that carries the
no-new-privileges bit (Desktop after an in-app restart) first runs itself again as a transient user service,
`systemd-run --user --pipe --wait --quiet --collect --same-dir`, passing the environment by name only (`-E NAME`) and
relaying TERM, INT and HUP (and QUIT where the Java runtime gives it up) to it (`PrivilegeEscape`, `EscapedLaunch`).

### 3. Code's native translator and the separate local ACP command

The translator plays the role of `claude` for Desktop. It reads and writes the same stream-json and writes the same
transcript and session files, so a tool that knows Claude sessions finds a Gemini one the same way. The separate
[Gemini shim](../../features/launch/src/main/kotlin/splice/launch/install/GeminiShim.kt) for launchers that swap
`claude` by name also uses `seatd-pipe --agy` for Gemini Code, never a gateway fallback.

#### Local ACP harnesses only

`splice desktop acp --harness <local-id>` requires an explicit command in `splice.toml`. There is no
implicit agy program. The following protocol describes that bridge, not the native Gemini Code transport.
Peer registration and the ACP inbox depend on the local harness's `peer` configuration.

With the ACP inbox enabled, `splice desktop acp` binds an owner-only peer Unix domain socket (`DesktopPeerSocketFactory`,
matching Splice's `PeerWire` / `PeerNoteSocket` contract: 0700 socket folder, 0600 socket, 0600
`<pid>.<sha256(socket)>.key` holding `peerToken`, `SO_PEERCRED` same-user check) and advertises
`messagingSocketPath`, `pidDomain`, `procStart` and `peerProtocol: 1` in `<config>/sessions/<pid>.json`. Every
connection must pass `SO_PEERCRED` same-user verification; when a sender opens with an `auth` line its `peerToken` is
compared in constant time (a bad token returns `denied`), while same-user frames without an `auth` line are accepted
after `SO_PEERCRED` verification, matching Claude Code's Linux contract and `PeerHelper` (the trust boundary is the
local Unix user, and claimed `from` / `from-name` attributes never prove identity beyond same-user; see `docs/peers.md`,
"Trust boundary"). Incoming `user` frames are always re-wrapped in a defused `<cross-session-message>` envelope — never
promoted to bare human prompts — so peer messages remain visibly distinct from human instructions and carry peer rather
than human-operator authority under the session's active permission mode. Accepted frames replay into Desktop's
stream-json and transcript, and go to `agy`'s `session/prompt` directly (bypassing slash-command interception such as
`/login`), one at a time and only while no answer runs. A frame that comes during an answer waits in the inbox's queue
(`DesktopPeerQueue`, at most 100, first in first out, no time limit). When the answer ends, the loop hears `agy` first,
then a line of Desktop's, then the queue, so a prompt the person typed is never put behind a waiting frame; one typed
during an answer still joins it at once. The sender gets receipts over `PeerNoteSocket`: `held` when its frame is not
taken within 250 ms, then `delivered` or `dropped` with the reason; `refused` at once when the queue is full or the text
too long; `denied` for a bad token. A frame is dropped only when the session ends, `agy` has ended, or `set_model` moves
the session to Claude Code, which runs in another process. On exit every waiting sender is told before the process may
end (2 s at most), and the session record, key file and socket are removed. A lost frame that names no `from` is logged. For outbound peer calls, `DesktopPeerIdentity` best-effort registers an owner-bound
`nativeInbox` peer pointing at the live `splice desktop acp` process (no duplicate `peer-host` helper or `ListAgents`
entry; auto-retiring on exit) and injects `SPLICE_PEER_NAME` and `SPLICE_PEER_KEY_FILE` into `agy`'s environment so
`agy` can run `splice peer send` without `--as`. Nothing touches `~/.gemini` and `agy` runs unmodified.

The translator starts the configured command with its declared arguments and sends ACP `initialize`.
The mapping below uses an agy-compatible agent as the example:

| Desktop | agy |
|---|---|
| `initialize` request (or the first `user` line, if Desktop sends none) | `session/new`, or `session/resume` for `--resume=<id>`, with Desktop's MCP servers; answer with the models, commands, `agents: []`, output styles, account; then `system/init` |
| `reload_skills` | nothing: the local skills are found again and listed (see "Local skills") |
| `user` line, also mid-turn | `session/prompt` (agy steers a running turn) |
| text and thinking stream, `assistant` | `agent_message_chunk`, `agent_thought_chunk` |
| tool cards (`Bash`, `Edit`, `Read`, `Grep`, `WebFetch`, `Task` + `system/task_started` / `system/task_notification`) | `tool_call` / `tool_call_update` by kind (`invoke_subagent` → `Task`) |
| `can_use_tool` | `session/request_permission` |
| `interrupt` | `session/cancel` |
| `set_model`, effort (`--effort`, `apply_flag_settings`) | `session/set_config_option` (`model`, `thought_level`) |
| `set_permission_mode` | `session/set_mode` |
| `result` | the prompt's `stopReason`, with usage when agy reports it |
| anything else | an error reply, so Desktop never waits |

The model name maps back to agy's id through `ReadableNames.upstreamOf`.

Like `claude`, it writes `~/.claude/projects/<cwd>/<id>.jsonl` and `~/.claude/sessions/<pid>.json`, which Desktop already
reads.

The ACP client is `AcpConnection` in `integrations/providers/antigravity` (step 1). The translator's mapping goes in
that module beside it, with the `--harness` command in `features/setup/.../acp/`.

### 4. Desktop Chat through the HTTP door (`AntigravityDoorEngine`)

Chat, Cowork and Projects use `/door/v1/messages` and `/door/v1/messages/count_tokens` with Desktop's
key (`DesktopCaller`). The project host may run Claude Code but is not the Code tab.

- **Gating (`DesktopDoor.desktopOnlyRoute`):** both messages and token counts require a Desktop caller, including
  on the share listener. Desktop project Chat and Code can send `claude-cli/`, `x-app: cli` and tools such as
  `Bash`, `Read` and `Edit`. Those are not credentials. Only an explicit `claude-desktop-3p` or
  `claude-desktop` Code entrypoint in the CLI User-Agent gets the managed-launcher diagnostic instead
  of ACP. Team Server Mode never routes desktop-only providers.
- **Session pool and prompt handling (`AntigravityDoorEngine`, `DoorAgySession`, `DoorAgyRequestParser`):** keeps
  unmodified `agy acp` processes in private scratch directories. `AgyFolders` creates `.seatd-no-mirror`
  before spawning agy, including on catalog probes and reuse of a resume path. The pool targets eight sessions with
  a ten-minute idle timeout. A process waiting for a Desktop tool result keeps its mailbox and is exempt from
  idle eviction. Another chat may temporarily borrow its slot. Only after the child exits can a completed
  conversation publish its private native session ID for another owner.
  Its lookup digest covers the conversation, tools, instructions and full transcript including agy's answer.
  Only one process can claim a record. If resume fails, the new session receives the history, including
  complete historical text results and tool arguments. No system instructions are appended on resume.
- **Prompt size and compaction**. agy clips a wrapped user request at 192,000 UTF-8 bytes.
  Before opening SSE, measure text blocks and separators with the session reserved. With the current ACP
  capabilities, instructions and fresh-session history (with oversized prior tool outputs indexed via
  `DoorHistoryRecords`) go once on a fresh session as 40 KB-bounded `PreInvocation` `systemMessage` steps
  over the authenticated loopback bridge rather than `systemPrompt.append`, keeping `session/prompt` to the
  latest user message. Oversized latest user text and indexed tool records are served in order through a
  message-scoped, read-only tool on the authenticated bridge in 32 KB UTF-8 pages. No files or shell access
  are granted. When the required capabilities are unavailable, preserve the client's compaction signals.
  With MCP paging the entire history is available even without system append. Without either capability,
  legacy chats immediately after compaction may omit middle messages with an explicit note.
- **Restart**. The ACP reader jobs are independent of the roster probes. The old daemon retires idle
  owners first, then drains active HTTP responses within its normal handover deadline before closing agy.
  A paused tool exchange has no active HTTP response and can require a fresh handoff.
- **A message sent while agy works:** it arrives beside the tool results agy waits on, and goes to agy with
  the last of them. Opening a fresh session for it would drop agy's work and replay the whole chat.
- **Strict tool isolation (`DoorToolPermission` + `DoorToolBridge`):** denies every built-in `agy` shell/filesystem
  tool, colliding native tool name, foreign MCP server, and request lacking a one-time `allow_once` option. Only
  registered tools on the session's virtual loopback MCP server are approved one call at a time. agy can name
  `mcp_chat_<tool>` directly or send `call_mcp_tool` with matching `args` and `rawInput` naming server `chat` and
  the exact registered tool. The card title is not authority.
- **Project mail and other door tools:** on eligible Desktop turns the gateway offers enabled door modes and runs
  their request hooks before ACP sees the tools. Client names stay client-owned. Desktop calls pause for Anthropic
  `tool_use` / `tool_result`; mode answers complete the same MCP call silently inside the prompt without injecting
  synthetic assistant text into the reply or transcript. No second server or synthetic user turn is involved. A
  changed mode description (such as a pending-mail notice) refreshes the cached ACP catalog on the next new prompt.

### 5. A live session switches to Gemini and back (Nov 21, 2026)

Desktop changes a running Code-tab session's model with `set_model` on the stdin of the process it already runs. It
starts no new process, so the program itself has to change underneath the session. The managed launcher uses
`seatd-pipe` for the switch. The separate `splice desktop launch` relays Desktop's stdin (`DesktopPipe`, `PipeSession`) and
gives the session's stdout straight to the program, so it can give that same stdout to a new program without ever
reading it. An HTTP turn routes to the selected model but does not replace the running client process.

- **The launch pipe (splice):** it keeps the session's first line (`initialize`). When it relays a
  `set_model` to a `claude-antigravity--` model, it resolves seatd first. If missing it answers the switch
  with a control error and keeps Claude running. Otherwise it ends `claude`, starts `seatd-pipe --agy` on the same id,
  replays the kept `initialize`, then the `set_model`. A `set_model` back to any other model does the reverse:
  it ends the translator and starts `claude --resume <session id>`. The session id comes from Desktop's `--session-id`
  or `--resume`, else from the running program's `<config>/sessions/<pid>.json`. Claude Code is only told its input
  ended, so it finishes its turn; the translator is given the `set_model`, which cancels its turn and ends it.
- **The native translator (seatd):** started mid-session, it answers the replayed `initialize` (Desktop ignores an answer
  to a request it already had answered) and the `set_model`. It opens an agy session and gives it the conversation
  so far, read from the session's Claude transcript. That handoff is lossy: Claude's reasoning and tool details
  don't carry over, as T3 Code documents for its own switch.
- **Back to Claude:** the translator writes Claude-format transcript lines, so `claude --resume` picks the
  conversation up, Gemini's turns included.

## Not built (agreed Nov 21, 2026)

Each of these came up and was dropped. They stay out unless explicitly requested again.

- **No new provider type, dialect or `splice add` profile.** Antigravity is a `ServedProvider` held apart from the
  door's, in `DesktopLineup.desktopOnly`, because `DoorCatalog` builds Desktop's list from served providers.
- **No change to `DoorRouting`.** `DoorRouting` itself still serves only regular `lineup.providers` and refuses
  Antigravity models; `DesktopDoor.desktopOnlyRoute` handles `desktopOnly` exclusively for `DesktopCaller`.
- **No profile for the translator in any session tool.** It keeps Claude Code's session files.
- **No sender check of any kind** on Desktop's stream-json stdin (the peer UDS inbox enforces `SO_PEERCRED` same-user
  and constant-time `peerToken` verification when an `auth` line is sent, and keeps inbound peer frames wrapped in
  `<cross-session-message>` rather than bare human prompts).
- **No filtering of prompts Desktop writes itself:** `send_message`, dispatch, scheduled tasks, usage-limit
  auto-resume and the skipped-form line.
- **No queueing of mid-turn messages for Send now / Cancel.** agy steers at once.
- **No Gemini API-key provider for agents.** The OpenRouter Gemini row already covers it.
- **No mapping file of session ids.** The probe showed agy's session ids are uuids, so agy's id is the session id.

## What agy offers (probe, Nov 21, 2026; agy 1.5.14, Google AI Ultra)

- **Handshake:** `initialize` answers protocol 1, `Antigravity ACP Server` 1.5.14. Sessions support `load`, `resume`,
  `list`, `close` and `additionalDirectories`, and auth reports `oauth-personal` among its methods. `session/new`
  returns the session id (a uuid), `models`, `modes` and `configOptions`, then sends `available_commands_update` and
  `usage_update {used: 0, size: 1048576}`.
- **Models:** the `model` option lists the base models:
  - Gemini 4 Neon, Carbon, Argon and Hydrogen;
  - Orchestrator (Neon, Carbon, Argon);
  - Gemini 3.8 Flash;
  - Claude Opus 5.5 and Claude Sonnet 5.5;
  - GPT-OSS 120B.

  These are the catalog's entries, except agy's Claude Opus and Sonnet (decision 1 says why). agy offers its Claude
  and GPT models to this client too.
- **Reasoning levels:** they come per model from `models.availableModels`, whose ids are the base id plus a level
  suffix:
  - Neon and Hydrogen: low, medium, high, xhigh;
  - Carbon, Argon, Flash, Opus and Sonnet: low, medium, high;
  - Orchestrators and GPT-OSS: none.

  The `thought_level` option (low, medium, high, xhigh "Extra") is what a turn sets. Each entry's `efforts` is its
  suffix list. The default is the level in `currentModelId` (high).
- **Context window:** 1,048,576 for every model, from `usage_update.size`.
- **Modes:** `default`, `accept-edits`, `auto`, `plan`. Desktop's `bypassPermissions` maps to
  `--dangerously-skip-permissions`; `acceptEdits` to `accept-edits`; `plan` to `plan`.
- **System prompt:** agy advertises `agentCapabilities._meta.antigravity.systemPrompt.append: true`, and a request
  passes `"_meta": {"antigravity": {"systemPrompt": {"append": "<text>"}}}`. The translator uses it only for the
  skill index (see "Local skills"). A probe on Nov 24 (agy 1.5.15) showed that `session/new` takes it, while
  `session/resume` with an append adds the new text to what the session already holds instead of replacing it.
- **Commands:** agy's slash commands (`/goal`, `/compact`, `/plan`, `/teamwork`, `/swarm`, skills …) come in
  `available_commands_update` and go to Desktop as the session's `commands`. agy finds skills in `.agents/skills`
  in the session folder and its parents up to the repository root, plus its own built-in ones. It doesn't read
  `.claude/skills` or `~/.agents/skills`.

## Local skills (Nov 24, 2026)

For a refused project link, Desktop's menu shows the target. Typing the local `/name args` sends the name,
arguments and a refusal, not the outside path, base directory or document. Links contained in the checkout and
skills installed in personal folders still work normally.

The managed launcher uses [seatd's implementation](https://github.com/torad-labs/seatd/blob/v0.3.0/apps/pipe/src/acp/acp-session-skill-outside.service.integration.test.ts).
The [pin](../../tools/release/seatd.json) supports stream-json over stdio, but is not a drop-in replacement for
the explicit Splice commands. It [reads metadata even on outside links](https://github.com/torad-labs/seatd/blob/v0.3.0/apps/pipe/src/acp/acp-skill-scan.adapter.ts),
so [frontmatter can still rename or hide an entry or add a description and hint](https://github.com/torad-labs/seatd/blob/v0.3.0/apps/pipe/src/acp/acp-skills.policy.ts).
It [uses the body captured at discovery](https://github.com/torad-labs/seatd/blob/v0.3.0/apps/pipe/src/acp/acp-skill-invocation.policy.ts),
not the latest edit at invocation. And after removing duplicate installations it [checks project links against
the project alone](https://github.com/torad-labs/seatd/blob/v0.3.0/apps/pipe/src/acp/acp-skill-roots.policy.ts#L189-L207),
so a project alias into a personal toolkit's subfolder can be refused. The rules below describe
`splice desktop acp --harness <local-id>`, which can run without the companion.

- **Where they come from** (`ClaudeSkillCatalog`, in this order, and the first one with a given name, or with a
  real folder already taken, wins): the person's own folders first, `<CLAUDE_CONFIG_DIR or ~/.claude>/skills`,
  `~/.agents/skills` and the skills in `$CLAUDE_CODE_DESKTOP_SKILLS_PLUGIN_DIR/skills` that its `manifest.json`
  doesn't turn off (only absolute config and plugin paths identify personal roots); then, nearest first,
  `.claude/skills` and `.agents/skills` in the session folder and each parent
  up to the repository root (the folder holding `.git`), or up to the filesystem root outside a repository. The walk
  never includes the home folder itself, in any case: it stops at the folder just below home, even for a repository
  rooted at `$HOME`, and is empty for a session run in `$HOME`, because the person's folders cover `~/.claude` and
  `~/.agents`. Personal over project is Claude Code's rule: when the person and a project both have a skill of that
  name, the slash menu, `/name` and the index all use the person's copy, whether the two copies are links to one
  install or differ, and the project's is not offered. Then `.claude/commands` along the same walk and
  `<config>/commands`, which a skill of the same name shadows. They are scanned when the session starts, before agy opens, and
  again on each `reload_skills`. Discovery keeps only bounded metadata and file paths; the selected skill or
  command's body is read from disk when invoked.
- **Outside links:** a project skill's real document and real base directory must each be inside the project or
  accounted for by the person's declared skill roots, including the real folder and file of each installed skill,
  never a link target's parent. A project command's real file must be inside the project. Otherwise the menu and
  `reload_skills` use the entry's local name and the real outside path alone, without reading the file. A refused
  link cannot shadow a working skill or command. Only entries that pass this boundary expand as described below.
- **Who may start one**, from the frontmatter as Claude Code reads it: `user-invocable: false` keeps a skill out of
  what the person can type (the slash menu, `reload_skills`, `system/init`'s `skills` and `/name` expansion), but the
  model may still choose it, so it is in the skill index. `disable-model-invocation: true` keeps a skill out of the
  index only; the person can still type it.
- **Autocomplete:** the `initialize` answer's `commands` and `system/init`'s `slash_commands` list agy's commands
  and then the local ones the person can type. On a shared name, agy's command wins. `skills` lists those local
  skills.
- **`system/init`** comes right after the `initialize` answer, so Desktop has the commands before any turn. The first
  turn doesn't say it again unless the model, mode, commands or skills changed in between. Each later turn begins with
  it, as each of Claude Code's stream-json turns does.
- **`/name args`:** when a message's first text is `/name args` and `name` is a local skill or command that the
  person can type and agy doesn't have, agy is sent `<command-name>/name</command-name>`, `<command-args>args</command-args>`, the skill's
  folder (`Base directory for this skill: …`, so relative `scripts/` and `references/` paths resolve), and then the
  body. In the body, `$ARGUMENTS` is replaced by the arguments; if the body has no `$ARGUMENTS` and there are
  arguments, they are added after it as `ARGUMENTS: …`. In a message made of blocks, only that text block changes and
  images stay where they were. Desktop's replay and the transcript keep what was typed. agy's own commands go through
  as typed, as do all commands until agy announces its native roster (which may be empty) or answers the session's
  first prompt. agy announces one after `session/new`; whether it does after `session/resume` or `session/load` is
  not known (the installed agy's readable files, its changelog included, don't say). agy writes a prompt's updates before its reply, so a roster not
  heard by that reply is taken as none, and a resumed session without one expands local skills from its second
  message on. A roster heard later still takes its names for agy. `/login` and
  `/splice:login` are never expanded, even when a local command has that name: as text alone
  they open Splice Console's Accounts page and never reach agy, and in a message with an image they go to agy as
  typed.
- **`reload_skills`** scans the folders again and answers `{"skills": [{name, description, argumentHint}, …]}`, as
  Claude Code does, with the local skills and commands the person can type. It leaves out only the names of commands
  agy has already reported in `available_commands_update`; before agy reports any, nothing is left out. It never
  opens the agy session. Autocomplete, `/name` and the index of a session not yet opened use the new list from then
  on.
- **The skill index.** When agy offers `systemPrompt.append`, a new session (`session/new`, including the retry
  without MCP servers) gets a short index appended to agy's system prompt. It is built from the skills as they stand
  when `session/new` is sent, so a `reload_skills` before then counts. The index lists each local skill's name,
  a one-line description when explicitly provided in frontmatter, and its `SKILL.md` path, so agy reads a skill when a
  task calls for it and loads nothing otherwise. Body-derived summaries stay in local autocomplete. The boundary it keeps:
  - only when agy's ACP `initialize` advertised the capability as JSON `true` (not the string `"true"`), and only on
    `session/new`, never on `session/resume` or the `mcp_set_servers` resume, because agy adds a resumed append to
    the one the session already has;
  - skills only, and only those the model may choose (not `disable-model-invocation: true`; a `user-invocable:
    false` skill is included);
  - trust follows who wrote the folder, not where a link lands (`SkillRoot.place`). A skill in one of the
    person's own folders (`<config>/skills`, `~/.agents/skills`, the Desktop plugin's `skills`) is listed whatever its
    entry or the folder itself links to, because a link there is how toolkits, stow and dotfile managers install
    skills. It is listed by the path where the person put it (`~/.claude/skills/<name>/SKILL.md`), never by the
    link's target, so the index never names where a link lands and agy's read follows the link to what is installed
    now, as Claude Code's would. A skill in a project's `.claude/skills` is listed only when its real folder and real
    `SKILL.md` lie inside the project (the repository root that ends the walk, or outside a repository the folder
    holding that `.claude`), and by its real path, so a link the project wrote can point neither the index nor a
    later read the model starts at a file outside the project. Because the person's folders come first, a skill a
    toolkit links into both `~/.claude/skills` and a project's `.claude/skills` is listed once, by the person's path;
    the project's copy only ever drops out, so it can neither keep the person's out nor bring a path outside the
    project in. A refused link can appear in autocomplete but never in this index;
  - leaving out every skill agy serves itself: one found in an `.agents/skills` folder of the
    session's walk (even when its entry or its `SKILL.md` links elsewhere), one whose real folder is that of such a
    skill (a `.claude/skills` alias that links into `.agents/skills`), and one sharing such a skill's name;
  - bounded to 100 entries, 160 characters per description and about 12,000 characters, then
    `(N more skills omitted)`;
  - never Desktop's system prompt; no `--add-dir` per skill folder (a probe with 106 `--add-dir` flags stalled
    `agy acp`); never `~/.gemini`.

## Steps

0. Install `agy` and sign in. A probe records agy's handshake: models, thought levels, modes, session id.
   agy 1.5.14 was verified on Nov 21 in `~/.local/bin/agy` from Google's release manifest, checksum checked, with its
   shell-setup step (`agy install`) skipped where `~/.local/bin` is already on PATH, and the probe recorded (see
   "What agy offers"). **Done.**
1. The ACP client and the Antigravity catalog source. Gemini rows appear in Desktop's picker with their reasoning
   levels. **Built Nov 21** (commit 361a0fb2c, then the review fixes).
2. The Code-tab translator, its `claude` shim and the launcher line. A Gemini Code-tab session works end to end.
   **Built.**
3. The live switch (decision 5): the launch pipe's swap and the translator's mid-session start. **Built** in
   `splice desktop launch`, using seatd for the Gemini leg.
4. Desktop's in-app tools for Gemini, so a Gemini session can orchestrate: seatd handles Code's tools,
   and `AntigravityDoorEngine` bridges Desktop Chat's tools over a virtual loopback MCP server
   for Desktop Chat HTTP turns. **Built.**

## The live test

- Desktop's picker lists the Gemini rows with their reasoning levels.
- A turn streams.
- With a regular provider and Gemini both available, send the same buffered message, streaming message and
  token count with the Desktop and terminal keys in a private gateway. Desktop succeeds. The terminal gets
  HTTP 400 each time. Check the ACP fixture too: no refused prompt may reach it, even after the HTTP response.
- Bash and Edit cards show, and a permission prompt appears in default mode.
- Effort changes reach agy.
- Stop works.
- A reopened session shows its history.
- A live switch to Gemini and back keeps the conversation.
- In a packaged Code-tab session with the pinned companion, compare a project link to a test document outside
  the checkout with a relative link inside it and a personal toolkit link. Check the menu and `reload_skills`,
  then invoke each with arguments. Inspect the native translator's index and prompts: only the menu names the outside path, the
  outside body is absent, the arguments survive, and both permitted links expand with their real base directories.

Builds and tests run through the checkout's Gradle runner ([local runs](../local-runs.md)). The live test runs on the machine with Desktop.
