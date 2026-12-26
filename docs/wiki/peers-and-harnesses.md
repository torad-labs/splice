[README](../../README.md) · [Wiki Home](README.md)

# Peer Messaging, Multi-Harness Catalog & LAN Sharing

Sessions on different models can message each other, and so can Codex threads, Antigravity sessions, scripts and bots you register as peers. This page covers which channel to use for what, how peers are named, delivered to and kept honest, how splice starts and controls sessions as `seatd` seats, how teams bind sessions to roles, the harness catalog Claude Desktop and MCP sync share, the bundled Splice skills, and sharing one machine's door with your others.

[Channels](#which-channel-to-use) · [Heads that see each other](#heads-that-see-each-other) · [Identity](#peer-identity-and-addressing) · [Delivery](#how-a-message-is-delivered) · [Sender identity](#sender-identity-and-anti-spoofing) · [Retirement](#retirement-and-splice-peer-prune) · [Teams](#teams) · [Named peers](#named-peers) · [Codex threads](#a-codex-thread-as-a-peer) · [Seats](#sessions-as-seats-splice-session-and-splice-launch) · [Harness catalog](#the-harness-catalog) · [Harness peers](#harness-peers) · [Skills](#bundled-splice-skills-and-splice-plugin) · [LAN sharing](#share-a-door-on-your-lan)

## Which channel to use

Agents coordinating through splice have four channels. Use them in this order, each for its own job:

| Order | Channel | Use it for | How |
| --- | --- | --- | --- |
| 1 | Straight to the session, over Unix-domain sockets | Every agent-to-agent message between sessions, peers, Codex threads and harnesses. It arrives in the middle of the session's turn (an Antigravity session takes it when its current answer ends) | Between Claude Code sessions, Claude Desktop's included, `SendMessage` to the session's name. Otherwise the `splice-peers` MCP tools (`list_peers`, `send_peer_message`, `peer_status`) or `splice peer list\|send\|inbox\|status` |
| 2 | Claude Desktop's own session tools | Waking a Desktop session that is not running, or a message that can wait | Desktop's `send_message`, or `SendMessage` to a `local_…` id. Desktop holds either until that session's current turn ends, and shows no sent time |
| 3 | `seatd` seats, under splice's own commands | Starting, reading, screening, stopping and resuming sessions | `splice session list\|read\|screen\|stop\|resume`, the MCP tools `read_peer_session`, `stop_peer_session`, `resume_peer_session`, and `splice launch claude` |
| 4 | `seatd`'s seated messaging (`seatd send-message`, `seatd inbox send`) | Input that comes from a person, an app or a voice assistant and should arrive in the seat as the person typing | `seatd`'s own CLI. Never the agent-to-agent channel |

Splice keeps channel 1 and channel 4 apart in code: a peer send goes out only through splice's own sockets (or a harness's configured delivery), and nothing in the peer send path, the `splice-peers` tools or `splice session` runs `seatd send-message`, `seatd inbox send` or `seatd delivery-status`. A target that is a live `seatd` seat but has no splice peer socket is refused (`409`, "seat '…' has no Splice peer socket") rather than handed to `seatd` messaging. `seatd` itself is the optional runtime bundle that `splice setup`, `splice setup --update` and `splice desktop on` offer to install; see [Claude Desktop](claude-desktop.md#claude-desktop-on-splice).

The bundled [`splice-peer` skill](#bundled-splice-skills-and-splice-plugin) teaches an agent this order, which is guidance for the agent rather than something splice enforces.

## Who can talk to whom

| Participant | Seen in `ListAgents` as | Seen in `splice peer list` and `list_peers` as | How it joins |
| --- | --- | --- | --- |
| A Claude Code session on any splice head, the door, or plain `claude` | Its session name | A `seatd` seat row when it runs in a seat | Automatically, through the shared `~/.claude/sessions` registry |
| Claude Code that splice launches, or that Claude Desktop's Code tab runs through the managed wrapper | Its session name | `cc-<pid>`, labelled with its seat name when it runs in a seat | Registered by splice against the Claude Code process, at launch or, in Desktop's Code tab, at the first use of a `splice-peers` tool, which splice adds to its MCP servers |
| An Antigravity (`agy`) session in Claude Desktop's Code tab | Its session name | `agy-<session id prefix or pid>` | Registered by `splice desktop acp` against the bridge process |
| A named peer (a bot, a script, another agent harness) | The name you registered | The same name | `splice peer register <name>` or `splice peer attach` |
| A native Codex conversation | `codex-<thread id>` | The same name, transport `codex` | `splice peer codex attach`, usually from Codex's hooks |
| A live `seatd` seat with no registration | Its session name, if Claude Code registered it | The seat name, `source: "seatd"` | Discovered from `seatd list` on each listing |

```mermaid
flowchart LR
  subgraph registry["~/.claude/sessions (shared registry)"]
    R[(registry records)]
  end
  H1[claude-grok session] --> R
  H2[claudex session] --> R
  C[plain claude session] --> R
  P[named peer<br/>splice peer register] --> R
  X[Codex thread<br/>splice peer codex attach] --> R
  R -->|ListAgents / SendMessage| H1
  R --> H2
  R --> C
  S[seatd seats] -.->|seat names and pids| L[splice peer list<br/>list_peers]
  R -.->|sockets| L
```

## Heads that see each other

Ask a session on one backend to get a review from a session on another. Both appear in Claude Code's `ListAgents`, and `SendMessage` carries the request and the reply. This works across splice heads and plain `claude` sessions on the same machine.

Claude Code discovers peers through a `sessions` directory. Each head has its own config folder, which would hide the other heads' sessions, so on the first launch of each head splice links that head's `sessions` directory to the shared registry under `~/.claude/sessions`, creating the registry if plain `claude` has never run. A real `sessions` directory a head already had is moved into the registry first, so a live session stays reachable across the swap.

There is nothing to configure:

| To | Do this |
| --- | --- |
| Share sessions across heads (the default) | Nothing; `sessions` is in the default `[claude].share` list |
| Wall one head off | Put `sessions` in that head's `isolate` list |
| Turn the feature off everywhere | Remove `sessions` from `[claude].share` |

Release tests check this on a clean install.

### Transcripts and resuming across heads

Transcripts are shared the same way: `projects` is in the default `share` list, so `-r` and the resume picker on any head see the sessions every head wrote.

| You run | What happens |
| --- | --- |
| `-c` | Stays with its head: resumes the newest session that head started or resumed in the folder. When there is none, it starts a new session and says so, instead of picking up another head's |
| `-r <id>` of a session another head wrote, whose replies name a model this head does not serve | Goes on as a copy under a new id, with the copy's replies moved onto this head's model. The original stays as its head wrote it, and the launch names the new id |
| Pick a session from the picker, or `/resume` inside Claude Code | Picked before splice sees it, so splice moves that session onto the head's model in place, after keeping its original |
| `-r` on a head with `isolate = ["projects"]` | That head keeps its own transcripts; `-r` of another head's session copies it in under the same id |

The [CLI reference](cli-reference.md#installed-launchers-and-internal-process-entry-points) lists every resume form the launcher recognizes.

## Peer identity and addressing

Every peer has a stable ID, which is its registered name, and may carry a readable label. splice accepts any of these as the target of a send, a session tool or `--as`:

| Identifier | Example | Where it comes from |
| --- | --- | --- |
| Peer name (the stable ID) | `gary`, `cc-12345`, `agy-3f2a9c1e`, `codex-<thread id>` | `splice peer register`, or the name splice gives an auto-registered harness |
| Seat name | `worker-api` | The `seatd` seat the session runs in, or `--seat` at register |
| Display name | `worker-api` | `--display-name` at register; defaults to the seat name |
| Session id | a UUID, or `local_<uuid>` for a Desktop session | The peer's registry record, or the seat's host session |
| `cc-<pid>` | `cc-7788` | A live seat's Claude Code process id |
| Session-id prefix | `3f2a9c1e` | At least 8 characters of a running session's id, when nothing else matched |

A target is resolved in this order: a registered peer by name, session id, seat name, then display name; then a running registry record by exact session id, then name, then a session-id prefix of at least 8 characters; then a live `seatd` seat by seat name, host session, launch name or pid. A query that matches two records is refused as ambiguous (`409`).

`splice peer list` prints one line per peer and per unregistered live seat:

```text
worker-api (seat: worker-api · id: cc-7788 · session: local_8c1d… · transport: native-pipe)  alive  pid 7788  send-to *  webhook none  unread 0
gary (id: gary · session: 5b0e… · transport: helper)  alive  pid 41230  send-to *  webhook example.com  unread 2
```

Only the webhook's host is printed, because its path may carry a token. `--json` prints the daemon's whole answer (`GET /api/peers`): each entry has `name`, `peerId`, `displayName`, `seat` when there is one, `transport`, `sessionId`, `pid`, `alive`, `socket`, `sendTo`, `limit` (`perMinute`, `burst`), `webhook` (`url`, `enabled`, `lastOutcome`, or `null`) and `inbox` (`total`, `unread`). A seat splice discovered rather than registered also has `"source": "seatd"` and, when `seatd` reports it, `activity`.

| `transport` | Meaning |
| --- | --- |
| `native` | The peer receives on its own session's socket (Claude Code, Antigravity) |
| `native-pipe` | The same, for a Claude Desktop pipe seat |
| `helper` | splice's `peer-host` helper receives for it and keeps its journal (a named peer) |
| `codex` | A Codex thread; its helper hands each message to the thread as a turn |
| `session-only` | A live seat with no splice peer socket: the session tools reach it, sends do not |

## How a message is delivered

Messages travel over Unix-domain sockets in Claude Code's own sockets folder, `$XDG_RUNTIME_DIR/cc-socks/<pid>.sock` (on Linux without `XDG_RUNTIME_DIR`, `/run/user/<uid>` when it is yours; on macOS without it, `/tmp/cc-socks`). A socket path longer than 103 bytes moves to `/tmp/cc-socks-<uid>/`, as Claude Code's own does, and then receives no receipts. splice refuses a sockets folder that is a link, another user's or open to group or others, creates a missing one owner-only, and sets each socket it binds to 0600.

A send goes through the daemon (`POST /api/peers/self/send`), which checks it and writes one frame to the target's socket. The text arrives wrapped in Claude Code's envelope, `<cross-session-message from="uds:…" from-name="…">`, so the recipient can reply to the address it names. Checks run in this order: the body and its text (empty, or over 32,768 bytes), the `--id` against earlier sends, the target, a send to itself, the sender's `sendTo` scope, the `--pid` pin, then the send rate.

| Answer | HTTP | `splice peer send` exit | Meaning |
| --- | --- | --- | --- |
| `{"msgId", "status": "accepted", "to": {"name", "sessionId"}}` | 202 | 0 | The frame was written to the target's socket |
| `"status": "queued"` | 202 | 0 | For a Codex thread, written to its helper, which starts the turn; for a local `webhook` harness, its URL answered 202 |
| `"status": "delivered"` | 200 | 0 | A local `command` harness took the message and exited 0, or a local `webhook` harness answered another 2xx |
| `"repeat": true` | 200 | 0 | A repeat of an earlier send under the same `--id`; nothing new went out |
| `{"error": …}` | 400, 403, 409, 413 | 1 | Malformed, outside `sendTo`, ambiguous, stopped, self, an `--id` conflict, or too long |
| `{"status": "unavailable", "reason": …}` | 404, 409 | 1 | No such target, its owner exited, or it has no splice peer socket |
| `{"error": "over the send rate"}` with `Retry-After` | 429 | 4 | Wait and send again |
| `{"status": "unavailable", …}` | 502, 503 | 5 | The socket write failed, or the sender's helper is not running; a later try may pass |
| (no answer) | | 3 | The daemon is not answering; if it stopped after the request went up, the send may have gone |

### Receipts and status

A receiver answers a frame with a receipt to the frame's `from` socket: `delivered`, `held`, `unconfirmed`, `denied`, `refused`, `dropped` or `expired`. splice's own receivers (a named peer's helper, a Codex thread's helper, the Antigravity bridge) send `delivered` when they accept a message. The Antigravity bridge sends `held` first when the session is answering: the message waits, with no time limit, and `delivered` follows when the answer ends, or `dropped` with the reason when the session ends first. At most 100 messages wait; the next one is `refused` at once. Claude Code sends a receipt only when it holds, expires or drops a message, so for a Claude Code target the usual answer is no receipt.

`splice peer status <msgId>` and the `peer_status` tool read what the sender's journal holds for that send:

```bash
splice peer status 7f3c…          # first line: the outcome; second: the receipt, or "no problem reported"
splice peer status req-1 --json   # look up by your own --id, as one line of JSON
```

```json
{"msgId":"req-1","to":{"name":"worker-api","sessionId":"local_8c1d…"},"at":1792459759719,
 "outcome":"submitted","status":"delivered","reason":null,"detail":null,
 "receipt":{"status":"delivered","detail":null,"at":1792459759802}}
```

| `status` | From |
| --- | --- |
| `delivered` | A `delivered` receipt came back |
| `queued` | A `held` receipt came back, and the message's end is not known yet |
| `unconfirmed` | The receiver took the frame but could not confirm it; look before sending again |
| `accepted` | The frame went out and no receipt came back (the normal case for a Claude Code target) |
| `unavailable` | A `denied`, `refused`, `dropped` or `expired` receipt, or the send itself was refused or failed |

A peer that receives on its own session socket (Claude Code or Antigravity) sends with two addresses: replies go to the session's own socket, the one its conversation reads, and receipts go to a hidden return socket that a helper journals, so `peer_status` settles without the return socket appearing as a second peer.

### Inbox

A named peer's helper journals what it receives. `splice peer inbox` reads that journal: messages, receipts for its own sends, webhook outcomes and, for a Codex peer, each hand-over to the thread.

```bash
splice peer inbox --as gary                                # one page, oldest first
splice peer inbox --as gary --follow                       # keep polling every 2 s
splice peer inbox --as gary --after 40 --limit 20 --ack --json
```

`--after N` starts after journal seq N (default 0). `--limit` is 1 to 200; without it the daemon sends 50. `--ack` marks everything through the page as read. `--json` prints each page as `{"items": […], "next": <seq>, "unread": <count>}`. Each message record shows its sender as splice checked it, for example `message from walk-a (registered), auth token`. A peer that receives on a session's own socket has no inbox for replies: they arrive in its conversation.

## Sender identity and anti-spoofing

The sender of every frame splice writes is the peer whose key opened the request, never a name from the request. These rules keep one peer from acting as another:

- **The peer routes take only a peer key.** `POST /api/peers/self/send`, the inbox, status and the `splice-peers` MCP endpoint admit a peer's own key; the management key is answered `403` ("use the peer's own key").
- **`--as` cannot switch identity inside a bound session.** A command runs bound when an ancestor process owns a registered peer, or `SPLICE_PEER_KEY_FILE`, `SPLICE_PEER_NAME` or `CODEX_THREAD_ID` is set. There, `splice peer send|inbox|status` acts as the bound peer, and `--as <other>` is refused with exit 1 ("cross-peer impersonation is not allowed"). `--as` naming the bound peer by its name, seat, display name or session id is accepted.
- **`--as` outside a bound session needs the management key.** From an operator shell, `--as <name>` works only when the management key is readable, and then reads that peer's key from `<settings dir>/peers/<name>/peer.key`. `--as` may name the peer, its seat, its display name or its session id.
- **Keys never appear in arguments or output.** The CLI reads the key from its file and sends it as a bearer header. `SPLICE_PEER_KEY_FILE` names the file, never the key. The `splice-peers` tools take no key argument and return none.
- **The MCP server picks its peer from process ancestry.** `splice peer mcp` acts as the live harness peer its own ancestor process owns, and the daemon refuses a tool call (`403`) unless a live, auto-subscribed harness owns that peer.
- **Owners are bound by kernel identity.** An owner is a pid plus its start time and pid domain, so a reused pid never inherits a peer. Plain shells (`sh`, `bash`, `zsh`, `fish`, `dash`) are never owners.
- **Sockets refuse other users and wrong tokens.** splice's sockets refuse a connection from another uid and a frame whose auth line carries a token other than the socket's own. A frame with no auth line is accepted, as Claude Code accepts one, and journaled with `"auth": "none"`.
- **Names that read as people or as splice are reserved** (see [Named peers](#named-peers)), and a name a running session already carries is refused.

`check: registered` on an inbox record means the sender's address names a live session or peer, not which process wrote the bytes. The trust boundary is your Unix user: any process running as you can read the registry and write to these sockets. Require `"auth": "token"` before acting on a message. Webhook signing and the storage layout are in [`docs/peers.md`](../peers.md).

## Retirement and `splice peer prune`

A peer bound to an owner lives exactly as long as that process. Its helper watches the owner and withdraws its registry record and socket when the owner exits, and the daemon revokes the registration instead of restarting it. splice treats an owner as gone when it has exited, is a zombie, or has become a leftover `cat`, `sleep`, `tail` or `tee` process. A peer labelled with a `seatd` seat is revoked when that seat is no longer live, but only when `seatd` answered; an unreachable `seatd` retires nothing.

These checks run on their own every 10 seconds, and on each `splice peer list` and `list_peers`. A peer registered without an owner stays until you revoke it, or until you prune it by age:

```bash
splice peer prune                        # retire dead-owner and gone-seat peers now
splice peer prune --stale-days 30 --dry-run   # list ownerless peers idle 30+ days, change nothing
splice peer prune --stale-days 30 --purge     # revoke them and delete their journals
```

| Flag | Effect |
| --- | --- |
| `--stale-days N` | Also revoke peers with no owner whose last journal activity (or registration) is older than N days; N is at least 1 |
| `--dry-run` | Print what would go and change nothing |
| `--purge` | Delete the revoked peers' journals too |
| `--json` | Print `{"retired": […], "pruned": […], "dryRun": …, "purged": …}` |

The text output is `no stale peers`, `pruned 2: gary, cc-7788` or `would prune 2: …`.

## Current work

When launching a dedicated Fleet worker, opt in with `SPLICE_CURRENT_WORK=1` in its environment. Its
`splice peer mcp` stdio server can advertise the read-only **current_work** tool to any model using that
connection. This requires a seatd build with `fleet current` support and a live assignment. The local
CLI uses the seat credential inherited by the worker. Never copy that credential into MCP configuration.
The shared HTTP server does not offer this tool. Do not use a shared stdio process across workers.

For a Desktop Code session, the managed launcher must actually start a seat through `seatd-pipe`
and include the peer MCP server. The host can use `seatd resolve --desktop <local_id> --json` to
locate the live seat, confirm the intended run and explicitly assign it in Fleet. A Desktop ID is
only a route. Neither the wrapper nor the peer reads Desktop's plan or infers a task from a title,
working directory or transcript. An unassigned session gets no extra tool. Wait for peer discovery
before relying on the tool; the first request can race startup.

There are no arguments. The answer shows the current goal, its unmet criterion, and whether the worker
is assigned, working or blocked by prerequisites, budget or a reported blocker. Failed or cancelled
prerequisites are counted separately. The revision tracks changes to this claim, not elapsed time.
A temporary socket outage withholds the view but preserves the identity pin. A working assignment
does not establish a completion subscription. A claim is not a verified outcome. Fleet goal and criterion
labels become model-visible: use short, display-safe labels only, without credentials, prompts or paths.

Discovery reads the current claim. If the worker is assigned later, refresh the client's tool list.
After discovery, reads are pinned to one run, task and attempt. If that binding disappears or changes,
reconnect the worker's MCP server for a new assignment. A failed read never falls back to another
seat or to a manager lookup. Unmanaged sessions and older seatd installations keep the usual peer tools.
No prompt, wake, subscription or task mutation is added. Remove the opt-in and reconnect to turn it off.

## Teams

A team gives each session a role, a goal and instructions, and tells it where to reach the lead. Create one with `PUT /api/teams` on the control plane: give it a repo, a goal and role slots, each with a role, a head, its own instructions and a session.

- On its next turn through splice, a session bound to an active team gets its role, the team goal, the slot's instructions and where to reach the lead.
- A slot marked to join by rule (`bind_by_rule`) takes the next session started on its head inside the team's repo while the slot has no running session, so a member joins without being bound by hand.
- The teams API reports each slot's role, head, model, account, instructions, bound session and earlier sessions, plus the team's hand-offs and sampled activity for a day.
- `GET /api/teams/{id}/economics` aggregates turns, tokens and estimated dollars at API rates per slot, and each slot's turns and tokens in the last 5 hours and 7 days on each plan account it used.
- A plain `claude` session can hold a slot, but its own messages don't pass through splice, so the teams API shows only what it receives.

Sessions that bind by rule tell splice where they started from a hook:

| Client | Hook | Route |
| --- | --- | --- |
| Claude Code on the door | `splice-door-start-hook.sh` (SessionStart `startup`), staged at each door launch under `~/.splice/state/door-login/` | `POST /hooks/resume/door` |
| A Claude Desktop Code-tab session on Antigravity (ACP) | Sent by the ACP bridge when a session starts; foreground tool activity also goes to `POST /hooks/foreground/door` | `POST /hooks/resume/door` |

The console's Teams page shows teams grouped by project. Other team routes (archive, restore, end, slot start/stop, chat, activity) are in the [CLI reference](cli-reference.md#local-daemon-control-and-console).

## Named peers

A peer is a name you register with splice. Every Claude Code session on this machine sees it in `ListAgents` and can `SendMessage` to it, though no Claude Code session runs behind it. The peer keeps what it receives in a local journal, can push each message to a webhook, and can send to any session or peer under its own name.

Nothing runs until you register a peer: no listener, socket, process, file or registry entry. One `peer-host` process serves every peer and leaves 10 s after its last peer ends.

```bash
splice peer register gary                          # prints its name, session id, key file path and socket; never the key
splice peer inbox --as gary --follow               # read what it receives, polling every 2 s
splice peer send --as gary walk-a "reply with the word PONG"
echo "a longer text" | splice peer send --as gary 3f2a9c1e -
splice peer status --as gary <msgId>               # the send's outcome and any receipt
splice peer list                                   # each peer: identity, running, pid, send scope, webhook host, unread count
splice peer rotate gary                            # a new key file; the old key fails at once
splice peer revoke gary                            # stop it; add --purge to delete its journal too
```

| Rule | Value |
| --- | --- |
| Name | 2 to 32 characters: a lowercase letter, then lowercase letters, digits or `-` |
| Reserved names | `system`, `user`, `operator`, `human`, `assistant`, `claude`, `anthropic`, `splice`, `splice-console`, plus any you list in `[daemon] reserved_peer_names` |
| Peers per user | No cap on peers you register; at most 64 Codex threads are peers at once |
| Send scope (`--send-to`) | `*` (the default), or names, seat names and session ids of 1 to 128 of `A-Z a-z 0-9 _ -`, each optionally `@<machine>` for [another machine](#peers-on-other-machines) |
| Text size | At most 32,768 bytes |
| Send rate | A burst of 20, then 60 a minute; `splice peer limit <name> <per-minute> <burst>` sets 1–600 and 1–100, and `splice peer limit <name> --default` restores the default |
| `--id` | A letter or digit, then up to 127 of letters, digits and `._:-`; makes a send safe to repeat |
| Key file | `<settings dir>/peers/<name>/peer.key`, mode 0600 |

```toml
[daemon]
reserved_peer_names = ["inbox"]   # each must itself be a peer name, or boot refuses; read at the daemon's start
```

Register options: `--cwd DIR` (the working directory the registry record shows; default your home folder), `--send-to A,B,…` (who it may send to; default anyone), `--owner PID` (bind it to a running process so it ends with that process; a pid that names no running process exits 2), `--display-name NAME` and `--seat SEAT` (the readable label `list` shows and targets accept). Registration beneath a running `claude`, `codex` or `agy`, or a program named in `SPLICE_PEER_HARNESS_PROGRAMS` (comma-separated), binds to that ancestor automatically. Register is safe to run every time a program starts: a repeat answers the same peer and key (`200` instead of `201`), and a changed `--cwd` or `--send-to` restarts its helper.

`--pid <pid> [--proc-start <start>]` on `send` pins the send to the process its target was when you looked it up (as `splice sessions --json` shows); a restarted target is refused rather than reached. The rules for repeating a send under `--id`, webhooks and their signatures are in [`docs/peers.md`](../peers.md).

### Peers on other machines

With `splice share on` on both, a session can message a session or peer on another of your machines over Tailscale as
`<peer>@<machine>`, the machine being its Tailscale (MagicDNS) name:

```bash
splice peer send --as gary walk-a@build-box "is the build green?"   # arrives as gary@laptop
splice peer send walk-a@build-box "is the build green?"             # from a shell: arrives as shell@laptop
splice peer list --machine build-box                                # names, seats and transports only
```

| Rule | Value |
| --- | --- |
| Who is answered | A node `tailscale whois` names as an untagged node of this machine's own Tailscale user, on the tailnet; everything else is 403 with the reason |
| Sender a session sees | `<from>@<machine>`, or `shell@<machine>`; the machine is Tailscale's name for the caller, the peer name is that machine's claim |
| Scope | A peer's `sendTo` must hold `*` or the whole `<peer>@<machine>` |
| Rate and size | As a local send: 32,768 bytes; 20 at once, then 60 a minute per `<from>@<machine>` on the receiving side |
| Replies | The frame names no reply socket: reply with `splice peer send <from>@<machine>` |

The full rules and the trust boundary are in [Message a session on another machine](../peers.md#message-a-session-on-another-machine).

### Sessions on your other machines

With `splice share on` on your machines, their sessions show up and are messaged as if they ran on the one you are at.
`splice peer list`, `GET /api/peers` and `list_peers` list them under their plain names, and `splice peer send walk-b
"…"` reaches `walk-b` on build-box when nothing on this machine is called `walk-b`. Claude Code's own `ListAgents`
lists them too, and its `SendMessage` reaches them, through a stand-in the daemon keeps in the session registry. Plain
Claude Code sessions, Claude Desktop's Code-tab sessions included, are listed and reached by their session names
(`splice peer send "can we please check the storage" "…"`), and a message from one is shown by its session name.

| Rule | Value |
| --- | --- |
| Machines asked | Online, untagged nodes of this machine's own Tailscale user, from `tailscale status --json`; each `GET /peers` in parallel, every 10 s at most, 1.5 s to answer; a silent machine adds nothing |
| Sessions listed | Named peers and seats, and each live plain Claude Code session with an inbox socket of its own that none of them stands for, under its session name (spaces allowed; its short session id when it has none that can be shown) |
| Names | Plain; `<name>@<machine>` only when the name is taken here or on two of the other machines; two plain sessions of one name on one machine are `<short id>@<machine>` |
| On the wire | A plain session's row carries its `sessionId` and `"source": "session"`; a message to it names that id as `to`, from the CLI, the MCP tools or a stand-in |
| A plain-name send | This machine first; then the one machine that has it; several is 409 with `choices`; none is 404 |
| Sender a session sees | The sender's plain name, or `<name>@<machine>` when a session here has that name; a plain Claude Code session by its session name (it sends `from` with `fromSession`, its session id); a shell is `shell@<machine>` |
| Replies | By the name shown, from the CLI, the MCP tools or Claude Code's `SendMessage`; the sender is listed here from the moment its message arrives |
| A lost message | When a message is lost after this machine took it, its writer on the other machine gets one line that names the recipient, the reason and the message's id. The line comes from `shell@<machine>` and is never answered. A shell has no inbox and cannot be told |
| Never | A machine lists only its own sessions in `GET /peers`: no other machine's, and no stand-in; never a socket, pid, path or working folder |

The full rules are in [Sessions on your other machines](../peers.md#sessions-on-your-other-machines) and [When a message is lost](../peers.md#when-a-message-is-lost).

### Attach a harness or wrapper

`splice peer attach` registers a peer bound to the harness it runs under, for a CLI harness or a wrapper that has no splice integration of its own:

```bash
splice peer attach                          # bind to the nearest claude, codex or agy ancestor
eval "$(splice peer attach --env --owner $$)"   # bind to this shell's parent program and export its identity
splice peer attach --harness my-agent --hook    # from a harness hook: silent, reads session_id and cwd from stdin
```

| Option | Effect |
| --- | --- |
| `<name>` or `--name NAME` | The peer's name. Omitted: `SPLICE_PEER_NAME`, else `<harness>-<first 8 of the session id, or the owner pid>` |
| `--cwd DIR` | The working directory recorded; default the hook's `cwd`, else the current directory |
| `--send-to A,B,…` | Who it may send to; default anyone |
| `--owner PID` | Bind to that live process instead of detecting an ancestor |
| `--harness NAME` | Also match ancestors running `NAME`; a plain shell is refused |
| `--env` | Print `export SPLICE_PEER_NAME=…` and `export SPLICE_PEER_KEY_FILE=…`, never the key |
| `--json` | Print the daemon's registration answer on one line |
| `--hook` | The hook contract: nothing on stdout, never exit 2. In a Claude Code hook, the two exports are appended to `$CLAUDE_ENV_FILE` |

With no recognized ancestor, attach needs `--owner` or a name, so an ordinary shell does not leave a peer behind. Plain output is `attached <name>` followed by its session id, key file, socket and owner pid.

### `splice peer` exit codes

| Code | Meaning |
| --- | --- |
| 0 | Done (for `send`: submitted) |
| 1 | Refused by the daemon, or the key file could not be read; the reason is on stderr |
| 2 | Usage |
| 3 | The daemon is not answering |
| 4 | Rate limited |
| 5 | Transport failed (502 or 503); a later try may pass |

The full flag tables for every verb are in the [CLI reference](cli-reference.md#peer-messaging).

## A Codex thread as a peer

A native Codex conversation can be a peer too. Every Claude Code session then sees it as `codex-<thread id>`, and a message sent to it arrives in the conversation as a turn. The thread answers with `splice peer send`, which inside the conversation acts as its Codex peer without `--as`.

```bash
splice peer codex attach                                   # the current thread
splice peer codex attach <thread id> --peer-name research --codex-home ~/.codex --cwd ~/work
splice peer codex detach                                   # revoke it; --purge deletes its journal
```

The thread is the argument, else `$CODEX_THREAD_ID` or `$CODEX_SESSION_ID`, else the `session_id` Codex writes on a hook's stdin. `--peer-name` gives an already registered peer delivery into the thread, keeping its session id, key, scope and inbox. Each hand-over is journaled as a `codex` record in the peer's inbox. Delivery into a ChatGPT desktop chat or a shared app-server, and the hand-over records, are described in [`docs/peers.md`](../peers.md#a-codex-thread-as-a-peer).

### Codex hooks: installed and migrated by setup

Codex reaches splice through three hooks in `~/.codex/hooks.json` (or `$CODEX_HOME/hooks.json`). splice can write them for you:

| Event | Command | Timeout |
| --- | --- | --- |
| `SessionStart` | `splice peer codex attach` | 30 |
| `UserPromptSubmit` | `splice peer codex attach` | 30 |
| `SessionEnd` | `splice peer codex detach` | 3 (as long as Codex lets that event run) |

No `matcher` on any of them, so SessionStart runs for `startup`, `resume`, `clear`, `compact` and `fork`.

- **Where it's offered:** only inside `splice setup` (on a terminal with Codex installed; install defaults No, migration defaults Yes) and `splice setup --update`. There is no command of its own for installing or migrating the hooks.
- **What counts as needing migration:** entries that wrap the call in `sh -c '… jq …'` (which eats stdin, so the hook loses `cwd`), a SessionEnd timeout other than 3, a matcher on splice's hook, duplicate splice entries, or a missing event.
- **What migration does:** rewrites them to direct `splice peer codex attach|detach`, keeping a custom binary path and flags, stripping redirects and `$var` / `$(…)` placeholders, keeping your other hooks and handler fields, following a symlinked file, and backing up to `hooks.json.bak` (0600). A file splice can't read or parse is never overwritten.
- **`splice doctor`** has a `codex peer hooks` row: OK when current, INFO when missing, WARN when it needs migration (with the fix `splice setup --update`), and WARN when the file can't be parsed (check it by hand).

Hooks that already match [`docs/peers.md`](../peers.md#a-codex-thread-as-a-peer) are reported current. A hook writes nothing to stdout and never exits 2, so it never blocks a Codex turn.

There is no separate peer-hook migration for Claude Code: the door's own hooks (`/login`, `/fast`, `/ultrafast` and the session-start hook above) are written fresh at each door launch. See [The Door, Launchers & Terminal Profiles](door-and-launchers.md#sign-in-and-speed-commands).

## Sessions as seats: `splice session` and `splice launch`

`seatd` runs sessions as named seats. splice drives it under the hood so you and your agents work with splice's commands, and keeps peer registrations in step with the seats. Every verb needs `seatd`; without it, the command exits 1 with `seatd is not installed; run 'splice setup --update' or 'splice desktop on' to install it`. splice looks for `seatd` in its managed `seatd` folder first, then on `PATH`, then in splice's bin folder.

### `splice session`

```bash
splice session list                          # every seat: SEAT  STATUS  PID  MODEL  WORKDIR
splice session read worker-api               # status header, then the current screen
splice session screen worker-api --since 9be1…   # only if the screen changed since that hash
splice session read worker-api --capture     # scrollback plus screen
splice session stop worker-api               # stop the seat and revoke a peer of the same name
splice session resume worker-api             # start it again in its recorded session
splice session resume worker-api --session <id> --attach   # a given session, then attach this terminal
```

| Verb | Options | Prints |
| --- | --- | --- |
| `list` | `--json` | A table of seats (`no active sessions` when there are none) and, when the daemon answers, an account-availability line. JSON: `{"ok": true, "sessions": [{"seat", "status", "workDir", "model", "pid"}], "availability": …}` |
| `read <name>`, `screen <name>` | `--since <hash>`, `--capture`, `--json` (not `--since` with `--capture`) | `seat=… status=… pid=… hash=… model=… workDir=…`, then the screen, or `(unchanged)`. JSON adds `exited`, `unchanged` and `mode` (`screen` or `capture`) |
| `stop <name>` | `--json` | `stopped <name> (peer revoked)` or `stopped <name>`. JSON: `{"ok", "seat", "stopped", "peerRevoked", "peerWarning"}` |
| `resume <name>` | `--session <id>`, `--attach`, `--json` (not `--attach` with `--json`) | `resumed <name> (peer attached)` or `(peer attaching)`. JSON: `{"ok", "seat", "resumed", "pid", "sessionId", "workDir", "peerAttached", "peerSocket", "peerWarning"}` |

`read` and `screen` are the same verb. A status is `seatd`'s activity for the seat, `running`, or `exited`. Exit codes: 0 done, 1 `seatd` missing or failed without a code of its own, 2 usage, otherwise `seatd`'s own exit code. A peer the seat's process owned retires on its own when the process ends, whether or not `stop` found one to revoke.

From inside a session, an agent uses the `read_peer_session`, `stop_peer_session` and `resume_peer_session` tools instead (see [Session MCP tools](#session-mcp-tools)); they apply the agent's `sendTo` scope, which the CLI does not.

### `splice launch claude` as a seat

`splice launch claude` runs Claude Code on splice's gateway beside your usual `claude` ([The Door, Launchers & Terminal Profiles](door-and-launchers.md) covers profiles and the side-by-side setup). The CLI's own launcher can run that session as a named `seatd` seat:

| Option | Effect |
| --- | --- |
| `--name <seat>` | The seat's name: a letter or digit, then up to 63 of letters, digits, `.`, `_` and `-`. Default: the working folder's name (up to 24 characters) and 6 random hex characters |
| `--cwd <dir>`, `--work-dir <dir>` | The seat's working directory; default the current one |
| `--model <model>` | The model to start on |
| `--profile <name>` | A `[launch.profiles.<name>]` profile; an unknown name exits 1 and lists the configured ones |
| `--detach` | Start the seat in the background and print its summary instead of attaching |
| `--brief <text>` | The first instruction. From a person's shell it is Claude Code's opening prompt. From inside a peer-bound session (`SPLICE_PEER_KEY_FILE` or `SPLICE_PEER_NAME` set) it is sent as a peer message once the new session's socket is up, waiting up to 5 seconds |
| `--json` | With `--detach` only: the summary as JSON |
| `--direct` | Run Claude Code directly, without a seat; not with the seat options |
| `--fail-if-exhausted` | Exit 1, instead of only warning, when the chosen model (or the default one) is currently exhausted or held |
| `--` | Everything after it goes to Claude Code |

A detached launch prints `seat=<name> peer=<name>(attached|attaching|unavailable) workDir=… model=… pid=… brief=prompt|peer|failed`, or as JSON `{"ok", "seat", "peer", "peerAttached", "workDir", "model", "profile", "pid", "briefSent", "briefChannel", "briefMsgId", "briefError", "peerWarning", "availabilityWarning", "availableModels"}`. A brief that could not be delivered exits 1 and says to retry with `splice peer send <seat> <text>`. Without `seatd`, a launch with no seat options warns and runs Claude Code directly (tmux still gives the console control); one with seat options exits 1.

`claude-splice`, where you linked it, starts Claude Code on the door directly, with no seat: use `splice launch claude` when you want one. `splice session` and the session MCP tools manage seats however they were started.

## The harness catalog

A harness is the program a session runs in. splice keeps one validated catalog of them, shared by Claude Desktop's harness map and by [MCP sync](mcp-hub-and-sync.md#sync-to-other-harnesses), so the registry, the CLI and Desktop agree on names.

| Harness | Desktop-map id | MCP sync name | What it is | Peer protocol |
| --- | --- | --- | --- | --- |
| Claude Code (Splice) | `claude-code` | `claude` | Claude Code started through splice's gateway, on the model the session picked | `native-cc-socks`, auto-subscribed |
| Codex CLI | `codex` | `codex` | OpenAI's Codex CLI, started by a session launcher that reads splice's harness map | `codex-app-server`, auto-subscribed |
| Antigravity | `antigravity` | `agy` | Google's `agy`, started through `splice desktop acp` in place of Claude Code | `acp`, auto-subscribed |

To list another **local** ACP program, declare it in `splice.toml`, not through the console. Omit the optional `.peer` table if the program should not register when launched:

```toml
[harnesses.local-agent]
name = "Local ACP agent"
description = "Optional description for launchers"
protocol = "acp"
argv = ["/path/to/agent", "--acp"]

[harnesses.local-agent.peer]
protocol = "acp"
auto_subscribe = true
```

| Key | Rule |
| --- | --- |
| id (`local-agent`) | A lowercase letter, then lowercase letters, digits or hyphens; cannot replace a shipped id |
| `name` | Required, nonblank |
| `description` | Optional; default `""` |
| `protocol` | Must be `"acp"` |
| `argv` | An absolute executable path, then separate arguments; no shell. Keep credentials out of it |
| `peer.protocol` | `acp`, `command` or `webhook` (`native-cc-socks` and `codex-app-server` belong to the shipped harnesses) |
| `peer.auto_subscribe` | Register the running program as a peer; default `false` |
| `peer.deliver_cmd` | For `command`: an absolute executable, then its arguments |
| `peer.webhook_url` | For `webhook`: an `http://` URL on `127.0.0.1`, `[::1]` or `localhost`, with no user info or fragment |

An invalid table refuses boot, with every finding listed. A catalog entry routes no models, adds no console routing choice and registers no peer by itself. Which program runs each Desktop model family is chosen in Settings → **Desktop harnesses**; see [Choose a Desktop harness](claude-desktop.md#choose-a-desktop-harness).

### Harness peers

Splice registers the Claude Code it launches as `cc-<pid>` against that process (labelled with its seat when it runs in one), attaches native Codex threads through their hooks, and uses the Desktop ACP bridge's inbox for Antigravity (`agy-…`). Claude Code in Claude Desktop's Code tab, run through the managed wrapper, is registered the same way. To register the local ACP harness in the example above, run `splice desktop acp --harness local-agent` with the `.peer` table in place.

When a Claude Code or Antigravity session sends through Splice, the recipient sees the session's own address, so a reply lands in that conversation, and receipts come back to a hidden return socket that `peer_status` and `splice peer status` read. Inside such a session, `splice peer send <to> <text>` acts as its peer without `--as`, because the session's process owns the registration.

The registration belongs to the running process, not the catalog entry, and retires when the owner exits. The ACP inbox is also bound to the Desktop session ID and reports delivery when the prompt is admitted, not when the turn finishes. A message that comes during an answer waits for its end; what the person types goes first. To deliver outside the ACP inbox, use `command` with an absolute executable and argv in `deliver_cmd`, or `webhook` with an HTTP loopback `webhook_url`. See the [configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing) for the fields and the [peer messaging spec](../specs/peer-messaging.md#harness-peers) for delivery and receipt semantics.

Outside a turn, use `splice peer list --json` to find registrations, `splice peer send --as <name> --json <to> <text>` to send, and `splice peer status --as <name> --json <msgId>` to look up the outcome and any receipt.

### Session MCP tools

Inside a harness, the built-in `splice-peers` MCP server gives the session six tools. Splice supplies it on the Claude Code it launches (as `--mcp-config`), on Claude Desktop's managed Code-tab launches, on Antigravity sessions started through `splice desktop acp`, and through MCP sync to Codex and `agy`, whose synced config gains a `splice-peers` entry. For another launcher, use the stdio command `splice peer mcp`.

| Tool | Arguments | Returns |
| --- | --- | --- |
| `list_peers` | none | `{"self", "selfSeat", "peers": […]}`: each reachable peer and live seat with `name`, `peerId`, `displayName`, `seat`, `sessionId`, `transport` and a `label`, excluding the caller and anything outside its `sendTo` |
| `send_peer_message` | `to`, `text`, optional `id` | The send answer from [How a message is delivered](#how-a-message-is-delivered) |
| `peer_status` | `msgId` | The send's status record |
| `read_peer_session` | `to`, optional `since` (screen hash), `capture` (boolean), `lines` (with `capture`) | `{"to", "peerId", "seat", "status": …, "screen": …}`, or `capture` in place of `screen` |
| `stop_peer_session` | `to` | `{"stopped": <seat>, "retired": <peer>}`; stopping yourself is refused (`409`) |
| `resume_peer_session` | `to`, optional `session` | `{"resumed": <seat>, "session": …}` |

Tool calls act as that harness's live peer, with the same send scope, rate limits, recipient pins and send IDs as the CLI. A tool result is the daemon's answer as JSON text, marked `isError` when its status is 400 or above. The session tools refuse a target outside `sendTo` (`403`), answer `404` when no seat matches, `503` when the daemon cannot run `seatd`, and `502` when `seatd` fails; each `seatd` call is given 5 seconds. The tools are listed at once, but until the harness's peer is registered (its session-start hook may run after the MCP server starts), every tool call answers `unavailable` with the reason. The peer key stays out of tool arguments and results.

## Bundled Splice skills and `splice plugin`

splice ships a Claude Code plugin, `splice@skills-dir`, inside `splice.jar`. It teaches agents to operate splice without a source checkout:

| Skill | What it teaches |
| --- | --- |
| `splice` | Operating and troubleshooting an install with the `splice` CLI and the control plane `/api/*`: status and doctor, account availability, failed turns, missing keys, sessions, usage, logs, wire and traces, `splice.toml` and runtime knobs, door and head lanes, providers and logins, restarts and config layering |
| `splice-peer` | The channel order above, peer names and IDs, launching detached worker seats, sending and checking receipts, reading, stopping and resuming peer sessions, `--as` rules, pruning and delivery troubleshooting |
| `splice-mods` | Writing TypeScript Mods v2 (`splice mod install`) and external JAR modes (`[[mods.jar]]`), MCP tools, `ui://` apps, door hooks and routes, and checking them against the live daemon |
| `splice-desktop-policy` | Claude Desktop third-party managed policy on splice: policy layers and overrides, the model picker, Code-tab context windows, `behavesAs` and `maxEffort`, and the managed `processWrapper` |

`splice install --all` (which the installer runs) lays the plugin, and each `splice upgrade` refreshes it where it is missing or stale. `splice plugin` manages it by hand and needs no running daemon:

```bash
splice plugin status                 # the bundled skills, then each target: installed, outdated, not installed or user-owned
splice plugin install                # lay ~/.claude/skills/splice and ~/.agents/skills/<skill>
splice plugin install --dir ~/work   # lay the plugin into ~/work/splice instead
splice plugin show splice-peer       # print one skill's SKILL.md
splice plugin uninstall              # remove splice's managed files only
```

The default targets are `~/.claude/skills/splice` (the whole plugin) and one standalone copy of each skill under `~/.agents/skills/` for other agent harnesses. splice never writes over files it did not lay: a target that is a link, or already holds files splice did not lay, is reported `user-owned` and skipped, and `uninstall` removes only splice's own files. After an install, run `/reload-plugins` in Claude Code or start a new session. `status` and `install` exit 1 when a target errors; `show` with an unknown skill exits 2 and lists the bundled ones. Every form is in the [CLI reference](cli-reference.md#plugin-commands).

## Share a door on your LAN

One machine can put its door on your LAN so your other machines run Claude Code on its logins. A machine shares its door **as a whole**: no single command, login or model list.

```bash
splice share on                          # on the machine with the logins: opens port 3097 (or --port N) and prints the add line
splice remote add http://devbox.lan:3097 --as claude-remote # on another of your machines
claude
```

| Fact | Detail |
| --- | --- |
| What the second machine keeps | One `[remote.claude]` line in its `splice.toml`; no login, key, token or copy of the models |
| Who is answered | Private and link-local addresses, an IPv6 address on one of the machine's own /64s, and peers on its tailnet; the `Host` must name the machine, and browser pages are refused |
| Encryption | None: prompts and replies cross the LAN unencrypted. Turn sharing on only on a network you trust |
| Refused at add time | An address naming one command, or one with `?auth=` or `?models=` |
| Beside a team server | A daemon runs share mode or [server mode](team-server-mode.md), never both |

`splice share status` (or bare `splice share`) shows the sharing state and `splice share off` stops it. The full walkthrough, `--as`, `splice remote` and the first-build migration are on [Use one machine's door from another](door-and-launchers.md#use-one-machines-door-from-another). Design history: [`docs/specs/lan-share.md`](../specs/lan-share.md) (superseded by [`docs/specs/door-network.md`](../specs/door-network.md)).

## Related pages

- [The Door, Launchers & Terminal Profiles](door-and-launchers.md): `splice launch`, door hooks and LAN sharing in full
- [MCP hub and sync](mcp-hub-and-sync.md): syncing MCP servers to Codex, agy and Desktop
- [Claude Desktop](claude-desktop.md): Desktop harness routing, Antigravity and installing `seatd`
- [Team server mode](team-server-mode.md): serving a team by key instead of a LAN
- [Console and sessions](console-and-sessions.md): the Sessions and Teams pages
- [Modes and extensions](modes-and-extensions.md): what the `splice-mods` skill helps you write
- [CLI reference](cli-reference.md#peer-messaging): every `splice peer` verb
- [Configuration reference](configuration-reference.md#door-launch-profiles-local-harnesses-and-lan-sharing)
- [Disk and privacy](disk-and-privacy.md): where peer keys, journals and the plugin live
- Specs: [`docs/peers.md`](../peers.md), [`docs/specs/peer-messaging.md`](../specs/peer-messaging.md)
