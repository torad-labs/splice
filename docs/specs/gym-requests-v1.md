# Gym request evidence v1

Use this stream to distinguish a new client request from a provider retry and to attribute a
measured bill **once**. It does not judge a task or count tool execution. It is off by default,
independent of [requesttags](../../mods/requesttags/README.md). That mod's `request.tagged`
events, turn-wide attempt numbers, authorization and FIFO do not change.

## Local control

Use the management bearer **only** on the existing loopback control listener. The console key,
a server or inference key, a label, a manifest, a PID or the correlation headers cannot grant
observation. No mod installation or additional listener is involved. Keep the enrollment reply
private. The daemon holds no evidence file or durable queue. There is no replay, restart
recovery or handover.

Relative to `/api/gym/requests/v1/episodes`:

* **POST** one JSON object (no duplicate or unknown fields) before the first request.
  The limit is 16 KiB, or 1 MiB with a valid optional [`tool_policy`](tool-surface-policy.md)
  object. Required: `run_id`, fresh `episode_id` (both UUID below), `launcher_pid` (positive
  integer), `ingress` and the binding below. Optional `queue_capacity`: 1–4096, default 1024.
  The launcher must be alive, not PID 1 or the daemon, and owned by the daemon's OS user.
  Its start instant must be available and match on subsequent checks. A reused PID cannot
  inherit the grant. A session or episode ID cannot be enrolled twice in one daemon epoch.
  201 returns `schema, producer_epoch, run_id, episode_id, proof, ingress, supported, reason`.
  Only a policy-bearing receipt adds `tool_policy_digest` (lowercase SHA-256 hex).
  A supported enrollment binds enforcement to the session for this daemon epoch. Missing
  or invalid observation credentials, close, revocation and launcher exit do not lift it.
  The proof is random and grants no inference privilege. Reason is null on success, otherwise a
  fixed unsupported code. Invalid enrollment returns 400; duplicate bindings return 409.
* **GET** `/{episode_id}/stream` once, before or after close. Read UTF-8
  `application/x-ndjson`; responses are `Cache-Control: no-store`. Start reading promptly:
  inference never waits for a consumer.
* **POST** `/{episode_id}/close` once to stop admissions and drain admitted turns for up to
  five seconds. Only this action seals the episode. Read through the final terminal and EOF.
* **DELETE** `/{episode_id}` to revoke. The grant immediately stops admitting work and drops
  queued projections. Any write already released must finish or be cancelled before the
  `{"episode_id":"…","status":"revoked"}` acknowledgement. No further records are written.
  Launcher exit or incarnation mismatch retires the grant too. There is **no revocation
  terminal**. EOF without a terminal is incomplete, not evidence of the reason.

### Local native Chat supervisor

