# Peers: a named mailbox every Claude Code session can message

A peer is a name you register with Splice. Every Claude Code session on this machine sees it in ListAgents and
can SendMessage to it, even though no Claude Code session runs behind it. The peer keeps what it receives in a
local journal, can push each message to a webhook, and can send to any session or peer under its own name.

Nothing here runs until you register a peer. With no peer registered there is no listener, no socket, no
process, no file and no registry entry.

One `peer-host` process serves every peer. Each peer still has a pid of its own, a small `cat` process the host
started, so Claude Code lists one session per peer. The host leaves 10 s after its last peer ends.

## Register a peer

```
splice peer register gary
```

This prints the peer's name, its session id, the path of its key file and its socket. It never prints the key.
The key file is `<settings dir>/peers/gary/peer.key`, mode 0600, where the settings dir is the folder holding
`splice.toml` (usually `~/.config/splice`).

When registration runs beneath a recognized native `codex`, `claude`, or `agy` process (plus any extra executable
names listed in `SPLICE_PEER_HARNESS_PROGRAMS`), the CLI binds the peer to that ancestor's pid, kernel start time and
process domain. Its detached helper watches that exact process's exit, withdraws its registry entry and socket when
the owner ends, and the supervisor revokes the registration instead of restarting it. Daemon restarts do not end the
owner. Registrations from an ordinary shell, and older peers without an owner binding, remain persistent until
revoked; Splice does not infer an owner for them.

Anything can be a peer: a bot, a script, another agent harness. Claude Code sessions and local ACP harnesses
(`splice desktop acp --harness <id>`) with an ACP inbox open their own peer sockets; anything else registers or attaches via
`splice peer` and reads its inbox or a webhook, as below. A program that wants its peer to live and die with it passes
`--owner <pid>`: the CLI reads that process's kernel start time and binds the peer to it exactly as it binds a
`codex`, `claude`, or `agy` ancestor. A pid that names no running process is refused before the daemon is called.

### Harness-agnostic `splice peer attach`

Standalone CLI harnesses (`agy`, `codex`, or custom wrappers and hooks) can attach an owner-bound peer without
per-harness plumbing:

```
splice peer attach
eval "$(splice peer attach --env --owner $$)"
splice peer attach --harness agy --hook
```

Options:

- `[<name>]` or `--name NAME` explicit peer name; omitted, derives `<harness>-<session_id prefix|pid>` (or uses
  `SPLICE_PEER_NAME`). When no recognized harness ancestor is found, `--owner <pid>` or an explicit `<name>` /
  `--name NAME` is required so ordinary shells do not leak permanent orphaned peers.
- `--cwd DIR` working directory recorded for the peer (defaults to hook payload `cwd` or the current directory).
- `--send-to A,B,…` limits targets (defaults to `*`).
- `--owner PID` binds the peer to that live process instead of detecting a `claude`, `codex`, `agy`, or
  `SPLICE_PEER_HARNESS_PROGRAMS` ancestor.
- `--harness NAME` sets the harness label and adds it to ancestor executable matching. Plain shells (`sh`, `bash`,
  `zsh`, `fish`, `dash`) are rejected in `--harness` and ignored in `SPLICE_PEER_HARNESS_PROGRAMS`.
- `--env` prints `export SPLICE_PEER_NAME=…` and `export SPLICE_PEER_KEY_FILE=…` (never the key itself) for wrappers.
- `--json` prints the daemon's registration response on one line.
- `--hook` enforces the hook contract (silent stdout, never exits 2; reads `session_id` and `cwd` from piped hook JSON).

Register is safe to run every time a program starts. A register that repeats one already there answers that peer,
`200` instead of `201`, with the same session id and key file, so the key a program saved still works. When the new
register asks for another `--cwd` or `--send-to`, the peer takes them and its helper restarts. A peer whose owner
process ended passes to the new owner. A name a running process still owns stays refused, and so does a peer with no
owner asked for by a process.

A management `POST /api/peers` can supply `owner: {pid, procStart, pidDomain}`. All three values must identify the
same live local process. An incomplete, stale or reused-pid tuple is refused before a peer is registered.

