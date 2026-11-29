---
name: splice-peer
description: Coordinate, message, inspect, launch, stop, and resume peer agent sessions through Splice (`splice-peers` MCP tools, `splice launch`, `splice peer`, and `splice session`). Use whenever listing peers or Desktop pipe seats, sending agent-to-agent messages over Splice sockets, checking delivery receipts, reading a peer's screen or scrollback, launching detached worker seats, stopping or resuming peers, pruning stale peers, or troubleshooting peer auth and delivery.
---
<!-- splice-managed: splice-plugin -->

# Peer Coordination & Session Control on Splice

Splice separates **agent-to-agent peer messaging** (over Splice's Unix domain sockets) from **session lifecycle & inspection** (backed by `seatd` under the hood) and **human/app-originating input** (`seatd` seated messaging).

---

## 1. Channel Rules (Strict Separation)

Use the right channel in this exact order:

1. **Claude Desktop native session tools first** — when running inside Claude Desktop with native session tools available (`list_sessions`, `send_message`, etc.) and targeting another Claude Desktop session, use them directly.
2. **Agent-to-agent messaging → ALWAYS Splice Peer over Splice UDS sockets:**
   - **MCP (`splice-peers`):** `list_peers`, `send_peer_message`, `peer_status`
   - **CLI:** `splice peer list`, `splice peer send`, `splice peer inbox`, `splice peer status`
   - Messages travel strictly over Splice's Unix domain sockets (`$XDG_RUNTIME_DIR/cc-socks/<pid>.sock`) with authenticated peer envelopes (`<cross-session-message>`) and socket delivery receipts.
   - **NEVER use `seatd send-message` or `seatd inbox send` for agent-to-agent messaging.**
3. **Human / voice / app-originating messages → `seatd` seated messaging ONLY:**
   - `seatd send-message` and `seatd inbox send` are reserved strictly for messages originating from a human user, an app, or a live voice assistant so they arrive in the session as the human ("me") — never as agent-to-agent peer traffic.
4. **Session launch, inspection, stop, and resume → Splice session controls (`seatd` under the hood):**
   - **MCP (`splice-peers`):** `read_peer_session`, `stop_peer_session`, `resume_peer_session`
   - **CLI:** `splice launch`, `splice session`
   - Only drop down to raw `seatd` CLI (`seatd doctor`) when diagnosing `seatd` daemon health.

---

## 2. Naming & Addressing Map

Every live peer carries both a human-readable label (including its `seatd` seat name when seated) and stable machine IDs. Splice accepts **any** of these as `to`:

| Identifier | Example | Where it comes from |
| --- | --- | --- |
| Readable seat / display name | `worker-api`, `repo-claude-pipe` | `seatd` seat name or `--display-name` / `--seat` |
| Stable peer ID | `cc-12345`, `codex-<thread>` | Auto-subscribed harness PID or registered peer name |
| Session ID | `local_<uuid>` or `<uuid>` | Desktop `hostSession` or harness session UUID |

`list_peers` and `splice peer list` display all three together, for example:
`worker-api (seat: worker-api · id: cc-12345 · session: local_<uuid> · transport: native-pipe)`.

Live `seatd` seats — including Claude Desktop pipe seats — are auto-surfaced in `list_peers` and `splice peer list` and mapped to their Splice UDS peer sockets. Dead, zombie, orphaned helper (`cat`, `sleep`, `tail`, `tee`) owners, and gone-seat peers are retired automatically.

---

## 3. Launching Detached Workers

Launch a named worker seat with automatic peer registration and an initial brief:

```bash
splice launch claude \
  --name worker-api \
  --cwd /path/to/repo \
  --model claude-opus-4-6 \
  --detach \
  --brief "Implement and test the pagination fix, then report back."
```

Then coordinate with it via Splice Peer using its readable name (`worker-api`).

---

## 4. Messaging, Receipts, and Session Control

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

Always pass a caller `id` (`--id`) when retrying so duplicate sends are idempotent.

### Inspect, stop, and resume peer sessions

All session control tools enforce the caller's `sendTo` scope and use `seatd` under the hood:

- **Read status + screen:** `read_peer_session({ "to": "worker-api" })`
  - Pass `"since": "<hash>"` for incremental screen diffs, or `"capture": true` (and optional `"lines": 200`) for scrollback + screen.
- **Stop & retire:** `stop_peer_session({ "to": "worker-api" })` — stops the `seatd` seat and retires its peer registration (self-stop is refused).
- **Resume:** `resume_peer_session({ "to": "worker-api", "session": "<optional-id>" })` — resumes a stopped seat in its recorded or specified session.
- **CLI equivalents:** `splice session list`, `splice session read <name>`, `splice session screen <name>`, `splice session stop <name>`, `splice session resume <name>`.

---

## 5. Auth Rules, Pruning & Troubleshooting

- **No cross-peer `--as` spoofing:** Inside a bound session (`SPLICE_PEER_NAME`, `SPLICE_PEER_KEY_FILE`, kernel-owned harness ancestor, or `CODEX_THREAD_ID`), passing `--as <other-peer>` is refused. Omit `--as` so Splice uses your bound identity automatically. Outside a bound session, `--as` requires a readable management key (authorized operator shell).
- **Outside `sendTo` (`403`):** The target is not allowed by this peer's `sendTo` scope. Check `splice peer list` to verify scope (`*` or explicit target names/IDs).
- **No peer socket (`409`):** A `session-only` seat is visible for `read_peer_session` / `stop_peer_session` / `resume_peer_session` but has not registered a UDS peer socket in `~/.claude/sessions/`. Ensure the target session runs with Splice peer messaging enabled rather than falling back to `seatd send-message`.
- **Cleaning stale peers:** `GET /api/peers` and `list_peers` automatically retire dead, zombie, orphaned-helper owners and gone seats. To also clean old persistent registrations explicitly, run `splice peer prune [--stale-days N] [--dry-run] [--purge]`.