On Linux x86-64 and aarch64, [`splice gym supervise`](../wiki/cli-reference.md#splice-gym-supervise)
runs one explicitly approved, handoff-aware Gym executable. It is a foreground companion,
not the daemon, a proxy or a provider. It never reads conversations, forwards model requests
or launches a provider. This contract does not cover live provider runs, other platforms,
stock callers without this protocol, or a `/door` launch in place of native Chat.

The operator chooses the executable, literal arguments, run and episode bounds, private key
file, output path, one local Chat command and one trusted loopback HTTP origin. **Trust both
the executable and the inference listener**: the child receives an ordinary inference key
and runs as the operator, not in a sandbox. The two ports have different roles. Only the
supervisor uses the management key, on the configured control port. It never includes that
key, its path or a control descriptor in the handoff. The native child inherits standard
I/O and the private socket, not open control, key or output handles. It gets only the
allowlisted OS environment and loopback proxy exclusions, never ambient provider credentials.

Before creating output or starting the child, the supervisor refuses management and console
keys locally. **POST** `/api/gym/requests/v1/native-key/verify` uses the management bearer,
a closed JSON body `{"key":"…","command":"…"}` and a no-store response. A 200
`{"eligible":true,"key_id":"…","person":"…","command":"…"}` identifies an active,
ordinary, **non-admin** server key permitted to use that exact Chat command. A 200
`{"eligible":false,"reason":"…"}` refuses with `invalid_or_inactive_key`, `non_ordinary_key`,
`admin_key_forbidden`, `command_unavailable` or `server_unavailable`. Browser and service
keys cannot qualify. A refusal, malformed reply or transport error stops the launch.
Enrollment and inference admission recheck the principal; verification grants no access.

The supervisor creates the immediate output directory if needed (0700), or requires it to
be owned by the caller and 0700. It opens a new 0600 file exclusively, without following
a symlink or replacing a file. Validated UTF-8 evidence lines are written unchanged, with
their LF. Concurrent episodes may interleave: group by run, episode and producer epoch,
not file position. The supervisor syncs the file at teardown. A failure can leave a prefix;
never treat the existence of the file as evidence of complete coverage.

#### Optional tool policy

Pass `--tool-policy-file <path>` (UTF-8 JSON policy object, at most 64 KiB) **or** inline
options: repeatable `--allow-tool <glob>` and `--deny-tool <glob>`, `--max-tool-result-bytes N`,
`--compact-tool-results`, `--strip-disallowed-from-request true|false` and
`--disallowed-call-mode refuse|return_tool_error`. Quote globs to prevent shell expansion.

Alternatively, a manifest (at most 1 MiB) can add a top-level `tool_policy` default alongside
`run_id` and `episode_ids` or `episodes`. An `episodes` object entry with `episode_id` and
optional `ordinal` may specify its own `tool_policy`, replacing rather than merging the
default. Do not combine a policy-bearing manifest with CLI policy options. The supervisor
enrolls the selected policy and checks its digest. The child handoff does not change.

### Handoff: splice.gym.handoff.v1

The child inherits **fd 5**, one end of an unnamed `AF_UNIX SOCK_SEQPACKET` socket pair.
One datagram is one strict UTF-8 JSON object, at most 16,384 bytes. Reject duplicate,
missing or extra fields, truncation and ancillary descriptors. Every frame has exactly
`schema:"splice.gym.handoff.v1"`, `kind`, `run_id:UUID`, `episode_id:UUID` and
the additional fields below. UUIDs use the evidence format. The supervisor also reads the id the first gyms send,
`qgre.gym.splice-handoff.v1`, and answers a run that opens with it in the same id; a run keeps one id throughout.
That alias will be removed once no supported gym sends it.

| Direction | Kind | Additional fields |
| --- | --- | --- |
| Gym to supervisor | `ready` | `ordinal`: unsigned JSON integer 0–18446744073709551615, canonical decimal, never quoted |
| Gym to supervisor | `finished` | None |
| Supervisor to Gym | `grant` | `server_origin`, `command`, `session_id`, `launch_owner`, `proof`, `authorization` (all strings; authorization is the ordinary key itself) |
| Supervisor to Gym | `unsupported` | `reason`: 1–64 lowercase ASCII letters, digits or underscores |
| Supervisor to Gym | `cancel` | None |

For each admitted `ready`, the supervisor enrolls its own PID (the daemon checks user,
liveness and process incarnation), a fresh session UUID and a random launch owner shared
only within this invocation. The first receipt pins the producer epoch. The stream opens
**before** grant; no first event is needed. For unsupported enrollment, the supervisor
withholds both proof and authorization, opens and closes the episode and reads its single
zero-count unsupported terminal and EOF before replying. No `finished` is due for that reply.

Each granted episode accepts one matching `finished`. The supervisor closes it once and
drains through both terminal and clean EOF while other episodes continue. Interrupted or
lost coverage stays in the file and fails the run. A gap can explain missing upstream
ordinals under lost coverage, never complete coverage. Invalid frames, an out-of-scope or
repeated assignment, failed enrollment, epoch change, broken stream, invalid evidence,
write failure or child exit with an open grant aborts the run. The supervisor attempts
`cancel` for open grants, revokes only its own pending bindings and drains without exporting
further records during revocation. It terminates and reaps the child. No invented terminal,
no inference of revocation from EOF, no retry of uncertain enrollment, no DELETE of a
conflicting 409 binding and no resume.

### Binding and inference

Both supported paths require an exact, single copy of each of these local headers:
`x-splice-gym-proof`, `x-splice-gym-run-id`, `x-splice-gym-episode-id`,
`x-splice-gym-decision` (1–4096), `x-splice-gym-attempt` (1–4), and
`x-splice-gym-request-id` (fresh UUID per physical request). Use the enrolled run and episode.
Continue using the route's ordinary inference credential. Never send the management key on a
model request. Invalid or ambiguous correlation disables observation, not ordinary inference.
Agents and parent agents are excluded.

* **messages**: also enroll `session_id` (UUID), then use the management-authorized launch
  for the exact local `/door` with that launcher. The launch owner and launch proof in its recipe,
  `x-claude-code-session-id` and the session in the JSON string `metadata.user_id` must match
  on `POST /door/v1/messages`. A launch opting out is not eligible. No installed mods are needed.
* **native_chat**: enroll `key_id` (the non-secret server key prefix), `person`, `command`,
  `launch_owner` (opaque nonblank local owner) and `session_id` (UUID). This is a separate
  management binding, **not** a door launch. The live server must recognize the ordinary non-admin key,
  person and permitted Chat command. An existing launch record must match the launcher.
  On direct loopback `POST /<command>/v1/chat/completions`, send the matching single
  `x-splice-launch-owner` and `x-splice-session-id`. Normal authentication and turn admission
  run first. No model listing, delegated actor, forwarded or remote client is observed.
* Other ingress names (for example `responses`, `desktop`, `lan`, `delegated` or `direct_head`)
  are unsupported probes: enroll only the common fields and close for an unsupported terminal.
  A missing native server or unverifiable native principal, command or owner also yields
  unsupported coverage. Network and team doors and direct heads do not receive the local grant.

The entire case-insensitive `x-splice-gym-*` namespace is private, even on malformed or
unobserved requests. It cannot be configured in `forward_headers`, inherited by a nested launch,
or sent on HTTP retries, pool failover, WebSocket handshakes or prefill. Correlation is not
added to model bodies, cache keys, logs, captures or inference responses.

## Wire: splice.gym-requests.v1

One JSON object per LF-terminated line, at most 16 KiB including LF. Closed field sets; only a
policy-bearing enrollment selects the additional fields below. UUID means canonical lowercase UUIDv4 with RFC variant. N is a JSON integer
0–9007199254740991; P is 1–9007199254740991. A nullable field remains present.

Every record: `schema:"splice.gym-requests.v1"`, `run_id:UUID`, `episode_id:UUID`,
`producer_epoch:UUID` (fresh on restart), `event_id:UUID` (unique), `seq:P`, `kind`.
Model request events (all nonterminals except MCP denials) add `decision:1..4096`, `attempt:1..4`, `request_id:UUID`, `turn_id:UUID`.

| kind | Additional fields |
| --- | --- |
| `request` | None. One per observed physical request, with a fresh turn ID. |
| `upstream` | `upstream_attempt:P` contiguous from 1 **per request**, `transport:http\|ws`, `status:100..599\|null`, `elapsed_ms:N`. Zero to 262141 per request. No HTTP headers or WS means null status. |
| `turn_complete` | `outcome:ok\|stopped\|error\|empty`, `usage:{input:N,output:N,cacheRead:N,cacheWrite:N}\|null`. One per settled request. |
| `terminal` | `coverage:complete\|interrupted\|lost\|revoked\|unsupported`, `last_seq:P` equal to this record's seq, `request_count:N`, `upstream_count:N`, `turn_count:N`. At most one, always last. |

### Policy evidence

With no policy, all extensions below are **absent**, not null. With one, every record except
`upstream` carries the receipt's `tool_policy_digest`. No pattern, tool name, call ID, arguments
or results appear in evidence.

* `request` and `turn_complete` add `declared_tools_count:N` (client declarations) and
  `filtered_tools_count:N` (declarations removed, not the number remaining).
  `turn_complete` also adds `disallowed_calls_count:N` for that turn.
* `disallowed_tool_call` identifies the same model request and turn and adds
  `enforcement_mode:refuse|return_tool_error` and `disallowed_calls_count:P`, starting at one
  and increasing per denied call in that turn.
* A denied JVM MCP invocation during a live episode can fall between turns. Its
  `disallowed_tool_call` has `source:"mcp"`, `enforcement_mode:"refuse"` and a separate
  episode-wide MCP `disallowed_calls_count:P`. It has no decision, attempt, request ID or
  turn ID. Lists and descriptions do not count as executions.
* `terminal` adds `disallowed_calls_count:N`, the total across model turns and MCP calls.
  No extra request, upstream attempt or bill is attributed to an MCP denial.

### Accounting and completeness

Client cancellation is stopped, upstream failures and cutoffs are errors, and a genuinely empty
answer is empty. Input includes cache reads and writes. Do not add them again. Usage covers the
whole turn, including absorbed rounds, not each retry. Missing, partial, cut-off or unrepresentable
measurements are null, not a zero bill. In particular, a missing cache-read measurement is not
a measured zero. OpenAI Chat and Responses have no cache write bucket.
No-generation WS prefill is not a generation attempt or an extra bill. WS stays off by default.

The producer allocates seq from 1 and counts at source **before** offering a ticket. Maximum
262144 records including the reserved terminal. Overflow leaves gaps, never renumbers and makes
loss sticky. A failed stream cannot be replayed. Only supported, settled, lossless coverage is
complete. Unsettled work at cutoff is interrupted, drops are lost, and unsupported probes
report zero fabricated work. Revoked is reserved vocabulary, not a terminal emitted on DELETE.
Check the epoch, expected request IDs, sequence, source totals and ordinals. A gap, missing
terminal, conflicting identity, non-complete coverage or post-terminal event precludes a
complete join. No prompt, answer, tool, session, credential, free text or URL is an event field.

Synthetic examples (not recorded traffic or evidence of a consumer integration):

* [Native 429, then a new client request](fixtures/splice.gym-requests.v1.native-429-retry.synthetic.jsonl)
* [Native pre-connect pool failover](fixtures/splice.gym-requests.v1.native-failover.synthetic.jsonl)
* [Transformed internal 429 retry](fixtures/splice.gym-requests.v1.transformed-429-retry.synthetic.jsonl)