A name is 2 to 32 characters: a lowercase letter, then lowercase letters, digits or `-`. These names are
reserved: `system`, `user`, `operator`, `human`, `assistant`, `claude`, `anthropic`, `splice` and `splice-console`.
To reserve more, such as an inbox of your own that no peer should pose as, list them under `[daemon]` in `splice.toml`
(`reserved_peer_names = ["inbox"]`) and restart splice. Each must itself be a peer name, or splice warns at startup. A
name a running session or another peer already carries is refused. There is no cap on how many peers a user may register.

Options:

- `--cwd DIR` sets the working directory the peer's registry record shows. It defaults to your home folder.
- `--send-to A,B,…` limits who the peer may send to, by name or session id. The default is anyone.
- `--owner PID` binds the peer to that running process instead of a `codex` or `claude` ancestor.

## Read what it receives

```
splice peer inbox --as gary
splice peer inbox --as gary --follow
splice peer inbox --as gary --after 40 --limit 20 --ack --json
```

Each record is a message, a receipt for one of the peer's own sends, or the outcome of a webhook push. A message
shows its sender as Splice checked it:

- `check: registered` means the sender's address names a live Claude Code session or peer, and the name shown is
  that session's name.
- `check: unregistered` means it does not, and the name shown is the one the sender claimed.

`--ack` marks everything shown as read. `--follow` keeps polling every 2 seconds.

For a Splice inbox advertising `splice-journal-ack-v1`, `accepted` means the receiver confirmed saving
the message, not that a chat read it. During an upgrade, an older helper still confirms transport only.
A stalled socket, a disconnect without confirmation or a failed journal write is a send failure.
If the reply was lost, retry with the same ID and words. A native client owns its own receipt protocol.

A sender may send the same message again under the same `msg_id`, as one does when it never heard whether the first
arrived. The peer keeps one record of it, and answers the repeat with `delivered`, as it answered the first. Another
message under an id the journal already holds, from another sender or with other text, is answered `refused` and not
kept. Every id the journal's two files hold counts.

## Quiet progress and status lookups

Use the `peerId` on a local row with `quietUpdates: true`. Splice joins an existing Gemini registration to its direct Desktop launcher after checking the live process identity. A seat name, its Desktop host session, `cc-<launcher pid>` and the registered peer ID resolve to the same quiet journal. A new registration starts with its own journal. Recheck the current listing after a restart. A discovered seat without a registration can still have an immediate socket.

The directory, ordinary send receipts and MCP session lookups include a short `coordination` hint. A client with a cached tool list can use the CLI below when it next works. Discovery never sends a message, changes the conversation prefix or starts a turn.

Use `list_peers` for activity or `read_peer_session` with `statusOnly: true` for process and activity details. These lookups use seatd records. They have no effect on the running session.

A registered peer can leave an informational update for a local registered peer. The receiver can read it while working or later. For example, from a bound worker and then from its coordinator, run

```sh
splice peer update lead build-47 1 "Tests running"
splice peer update lead build-47 2 "Tests passed"
splice peer updates build-47
```

The MCP equivalents are `post_peer_update` and `read_peer_updates`. Use the local peer ID, a task ID of up to 128 letters, digits or `._:/-` starting with a letter or digit, a nonnegative decimal revision, and up to 1024 UTF-8 bytes of peer data. The reader returns the latest revision and count per sender session and task. Repeated revisions with identical content are idempotent and older revisions are superseded within retained history. A different result for the same revision requires a higher revision. Only the recipient session can read its records through this API. The private journal keeps two generations of about 256 KiB each and follows mailbox purge.

Project mail (`dp-`) can enter an active turn, reach a thread through its running main chat,
or resume an eligible conversation through Seatd.
If an older message is unread, Splice offers it first. An uncertain receipt stays in the inbox.
A held receipt means wait, not resend. The chat can read and acknowledge mail even after its
program restarts. Its writer then gets a `delivered` receipt, also when the daemon stops first or the
writer's inbox can't be reached: the next daemon to start sends it. Until it arrives, `splice peer status` already
shows the acknowledgment. Neither sending mail nor recovering the inbox opens Desktop.

A progress receipt says `woke: false`. It never starts a turn or invokes a webhook. For questions, failures requiring action, work assignments, decisions, final handoffs and any uncertainty, use `send_peer_message` or `splice peer send` immediately. Explicit wake subscriptions and human sends remain independent of progress. See the [optional local job readers](../tools/probes/agy-observer/README.md).

## Send as the peer

