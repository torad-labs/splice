# The door, served on the network

> **Status: share mode is removed.** These parts of this spec no longer exist: the listener on port 3097,
> admission by source address or `Host`, the `splice share` command, the `[share]` setting, and the door and the peer
> routes answered on the share listener. What remains is the client side: `[remote.<command>]` (`splice remote`) and
> its address grammar, with `splice desktop on --door`; both reach only a machine on an older build that still shares. `[share]` in `splice.toml` is now a `check-config` finding. Another machine presents a key
> to the [server listener](server-mode.md). The sending side of section 7 (peers on the tailnet: the Tailscale
> lookups, the client that posted to another machine's share listener, `splice peer list --machine`) is removed too.

## Historical record

One splice runs on a box. Its door answers on the network, the way Bedrock does, and any machine pointed at it gets
every model of every account signed in on that box plus every local server it runs, with one command and no credential
on the machine.

`docs/specs/door-default.md` built the door for `claude` on one machine: Claude Code's Mantle dialect, where the model a
request names decides which provider runs it. This spec lets another machine use that door.

Decided on Nov 18, 2026: heads are deprecated, so the network goes through the door and not through a command
per head; and the tailnet is part of "the network", which reverses the Oct 24 "Tailscale is not part of this" in
`lan-share.md`.

## What a person sees

- On the box: `splice share on` (the share listener, port 3097) now also answers the door. `splice share status` prints
  the door's address, how many models it serves, the one command another machine runs, and the gateway variables a
  Claude Code without splice runs on it.
- On another machine: `splice remote add http://<box> --as claude-remote` links `claude-remote` to the box’s door. `/model` lists
  every model the box serves, labelled `splice · <command> on <box>`. The session runs over that machine's own
  `~/.claude`, and no credential lands there.
- A Claude Code without splice runs on it from the gateway variables `splice share status` prints:
  `ANTHROPIC_BASE_URL=http://<box>:3097/door`, `ANTHROPIC_AUTH_TOKEN=splice-lan`,
  `CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY=1`, `ANTHROPIC_MODEL=<starting model>` (when a model is served) and
  `CLAUDE_CODE_MAX_CONTEXT_TOKENS=<window>` (the starting model's published catalog window).
- On the box itself the same door answers at `http://127.0.0.1:<control_port>/door`, for its own `claude` and its
  own Claude Desktop, each with its key. A call at the share listener that presents one of those keys is answered
  as that caller.
- A machine that answers no door (an older splice) is refused with the door's add, never linked command by command.

## Decisions

### 1. The door is a path of the share listener

`GET /door/launch`, `GET /door/v1/models`, `POST /door/v1/messages` and `POST /door/v1/messages/count_tokens` on the
share listener; any other method there is a 404. No head may be offered under the name `door`. Every request passes the
share listener's admission first, then, for a turn, the JSON-only rule every turn there has. A daemon with no door
answers 404 naming the machine; a door whose heads are still starting answers 503 saying when it opens.
`/door/v1/models` is the list a team's door gives (DoorCatalog), so a provider on another machine whose `base_url` is
this door discovers its models as it discovers any provider's.

### 2. Who may reach it: where a request comes from

There is no key. The box admits a source by where it is: this machine's LAN as `lan-share.md` defines it, and its
tailnet. A source on 100.64/10 or fd7a:115c:a1e0::/48 is admitted while the box holds an address there itself (so it is
a peer of the same tailnet, which Tailscale already admitted); on a box with no tailnet address those ranges are a
carrier's NAT and are turned away. The Host may also be the box's MagicDNS name (`<box>.<tailnet>.ts.net`). A request
with an Origin, and a turn that is not JSON, are still refused, so a web page cannot use the door.

Mantle sends a bearer token whatever happens. The box ignores it; the machine sends the fixed word `splice-lan`, so a
door key per device costs the user nothing and the LAN alone is trusted, as `lan-share.md` decided.

### 3. What a turn runs on

The same door the terminal's `claude` uses: the model a request names picks the head (`DoorRouting`), Claude's own
models run on the Claude accounts added to splice, and a model the door does not serve is refused by name with nothing
sent upstream. The caller is the terminal's (`runsNamedModels`), the window and starting model are the terminal lane's,
and a turn's row reads as a `claude` session of this door.

### 4. The launch on the other machine

`splice remote add http://<box> --as claude-remote` writes `[remote.claude-remote] url = "http://<box>:3097/door"`.
The share port is used when the address names none. Plain `claude` stays personal unless already wrapped. Each launch asks `GET /door/launch`
for the box's models, window and starting model, so a sign-in on the box reaches the next session with no restart, and
builds the launch `claude` on the door has here (`DoorSession`), with the box's door as the base URL. A `[remote.claude]`
is asked before this machine's own door and head. A box that can't be reached, or refuses, is said before Claude Code
starts, naming it and the reason.

### 5. The per-command share is removed

`splice share status` prints the door and the one add that puts another machine's `claude` on it. Any other first path
segment on the share listener is a 404 saying the machine shares its door alone, with the add to run. `splice remote
add` of one command's address is refused, and a `[remote.<command>]` left from the per-command days still loads: its
launch reaches the box and prints that 404.

### 6. Claude (Splice) on another machine's door (desktop-remote-door)

`splice desktop on --door <address>` puts Claude (Splice), the isolated Desktop profile beside the regular Claude
Desktop, on another machine's door. The regular Claude Desktop stays as it is. The address is read as `splice remote
add` reads one: `devbox.lan`, `http://devbox.lan:3097` and `http://devbox.lan:3097/door` all name
`http://devbox.lan:3097/door`. `GET <door>/launch` and `GET <door>/v1/models` are asked first. A machine that can't be
reached, refuses, or answers no door is refused with its reason, and nothing changes.

- **A relay on loopback, not the door's address.** Claude Desktop accepts an http gateway address only on loopback; any
  other address must be https. It checks this when it reads `inferenceGatewayBaseUrl` (seen in Desktop 19.39161.4). So
  the profile names `http://127.0.0.1:<control_port>/remote-door`, and this machine's daemon relays each request to the
  recorded door at the same path under it.
- **No key leaves the machine.** The credential helper and the launcher are unchanged. They give the desktop key to
  the relay alone, on loopback, which checks it as the door does, holds it back, and sends `splice-lan` in its place
  (decision 2). The launcher restores the key for the relay's address and for nothing that names the other machine.
- **The record.** `<state>/desktop.json` keeps `remote_door: {url, machine}`. A daemon start, a policy publish and
  `splice launch claude-desktop` keep the profile on the relay while it is there. `splice desktop --json` gives
  `remote_door`, and `splice desktop` and `splice doctor` name the machine.
- **Models.** The other door's list is written into `inferenceModels` at `on`, with discovery left on, so Desktop
  follows that door at each launch. Claude's rows keep their tier. Another lab's model takes its Effort control from
  that door's Claude Opus. The model its sessions start on, or `--model`, is listed first.
- **The `x-splice-desktop: app` header stays.** It rides through the relay, and the other machine's door gives a
  Desktop turn the app-mode window it gives its own Desktop.
- **`--replace-default` is refused with `--door`.** The regular Claude Desktop never runs on another machine. `splice
  desktop on` without `--door` puts Claude (Splice) back on this machine's own door, and `off` forgets the other door.

### 7. Peers on the tailnet (Dec 21, 2026)

A session on one of a person's machines messages a session on another as `<peer>@<machine>`, the machine being its
Tailscale MagicDNS short name. The share listener carries it, since it is already the one port a machine opens to its
other machines.

- **Routes.** `POST /peers/send` takes `{"from"?, "to", "text", "id"?, "pid"?, "procStart"?}` and answers in the local
  send's shapes. When an earlier send under the `id` may have arrived, the body is `{"from"?, "unconfirmed": {"to",
  "text", "id", …}}`: the message then goes only to a session that keeps ids, also when this daemon restarted since. A
  Splice from before Dec 29, 2026 finds no `to` in that body and answers 400, so it never delivers such a repeat as a
  new message. The sending machine then answers 409 with what it knows of the earlier send, and never sends the
  ordinary shape instead.
  `GET /peers` gives `name`, `displayName`, `seat`, `alive` and `transport` alone. Both answer `{"error"}` when refused.
- **Who.** Decision 2's checks and no `Origin`, then the tailnet owner check: the source is on a tailnet range, and
  `tailscale whois --json <ip>` names an untagged node whose `UserProfile.ID` is this machine's `Self.UserID` from
  `tailscale status --json`. The CLI runs with a fixed argv, the IP checked first, a 2 s deadline and an environment
  of `HOME` alone; this machine's user is kept 30 s and each whois 5 s. The machine name is the node's `ComputedName`,
  else the first label of its `Name`.
- **Who sent it.** The recipient sees `<from>@<machine>`, or `shell@<machine>` with no `from`, which must be a peer
  name. The machine is Tailscale's; the peer name is that machine's claim.
- **Delivery.** The local resolution and drivers, with no reply address and never seatd; text at most 32,768 bytes
  (413 above), 404 and 409 from resolution, a rate per `<from>@<machine>`, and `id` idempotence.
- **Sending.** `POST /api/peers/self/send` with a remote `to` checks the peer's `sendTo` (`*` or the whole address) and
  rate, then posts to the other machine with `from` the peer's own name, no proxy, no redirects and a short deadline,
  and records the send. It connects to the tailnet address the name resolves to, so a name that resolves off the
  tailnet is never sent to. A machine that does not answer is 503 `unavailable`. `splice peer send <peer>@<machine>`
  with no peer bound and no `--as` posts straight to the other machine with no `from`; `splice peer list --machine`
  reads `GET /peers`.

### 8. Sessions on the owner's machines appear as if local (Dec 21, 2026)

Decision 7 made a session on another machine reachable as `<peer>@<machine>`. A person running sessions on several of
their own machines should not have to know which one a session runs on. So the sessions on all of the owner's
machines appear, and are addressed, as if they ran on the machine at hand; `@<machine>` is written only on a collision.

- **Directory.** Each daemon with `[share] enabled` lists the owner's other machines from `tailscale status --json`
  (online, untagged, the same `UserID` as `Self`; the MagicDNS short name) and reads each one's `GET /peers` in
  parallel, 1.5 s each, cached 10 s and read again on a lookup miss (at most every 2 s). A machine that does not answer
  contributes nothing. A sender heard from is added at once and kept 10 minutes.
- **Listing.** `GET /api/peers`, `splice peer list` and `list_peers` add the remote sessions as ordinary rows under
  their plain names, with `machine` in the JSON; the human line has no machine. A name taken here, or on two other
  machines, is listed `<name>@<machine>`.
- **Sending.** A plain name is resolved here first; failing that, one remote match is forwarded as decision 7's send,
  several is 409 with `choices`, none is 404. The peer's `sendTo` may name the plain name or the whole address.
- **Receiving.** The recipient sees the plain sender name, unless a session on its machine has that name; a shell is
  still `shell@<machine>`.
- **Claude Code's own tools.** The daemon keeps a stand-in per live remote session: a registry record under the shown
  name, marked `spliceStandIn`, whose pid is an anchor process of the daemon's, and an inbox socket the daemon serves.
  `ListAgents` lists it; `SendMessage` to it is forwarded over the tailnet as from the writing session (within its
  `sendTo`); a message from the remote session names the stand-in's socket as `from`, so a native reply goes back. At
  most 32; removed when the session or machine leaves the directory, and all of them when the daemon stops.
- **No loops.** `GET /peers` on the share listener lists only the machine's own sessions; splice's registry read skips
  every record marked `spliceStandIn`, so no stand-in is listed, resolved, or re-exported.

**Addendum, Dec 21, 2026: plain Claude Code sessions.** A two-machine test found two gaps. A plain Claude Code session
(Claude Desktop's Code-tab sessions are these) is neither a peer nor a seat, so `GET /peers` left it out and the other
machine listed nothing, although a local send reaches it by its registry record. And such a session's message through
a stand-in arrived as `shell@<machine>`, since its session name, free text with spaces, is no peer name, so nobody
could reply to it.

- **Listing.** `GET /peers` also gives each live registry session that has its own messaging socket and a well-formed
  session id no other live record shares, and that no peer or seat row stands for (by session id or socket):
  `name` (the registry name, or the first 8 characters of the session id when it has none, or none that may be shown),
  `sessionId`, `alive`, `transport: "native"`, `source: "session"`. Never a socket, pid, path or working folder; never
  a `spliceStandIn` record. A name may be shown when an envelope attribute carries it as written (no `"`, `<`, `>` or
  line break), with no other control or format character, no `@`, no space at either end, and at most 128 characters.
