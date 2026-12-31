# Claude Desktop, Claude Code, ACP and agy

Start with [mapping.json](mapping.json). Each incoming Desktop control has a named owner, field semantics, an expected outcome and the protocol operations that implement it, where available. Check the direction before sending a frame. A reply, a tool notification and a command can share a name. Forwarding all three as prompts would execute work twice.

| Catalog | What to look up |
| --- | --- |
| [claude-desktop.json](claude-desktop.json) | Desktop launch switches, stdin messages, controls and their parameters, stdout events, reverse requests, response envelopes, SDK types, local notices and runtime probes |
| [acp.json](acp.json) | Per-version JSON-RPC method, receiver, request and result types, updates and referenced definitions from the ACP schema |
| [agy.json](agy.json) | Historical agy 1.6.5 snapshot of binary revision, subcommands, options, slash commands, stream events, status, hooks, tool arguments and negotiated ACP capabilities |
| [mapping.json](mapping.json) | Per-direction routes for the three catalogs, including the gateway's ACP methods and the standalone adapter's dispatch and capabilities |
| [expectations.json](expectations.json) | Independently pinned minima, response shapes and behavior the implementation must preserve |

## agy 1.6.7 initialization

A separate isolated `agy acp --disable-telemetry` run on 1.6.7 returned protocol version 1.
Its `initialize` response advertised the same complete capability object and authentication method IDs
as the 1.6.5 snapshot in `agy.json`, including session resume, close, load, list, additional directories
and fork, HTTP MCP and multimodal prompts. The binary SHA-256 was
`aecc6f5f38c7b8176a3b8ce4e5bf43f400a07a23d81cd892cb24cfcf73ab2eb6`.
The probe sent no authentication, session or prompt requests. Session options, method execution and
model behavior on 1.6.7 remain unverified.

## Read a route

1. Look up the outer frame in `messages`, then its subtype in `controls`. Check `fields` and the receipt. Responses are correlated by the original request ID. An acknowledgement of delivery and proof of completion have separate meanings.
2. For the gateway, use the active session's negotiated ACP version. Read the corresponding `acp` entry for direction and capability requirements. A v2 operation in the inventory does not imply v1 supports it. For the native driver use the agy hook, stream and transcript events.
3. Read outbound frames in `frames` and agent-to-host requests in `reverseControls`. `localNotices` stay on the host. A notice never opens a new turn. A delayed subagent receipt and the matching terminal record represent one task ending.
4. A `handled` route performs a supported action. A `local-ack` belongs to the host and needs no model call. A `capability-readback` answers a query about availability. A `host-required` route names a capability that needs the original application, authenticated service or runtime. Keep it visible to the caller and route it to the named owner. Do not advertise a host feature on an agent solely because its name appears here.

A normal user message keeps its payload, whitespace, attachments and destination. `interrupt` with `send_now` names a particular message. A bare Stop and cancelling unread input have different scopes. Use one owner for a conversation. A retry queries the original identity. A second deliberate send gets a distinct identity.

## Splice delivery and recovery

Use `mapping.json` → `splice.routes` for the eleven HTTP operations. Each entry identifies the owner, guard, field meanings, effect, recovery and regression IDs. The guard names match `ControlGuard.kt`. MANAGEMENT accepts a management or console bearer. SESSION also accepts a turn bearer. MANAGEMENT_KEY requires the management key itself. The body signatures and process ownership checks apply separately.

Sign the compact UTF-8 JSON array beginning with the domain in `splice.signatures`, then its ordered string values. Preserve the exact text. A v1 signature authorizes native submission. Gateway sends also require v2 or turn-pinned v3 proof. A v3 request cannot fall back to a native poll. The optional external ACP harness handles interrupt by cancelling active work and has no UUID-scoped promotion.

| Observation | Recovery |
| --- | --- |
| Lost reply, handed or unknown | Read the original public ID. Keep the same ID for reconciliation or promotion. Never send another copy through a different writer on uncertainty. |
| HTTP 409 with ambiguous and gateway true | Wait for a single owner. Preserve the same ID and the original payload. |
| HTTP 409 with an ID conflict error | Inspect the original receipt. A new ID is for a deliberate separate send. |
| Native poll returns an attempt ticket | Report that exact ticket to the receipt hook. Entry proves acceptance. Model completion and rendering require separate evidence. |
| Native poll returns stopTurn | Abort only the matching turn. Confirm through the Project hook. This leaves message receipts untouched. |

`splice.journeys` records the evidence boundary for P13–P16. A regression names a specific declaration in `splice.tests`. Unverified rows may reference partial evidence. Unsupported applies only to the named transport. A scripted child completion or widget fallback proves neither client rendering nor an OS notification. To qualify a real journey, correlate the client action, delivery intent, owner, provider evidence and rendered result under one ID on the relevant builds. No live journey is claimed here.

## Evidence and updates

This is a versioned census. The JSON records source hashes, extraction locations, type references, observed names and probe limitations. The installed Desktop bundles, CLI and SDK were checked separately. An observed field is evidence of one variant. It does not prove the field is required. Dynamically registered tools, plug-ins, open strings and protocol extensions remain explicit in the catalogs. Unknown names must be examined on upgrade.

The source protocols are the [ACP schema](https://agentclientprotocol.com/protocol/v1/schema), [turn lifecycle](https://agentclientprotocol.com/protocol/v1/prompt-turn), [Antigravity ACP](https://antigravity.google/docs/ide/extensions/acp/), [CLI](https://antigravity.google/docs/cli/reference/), [headless output](https://antigravity.google/docs/cli/headless/) and [hooks](https://antigravity.google/docs/hooks/?tab=cli). The installed binary's handshake determines what is actually offered.

Run `bun plays/protocol/verify.ts` from either repository root. It checks the inventories against their mappings, source digests, pinned actions and repository-specific implementation. In Splice it also runs `bun test plays/protocol/delivery.test.ts` and checks route guards and recovery rules. This checks references without running the cited product tests. In pull requests the base revision supplies the protected contract. Seatd also exercises the adapter through a real child process. The gateway tests replay sanitized conversation shapes. Raw conversations, identities, private prompts and credentials stay out of both trees.

For an upgrade, use Seatd's `bun scripts/desktop-requests.ts <main-bundle> [renderer-bundle ...]` to compare the shipped request names, reconcile new SDK types and runtime observations, then compare the negotiated agy features against the matching schema. Change the inventory and mapping together. Record source versions and hashes. Keep both copies of this directory byte-identical and review any expectation change separately from the implementation.