```
splice peer send --as gary walk-a "reply with the word PONG"
echo "a longer text" | splice peer send --as gary 3f2a9c1e -
splice peer status --as gary <msgId>
```

The target is a session or peer name, a session id, or the first 8 or more characters of one. Splice writes the
sender's address and name itself, from the peer's registration, so the recipient sees `from-name="gary"` and can
reply. Nothing in the request can change them.

`splice peer status` shows the send's outcome, then a receipt if one came back. A Claude Code recipient sends a
receipt only when it holds, expires or drops a message, so the usual answer is `no problem reported`.

`held` means the message waits for the recipient. It is the one receipt another one follows: `status` shows `held`
until the message's end is known, and then `delivered`, or why it was lost.

### When the recipient is answering

A local `splice desktop acp --harness <id>` session with an ACP inbox takes a message between answers. One that comes while it answers
waits, and its sender gets `held` at once. When the answer ends, the waiting messages go to the session in the order
they came, each one after the answer to the one before it.

- There is no time limit on waiting while the session runs.
- What the person types is not kept waiting. It joins the answer under way at once, as it always did, and goes before
  any message that still waits. Pressing Stop ends the answer, and the next waiting message then starts.
- At most 100 messages wait for one session. The next one gets `refused` at once, with that reason.
- A message is lost only when the session ends, agy ends, or the person moves the session to a Claude model before the
  message's turn came. Its sender then gets `dropped` with the reason.

`splice peer status --as gary <msgId> --json` prints the same record as one line of JSON: the message id, its
target, when it went, the outcome, and the receipt, or `null` when none came back. The target is the session the
send resolved to, as `{"name","sessionId"}`, the same pair the send answered with, so a program matches it by
the session id rather than the name it typed. Only a receipt whose status is
`delivered` means the recipient accepted the message. A read the daemon refuses, such as an id this peer never sent,
prints nothing on stdout and exits non-zero.

A text is at most 32,768 bytes, and its message at most 65,536 bytes once written as JSON, where a quote, a backslash
or a line end takes two: text made mostly of those is refused below the first limit. A peer may send 20 messages at
once and 60 a minute after that, enough for a program that tells a whole team at once. `splice peer limit <name> <per-minute> <burst>` gives one peer its own limit, from 1
to 600 a minute and a burst of 1 to 100, and `splice peer limit <name> --default` gives it the default back.
`splice peer list` shows each peer's limit.

`--id <id>` sends the message under your own id, a letter or digit then up to 127 more of letters, digits and
`._:-`, and makes the send safe to repeat:

- Sending the same text to the same target under an id that already went answers that send again and sends nothing.
- Another text, or another target, under an id that already went is refused.
- An id whose send was refused before it left may be sent again.
- An id whose send failed part way may have arrived, so it goes again only to a Splice peer, whose inbox keeps one
  copy of each id. A Claude Code session keeps no ids, so to one it is refused: look it up with `splice peer status`
  or send under a new id.

`splice peer status --as gary <id>` looks a send up by your id too.

`--pid <pid> --proc-start <start>` pins the send to the process its target was when you resolved it, as
`splice sessions --json` shows them. When another process now answers to the name or session id (a session that was
restarted, or a pid the kernel gave to someone else), the send is refused rather than reaching it. `--pid` alone
checks the pid only.

For scripts and harness child processes, `--as` may be omitted. `splice peer send`, `inbox`, and `status` resolve
the acting peer in this order: explicit `--as <name>`, `SPLICE_PEER_KEY_FILE=<path>`, `SPLICE_PEER_NAME=<name>`, an
owner-bound peer owned by an ancestor process in `<settings dir>/peers/`, and finally `CODEX_THREAD_ID`. The key is
always read from its file and sent as a bearer header, never appearing in the command line or output. An auto-subscribed local ACP harness with an ACP inbox (`splice desktop acp --harness <id>`) registers an owner-bound `nativeInbox` peer (reusing its own UDS inbox
socket without spawning a duplicate `peer-host` helper) and exports `SPLICE_PEER_NAME` and `SPLICE_PEER_KEY_FILE` into
the child program automatically. Gemini Code runs under `seatd-pipe --agy`, not this local ACP command.

## Message a session on another machine

With `splice share on` on both machines, a session on one of your machines can message a session or peer on another
of them over Tailscale. Address it as `<peer>@<machine>`, where `<machine>` is the other machine's Tailscale name (its
MagicDNS short name, as `tailscale status` shows it):

