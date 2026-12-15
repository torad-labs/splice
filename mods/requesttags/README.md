# Request tags for a single local run

`requesttags` is an observe-only TypeScript mod. It sends metadata as JSON lines to a local, owner-only
FIFO. No event history, replay, network destination, inference-body changes, model tools or rewards.
Shape decides how to use an event. **Off by default**, also after installation, upgrade, mod enable,
mod restart and daemon handover. No Splice or seatd session is enrolled by these files.

The separate [Gym request stream](../../docs/specs/gym-requests-v1.md) uses the local management API,
not this mod or FIFO. It numbers sends per physical request; `request.tagged` keeps turn-wide attempts.

## Owner workflow (Linux or macOS)

Use a build containing the `request.tagged` host and launcher, a running local daemon, and Bun. As with
all Mods, install only code you trust: mods run as your OS account, not in a sandbox. A process already
controlling that account or the management key is an owner, not an untrusted inference client.

1. Install the mod from this repository with `splice mod install ./mods/requesttags`. Confirm it
   is running with `splice mod list`. An older host says the event is not served and emits nothing.
2. Create the FIFO once, in this mod's private data folder (adjust for a custom state root):

   ```bash
   mkfifo -m 600 "${SPLICE_STATE_DIR:-$HOME/.splice/state}/mods/data/requesttags/events.fifo"
   ```

   Have a trusted local reader open the FIFO for the run, for example with `O_RDWR | O_NONBLOCK` on Linux
   or macOS. Each event opens and closes a writer. A plain read-only reader must reopen at EOF. Missing
   or slow readers lose events; nothing is spooled. Do not substitute a regular file or symlink.
3. Choose **two different lowercase random UUIDv4s**. Set `session` to the new client session ID and
   `episode` to an opaque ID not derived from a name, session or secret. Supply the same episode explicitly
   and separately at seatd only if you also opt that task in. No ID lookup, auto-join or forwarding.
   From an owner terminal, start one run on the local Splice door (the `claude` command must be the
   Splice launcher):

   ```bash
   sh -c 'splice mod tags requesttags "$$" on "$1" "$2" code implement worker && exec claude --session-id "$1"' sh "$session" "$episode"
   ```

   The shell's PID survives exec. The CLI prints the matching stop command. Do not arm a long-lived
   shell or daemon. No earlier turn or existing seat is retroactively included.
4. Stop from another owner terminal at any time with the PID printed when arming:

   ```bash
   splice mod tags requesttags "$pid" off
   ```

   Every successful stop waits for an already released handler and discards pending payloads, including
   retries in an open turn. It cannot recall bytes delivered to a reader. A wrong mod name or PID, or a
   grant already gone, returns an error (HTTP 404), not a successful stop. Process exit, another owner
   launch through the local door using the PID, disabling/removing that mod or losing that host also
   ends the grant. A subsequent launch needs a new explicit opt-in. `SPLICE_MODS_OFF=1` or naming this
   mod vetoes delivery.

## Control and data contracts

The CLI uses the loopback management-key-only `POST /api/mods/{name}/request-tags/{pid}` with exactly
`session_id`, `episode_id`, `task`, `phase` and `role` strings. `DELETE` on that path revokes the grant.
The launcher must be a live process owned by the daemon's OS user. Only a management-key launch on
this daemon's own door can claim a grant and receive a fresh proof in its process environment.
Browser and remote launches cannot claim or cancel a grant. That proof is not
a tag. The gateway checks it with the launch ID, session and absence of agent/parent headers on each
admission. It is stripped on nested launches, redacted in traces and not forwardable. No grant applies
to a remote recipe, a desktop session without this launch, or an older session restored from disk.
Launch labels, inference headers or bodies alone, manifests, team keys and telemetry settings cannot arm it.
Ordinary Mods events, including their existing labels and opt-outs, are unchanged.

| Annotation | Accepted values |
|---|---|
| task | code, debug, review, test, docs, research, other |
| phase | plan, implement, verify, revise, other |
| role | lead, worker, reviewer, other |

The mod emits `source: "splice"` plus the [RequestTagged contract](../contract/index.ts). Each line has
a unique `event_id`, `timestamp_ms` (Unix ms), `episode_id`, random per-run `session_id` (not the client
ID), `turn_id`, annotations and `kind`. Deduplicate on source and event ID. Each `request` identifies a
logical upstream round; `request_id`, one-based `round` and `model` also accompany its `attempt`,
`response` and `tool_requested` events. Only exact public model IDs from the shipped rate table appear;
others become `other`. Attempts use the turn-wide transport ordinal, including retries, and `http` or
`ws`. Only an observed HTTP response has a status. A requested tool category does **not** establish
execution. `turn_complete` reports the whole turn's outcome and usage once, not per attempt. Input tokens
include cache reads and writes. Missing events are unknown, not a failure or success.

Synthetic example (the [host fixture](../contract/examples/request-tagged.json) with the source added):

```json
{"source":"splice","event_id":"158ab4b5-5238-44ca-b731-bb29b9e9b9fe","episode_id":"487d29fc-3979-4022-926b-ba35cc9ca1c4","session_id":"a5ed9bed-60eb-4cae-aefd-bfa3c1c742d4","turn_id":"e95877f3-e6a7-4eb0-b4ee-1cf37b544419","request_id":"34f869a1-5ad8-4f4a-befd-623215778ed7","timestamp_ms":1796999999000,"kind":"attempt","round":1,"attempt":1,"transport":"http","task":"code","phase":"implement","role":"worker","model":"other"}
```

For an isolated check, build `:app:shadowJar` then run `bun tools/e2e/src/mods/request-tags.ts`.
The scratch daemon, synthetic client, local upstream, two subscribers and ordinary recorder use a
temporary home. No real session, provider login, installation or restart is needed.
