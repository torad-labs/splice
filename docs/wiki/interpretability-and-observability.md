[README](../../README.md) · [Wiki Home](README.md)

# Interpretability, Observability & Diagnostics

How to see what splice and the models behind it are doing: what reasoning reaches Claude Code and what goes back to the
provider, what a failed turn tells you, what splice sent upstream, the records it keeps of every turn, the metrics and
telemetry it can export, and the order to look at them in when something goes wrong. Everything on this page reads
local files or loopback routes; nothing is uploaded unless you configure an exporter.

## Where to look first

| Question | Look at |
| --- | --- |
| Is the install healthy, and what is broken? | [`splice doctor`](#splice-doctor) |
| Is the daemon up, and is each command ready? | `splice status`, `curl -s http://127.0.0.1:3096/health` |
| What did the daemon log? | `splice logs [--provider <key>] [--tail N] [--follow]` |
| What exactly went upstream and came back on a turn? | [`splice trace <head> --turn <id>`](#traces-and-transcripts), or **Activity** → a request → **Full request** in the console |
| What body did splice POST, byte for byte? | [`splice wire <head>`](#wire-capture) (opt-in) |
| How fast, how often failing, how cached? | [`splice perf`](#performance-records) |
| How close is an account to its limit? | the status line's `⚠`, [`/api/usage`](#plan-usage-and-soft-warnings), `splice usage --json` |
| What is happening across a fleet? | [Prometheus](#prometheus-metrics) and [OTLP](#otlp-telemetry) |

## Reasoning display and replay

"Reasoning" on this page means one of three narrow things, never the model's raw private chain-of-thought, which splice
never has, exposes or reconstructs:

- **Provider-generated reasoning summaries**: text the backend itself writes and returns, such as the Responses API's
  `reasoning_summary_text`.
- **Readable reasoning fields** the backend supplies on the wire, such as `reasoning_content`, `reasoning`, `thinking`
  or `reasoning_text` on an OpenAI-compatible chat stream, or an Anthropic-compatible backend's `thinking` blocks.
- **Opaque encrypted reasoning items**: the backend's own `encrypted_content`, carried forward into a later request
  verbatim and unread.

### What Claude Code shows

Readable reasoning reaches Claude Code as ordinary Anthropic `thinking` blocks, streamed as `thinking_delta` frames while
the provider sends them. Where a provider sends none, splice invents none.

| Dialect | What is shown as thinking |
| --- | --- |
| `openai-responses` (ChatGPT, Grok, Muse, an OpenAI API key) | Summary paragraphs join with a blank line. A confirmed standalone status heading closes immediately so the client can show it while the item continues. Later text gets a new block. |
| `openai-chat` (OpenRouter, local runtimes, other API-key providers) | Any of `reasoning_content`, `reasoning`, `thinking` or `reasoning_text` on the stream. |
| `anthropic-passthrough` (Claude, Kimi, DeepSeek) | The backend's own thinking blocks, passed through verbatim with their signatures. |

Three settings govern the Responses side. Each is read again on every turn, so a change made on Settings or through
`PATCH` reaches the next turn without a restart:

| Setting (`[daemon]` key / serving knob) | Default | Effect |
| --- | --- | --- |
| `show_reasoning` / `showReasoning` | `text` | `text` or `thinking` shows the summary; `off` (or any other word) asks the provider for no summary (`summary: "none"`) and shows none. Env `CLAUDEX_SHOW_REASONING`. |
| `summary` / `summary` | `detailed` | The summary the request asks for: `auto`, `concise`, `detailed` or `none`. While reasoning is shown, a weak summary named by the *request* (`none`, `auto`, `concise`) is raised to `detailed`; your own configured value is sent as you set it. Env `CLAUDEX_REASONING_SUMMARY`. |
| `effort` / `effort` | unset (`high`) | See [Effort](#effort). Read when the head is built, so it takes a restart. |

```toml
[daemon]
show_reasoning = "text"
summary = "detailed"
```

When splice writes its own wait notice into a quiet turn (see [Idle is a probe](#idle-is-a-probe)), that notice is also
a thinking block, but it is signed `splice-wait-notice-v1` and every upstream path that can replay thinking drops it, so
it never reaches a model as reasoning. The line that names what a turn was sent without (see
[Request fields splice does not know](configuration-reference.md#request-fields-splice-does-not-know)) is the same kind
of block.

### Summary mirroring (`mirror_reasoning`)

The mirror is a separate, older feature: it would copy the turn's reasoning summary into the transcript as a visible
**text** block, in this exact wire format:

```text
\n[reasoning summary]\n<the trimmed summary>\n
```

It would fire only on a turn that ends clean, never on a compaction, only while `show_reasoning` is `text`, and only
when the trimmed summary is at least 20 characters (the promote-to-text floor, used when a turn has no text and no tool
call, is 40). That block would then sit in Claude Code's history and go back upstream as text the model appears to have
written.

**`mirror_reasoning` is locked off on every head.** The config layer pins it to `false` after reading every source
(`[daemon] mirror_reasoning`, the state file, `CLAUDEX_MIRROR_REASONING`, a head override and a runtime `PATCH`), the
console shows it as "pinned false by project rule; not configurable", and the turn pipeline refuses to start with it on.
The reason: provider-native reasoning already displays as thinking blocks, and a splice-authored summary in the
transcript is text the model never produced, replayed as if it had. A value you set is ignored, not an error.

### Encrypted reasoning replay (`replay_reasoning`)

On a Responses provider, splice asks for the encrypted reasoning handle (`reasoning.encrypted_content`) whenever
reasoning is shown, replay is on, or the provider's reasoning cache is on. What goes back is decided in two places:

- **`replay_reasoning`** (default `true`; env `CLAUDEX_REPLAY_REASONING`; read every turn). On: every earlier turn's
  reasoning items ride back as input until the conversation compacts, the way Codex sends its own history. Off: before
  the request leaves, splice drops every reasoning item that precedes the last real user prompt; the turn in flight keeps
  its own reasoning across its tool calls. A user message that only carries a tool result's text or images does not
  count as a new prompt. A compaction is built exactly like a turn and follows the same rule.
- **The reasoning cache** (`[providers.<key>.quirks] reasoning_cache`, on by default for ChatGPT, OpenAI and Muse, off for
  Grok, whose backend returns no encrypted items). It keeps each conversation's encrypted items at their verified
  positions, in `~/.splice/state/heads/<key>/reasoning/`, so the items survive a restart and go back in front of the
  matching tool calls even though Claude Code never held them. Encrypted reasoning stays in that server-owned history:
  Claude Code receives only the readable summary, never an opaque block that would draw an empty "Thinking…" row. A
  compaction ends the conversation's cached reasoning.

```toml
[daemon]
replay_reasoning = false
```

On `anthropic-passthrough`, Claude Code itself carries the thinking blocks in its history and splice passes them back
verbatim. A provider whose upstream verifies signatures drops thinking that upstream did not sign. Old transcripts that
carry splice's legacy `redacted_thinking` envelope (tagged `splice-reasoning`, version 1) are still read.

Cache implications. The prompt-cache key is `splice-` plus the first 32 hex characters of the SHA-256 of the
conversation's first user message, so it stays the same for the whole conversation whatever replay does. With replay on,
each request repeats the previous one's input and appends to it. With replay off, the first request after a new prompt
leaves out reasoning items the previous request carried, so it differs from that request at the first item dropped; how
much of the cache that costs depends on the backend. The [cache-replay experiment](architecture-and-troubleshooting.md#the-cache-replay-experiment)
records why replay ships on.

### Effort

The effort a turn asks for, strongest first: an explicit effort in the request body, then Claude Code's `/effort`
picker (sent as a thinking budget and mapped to the provider's vocabulary), then the configured `effort`, then `high`.
Splice then applies the provider's limits: a visible summary raises `minimal` to `low`, a provider's own vocabulary
floors the word (Kimi has low, high and max), and a model that refuses `max` gets `xhigh`. Effort is part of the prompt
cache key, so splice never varies it by turn type; a compaction runs at the session's own effort and model.
[Reasoning effort](providers-and-accounts.md#reasoning-effort) has the configuration layers.

Where it shows: Claude Code's status line prints the session's effort level beside the model (`● <model>·<effort>`);
the request body in a trace or a wire capture carries what was actually sent (`reasoning.effort` on Responses,
`reasoning_effort` on chat, `output_config.effort` or a thinking budget on passthrough); `splice doctor --json` reports
the configured `effort` under `topology.daemon`. Claude Desktop's reasoning picker is covered on
[Claude Desktop](claude-desktop.md#the-model-catalog-and-reasoning-picker).

## Honest errors

A failed turn must look failed. Claude Code decides whether to retry, keep a summary or show an answer from how the
stream ends, so splice keeps three invariants (the code calls them L2 to L4; L1, the old replay lock, is retired).

### How a turn can end

One class owns every ending of the Anthropic stream, and there are exactly three:

| Ending | What Claude Code receives | When |
| --- | --- | --- |
| Clean stop | `message_delta` with a `stop_reason`, then `message_stop`. `stop_reason` is `tool_use`, `max_tokens` (an incomplete answer), the provider's own `stop_sequence`, or `end_turn`. | The provider finished. |
| Failure | Before any byte: an HTTP error status with the body `{"type":"error","error":{"type":"<wire type>","message":"[splice] …"}}`. After the stream began: the same JSON as an SSE `event: error` frame. | A provider failure, a cut stream, a refusal, a turn splice ended. |
| Abandon | Nothing. | The client is gone; nothing is written to a closed connection. |

So a provider that cuts off mid-answer, a stream that ends without its completion event, or a refusal after partial
output always arrives as an error event, never as a short answer with `end_turn`. A non-streaming request gets the same
verdict as one JSON body. The error `type` is the Anthropic wire type the failure maps to (`overloaded_error`,
`rate_limit_error`, `api_error`, `authentication_error`, `permission_error`, `invalid_request_error`, `not_found_error`),
because that type is what decides whether Claude Code retries.

Every line splice writes for a person starts with `[splice] ` and names the command and what happened, for example
`<head> reached <window>, which resets <time>` followed by what happens next. The trace records the same sentence in the
turn's `failure_sentence`.

### Empty answers and no fake summaries

Empty in, empty out: splice never invents a summary or an answer. The only text it writes itself is error lines, its
`[splice]` notices and `[… omitted …]` markers.

| Turn shape | What happens | Outcome tag |
| --- | --- | --- |
| No text and no tool call, but the model reasoned | The reasoning summary (40 characters or more) is promoted to a text block, so a compaction still gets its summary. This is model content, moved, not written. | `ok` |
| A compaction that produced nothing usable | An `overloaded_error`, so Claude Code retries on its backoff instead of storing a blank summary. | `empty_compact` |
| The model closed an empty message, or used all of the client's `max_tokens` before a block opened | A clean ending, so the client does not re-send the same request. | `empty_message` |
| Nothing at all reached the client | An `overloaded_error` (an `api_error` here made Claude Code re-send identically until it gave up). The daemon log records the upstream's shape: `[gateway] empty-turn shape compact=false …`. | `empty_model` |

A turn whose thinking already streamed is not empty, even with no text.

### Retries are total

Every failure gets a plan. One decision table, keyed by what failed and how far the turn had got, picks the next step;
known failures have specific budgets and anything unrecognised is tried once more and then ends with its honest line.
No layer multiplies another's tries: a turn ends within 24 sends outside of holds, whatever happened.

| Failure | What splice does |
| --- | --- |
| Throttle with no window or reset named | Moves the turn to a free pooled login before any content reached the client; otherwise waits 2, 4, 8, 16, 30, 30 and 30 s (two minutes, shared across logins), then ends retryable. |
| Burst limit stated at 15 s or less | Waits 2, 4, 8 and 15 s, then holds. |
| Overload with no time stated | Waits 2, 4, 8, 15 and 30 s; a model still loading is asked every 60 s, up to 5 minutes. |
| Server error before the stream began | Re-sent after 200, 400 and 800 ms. |
| Provider unreachable | Waits 1, 2, 4, 8, 16, 30, 30 and 30 s, which outlasts a local model server's restart. |
| Stream torn, stalled or server error mid-answer | Up to 5 recoveries, each continuing from what arrived (a re-anchor); a planned socket rotation has its own count of 12. |
| Stream closed before any event, or no first byte | Sent fresh twice. |
| Empty answer | Asked again once. |
| Stale reasoning refused | Sent once without it. |
| Login rejected (401) | Renewed once per turn, by up to 3 token exchanges 2 s and 4 s apart. |
| Stated reset or plan limit | A wait within 15 s is waited out; a later one becomes a hold (below). |

A hold keeps the turn open until the stated reset or until a login frees, probing on a schedule; it ends after seven
days or three missed resets, or is handed back to Claude Code when the session's own timeout cannot hold it. A wait of
10 s or more is announced when it starts. No login switch and no fresh resend happens once answer content has reached
the client. The same table drives the Throttles section of
[Architecture and troubleshooting](architecture-and-troubleshooting.md#throttles-and-account-pools).

### Idle is a probe

Silence is never a verdict. Splice holds a turn whose model is thinking without output, and acts only on a path it has
found dead:

- **Before the client has seen content**, silence up to `firstByteTimeoutMs` (90 s) is prefill or reasoning. Past it the
  watchdog asks whether the connection is still alive; an alive path is held, never reaped, up to the whole-turn cap
  (`upstreamTimeoutMs`, 30 minutes). A compaction has no first-output tier at all.
- **After content**, `streamIdleMs` (90 s) is the mid-output tier, asked the same way. A provider measured to continue
  from a prefill can be resumed after `stallReanchorMs` (20 s) of mid-answer silence.
- Model, tool and reasoning events renew the timer; transport keepalives do not.
- Toward Claude Code, splice writes an SSE comment (`: ping`) every 2 s so a vanished client is noticed at once, and a
  real `ping` event after 30 s of silence so Claude Code's own stream watchdog keeps counting progress.
- With `progressLine` on (the default), a quiet turn also shows a notice such as `[splice] No answer from <head> yet, <time>
  into the turn` in a signed thinking block. It describes the wait, never the model's thinking. Turn it off with
  `progressLine = "false"` in `[defaults]`.
- With the same setting on, if Code Mode is still receiving a script after 8 s without a client frame, a fresh input
  fragment can trigger a signed “Receiving tool input” notice. It can repeat at most once per 24 s. It exposes no
  script text and does not mean the tool has started. A Write that is already streaming needs no notice.
- When a request carries a field splice does not know, the turn runs without it and its answer opens with
  ``[splice] This turn went to <head> without `<field>`, because splice does not know the field or its value.`` A
  session reads that once per field. Side queries, subagents, compactions, auto-mode reviews and callers that do not
  stream or name no session are not told in their answer; `splice doctor`, `daemon.log` and the provider's glass on the
  console's Providers page name the field for all of them, on the gateway and on a
  `[heads.<key>]` listener alike. `progressLine` does not turn this line off.

## Wire capture

The wire tap keeps the last N upstream **request bodies** a head sent, exactly as each round posted them, in the daemon's
memory. Every round counts, re-anchor and tool-search rounds included. It is off on every head (`wireTap = 0`) and is
turned on per head only, because a body carries the whole conversation:

```toml
[heads.example.overrides]
wireTap = "20"
```

Restart the daemon after setting it. Nothing is written to disk, a restart forgets what was kept, and `splice doctor`
names the head on every run while the tap is on (`wire-tap:<head>`). The tap holds bodies only, no headers and no
responses; use the [trace](#traces-and-transcripts) for those.

```bash
splice wire claudex                # every kept body, oldest first
splice wire claudex --last 3       # the newest three
splice wire claudex --json | jq '.records[-1].body | fromjson | .model'
```

`splice wire <head> [--last N] [--json]` reads the configured head's port from `splice.toml` and asks that port's
`GET /wire?last=N` with the management key, so the daemon must be running. The text form prints a header line,
`splice wire <head> (<n>/<keep> kept upstream bodies, oldest first)`, then for each record a line
`── <ISO time>  session=<id>  model=<upstream model>[ compact]  <n> bytes` followed by the body verbatim. With nothing
sent since boot it says `no upstream request since the daemon started`. `--json` prints the payload as served:

```json
{ "key": "claudex", "keep": 20, "records": [
  { "ts": 1764400000000, "session": "…", "model": "gpt-6-sol", "compact": false, "body": "{…}", "turn_id": "…" } ] }
```

`turn_id` joins a record to its perf row and trace. With the tap off, the head answers 404 and the console route
`GET /api/heads/<head>/wire[?last=N]` answers 409, both with
`wire tap is off for head <key>: set [heads.<key>.overrides] wireTap = N (bodies to keep) and restart`; an empty list
therefore always means the tap is on and nothing has gone out yet. Bodies are not redacted: they are what the provider
received. Errors go to stderr prefixed `splice wire:`, so `--json | jq` never reads a refusal.

## Traces and transcripts

### Trace files

Every head records a full trace of each turn, on by default: the client's request, every upstream attempt with its
request and response, and the answer the client got. Opt a head out with `[heads.<key>.overrides] trace = "false"` and a
restart, or switch saving off and on live with `PUT /api/heads/<head>/capture` (`{"enabled": false}`); `splice doctor`
names every head whose trace is off.

| Property | Value |
| --- | --- |
| Files | `~/.splice/state/trace/<head>-YYYY-MM-DD.jsonl`, one per head per UTC day, owner-only; bodies are in shared daily packs beside them (`.bodies2`) |
| Size | A day file rolls to `.1`, `.2`… past 512 MiB; a body longer than `traceMaxBodyChars` (16 Mi characters) is cut and marked `truncated` |
| Retention | Whole days are removed at UTC midnight, at start and on the first write of a new day. `traceRetentionDays` applies when you set it; otherwise traces follow the history window (`historyRetentionDays`, 35 days on a fresh install) |
| Redaction | Header values whose name contains auth, key, token, secret, cookie, session, credential, signature, password, turn-state or account read `[redacted]`, and the same names are masked inside bodies, streams and failure text. Conversation content is kept as sent |

Each line starts with `kind` (`attempt` or `turn`), `turn` (a 12-hex turn id), `ts`, `head`, `session`, `model` (what
went upstream), `clientModel` (what Claude Code asked for) and `compact`.

- An **`attempt`** record is one upstream send: `round`, `attempt`, `transport` (`http` or `ws`), `url`; `request`
  with `headers`, `body`, `truncated`, `bodyChars` and `bodySha256` (taken before any cut); `response` with `status`,
  `headers` and `text` when an answer came back; `failure`; `durationMs`.
- A **`turn`** record is written once, at the end: `client` (`method`, `path`, `headers`, `body`), `answer` (`status`,
  `stream`, `body`), `outcome`, `failure_sentence`, `rounds`, `attempts`, and `perf` with the turn's marks and counters.

### `splice trace`

```bash
splice trace claudex                       # the last 20 turns, one line each
splice trace claudex --last 100 --session 3f2a
splice trace claudex --turn 9c41d07e2b1a   # one turn in full
splice trace claudex --turn 9c41d07e2b1a --json
splice trace claudex --purge               # delete this head's trace files
```

`splice trace <head> [--last N] [--session S] [--turn ID] [--json] [--purge]` reads the files directly; the daemon need
not run. `<head>` must be in `splice.toml`. `--last` defaults to 20. `--session` matches the start of the session id.
The table prints `<time>  <turn>  session=<8 chars>  model=<model>[ compact]  <outcome>  rounds=R attempts=A
total=<ms>ms`, oldest first, and a turn still running shows `(open)`. `--turn` prints each upstream attempt (request
headers, body with its size and SHA-256, response headers and text), then the client's request, the answer and the
outcome with its perf marks. `--json` prints the raw records. A request that would need more memory than the CLI's
heap is refused with a hint to use a smaller `--last` or `--turn`.

### Console: Activity and the request view

**Activity** (`/activity.html`) lists the newest requests for the chosen window (`5h`, `7d` by default, or `30d`), re-read
every minute. Filters come from the URL (`?session=`, `?project=`, `?account=`, `?model=`, `?provider=`, `?q=`) or the
`/` finder, which also searches what was sent or returned. Its **Latest requests** columns:

| Column | Shows |
| --- | --- |
| Time | Clock time today, else day and time |
| (lamp) | Green OK, grey cancelled, red failed |
| Model | Provider colour and model name, or "Model not recorded" |
| Session | The session's name, with project and account below; a failed or cancelled row leads with its outcome word |
| First token | Time from arrival to the first upstream byte (`first_byte`) |
| Duration | A bar of waiting then streaming, and the total (`total`) |
| Output | Output tokens |
| API value | What the turn would cost at API rates (`plan_value_usd + cost_usd`) |

Outcome words map the [outcome tags](#outcome-tags): `empty_message` reads "Empty response", `client_abort` and
`error:stopped` "Cancelled", `error:restarted` "Cut by restart", `error:rate-limited` "Rate limited",
`error:conn-reset` "Connection reset", every other failure "Failed".

Opening a row shows its outcome (for a failure, the provider's own words when it gave any), three timings (Sent to
provider, Time to first token, Duration), the token split (input, cached, cache written, output), cost, time waited in
line (`admit_held_ms`), concurrent turns at arrival (`inflight`), provider, account, session, project, where it came
from (Claude Desktop or Terminal), request size, retries and whether it was a compaction. **Full request** opens the
trace for that turn with a **Sent** / **Attempts** / **Returned** switch: the request with its headers (redacted values
read "Redacted") and body, each attempt's host, status, duration and timeline, and the answer with its stop reason.
Bodies load page by page. When there is no trace it says why: deleted, not saved for this command, older than the
retention, or no records. The rest of Activity is on [Console and sessions](console-and-sessions.md#activity).

### Transcripts

Claude Code writes its own transcripts at `<config dir>/projects/<cwd slug>/<session id>.jsonl`. Splice only reads them:
the console's **Sessions** page shows a conversation through `GET /api/sessions/<id>/transcript` (pages of up to 500
messages, credential shapes masked, subagent records skipped), searching the session's own head folder, then
`~/.claude`, then every other head's. Turn the view off with **Settings → Storage → Show conversations in Sessions**
(`transcriptView`).

`splice session read <name>` is a different thing: it prints the live terminal screen of a seat that `seatd` runs
(`--capture` for its capture text, `--since <hash>` to print `(unchanged)` when nothing moved). See
[Peers and harnesses](peers-and-harnesses.md#splice-session).

## Performance records

Every turn writes one row to its key's performance file when it ends. Collection is on by default
(`perfCollectionEnabled`); **Settings → Storage → Request timings** turns it off or sets the archive length.

| Property | Value |
| --- | --- |
| Live file | `~/.splice/state/<key>-perf.jsonl`, rotated to `.1` at 64 MiB |
| Archive | each rotated generation is copied to `~/.splice/state/perf-archive/<key>-perf.jsonl-<UTC stamp>` and swept by the history window |
| Writes | asynchronous and best-effort: a turn never fails on its row; a torn line is healed, and rows lost are counted (`async_io_drops`) |

### Row fields

Absent usually means zero or not applicable. Times in the marks and counters are milliseconds since the request
arrived.

| Field | Meaning |
| --- | --- |
| `ts` | When the row was written (epoch ms), at the turn's end |
| `model` | The model that served the turn |
| `outcome` | The [outcome tag](#outcome-tags) |
| `compact` | A compaction request |
| `session`, `session_id` | The first 8 characters of the session id, and the whole id |
| `turn`, `turn_id`, `capture` | The trace turn id when a trace was kept, the request's turn id, and whether a trace was kept |
| `response_message_id`, `messages_hash` | Splice's message id for the answer, and a hash of the request's messages |
| `agent_id`, `parent_agent_id` | The Claude Code subagent and the agent that started it |
| `door` | Which door relayed the turn: `desktop` (Claude Desktop's Code tab), `terminal` (`claude` on the door) or `claude` (`claude` on its head, handing another head's model on) |
| `worked_for` | The session a Context Getter request served |
| `account`, `cache_cold` | The login that served it, and whether this was the session's first turn on that login |
| `cause`, `provider_message`, `provider_status`, `failure_permanent` | Why it failed, the provider's own words (redacted), its HTTP status, and whether retrying could help (0) or not (1) |
| `retries`, `attempts`, `refreshes`, `reanchors`, `empty_retries`, `post_send_retries` | The recovery the turn needed |
| `in_tokens`, `out_tokens`, `cached_tokens`, `cache_write_tokens`, `cache_write_1h_tokens`, `reasoning_tokens` | Tokens; `in_tokens` includes cached and cache-written tokens, `out_tokens` includes reasoning |
| `inflight` | Turns already running on this key when it arrived |
| `admit_wait_ms`, `admit_held_ms` | Time waiting for an admission slot; `admit_held_ms` only when a full limit held it |
| `req_bytes`, `upstream_req_bytes`, `bytes_out`, `frames_out`, `events_in` | Sizes and frame counts in each direction |
| `up_gap_max_ms`, `up_gap_end`, `out_gap_max_ms` | The longest upstream silence and the event that ended it, and the longest gap toward the client |
| `arrival_to_upstream_write_ms`, `upstream_write_to_first_byte_ms` | Arrival to the request fully sent, then to the provider's first byte (null when not observed); WebSocket turns carry `arrival_to_ws_send_accepted_ms` and `ws_send_accepted_to_first_fragment_ms` instead |
| `speed_asked`, `speed` | The speed tier asked for and served |
| `local_step`, `activity_query`, `compare` | A code-mode step answered without a model call, a question answered by splice itself, a Compare models send |

The marks, in pipeline order, are `recv`, `parse`, `build`, `gate`, `headers`, `first_byte`, `first_frame`,
`first_delta`, `stream_end`, `finish` and `total`. A retry overwrites a mark; the `first_*` marks are set once.
`splice perf schema --json` prints the machine schema of everything the query service reads.

### Outcome tags

`ok` and `empty_message` are clean. `client_abort` and `error:stopped` are cancellations. `?` is an unattributed row,
such as a liveness probe. Everything else is a failure: `empty_model`, `empty_compact`, `error:cancelled`,
`error:turn-cap`, `error:restarted`, `error:at-capacity`, `error:refused`, `error:unexpected`, `error:rate-limited`,
`error:rate-limit-relayed`, `error:plan-limit`, `error:all-accounts-exhausted`, `error:budget-blocked`,
`error:auth-missing`, `error:upstream-failed`, `error:upstream-frame-too-large`, `error:conn-reset`, the three
`error:compaction-preflight-*` tags (see [Compaction statistics](#compaction-statistics)), and `failure:<wire type>` for
a provider error by its Anthropic type. Only rows from before October 27, 2026 carry `error:rate-limit-relayed`.

### `splice perf`

```bash
splice perf                 # the last 24 hours, per key
splice perf --window 1h     # or 24h, 7d
```

The text form reads the files (the daemon need not run) and prints, per key, the turn and local-step counts and:
`time before first byte`, `time streaming` (first byte to stream end), `total`, each as
`p50 … ms · p95 … ms · max … ms (n=…)`; `outcomes` with the failure share; `kinds` (turn, compaction, activity query,
local step); one line per model with its failure share and total latency; `retries / refreshes`; `cache hit ratio`
(cached input tokens over all input tokens); `peak inflight`; and `record gaps` when rows were lost. `clamped` means the
files hold less than the window. Failure share counts cancelled and `?` rows in the denominator but not as failures.

For machine output, `splice perf --json` and `splice perf summary|series|diagnose|export|schema` take query options
(window, time range, head, model, outcome, session, project, account and more), and `splice perf profile
start|status|stop|capabilities` takes a JFR or native profile of the running daemon (at most 300 s). Every option is on
[CLI reference](cli-reference.md#performance-and-profiling); the [performance operator guide](../observability/README.md)
covers the query service, objectives and measurement limits. `diagnose` ranks the largest measured durations and says
that a large duration is not proof of cause.

In the console, **Activity** is built from these rows (`GET /api/perf/turns`) and **Providers** shows the 24-hour
summary (`GET /api/perf/summary?window=24h`). `splice doctor` reads the last 20 outcomes of each key, and
`splice doctor --json` includes the last 200 rows of each.

## Compaction statistics

**Doctrine.** A compaction is built exactly like a turn: the session's own model, effort, tools and system prompt, so
the provider's prompt cache still covers the transcript. Splice never shrinks a transcript, never pins a cheaper model
or effort for it, and never writes a summary itself. A compaction is refused before sending only against a known ceiling
(below). Compaction instructions are configured per project or model; see
[Providers and accounts](providers-and-accounts.md#gateway-headers-standing-prompts-and-compaction-text).

**How splice recognises one.** Each request's system prompt and last user message are scanned for Claude Code's
summariser sentences. Only the last user message is read, so a history that quotes a summary does not count. The
**shadow classifier** records, for every request, whether it was classified a compaction, whether the marker was
present, the tool count and the system prompt's length, and writes one daemon-log line:

```text
[shadow-compact] compact=true has_marker=true tool_count=42 sys_len=18311
```

It exists to catch drift in Claude Code's wording: a run of `compact=false` on what you know were compactions means the
marker moved. Read it with `splice logs | grep shadow-compact`; its in-memory ring has no route of its own.

**Outcome statistics.** Each finished compaction appends a row to `~/.splice/<head>-compact-stats.jsonl`
(`claudex-compact-stats.jsonl` for `codex` and `claudex`, `claude-grok-compact-stats.jsonl` for `grok`): `ts`, `outcome`,
`ms`, `chars`, `error` and `instructions_source` (`global`, `model:<m>`, `project:<path>`, `project:<path> model:<m>`,
or `client`). Outcomes:

| Outcome | Meaning |
| --- | --- |
| `model_text` | The model answered in text: a normal summary |
| `model_thinking`, `model_text_weak` | No usable text; the summary was promoted from the model's reasoning or from weak text |
| `tooled_no_text` | The model called a tool and wrote no text, which a compaction should not do |
| `empty_model` | Nothing usable; the client got a retryable error |
| `stream_error` | The stream failed; `error` names the wire type |

`GET /api/compact` (management key) aggregates the tail of every head's file: `total`, `by_outcome`, `by_outcome_7d`,
per-head counts and first and last timestamps, and the last 50 rows. Compactions also show as `compact: true` on perf
rows and trace records, as `kinds compaction` in `splice perf`, and as "Compaction: Yes" in a request's detail.

**Preflight refusals.** When splice has a backend-measured size for the conversation and it exceeds the model's
window, it answers HTTP 400 before sending, which is what makes Claude Code compact: `error:compaction-preflight-compactable`
(there are earlier exchanges to compact), `error:compaction-preflight-first-exchange` (a single exchange, which the
client cannot compact) and `error:compaction-preflight-compact-overflow` (the compaction request alone is over the
window). A history with no measured size, or with media, goes upstream unrefused.

## Plan usage and soft warnings

Splice reads how much of each account's limit is used from three sources: the provider's rate-limit headers on every
round, the plan windows (5-hour and 7-day) that subscription providers report, and, as a fallback for providers with
neither, the output tokens of the last five hours. The **soft warning** is a level computed from those readings:

| Level | When |
| --- | --- |
| `critical` | A rate-limit reading with nothing remaining or at 98% used or more; a live plan window at 98% or more; or, on the fallback, five-hour output at or over `usageWarnTokens5h` |
| `warn` | The worst reading at or over `usageWarnPct` |
| `ok` | Otherwise |

When both rate-limit headers and plan windows report, the worse one wins; a window whose reset has passed is ignored.
The warning never blocks or slows a turn.

| Key | Default | Effect |
| --- | --- | --- |
| `usageWarnPct` | `80` | The warn threshold in percent, 0 to 100. `0` turns `warn` off; `critical` still fires. Env `SPLICE_USAGE_WARN_PCT`. **Settings → Usage alerts → Alert threshold** |
| `usageWarnTokens5h` | `0` (off) | Five-hour output-token budget for providers without plan limits. Env `SPLICE_USAGE_WARN_TOKENS_5H`. **5-hour token alert** (advanced) |
| `quotaPoll` | `auto` | `off` stops the plan-usage pollers; usage then comes only from each round's headers. Env `CLAUDEX_QUOTA_POLL`; restart |
| `quotaPollIntervalMs` | `300000` | How often a subscription account's usage endpoint is read. **Plan usage refresh** |

The first two are read on every ask, so a change applies at once:

```toml
[defaults]
usageWarnPct = "90"
usageWarnTokens5h = "5000000"
```

Where it shows:

- **Claude Code's status line**: a yellow `⚠ NN%` for `warn`, a red one for `critical`. The status line weighs the
  current rate-limit reading and the five-hour fallback; plan windows draw as their own bars (yellow at 60%, red at 85%).
- **`GET /api/usage`** (management key): each command's `usage.warn` as `{level, pct, source, reset}`, where `source` is
  `ratelimit`, `quota_5h`, `quota_7d`, `tokens5h` or `none`, and `reset` is when that window turns over. A provider refusal
  still pending forces `critical` at 100 with source `provider_reset`.
- **`splice usage --json`**: every provider's logins and their plan windows as one document.

**Alerts and budgets.** The soft warning is separate from both. Login alerts fire when the last login that can serve a
command passes 80% of a limit and when no login can serve it, each said once, and go to the program named by
`[daemon] alert_command` and the webhook saved under **Settings → Usage alerts → Send alerts to**. A daily dollar budget per command
(`budgets.json`, action `warn` or `block`) is described on [Console and sessions](console-and-sessions.md#daily-budgets);
a `block` budget refuses the turn with outcome `error:budget-blocked`. A team server's per-person budgets are on
[Team server mode](team-server-mode.md#budgets-and-usage).

## Prometheus metrics

Two scrape surfaces exist, and they never mix: the daemon's own operator metrics, which carry no identity, and a team
server's per-person metrics.

### Operator metrics: `GET /api/perf/metrics`

Off by default. Turn it on and restart:

```toml
[telemetry.operator]
prometheus_enabled = true
```

The route is on the control port (loopback only). Its bearer is the metrics key, which opens this route and no
other; the management key and the console key also work. With the export on, the daemon writes the metrics key to
`metrics-key` beside `mgmt-key` (0600) at start:

```bash
curl -s -H "Authorization: Bearer $(cat ~/.splice/state/metrics-key)" http://127.0.0.1:3096/api/perf/metrics
```

For a Prometheus that runs as its own user, copy the file where that user can read it and point the job at it:

```bash
sudo install -o root -g prometheus -m 0640 ~/.splice/state/metrics-key /etc/prometheus/splice-metrics.key
```

```yaml
- job_name: splice
  metrics_path: /api/perf/metrics
  authorization:
    credentials_file: /etc/prometheus/splice-metrics.key
  static_configs:
    - targets: ["127.0.0.1:3096"]
```

The key is derived from the management key, so rotating that key changes it: copy the new file, or the scrape
answers 401.

It answers `text/plain; version=0.0.4` with `# TYPE` lines and samples. It answers 404 while disabled, and 503 with
`# splice Prometheus scrape unavailable: <state>` while the sample is not ready (`unsampled`, `busy`, `oversize`,
`stale`, `closed`, `source_failed`). The text is rendered every 5 s by the export worker, never by a scrape, is stale
after 15 s, and is capped at 256 KiB: when everything does not fit, gauges and counters come first, then the
histograms with the most observations, and a series that does not fit is left out whole. Only series that have
observations appear; gauges always do.

Names are `splice_<id>`; counters add `_total`; an id ending in `_ms` becomes `_seconds` and its values are seconds.
Histograms have the usual `_bucket{le=…}`, `_sum` and `_count`, with buckets from 0 to 600 s. Labels: `head`,
`work` (`client`, `compact`, `tool`, `compare`, `local`, `runtime`, `instrumentation`, `upstream`), and where known
`model`, `transport` (`sse`, `ws`, `websocket`, `http`, `local`, `mcp`), `outcome` (`good`, `bad`, `cancelled`,
`refused`, `unknown`), `streaming`, `local` and `compact`. No request, session, project, account or trace id is ever
a label. A family is capped at 256 series at the source and a run keeps at most 1,536 series; values beyond that
count in `splice_export_dropped_total`, and series a render left out for size in `splice_export_omitted_series`.

| Family | Type | Meaning |
| --- | --- | --- |
| `splice_arrival_to_terminal_seconds` | histogram | Arrival to the turn's end |
| `splice_arrival_to_first_meaningful_content_seconds`, `…_first_reasoning_…`, `…_first_text_…`, `…_first_tool_seconds` | histogram | Arrival to the first content of each kind |
| `splice_arrival_to_first_client_byte_seconds` | histogram | Arrival to the first byte written to the client |
| `splice_queue_wait_seconds`, `splice_attempt_duration_seconds` | histogram | Admission wait; one upstream attempt |
| `splice_upstream_gap_seconds`, `splice_downstream_gap_seconds` (and `…_gap_max_seconds`) | histogram | Silences on each side of splice |
| `splice_local_read_block_seconds`, `splice_client_write_flush_seconds` | histogram | Time blocked reading upstream; flushing to the client |
| `splice_http_request_write_seconds`, `splice_http_response_headers_seconds`, `splice_http_first_body_byte_seconds`, `splice_ws_send_accepted_seconds`, `splice_ws_first_fragment_seconds` | histogram | Transport phases |
| `splice_tool_duration_seconds`, `splice_tool_queue_seconds`, `splice_tool_execution_seconds`, `splice_tool_callback_wait_seconds`, `splice_tool_buffered_seconds`, `splice_tool_cold_start_seconds`, `splice_tool_pending_reply_seconds`, `splice_tool_delivery_seconds` | histogram | Code-mode and MCP tool phases |
| `splice_self_snapshot_seconds` … `splice_self_sampler_seconds` (`snapshot`, `serialize`, `enqueue`, `write`, `read`, `export`, `query`, `compaction`, `flush`, `queue_oldest`, `scheduler_delay`, `sampler`) | histogram | The cost of splice's own instrumentation |
| `splice_requests_arrived_total`, `_admitted_total`, `_finished_total`, `_good_total`, `_bad_total`, `_unknown_total` | counter | Requests by stage and verdict |
| `splice_attempts_started_total`, `splice_attempts_finished_total`, `splice_tools_started_total`, `splice_tools_finished_total` | counter | Attempts and tool calls |
| `splice_upstream_bytes_total`, `splice_downstream_bytes_total`, `splice_upstream_events_total`, `splice_downstream_events_total` | counter | Bytes and events each way |
| `splice_input_tokens_total`, `splice_output_tokens_total`, `splice_cached_tokens_total`, `splice_missing_usage_total` | counter | Tokens, and turns whose provider reported no usage |
| `splice_usage_cache_write_tokens_total`, `splice_usage_cache_write_1h_tokens_total`, `splice_usage_absorbed_rounds_total`, `splice_usage_cut_rounds_total`, `splice_usage_no_request_total`, `splice_usage_observed_{input,output,cache_read,cache_write,cache_write_1h}_total` | counter | Usage accounting detail |
| `splice_tool_calls_per_turn_total`, `splice_tool_timeouts_total`, `splice_tool_cancelled_total` | counter | Tool outcomes |
| `splice_self_record_ns_total`, `splice_self_dropped_total`, `splice_self_failures_total`, `splice_self_bytes_written_total` | counter | Instrumentation cost and loss |
| `splice_export_dropped_total` | counter | Values dropped because the run reached its series cap |
| `splice_export_omitted_series` | gauge | Series the latest render left out to stay under 256 KiB |
| `splice_requests_live`, `splice_attempts_live`, `splice_tools_live` | gauge | In flight now |
| `splice_gate_permits`, `splice_gate_queued`, `splice_gate_limit`, `splice_gate_oldest_wait_seconds`, `splice_gate_refused`, `splice_gate_queued_cancelled`, `splice_gate_saturated` | gauge | Admission gate state |
| `splice_tool_buffered_bytes`, `splice_tool_admission_depth`, `splice_tool_admission_capacity`, `splice_tool_occupied_cells`, `splice_tool_native_span`, `splice_self_queue_depth` | gauge | Tool pool and instrumentation queue |
| `splice_runtime_heap_used_bytes`, `…_heap_committed_bytes`, `…_heap_max_bytes`, `…_nonheap_used_bytes`, `…_nonheap_committed_bytes`, `…_rss_bytes`, `…_pss_bytes`, `…_direct_bytes`, `…_mapped_bytes` | gauge | JVM and process memory; `…_pss_bytes` is read again once a minute |
| `splice_runtime_cpu_ratio`, `splice_runtime_cpu_ns`, `splice_runtime_system_load`, `splice_runtime_gc_count`, `splice_runtime_gc_pause_seconds`, `splice_runtime_allocation_bytes`, `splice_runtime_allocation_bytes_per_second` | gauge | CPU, load, GC and allocation |
| `splice_runtime_threads`, `…_platform_threads`, `…_virtual_threads`, `…_fd_count`, `…_fd_limit`, `…_dispatcher_lag_seconds`, `…_executor_queued`, `…_executor_active`, `…_tools_active`, `…_processes_active` | gauge | Threads, descriptors and executors |
| `splice_runtime_http_connections`, `…_http_connections_idle`, `…_http_calls_queued`, `…_http_calls_running`, `…_connections`, `…_connections_idle`, `…_connections_reused`, `…_connect_wait_seconds` | gauge | Upstream HTTP client pool |
| `splice_runtime_tool_capacity`, `…_tool_queued`, `…_tool_pending_replies`, `…_tool_oldest_reply_seconds` | gauge | Tool worker pool |
| `splice_runtime_file_io_{accepted,completed,failed,failed_writes,dropped,pending,running,scheduled,queued,peak_pending}`, `…_file_io_queue_wait_seconds`, `…_file_io_run_seconds`, `…_file_io_peak_queue_wait_seconds`, `…_file_io_peak_run_seconds` | gauge | The asynchronous file-write lane that perf rows and traces use |

`GET /api/perf/export/status` (same key) reports whether Prometheus and OTLP are on, the configured protocol and
signals (headers read `[redacted]`), queue depth, drops and worker failures. When `perf_collection_enabled` is off the
exporters run but receive nothing.

### Team server metrics: `GET /server/metrics`

On a team server's listener (`[server] listen`), always on while the server is open, for a live key whose person is in
`[server] admins` (and whose address is inside `admin_cidrs` when that is set). Families, with `person` and `team`
labels (prefix `[server] metrics_prefix`, default `splice_server_`):

| Family | Type | Meaning |
| --- | --- | --- |
| `splice_server_requests_total` | counter | Requests ended, by `command` and `status_class` (`2xx`, `4xx`, `5xx`) |
| `splice_server_tokens_total` | counter | Tokens billed, by `kind` (`prompt`, `cached`, `completion`) |
| `splice_server_ended_by_limit_total` | counter | Turns a limit ended between two of their rounds, by `limit` (`person_budget`, `team_budget`, `tokens_per_minute`, `provider_budget`). Each is also a `2xx` request above |
| `splice_server_ttft_seconds` | histogram | Arrival to first word |
| `splice_server_duration_seconds` | histogram | Arrival to the end of the answer |
| `splice_server_prefill_tokens_per_second`, `splice_server_decode_tokens_per_second` | histogram | The model server's own prefill and decode speed |
| `splice_server_stream_stall_seconds` | histogram | Longest wait for the upstream's next words |
| `splice_server_inflight`, `splice_server_inflight_limit` | gauge | Requests in flight per person, and that person's cap |

Counters start at zero with the daemon. Setup and the access rules are on
[Team server mode](team-server-mode.md#prometheus-metrics).

## OTLP telemetry

The daemon can push the same operator observations to an OpenTelemetry collector. All five keys live in
`[telemetry.operator]`, are read once at boot, and are also on **Settings → Monitoring** (advanced):

| Key | Default | Allowed |
| --- | --- | --- |
| `otlp_endpoint` | `""` | An `http` or `https` base URL with a host; no credentials, query or fragment. Splice appends `/v1/metrics`, `/v1/traces` or `/v1/logs` for `http/protobuf`; for `grpc` the path must be empty |
| `otlp_protocol` | `http/protobuf` | `http/protobuf` or `grpc` |
| `otlp_signals` | `""` | A comma-separated subset of `metrics`, `traces`, `logs` |
| `otlp_headers` | `{}` | A JSON object of string values, as a TOML string: at most 16 headers; `host`, `content-length`, `content-type`, `connection` and `transfer-encoding` are refused |
| `prometheus_enabled` | `false` | See [Prometheus metrics](#prometheus-metrics) |

Export runs only when both the endpoint and at least one signal are set. A bad value disables operator export with a finding at
`telemetry.operator.<key>` that never repeats the value. No `OTEL_*` environment variable is read.

```toml
[telemetry.operator]
otlp_endpoint = "http://127.0.0.1:4318"
otlp_protocol = "http/protobuf"
otlp_signals = "metrics,traces,logs"
```

A collector that needs a token takes it in `otlp_headers`, never in the URL:

```text
otlp_headers = '{"Authorization":"Bearer <token>"}'
```

| Signal | What is sent |
| --- | --- |
| `metrics` | The families in the Prometheus table, every 5 s, as cumulative counters, gauges and explicit-bucket histograms in seconds. OTLP names have no `_total` suffix. |
| `traces` | Spans `splice.request`, `splice.attempt` and `splice.tool` (kind `INTERNAL`, status OK when the outcome is good, else ERROR with no description), plus code-mode spans renamed `splice.tool`. |
| `logs` | One INFO record per observation, its body the event kind (such as `REQUEST_FINISHED`), event name `splice.<kind>`. |

Every record carries the resource attribute `service.name = "splice"` (no version, host or user), the instrumentation
scope `splice.operator`, the same eight dimensions as the Prometheus labels, and numeric measurements named by their
export name (such as `splice_arrival_to_terminal_seconds`). **What is never exported**: prompts, completions, tool names,
arguments or results, error text, URLs, and session, project, account, tool or request ids. No setting adds content.
Each export tries twice with a 750 ms timeout; a failed span or log batch is dropped and counted, and metrics catch up as
cumulative totals on the next cycle. A team server also pushes its per-person `splice_server_*` families (scope
`splice.server`) to the same collector when `metrics` is among the signals.

**Server-mode relay.** A team server can also forward each laptop's own Claude Code telemetry to your collector:
`[server.telemetry] forward_to` opens `POST /server/otlp/v1/{logs,metrics,traces}` on the listener for any live key.
The server removes any identity attributes the client set and stamps the key's person and team on every resource
(`splice.person`, `user.email`, `splice.team` by default, renamable under `[server.telemetry.identity_attributes]`),
then forwards with only `Content-Type`, so a person's key never leaves the server. A laptop launched against the server
turns on Claude Code's metrics and logs exporters toward the relay and clears `OTEL_LOG_USER_PROMPTS`, so prompt text is
not exported. Configuration and the full contract: [Telemetry relay with identity
attributes](team-server-mode.md#telemetry-relay-with-identity-attributes); exporter internals and dashboards:
[exporters](../observability/exporters.md), [objectives](../observability/objectives.md),
[measurement contract](../observability/measurement-contract.md) and the
[observability troubleshooting guide](../observability/troubleshooting.md).

## splice doctor

```bash
splice doctor                                       # checkup; a fix under every failing check
splice doctor --live                                # also a small streamed tool call to each local runtime
splice doctor --json                                # the report as JSON on stdout
splice doctor --json --with-logs --out report.json  # a shareable file, owner-only, with the log tail
```

Each flag may appear once; `--with-logs` and `--out` need `--json`. The exit is 0 when no check FAILs (warnings and notes
never fail it), 1 when one does or the arguments are wrong. Only `--live` sends a request anywhere, and nothing is
uploaded. The text report lists passing checks as one dim line each and expands every warning and failure with its
detail and a `fix` line, then ends `N issue(s): fixes listed above. Re-run splice doctor after.`, `No blockers (N
warning(s) above).` or `Everything checks out.` A check that crashes becomes a FAIL row of its own instead of ending
the run.

| Section | Checks, and what a failure or warning means |
| --- | --- |
| **prerequisites** | `claude settings` and `claude state` (WARN for an unreadable shared settings file or `~/.claude.json`); `java`; `claude` (FAIL: Claude Code is not on PATH); `curl` and `bash` (FAIL: the launcher and installer need them); `gh` (note only: release provenance checks are skipped without a signed-in `gh`); `claude on PATH` (whether splice's launcher wraps it and what it resolves to; WARN when the program is lost, fix `splice claude use`). |
| **installation** | `jar` (FAIL: unreadable); `shim` (FAIL: the launcher is missing, dangling or unreadable, every command needs it; WARN: stale, fix `reinstall splice's launcher`); a `wrapper` row per command (FAIL: not linked, fix `splice install --all`; WARN: a different file or link owns `splice`, fix `replace_splice` saves it before replacing it, or a link names no head); `PATH` (FAIL: `~/.local/bin` is not on PATH, with the line to add); `code mode`, while a provider has it on (FAIL: this build holds no code-mode host for this machine, as a jar built on another one without `-Psplice.allPlatforms=true` does, so models that run tools only through code mode fail every tool call; fix: install this machine's release build, or build with that flag; WARN: no build holds a host for this machine, an Intel Mac). |
| **tools** | `seatd`, `claude-desktop`, managed settings, `agy`, the Antigravity shim, `codex` and its peer hooks, `systemd` for the MCP hub. FAIL only when `seatd` is missing (fix `splice setup --update`). WARN when Splice's copy of `seatd` is older than this release needs, Desktop is set up but missing, or a shim or hook is stale (fix `splice setup --update`). Also WARN when the running `seatd` daemon is an older build than the program: back up its database and restart it yourself ([Moving to seatd 0.3.0](getting-started.md#moving-to-seatd-030)). |
| **configuration** | `topology` (FAIL: `splice.toml` does not parse, a head names a missing provider, two heads claim one port, or an auth kind cannot ride its dialect; WARN: an ignored setting, an unusable `state_dir`, a value to move to its provider, fix `splice check-config --fix`); `model-slot:<head>:<slot>` (a tier maps to a model the provider does not serve); `system-prompt:*` and `project-prompt:*`; `wire-tap:<head>` while a tap is on; `trace:<key>`, per head and per provider no head runs, while its trace is off (the row names the table that turns it off) or waits for a restart; `local:<provider>` per local runtime, for the rows the gateway and every head on it serve (not answering, model missing, context window over what it serves); `window:<provider>`; `budgets` (WARN: a row of `budgets.json` that is not in force, or a file that does not parse, so no budget applies); the `claude` and `desktop` lanes (WARN: quit and reopen Claude Desktop to apply splice's configuration). |
| **daemon** | `daemon` (stopped is a note; WARN: slow to answer `/health`, fix `splice logs`; WARN: something else answers on the control port, fix `lsof -iTCP:<port> -sTCP:LISTEN`; WARN: running a different version than this CLI, fix `splice restart`); `head <key>` port listening; `heads` (FAIL: some failed to start, fix `splice restart` then `splice logs --provider <key> --tail 50`); `turn path` (FAIL `WEDGED`: requests are accepted and never answered, fix `splice restart`); `Claude Code` version drift; `MCP hub` (WARN: its front is not answering on 127.0.0.1:3095); `provider <key>` (WARN: turns ran without a request field splice does not know, with the count, fix `splice upgrade`; or the gateway could not start it); `topology` (WARN: `splice.toml` changed since boot, fix `splice restart`); `mgmt-key` (FAIL: missing or unreadable while the daemon runs, so admin routes answer 401); `state dir` and `logs dir` (FAIL: not writable, or out of space). |
| **auth** | One row per head, and per provider no head runs: an API key not set (fix `splice key set <ENV>`), not signed in (fix `splice login <key>`), a forwarded Claude login the provider rejected, the newest retained 401, 403 or 429 from the provider; a key set in your shell that the daemon started without (fix `splice restart`); a credential file shared with another app, so each refresh signs the other out. Missing credentials FAIL only when no head has one. |
| **accounts** | Each pooled command: which login is selected and pinned, plan windows, the last switch and why; WARN when every account is out (with the earliest reset), when the primary credential is missing, or when a native login has expired. |
| **runtime** | One pair of rows per provider. `provider <key> errors` since the restart (provider errors, errors inside splice, rate-limited turns splice held), from the gateway's counters for it (`GET /api/gateway`) plus those of any head `splice.toml` still runs on it, and `provider <key> turns`: the last 20 outcomes from its perf files, WARN when some failed recently. Both fix with `splice logs --provider <key> --tail 50`. |

**The JSON report** (`schema_version` 1) is built from an allowlist, so no field leaks by accident: `generated_at`,
versions of splice, Claude Code, the OS and the JVM; the topology's shape (dialects, auth kinds, base-URL hosts, ports,
models, never a credential); every check as `{id, status, detail, fix, fix_id, fix_kind, pending_restart}` with `id`
written `<section>/<name>`; account availability and plan windows; the last 200 perf rows per key; the state folder's
size. Free text is scrubbed: your home becomes `~`, tokens, keys, e-mail addresses, UUIDs and paths outside splice's
own folders are replaced by `<redacted:…>` markers, and names that are not plain tokens become aliases like `<head-1>`.
`--with-logs` adds the last 500 lines of `daemon.log` (from at most 1 MiB of each generation) with every line's payload
masked; with `--out` it first prints those lines so you see what leaves the machine.

### Companions

| Command | What it tells you |
| --- | --- |
| `splice check-config` | Exit 0 for clean, absent or warnings only. Exit 3 for any finding: `splice: off: <part> (line N): <reason>` means the rest can run. A bullet names a startup blocker. `--fix` opens an interactive fix session with a backup. |
| `splice check-code-mode` | The `code mode` row alone, for an installer to ask a jar before it goes live. Exit 3, with the reason and the fix, when `splice.toml` turns code mode on and this build lacks the host a build for this machine holds; exit 0 otherwise, with a line when the build lacks it and `splice.toml` gives no provider with code mode on, or when no build holds one for this machine. `install.sh` refuses a jar that answers 3 and leaves the installed one as it was. |
| `splice check-boot` | The installer's isolated boot check. Boots this jar in a scratch home, state and config on free loopback ports from a sanitized copy of the topology (no credentials, headers, prompts, telemetry or live listeners), and exits 0 only after its own `/health` is ready. Exit 3 when `splice.toml` refuses boot; exit 1 when the candidate exits or never becomes healthy, with a bounded redacted tail of the test daemon's output. `install.sh` and `release local` run it before anything live is replaced and refuse to install on a failed check. |
| `splice status` | No flags. The daemon's version and port, then a row per provider the gateway knows (`provider models upstream`) whose last column is the one thing to do: `left out: <reason>`, `not running: <reason>`, `runtime not answering on …`, `refusing every turn: …`, `out of quota until …`, held turns, or `ready`. See [the CLI reference](cli-reference.md). |
| `splice logs` | `[--provider <key>] [--tail N] [--follow\|-f]`. Reads `~/.splice/logs/daemon.log` directly (no daemon or key needed); `--provider` keeps lines tagged `[<key>]`; `--tail` defaults to 50; `--follow` polls every 500 ms and survives rotation. |
| `splice listeners` | One JSON object, `{"listeners":[…]}`: the control port, each head's port and the team server's address, as the daemon would bind them. Exit 3 when boot would be refused. |
| `splice sessions` | Every Claude Code session on the machine, the command it runs on, whether it is live, stale or gone, and for a live one the `SendMessage(to="…")` line that reaches it. `--json` for the joined registry. |
| `splice accounts [--available] [--json]` | Which signed-in accounts and models can serve a turn right now. |
| `GET /health` | No key needed (loopback only). Always `ok`, `version`, `heads`, `readyHeads`, `failedHeads`, `topologyDigest`, `topologyStale`; when they apply, `failedHeadReasons`, `turnPathStalled`, `heldTurns`, `quotaFull`, `quotaResetAtEpochSeconds`, `refusingHeads`, `clientVersionWarning`, `mcpHub`, `pid`. |

`~/.splice/logs/daemon.log` rotates to `daemon.log.1` at 64 MiB; each line is stamped `[YYYY-MM-DD HH:mm:ss.SSS]`.
`~/.splice/logs/daemon-boot.log` holds the JVM's own output from a cold start, which is where a crash before logging
starts ends up; when a cold start fails, the CLI prints its last 15 lines. **Settings → Splice → Debug logs** turns on
more detail in the daemon log.

## Troubleshooting playbooks

Each playbook lists what to look at in order, the likely cause and the fix. Start every one with `splice doctor`; when
all you know is that something stopped working, `splice status` and the newest `splice trace <head>` lines usually say
which playbook you are in.

### A turn fails or hangs

1. Read the line Claude Code shows. A `[splice] …` line is splice's own verdict and names the cause and what happens
   next; a quiet turn shows `[splice] No answer from <head> yet, …` while splice holds it.
2. `splice status`: is the command `ready`, `not running`, `refusing every turn`, or holding turns until a time?
3. `splice doctor`: a `turn path` FAIL (`WEDGED`) means requests are accepted and never answered; `provider <key> errors`
   counts provider-side and splice-side errors since the restart.
4. `splice trace <head> --last 10` for the outcome and attempt count, then `splice trace <head> --turn <id>` for the
   upstream status and response text of each attempt.
5. `splice logs --provider <key> --tail 50` around that time.

Likely causes: the provider refused or is overloaded (the response text in the trace says which), a hold waiting for a
reset, a local runtime that stopped answering. Fixes follow the cause; `splice restart` clears a wedged turn path.
A turn that is slow but alive is not a failure: splice holds a silent model until the whole-turn cap.

### The wrong model answers

1. `splice trace <head> --last 5`: `model=` is what went upstream; `--json` also shows `clientModel`, what Claude Code
   asked for.
2. On the door: `splice claude` shows the starting selector and the model list; in Claude Desktop, `splice desktop`
   shows `Last turn sent: … asked <A>, sent as <B>`.
3. `splice doctor` for `model-slot:` warnings.

Likely causes: a tier alias (`opus`, `sonnet`, `haiku`, `fable`) resolved through the provider's `model_slots`; a saved
starting selector; a session that switched with `/model`. Fix: `/model <selector>`, or set `model_slots` on the
provider ([Door and launchers](door-and-launchers.md)).

### 401 or 403 from a provider

1. The Claude Code line: `… did not accept this session's login` (run `/login`), `<head>'s login expired and could not be
   renewed` (run `<command> login`), or a 403 naming terms to accept, organization access, or a model the account may
   not use.
2. `splice doctor`, auth and accounts sections: the per-head row names the cause (`key_not_set`, `not_signed_in`,
   `login_rejected`, `provider_refused`) and the fix.
3. `splice accounts --available` for which logins can serve now.

Fixes: `splice key set <ENV>` for an API key (re-read on the next request, no restart); `<command> login` or
`splice login <head> [--label <name>]` for a splice-held login; `/login` inside the session for a forwarded Claude login.
A key exported in your shell after the daemon started is not seen: store it with `splice key set` instead
([Providers and accounts](providers-and-accounts.md#credential-locations)).

### Held by a rate limit

1. The Claude Code line: `<head> reached <window>, which resets <time>` with `This turn waits and continues then…`, or
   `Every <head> login is at its usage limit…`.
2. `splice status` (`out of quota until …`, `N turns held until …`) and `/health` (`heldTurns`,
   `quotaResetAtEpochSeconds`).
3. `splice doctor` accounts section (`every account is out`, earliest reset) and `splice accounts --available`.

Fixes: wait (the held turn continues by itself); add or sign in another login to the pool; on a Claude command,
`splice limit-reset <command>` lists the resets each login has left and `splice limit-reset <command> <login> <kind>`
spends one; `splice fallback <session> <model>` names a model a session uses while every login is held.

### Compaction loops

1. `splice perf --window 1h`: a high `kinds compaction` count for few turns.
2. `splice trace <head> --session <id>`: consecutive `compact` turns and their outcomes; `GET /api/compact` for
   `empty_model` or `stream_error` rows.
3. Perf rows with `error:compaction-preflight-*` outcomes, and the context window splice reports for the model.

Likely causes: a `context_window` larger than the backend really serves, so every turn overflows (set the model's
`context_window`; it applies without a restart); a compaction that comes back empty and is retried; a single exchange
already over the window (`…-first-exchange`), which no compaction can fix.

### Claude Desktop does not show the models

1. `splice desktop`: the mode, the door, the model list Desktop is given, `Left out:` with reasons, and whether Desktop
   still has to be reopened.
2. `splice doctor`: the `desktop` lane row and the `claude-desktop` tools row.

Fix: quit Claude Desktop completely and reopen it; it reads its configuration only at launch. A provider listed under
`Left out:` needs its sign-in or key. More on [Claude Desktop](claude-desktop.md#quit-and-reopen-desktop-after-every-change).

### The daemon will not boot

1. `splice check-config`: exit 3 lists findings. A `splice: off:` line names what is left out;
   the rest can still run. A bullet names a problem Splice cannot isolate.
2. `splice check-config --fix` to repair them interactively (the file is backed up first).
3. If the findings are clean, `~/.splice/logs/daemon-boot.log` and `splice logs --tail 100`.

### A port is already in use

1. `splice doctor`: `daemon` WARN `something on :<port> answers, but not as splice's daemon` (control port), or
   `topology` FAIL `port N is claimed by A and B` (two heads), or `heads` FAIL with `start failed: …` (a head's port).
2. `splice listeners` for the ports splice wants; `lsof -iTCP:<port> -sTCP:LISTEN` for who holds one.
3. The daemon log: `control plane could not bind :<port> …; another owns it, exiting`, or `another splice daemon serves
   on :<port>; exiting (the winner serves)`.

Fix: stop the other process, or move splice with `[daemon] control_port` or the head's `port`, then `splice restart`.
Right after a restart, `control port <port> is still bound (a daemon is still shutting down); retry in a moment` clears
by itself.

### A peer message is not delivered

1. `splice sessions`: only a LIVE session can be messaged; copy its `SendMessage(to="…")` line.
2. `splice peer status <msgId>` for the outcome and receipt; `splice peer list` for each peer's state, transport and
   unread count; `splice peer inbox --as <name>` for receipts and webhook results. `held` (status `queued`) is not a
   failure: the message waits until the session's current answer ends.
3. `splice peer webhook test <name>` for a peer delivered by webhook.

`splice peer` exits 3 when the daemon was unreachable (a retried send can arrive twice), 4 when rate limited and 5 on a
transport failure. More on [Peers and harnesses](peers-and-harnesses.md#receipts-and-status).

### An MCP server is missing from a session

1. `splice doctor`: the `MCP hub` row (off, never run, or its front not answering on 127.0.0.1:3095) and the
   `Claude Code <version>` note about plugins keeping their own servers.
2. **Settings → MCP servers** in the console: **Not shareable** lists servers that run per session and why, and **Max
   running servers** is the ceiling.
3. `systemctl --user status splice-mcp-front.socket splice-mcp-front.service` when the hub runs under systemd.

Likely causes: the server is in `[daemon] mcp_hosting_exclude`, it is a plugin's own server, the hub's front is down, or
the running-server ceiling was reached. See [MCP hub and sync](mcp-hub-and-sync.md).

## Related pages

- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
- [Console and sessions](console-and-sessions.md)
- [Providers and accounts](providers-and-accounts.md)
- [Team server mode](team-server-mode.md)
- [Disk and privacy](disk-and-privacy.md)
- [Configuration reference](configuration-reference.md)
- [CLI reference](cli-reference.md)
- [Performance operator guide](../observability/README.md)