```
splice peer send --as gary walk-a@build-box "is the build green?"     # as the peer gary on this machine
splice peer send walk-a@build-box "is the build green?"               # from a shell: arrives as shell@laptop
splice peer list --machine build-box                                  # the sessions build-box takes messages for
```

The session on build-box sees the message as from `gary`, or as from `gary@laptop` when a session on build-box has that
name too. A send from a shell with no peer bound and no `--as` arrives as `shell@laptop`. It replies the same way:
`splice peer send gary "green"`. A target naming this machine is an ordinary local send.

- **The sending side.** A bound peer's send goes through this machine's daemon, which checks the peer's `sendTo` (it
  must hold `*` or the whole address, `walk-a@build-box`) and its send rate, then posts to build-box's share listener
  with `from` set to the peer's own name, never anything the request says. A send from a shell goes straight to
  build-box with no `from`. The machine name must resolve to a tailnet address (100.64.0.0/10 or fd7a:115c:a1e0::/48):
  a name that resolves anywhere else is refused before anything is sent. A machine that does not answer is
  `unavailable` (503), and the reason says so when the message went out and may have arrived; its own
  refusals (404 for no such session, 409, 413, 429) are passed back as it gave them. An `--id` whose send may have
  arrived is not sent again to a machine whose Splice is too old to tell a repeat from a new message, a Splice peer
  there included: the answer (409) says what is known of the first send. Look it up with `splice peer status`, update
  Splice there, or send under a new id.
- **The receiving side.** The share listener answers `POST /peers/send` and `GET /peers` only to a caller on this
  machine's tailnet that `tailscale whois` names as an untagged node of the same Tailscale user as this machine.
  Another user's node shared into the tailnet, a tagged node, a LAN address, a browser page, or a machine where the
  `tailscale` CLI is missing or not logged in is refused with 403 and a sentence saying why. The message is then
  resolved and delivered exactly as a local send is, under the sender's rate (20 at once, 60 a minute per
  `<from>@<machine>`), with the same text limit, the same `id` rules and the same `--pid` pin, met by the process
  that runs there. It never goes through seatd.
