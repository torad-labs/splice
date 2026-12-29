---
name: splice-peer
description: "Use post_peer_update for optional progress and read_peer_updates at checkpoints. Send assignments, questions, blockers and handoffs immediately. Manage Splice peers and worker sessions."
---
<!-- splice-managed: splice-plugin -->

# Peer Coordination & Session Control on Splice

Splice keeps three concerns strictly separated: **agent-to-agent messaging** (authenticated Splice Unix domain sockets), **session lifecycle & inspection** (`splice launch` / `splice session` / `splice-peers` MCP backed by `seatd` seats), and **human/app/voice input** (`seatd` seated messaging).

For general gateway operations, config, or daemon troubleshooting, use the `splice` skill.

---

## Choosing whether to wake another session

- Send user input, steering and cancellations through the existing human controls immediately. Send assignments, questions, blockers, decisions, requests for action and required completions immediately with the normal peer tools. Keep requested Rig and CI wake subscriptions. If in doubt, send.
- For status checks, use `list_peers` or `read_peer_session` with `statusOnly: true`. With the local tools installed, use `splice-status rig WORK_ID` or `splice-status ci OWNER/REPO RUN_ID`. These read records without asking another agent.
- For progress that needs no response, use `post_peer_update` with the `peerId` of a local row marked `quietUpdates: true` in `to`, a stable `task`, an increasing decimal `revision` and short `text`. Read grouped progress with `read_peer_updates` when checking on work. A quiet receipt only records state. Always send the actual handoff separately when a worker needs to continue.
- In automation, `splice-status rig WORK_ID --follow --post PEER` records progress and completion in the peer's journal. CI supports the same options. No wake-up happens on failure either, so keep active subscriptions for fixes. For an immediate request, including across machines or with older versions, use `splice peer send`.

---

If your tool list predates quiet progress, run `splice peer update TO TASK REV TEXT` and `splice peer updates --json`. The current seat name, Desktop session ID and verified launcher ID address the same registered peer. Check the current listing after a process change. A missing progress journal or an empty one says nothing about whether work is finished. Never start a turn just to announce these commands.

## 1. Immediate messages and session controls

Follow this channel hierarchy in order so messages always carry truthful provenance:

1. **Work, questions, blockers, handoffs and anything needing attention go straight to the session.** A busy session can take mail during its turn; Antigravity queues it until its current answer ends:
   - **Claude Code to Claude Code (Claude Desktop's Code sessions included):** `SendMessage` to the session's **name** from `ListAgents`.
   - **Desktop Project chat:** send once to its full `dp-` ID, even when unlisted. Splice offers earlier unread mail first. A running main chat can relay thread mail. Seatd can resume an eligible chat with its saved transcript and CLI. Never use the Desktop window to deliver mail. Check the original send ID with `peer_status`; `reason` explains a hold.
   - **Anything else, or when you want a receipt:** the Splice peer tools below, which take a name, a seat or any id.
   - **MCP (`splice-peers`):** `list_peers`, `post_peer_update`, `read_peer_updates`, `send_peer_message`, `peer_status`
   - **CLI:** `splice peer list`, `splice peer send`, `splice peer inbox`, `splice peer status`
   - Messages travel over Splice's Unix domain sockets (`$XDG_RUNTIME_DIR/cc-socks/<pid>.sock`) with authenticated `<cross-session-message>` envelopes and delivery receipts.
   - **Why not `seatd`?** `seatd send-message` / `seatd inbox send` injects input as the human operator ("me"), breaking agent provenance and auditability. Never use `seatd` messaging for agent-to-agent traffic.
2. **Claude Desktop's own messaging -> only for what can wait.** Desktop's `send_message`, and `SendMessage` to a `local_…` id (Desktop delivers that one too), hold the message until the other session's current turn ends. That can take hours; it then arrives with no sent time, beside everything else that was held. Use them to wake a Desktop session that is not running, and put the time in the message.
3. **Session launch, inspection, stop, and resume -> Splice session controls (`seatd`-backed):**
   - **CLI:** `splice launch claude`, `splice session list|read|screen|stop|resume`
   - **MCP (`splice-peers`):** `read_peer_session`, `stop_peer_session`, `resume_peer_session`
   - Without seatd, plain `splice launch claude` starts in the current terminal (including a tmux pane); `--direct` requests this explicitly. Named and detached seats, briefs, JSON seat reports and `splice session` need seatd. Add it with `splice setup --update`.
   - Drop down to raw `seatd` CLI (`seatd doctor`) only when diagnosing `seatd` daemon health.
4. **Human / app / GPT Live input ONLY -> `seatd` seated messaging:**
   - Reserve `seatd send-message` and `seatd inbox send` strictly for input originating from a human user, a desktop/mobile app, or a live voice assistant (e.g., GPT Live) so it arrives in the target session as the user.

---

## 2. Pre-Launch Availability Check & Launching Detached Workers

Before launching a worker seat, check live provider and model availability so you do not spawn a worker onto a held, signed-out, or quota-exhausted model:

```bash
splice accounts --available
```

Then launch a named detached worker seat with automatic peer registration and an initial brief:

```bash
splice launch claude \
  --name worker-api \
  --cwd /path/to/repo \
  --model claude-opus-4-6 \
  --detach \
  --brief "Implement and test the pagination fix, then report back."
```

Give every worker a short, readable `--name` (`worker-api`, `verifier-auth`, etc.) so both you and the user can recognize it immediately in `list_peers` and `splice session list`.

---

## 3. Naming & Addressing Map

Every live peer carries both a human-readable label (including its `seatd` seat name when seated) and stable machine IDs. Splice accepts **any** of these as `to`:

| Identifier | Example | Source |
| --- | --- | --- |
| Readable seat / display name | `worker-api`, `repo-claude-pipe` | `seatd` seat name or `--name` / `--display-name` / `--seat` |
| Stable peer ID | `cc-12345`, `codex-<thread>` | Auto-subscribed harness PID or registered peer name |
| Session ID | `local_<uuid>` or `<uuid>` | Desktop `hostSession` or harness session UUID |

`list_peers` and `splice peer list` format all three together, for example:
`worker-api (seat: worker-api · id: cc-12345 · session: local_<uuid> · transport: native-pipe)`.

Live `seatd` seats — including Claude Desktop pipe seats — surface automatically in `list_peers` and `splice peer list` mapped to their Splice UDS peer sockets. Dead, zombie, orphaned helper (`cat`, `sleep`, `tail`, `tee`) owners, and gone-seat peers are retired automatically.

---

## 4. Messaging, Delivery Receipts & Session Control

### Discover peers

- **MCP:** `list_peers({})` — returns `self`, optional `selfSeat`, and reachable `peers` (with `name`, `peerId`, `displayName`, `seat`, `sessionId`, `transport`, and formatted `label`).
- **CLI:** `splice peer list [--json]`

### Send an agent-to-agent message & check receipts

- **MCP:** `send_peer_message({ "to": "worker-api", "text": "Please run the test suite", "id": "req-1" })`
- **CLI:** `splice peer send [--id req-1] [--json] worker-api "Please run the test suite"`
- **Check receipt:**
  - **MCP:** `peer_status({ "msgId": "req-1" })`
  - **CLI:** `splice peer status req-1 [--json]`
- **Read inbox (helper-backed/shell peers):**
  - **CLI:** `splice peer inbox [--after N] [--ack] [--follow] [--json]`

Native-inbox harnesses (Claude Code and Antigravity) receive replies on their own UDS socket while journaling outbound send receipts through an unlisted Splice return socket so `peer_status` settles to `delivered` without creating duplicate peer entries.

| Status | Meaning |
| --- | --- |
| `delivered` | Target acknowledged receipt. For a Desktop Project, the command started or entered a turn, not necessarily answered. |
| `queued` / `accepted` | Frame written to the socket, or waiting there. A `held` receipt means delivery is still pending; read `reason` and do not send it again |
| `unconfirmed` | Target accepted the frame but could not confirm delivery; inspect before resending |
| `unavailable` | Lost: refused, dropped, expired, or target offline. `reason` says why |

A message to a session on another machine that is lost after that machine took it comes back as one line from `shell@<machine>`: `Your message to <name> was not delivered (<reason>). It was message <msgId> and began: "…"`. It is a notice: do not reply to it. `peer_status` keeps saying `accepted` for that send.

Pass a caller `id` (`--id`) whenever retrying so duplicate sends remain idempotent.

### Inspect, stop, and resume peer sessions

All session controls enforce the caller's `sendTo` scope and operate through `seatd` under the hood:

- **Read status + screen:** `read_peer_session({ "to": "worker-api" })`
  - Pass `"since": "<hash>"` for incremental screen diffs, or `"capture": true` (with optional `"lines": 200`) for scrollback + screen.
- **Stop & retire:** `stop_peer_session({ "to": "worker-api" })` — stops the `seatd` seat and retires its peer registration (self-stop is refused).
- **Resume:** `resume_peer_session({ "to": "worker-api", "session": "<optional-id>" })` — resumes a stopped seat in its recorded or specified session.
- **CLI equivalents:**
  ```bash
  splice session list
  splice session read <name>
  splice session screen <name>
  splice session stop <name>
  splice session resume <name>
  ```

---

## 5. Anti-Spoofing, Pruning & Troubleshooting

- **Anti-spoofing (`--as` refused inside a bound session):** Inside any bound session (`SPLICE_PEER_NAME`, `SPLICE_PEER_KEY_FILE`, kernel-owned harness ancestor, or `CODEX_THREAD_ID`), passing `--as <other-peer>` is refused so one agent cannot impersonate another. Omit `--as` so Splice uses your bound identity automatically. Outside a bound session, `--as` requires a readable management key (authorized operator shell).
- **Outside `sendTo` (`403`):** The target is outside this peer's `sendTo` scope. Check `splice peer list` to confirm allowed targets (`*` or explicit names/IDs).
- **No peer socket (`409`):** A `session-only` seat is visible to `read_peer_session` / `stop_peer_session` / `resume_peer_session` but has no registered UDS peer socket in `~/.claude/sessions/`. Ensure the target session runs with Splice peer messaging enabled rather than falling back to `seatd send-message`.
- **Prune stale peers:** `GET /api/peers` and `list_peers` automatically retire dead, zombie, orphaned-helper owners, and gone seats. To explicitly clean old persistent registrations, run:
  ```bash
  splice peer prune [--stale-days N] [--dry-run] [--purge]
  ```
- **Diagnose `seatd`:** If launching or reading seats fails across all peers, run `seatd doctor` and `splice doctor`.