- **Addressing.** The directory keeps such a session by its session id at its machine. It is listed under its name, as
  any remote session is (`<name>@<machine>` on a collision, `<short id>@<machine>` beside another of its name on its
  own machine), and found by that name, its session id, or an 8-character prefix. A send to it, by plain name or by
  `<name>@<machine>`, names its session id as `to`, which the receiving resolver matches exactly; `POST
  /api/peers/locate` gives that `to` to a shell's `splice peer send`. A `<name>@<machine>` address may carry such a
  name, spaces included. The stand-in's registry record shows the name.
- **Sender.** A stand-in that a live registry session (not a named peer) writes to forwards `from`, its shown name,
  with `fromSession`, its session id; the rate counts it by that id. The receiver accepts a `from` that is no peer
  name only beside a `fromSession` that is a session id, and only a name that may be shown; anything else is 400. It
  shows the sender by that name (or `<name>@<machine>` on a collision), adds it to the directory by its session id,
  and names its stand-in socket as `from`, so a reply by name or a native reply reaches that session. Its rate and
  `id`s count it by that id. A bound peer's `POST /api/peers/self/send` is unchanged, and an unbound CLI send from a
  shell is still `shell@<machine>`.

**Addendum, Dec 25, 2026: lost messages.** `POST /peers/send` answers when the message reached the session's socket. A
session that lost it afterwards says so by receipt to the stand-in the message came from, and the stand-in let every
receipt go, so the writer never learned of it.