- **What another machine can read.** `GET /peers` gives each peer's and seat's `name`, `displayName`, `seat`, `alive`
  and `transport`, and each plain Claude Code session's `name`, `sessionId`, `alive`, `transport` and
  `"source": "session"` ([below](#sessions-on-your-other-machines)); nothing else: no socket, key, pid, path, working
  folder, scope or webhook.
- **No reply socket.** The frame of a shell's message names no `from` address on this machine, so a reply or receipt
  cannot be sent back over the socket. If the message is lost later, the shell cannot be told, and the log on the
  receiving machine says so. (A named sender on one of your machines has a stand-in here, below: a reply to it goes
  back over the socket, and it is told [when its message is lost](#when-a-message-is-lost).)

## Sessions on your other machines

With `splice share on` on your machines, the sessions on all of them show up and are messaged as if they ran on the
one you are at. Nothing names the other machine unless two sessions share a name:

```
splice peer list                              # this machine's sessions, then walk-b, which runs on build-box
splice peer send walk-b "is the build green?" # nothing here is walk-b, so it goes to build-box
splice peer send "can we please check the storage" "it is at 91%"   # a Claude Desktop session on laptop
```

- **Which sessions.** Each machine lists its named peers and its seats, and also its plain Claude Code sessions: every
  live session in Claude Code's session registry with an inbox socket of its own, Claude Desktop's Code-tab sessions
  included, that no peer or seat already stands for. A plain session is listed under its session name, free text
  with spaces and all (its short session id, the first 8 characters, when it has none or one that cannot be shown: a
  name holding a quote, `<`, `>`, `@` or a control character, or longer than 128 characters). On the wire it also
  carries its session id, and a message to it names that id, so it reaches that one session even where two share a
  name. Two plain sessions of one name on one machine are listed as `<short id>@<machine>` each.
- **Which machines.** Tailscale's own list (`tailscale status --json`): every node that is online, untagged and
  logged in as the same Tailscale user as this one. An offline node, a tagged server, and another person's node
  shared into the tailnet are never asked. Each is asked for its `GET /peers` in parallel, at most every 10 seconds,
  with 1.5 seconds to answer; one that does not answer adds nothing and is not logged.
- **Listing.** `splice peer list`, `GET /api/peers` and the `list_peers` MCP tool give the other machines' live
  sessions as ordinary rows under their plain names. The JSON row carries `machine` and `source: "tailnet"`, and
  never a socket, key, pid or scope; the human line does not show the machine. Only when a name is taken here, or on
  two of the other machines, is the other machine's session listed as `<name>@<machine>`.
- **Sending by a plain name.** `splice peer send <name>`, `POST /api/peers/self/send` and `send_peer_message` resolve
  the name on this machine first, so a session here always wins. When nothing here answers to it, the other machines'
  lists are read (asked again at once when the name is not in them): one session with that name gets the message over
  the tailnet, exactly as `<name>@<machine>` would; two or more is 409, with each `<name>@<machine>` to choose from in
  `choices`; none is the 404 it always was. A bound peer's `sendTo` applies to the plain name (or the whole address).
  `<name>@<machine>` still works, and `splice peer list --machine` still asks one machine.
- **Who it is from.** The session that receives a message sees the sender's plain name, unless a session on its own
  machine has that name too; then it sees `<name>@<machine>`. A plain Claude Code session that writes through a
  stand-in is shown by its session name, as it is listed, not as `shell`: its message carries `from`, its session
  name, with `fromSession`, its session id, and the receiving machine accepts such a name only beside a well-formed
  session id and only when an envelope can carry it as written. A send from a shell, or a CLI send from an unbound
  session, still arrives as `shell@<machine>`. The sender is listed on the receiving machine from that moment, a plain
  session by its id, so a reply by the name it was shown, or through its stand-in, goes back to that one session.
- **In Claude Code's own tools.** For each live session on another machine the daemon keeps a stand-in in Claude
  Code's session registry (`~/.claude/sessions`), under the name the lists show, with an inbox socket of its own. So
  Claude Code's `ListAgents` lists the remote session, and `SendMessage` to it is sent on over the tailnet, as from
  the session that wrote it and within that session's `sendTo` if it is a registered peer. A message from a session on
  another machine names its stand-in as `from`, so a native reply goes back the same way. A stand-in is marked
  (`spliceStandIn`) so splice itself never lists, resolves, or shares it with another machine; there is never one for
  a session of this machine; at most 256 exist at once; and one whose session or machine goes away is removed, record,
  socket and anchor process, once no message it carried [is held here](#when-a-message-is-lost), as they all are when
  the daemon stops.
- **No loops.** A machine's `GET /peers` lists only its own sessions: never another machine's, and never a stand-in
  (splice's registry read skips every record marked `spliceStandIn`, so none is listed as a plain session).

### When a message is lost

A send to a session on another machine answers as soon as that machine took the message. If the message is lost after
that, the session that wrote it is told, in one line:

```
Your message to walk-b was not delivered (dropped: the session ended before it took this message). It was message 3f0c8a52-6d1e-4b7a-9c25-1e8f4a7b0d93 and began: "is the build green?"
```

- **Which way it goes.** The receipt for the lost message (`dropped`, `refused`, `denied` or `expired`) comes to the
  writer's stand-in on the receiving machine, and that machine sends the line to the writer over the ordinary
  `POST /peers/send`. `held` and `delivered` are not passed on. `splice peer status` on the writer's machine keeps
  saying `accepted`: the line is a message, not a receipt.
- **It cannot loop.** The line names no sender, so it arrives as from `shell@<machine>` and brings no receipt back. A
  line that is itself lost is only logged.
- **When it cannot be sent.** A shell has no inbox, so nothing can be sent to it. A writer whose machine is offline at
  that moment is not told later. A line its machine has no room for under its send rate is tried once a second for a
  minute. Splice remembers the last 4,096 messages it carried this way, and forgets them when
  the daemon restarts. In each case the log of the receiving machine says that the writer could not be told, except
  after a restart, when the recipient's own log says that its receipt could not be sent.
- **The stand-in stays.** While a session here holds a message, the stand-in of its writer keeps its socket, also when
  the writer is listed under another name. When its machine stops listing the writer, the stand-in leaves the lists but
  still takes the receipt, and passes a loss on. Only when 256 stand-ins exist and a new one is needed does one that is
  on no list give way, and then the recipient's own log says that its receipt could not be sent.
- **The other way.** A message written to a stand-in with Claude Code's `SendMessage` that the other machine refuses gets
  its writer a `refused` receipt with the reason, and one that never left this machine gets `dropped`. If it was sent
  and no proper answer came back, for example within 10 seconds, the receipt is `unconfirmed`: the message may have
  arrived, so look before sending it again.

## Push each message to a webhook

```
splice peer webhook set gary https://example.com/hook
splice peer webhook set gary http://127.0.0.1:8787/hook --bearer-file ~/.config/hook-bearer
splice peer webhook test gary
splice peer webhook clear gary
```

The URL is `https://` to any host, or `http://` only to `127.0.0.1`, `[::1]` or `localhost`. It carries no user
name, password, query or fragment, and `set` refuses one: it prints the URL and keeps it in clear, so a credential
goes in the bearer file. `set` prints the URL and the path of the secret file. It never prints the secret or the
bearer.

Each push is `POST <url>` with these headers:

- `Content-Type: application/json`
- `User-Agent: splice-peer/<version>`
- `Authorization: Bearer <bearer>`, only when you gave `--bearer-file`
- `X-Splice-Peer: <name>`
- `X-Splice-Delivery: <journal seq>`
- `X-Splice-Timestamp: <unix seconds>`
- `X-Splice-Signature: v1=<lowercase hex HMAC-SHA256(secret, "<timestamp>.<raw body bytes>")>`

The body is:

```json
{"v":1,"peer":"gary","seq":17,"id":"<msg_id>","at":1792459759719,
 "from":{"name":"walk-a","sessionId":"…","address":"uds:…","claimedName":"walk-a","check":"registered"},
 "auth":"token","text":"…"}
```

`auth` is `token` when the sender presented the peer's token and `none` when it sent no auth line. A frame with no
auth line that names a live session's address arrives with that session's name and `check: registered`, so `from`
alone cannot tell it from the real sender. Require `"auth":"token"` before you act on a message, and know that even
that proves only that the sender could read the peer's registry record, which any process of your user can.

To verify a push, compute the HMAC over the exact body bytes with the secret in
`<settings dir>/peers/<name>/webhook.secret`, compare it to the signature in constant time, and refuse a
timestamp more than 300 seconds from your clock. The test push has the same shape, with `"test":true`, a seq of
0 and the text `splice webhook test`.

Pushes go out in order, one at a time, with redirects off and a 10 second timeout. A connection error, a
timeout, 408, 425, 429 or a 5xx is retried after 5 s, 30 s, 2 min, 10 min and 30 min. Any other 4xx, or the
sixth failure, is final. A failed push is never lost: the message stays in the inbox, and the journal records
the failure.

## Manage peers

```
splice peer list
splice peer rotate gary
splice peer revoke gary
splice peer revoke gary --purge
```

`list` shows each peer's name, whether it is running, its pid, its send scope, its webhook host and its unread
count. `rotate` writes a new key and the old one stops working at once. `revoke` stops the peer and removes its
registry record, socket and key. The journal stays unless you pass `--purge`.

The peer's process outlives a Splice restart. It runs as `splice-peer` and holds about 48 MB.

## A Codex thread as a peer

A native Codex conversation can be a peer too. Every Claude Code session then sees it in ListAgents as
`codex-<thread id>`, with the thread's id as its session id, and a message sent to it arrives in the conversation
as a turn.

```
splice peer codex attach
splice peer codex attach 019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f --codex-home ~/.codex --cwd ~/work
splice peer codex detach
```

To give an existing named peer automatic delivery into a Codex conversation, attach it with
`--peer-name <name>`. For example:

```
splice peer codex attach 019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f --peer-name research --codex-home ~/.codex --cwd ~/work
```

The name must already be registered. Its session ID, key, send scope and inbox stay in place.
The first Codex connection skips mail already acknowledged through the CLI inbox and delivers pending
mail. Existing Codex delivery records and interrupted handovers keep their own recovery cursor.
Later hook attachments find the same peer by thread ID, and `codex detach <thread>` revokes that
peer by its actual name. A peer already bound to another thread, or a thread already bound to a
different peer, is refused. Revoke the old binding explicitly before assigning a different one.

Codex does not set `$CODEX_THREAD_ID` or `$CODEX_SESSION_ID` in a hook's environment (codex-cli 0.159). It writes one
JSON object to the command's stdin. The thread id is `session_id` and the working directory, when the object carries
it, is `cwd`. Those are the fields on `SessionStart`, `UserPromptSubmit` and `SessionEnd`
(`codex-rs/hooks/src/schema.rs`). `$CODEX_HOME` (else `~/.codex`) is still the Codex home. An argument or either
environment variable, when a caller did set one, names the thread instead of stdin.

The hooks attach on start and on each prompt and detach on end. In `~/.codex/hooks.json` they read:

```json
{
  "hooks": {
    "SessionStart": [
      {
        "hooks": [
          { "type": "command", "command": "splice peer codex attach", "timeout": 30 }
        ]
      }
    ],
    "UserPromptSubmit": [
      {
        "hooks": [
          { "type": "command", "command": "splice peer codex attach", "timeout": 30 }
        ]
      }
    ],
    "SessionEnd": [
      {
        "hooks": [
          { "type": "command", "command": "splice peer codex detach", "timeout": 3 }
        ]
      }
    ]
  }
}
```

SessionEnd's timeout is 3 seconds because that is as long as Codex lets that event run. Omit `matcher` on all three:
SessionStart then runs for `startup`, `resume`, `clear`, `compact` and `fork`. `--hook` forces the same hook contract
when you are the one running the command at a terminal.

A hook writes nothing to stdout. Codex would add that text to the model's context, and a JSON object there is a
decision (`continue`, `decision`, `hookSpecificOutput`). A missing thread id leaves the session alone: exit 0, one
line on stderr. A daemon that is down, or that answers 404 or any other refusal, is reported on stderr and exits with
that command's usual code. Exit 2 is the usage code at a terminal; Codex and Claude Code both treat it as "block this
turn", so a hook never exits 2.

An attach that finds the peer as asked changes nothing and answers once its helper runs. For a ChatGPT desktop chat,
Splice first discovers its existing owner through the home's private `ipc/ipc.sock`. The desktop owner forwards the
input to its own app-server and preserves the chat's current model, effort, permissions and workspace. Attachment
does not start or resume the chat in a second app-server.

If the desktop does not own the thread, Splice checks `app-server-control/app-server-control.sock` (or the daemon its
`app-server-daemon/daemon.pid` names). Attach is refused when neither endpoint owns a loaded thread. A standalone
`codex --no-daemon` session without a reachable control interface still cannot receive automatic delivery.

Attach looks up its own ancestry for the nearest process running `codex`. When it finds one, the peer's registry
record carries a `lifecycleBinding` (version 1) naming that process as the thread's native owner and the peer's
helper as the process that receives for it, which is how a coordinator outside splice can tell which conversation a
Codex hook belongs to. The binding is written only while that process is still the one named.

The helper submits messages in order, in Claude Code's own envelope
(`<cross-session-message from="…" from-name="…">`), with the message's id as the input's client id. A shared
app-server receives `turn/start`; a desktop chat receives input through its owner's normal turn admission. Handling
of an already active chat follows that installed desktop's admission behavior. Splice does not force an interruption
or override the chat's settings. The thread answers with `splice peer send`, which inside the conversation acts as
its codex peer without `--as`:

```
splice peer send gary "the gate is green"
splice peer inbox
```

Each hand-over is journaled as a `codex` record: `issuing` before the request goes out, then `started` with the turn
Codex named, `refused` with Codex's reason, or `unconfirmed` when acceptance could not be established. Nothing is
handed over twice. A helper that stops between `issuing` and its outcome leaves the next helper to read the thread's
history: `started` when the history holds the message, `unconfirmed` otherwise, never a second send. Desktop IPC does
not expose a complete read-only message history; a desktop hand-over interrupted by a helper restart therefore stays
`unconfirmed`. A message Codex
refused gets a `dropped` receipt, so its sender learns the thread never saw it. The record's status is `busy` while
the thread runs a turn and `idle` otherwise.

When the thread closes or unloads, or its app-server closes the connection, the helper journals `ended` and stops,
and the daemon revokes the peer; its journal stays. A thread that loads again attaches again from its next hook. The
helper answers no request the app-server makes of it, such as an approval, and grants the thread no tool.

Desktop lifecycle tracking consumes the versioned state stream but retains only thread status, not its transcript.
Large desktop snapshots are parsed as a stream and their conversation content is skipped. An unsupported stream
version, missing initial status, or a frame exceeding the desktop's 256 MiB protocol limit stops the connection
rather than claiming that delivery is available. Retained routing and status strings are limited to 1,024 characters;
response frames are capped at 1 MiB. Outgoing input remains bounded at 8 MiB. IPC writes and reply waits
have deadlines. A partial write or desktop error after forwarding is recorded as `unconfirmed`, because the desktop
may have accepted the input before its reply was lost.

At most 64 Codex threads are peers at once. `splice peer codex detach` revokes one at once, and `--purge` deletes its
journal too.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | done (for send: submitted) |
| 1 | refused by the daemon, with the error printed |
| 2 | usage |
| 3 | daemon unreachable |
| 4 | rate limited |
| 5 | transport failed |

## Where it stores things

| Path | What |
|---|---|
| `<settings dir>/peers/<name>/peer.json` | the registration |
| `<settings dir>/peers/<name>/limit.json` | the peer's own send limit, when it has one |
| `<settings dir>/peers/<name>/peer.key` | the peer's key, the only copy |
| `<settings dir>/peers/<name>/webhook.secret` | the webhook signing secret |
| `<settings dir>/peers/<name>/webhook.bearer` | the optional webhook bearer |
| `<settings dir>/peers/<name>/webhook.secret.<id>` and `webhook.bearer.<id>` | the same two for one webhook, named in `peer.json` beside its URL, so a push to one receiver never carries another's; the ones before the last `set` stay until the next |
| `<state dir>/peers/<name>/journal.jsonl` | what the peer received, rotated at 50 MiB |
| `<state dir>/peers/<name>/outbox.jsonl` | one line per send, with its id, the size and the SHA-256 of the text, never the text |
| `<state dir>/peers/<name>/acknowledged.json` | the messages a Desktop Project chat acknowledged, by id, and whether each writer's receipt went |
| `<state dir>/peers/<name>/codex.cursor` | a codex peer's last message handed to its thread |
| `<state dir>/peer-host/host.json`, `host.lock` and `start/<name>` | the one process that serves every peer, and the peers asked of it |
| `~/.claude/sessions/<pid>.json` and its `.key` | the registry record that makes the peer visible to Claude Code |

Folders are mode 0700 and files 0600, except the registry record, which is 0644 as Claude Code writes its own.

## Trust boundary

The boundary is the Unix user. The registry, the key files, the sockets and the Splice config are all
readable by any process running as this user, and by nothing else. A same-user process can write any frame
to any socket. Splice cannot stop that, and Splice does not claim to.

Here is what Splice does guarantee:

- **A sender name cannot be forged through Splice.** Every frame Splice writes carries the name of the
  peer whose key authenticated the request, and nothing taken from the request.
- **A peer key opens only its own peer's routes.**
- **No socket accepts a wrong token or another uid.** Splice's sockets refuse any connection from another
  uid, and any frame that follows an auth line with a token other than the socket's own `peerToken`. A
  frame with no auth line is accepted, as Claude Code itself accepts one on Linux, and is journaled with
  `"auth":"none"`.
- **Every inbound sender is labeled by how it was checked.** The journal marks it `registered` when its
  `from` address names a live registry record, or `unregistered` when it does not. Neither label proves who
  wrote the bytes, and the docs say so.

So `check: registered` tells you the address belongs to a live session. It does not prove which process wrote
the message.

### Across machines

A message from another machine (`<peer>@<machine>`) crosses a second boundary: **the Tailscale user**. The receiving
machine trusts Tailscale's answer to `tailscale whois` for the caller's address, and admits only an untagged node of
its own Tailscale user. Tailscale's WireGuard encrypts and authenticates the traffic between the two machines; the HTTP
on top of it carries no key of its own.

- **The machine name is Tailscale's.** The `@<machine>` a recipient sees is the name Tailscale gives the caller's node,
  never one taken from the request.
- **The peer name is the other machine's claim.** The `from` in front of the `@` is whatever that machine's splice
  says sent it, checked only for the shape of a peer name (or, beside a `fromSession`, for the shape of a session name
  and id). Any process of your Tailscale user on that machine can send as `anything@that-machine`. Treat it as you
  treat a same-user process here: a label, not a proof.
- **Nothing reaches other users.** A node another user shared into your tailnet, or a tagged server, is refused even
  when it can reach the port.
