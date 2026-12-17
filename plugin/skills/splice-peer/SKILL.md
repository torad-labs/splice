---
name: splice-peer
description: >-
  Message, inspect, stop, and resume agent sessions that Claude Code Desktop's
  own session tools cannot reach (terminal seats, Codex, and agy outside
  Desktop) through Splice peers: the `splice-peers` MCP tools, `splice peer`,
  and `splice session`. Inside Claude Code Desktop, start a session with
  Desktop's `start_session` and the model you want (any model the Desktop
  picker defines, non-Anthropic ones included) and message one with
  `SendMessage` or `send_message`; never `splice launch claude`. When Desktop
  cannot start a session, start a `seatd` seat. Use this skill for listing
  peers, sending agent-to-agent messages over Splice UDS sockets
  (`send_peer_message`, `splice peer send`), delivery receipts (`peer_status`),
  reading a peer's screen (`read_peer_session`, `splice session screen`),
  stopping or resuming seats, pruning stale peers, anti-spoofing, and peer auth
  or delivery troubleshooting. Agent traffic never goes through human `seatd`
  messaging.
---
<!-- splice-managed: splice-plugin -->

# Peer Coordination & Session Control on Splice

Three concerns stay separate: **starting a session** (Claude Code Desktop's `start_session`, else a `seatd` seat), **agent-to-agent messaging** (Desktop's own tools between Desktop sessions, Splice's authenticated Unix domain sockets for everything else), and **human/app/voice input** (`seatd` seated messaging).

For general gateway operations, config, or daemon troubleshooting, use the `splice` skill.

---

## 1. Strict Channel Order

Follow this order so every session starts where its owner can see it and every message carries truthful provenance:

1. **Inside Claude Code Desktop, Desktop's own tools come first.** A session Desktop starts shows in the user's sidebar, where they can open, steer and stop it.
   - **Start a worker or reviewer:** `start_session` with the model given directly. It takes any model the Desktop picker defines, non-Anthropic ones included, so no later model switch is needed.
   - **Message a session:** `SendMessage` (or the session tools' `send_message`) to its `local_…` id.
2. **When Desktop cannot start one** (refused, or you are not in Desktop): start a `seatd` seat (`seatd start <seat>`; the `seatd` skill has its options). Not `splice launch claude`: it is the side-by-side terminal launcher for people, not how agents start workers.
3. **Agent-to-agent messaging with what Desktop cannot reach** (terminal seats, Codex, agy outside Desktop) -> Splice peers over Splice UDS sockets:
   - **MCP (`splice-peers`):** `list_peers`, `send_peer_message`, `peer_status`
   - **CLI:** `splice peer list`, `splice peer send`, `splice peer inbox`, `splice peer status`
   - Messages travel over Splice's Unix domain sockets (`$XDG_RUNTIME_DIR/cc-socks/<pid>.sock`) with authenticated `<cross-session-message>` envelopes and delivery receipts.
   - **Why not `seatd`?** `seatd send-message` / `seatd inbox send` injects input as the human operator ("me"), breaking agent provenance and auditability. Never use `seatd` messaging for agent-to-agent traffic.
4. **Inspect, stop, and resume seats** -> Splice session controls (`seatd`-backed):
   - **CLI:** `splice session list|read|screen|stop|resume`
   - **MCP (`splice-peers`):** `read_peer_session`, `stop_peer_session`, `resume_peer_session`
   - Drop down to raw `seatd` CLI (`seatd doctor`) only when diagnosing `seatd` daemon health.
5. **Human / app / GPT Live input ONLY -> `seatd` seated messaging:**
   - Reserve `seatd send-message` and `seatd inbox send` strictly for input originating from a human user, a desktop/mobile app, or a live voice assistant (e.g., GPT Live) so it arrives in the target session as the user.

---

## 2. Check Availability Before Starting a Worker

Before starting a worker on a model, check live provider and model availability so it does not start on a held, signed-out, quota-exhausted or not-ready model:

```bash
splice accounts --available
```

Then start it as section 1 says, with a short, readable name (`worker-api`, `verifier-auth`) so you and the user recognize it in the sidebar, `list_peers` and `splice session list`.

---

## 3. Naming & Addressing Map

Every live peer carries both a human-readable label (including its `seatd` seat name when seated) and stable machine IDs. Splice accepts **any** of these as `to`:

| Identifier | Example | Source |
| --- | --- | --- |
| Readable seat / display name | `worker-api`, `repo-claude-pipe` | `seatd` seat name, `--display-name` or `--seat` |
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
| `delivered` | Target peer's UDS socket acknowledged receipt |
| `queued` / `accepted` | Frame written to socket or queued; poll `peer_status` with the returned `msgId` |
| `unconfirmed` | Target accepted the frame but could not confirm delivery; inspect before resending |
| `unavailable` | Refused, dropped, expired, or target offline |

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