- **From another machine.** The stand-in remembers each message it carried (its id, the name its writer used for the
  recipient, and the first 80 characters; the last 4,096 in all). On a receipt that says `dropped`, `refused`, `denied`
  or `expired` it posts one line to the writer's machine as an ordinary `/peers/send`, to the writer's name or session
  id, and forgets the message. The line holds the message's id, because Claude Code drops a text it had from the same
  sender within 30 s. On a 429 the line waits for room and goes again; lines to other machines do not wait for it.
- **The socket stays while a message is held.** The receipt goes to the socket the message named. After a `held`
  receipt the stand-in keeps its anchor and socket until the message ends: a new label rewrites its record in place, and
  a session its machine no longer lists loses only the record. At the cap of 256, one without a record gives way.
- **No loops.** The line carries no `from`, so the writer's machine delivers it as from `shell@<machine>`, with no reply
  socket. No receipt for it can come back. A message whose writer is a shell has no stand-in: its loss is only logged.
- **To another machine.** A message written to a stand-in here that the other machine refused, or that never left this
  one, gets its writer a `refused` or `dropped` receipt with the reason. One that went out and got no answer of a peer
  route (none within 10 s, a connection cut, another program's answer) gets `unconfirmed`, since it may have arrived.
- **Not covered.** The wire has no receipt between machines, so `peer status` on the writer's machine still says
  `accepted`, and `held` is not passed on. A daemon restart gives every stand-in a new socket, so a receipt for a message
  carried before it reaches nobody.

## Not in this change

- Server mode's keys, ledger, budgets and metrics for whoever reaches this door. They stay on the server-mode listener.
- The plan-login refusal in server mode's check-config.
- A door key per device, and a join step.
