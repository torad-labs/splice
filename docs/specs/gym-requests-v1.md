# Gym request evidence v1

Use this stream to distinguish a new client request from a provider retry and to attribute a
measured bill **once**. It does not judge a task or count tool execution. It is off by default,
independent of [requesttags](../../mods/requesttags/README.md). That mod's `request.tagged`
events, turn-wide attempt numbers, authorization and FIFO do not change.

## Local control

Use the management bearer **only** on the existing loopback control listener. The console key,
a server or inference key, a label, a manifest, a PID or the correlation headers cannot grant
observation. No mod installation or additional listener is involved. Keep the enrollment reply
private. There is no evidence file, durable queue, replay, restart recovery or handover.

Relative to `/api/gym/requests/v1/episodes`:

* **POST** a flat JSON object (at most 16 KiB, no duplicate or unknown fields) before the first
  request. Required: `run_id`, fresh `episode_id` (both UUID below), `launcher_pid` (positive
  integer), `ingress` and the binding below. Optional `queue_capacity`: 1–4096, default 1024.
  The launcher must be alive, not PID 1 or the daemon, and owned by the daemon's OS user.
  Its start instant must be available and match on subsequent checks. A reused PID cannot
  inherit the grant. A session or episode ID cannot be enrolled twice in one daemon epoch.
  201 returns `schema, producer_epoch, run_id, episode_id, proof, ingress, supported, reason`.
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

### Who runs Gym

At enrollment, `GymLauncher` validates an **already-running** local process. It checks liveness,
the OS user and the process incarnation (`startInstant()`). Splice does not launch Gym or deliver
the binding, proof or headers to it.

`native_chat` requires both of these external components:

* An independently trusted local supervisor holds the management key (`Door.MANAGEMENT_KEY`)
  out of band. It enrolls the episode, passes only the short-lived episode binding and proof to
  the actor, reads the stream and closes or revokes the episode. **Never give Gym the management
  key.**
* A compatible Gym caller sends the correlation headers on each request, and its receiver
  consumes the stream relayed by the supervisor.

Neither Splice's `/door` launcher nor stock Gym provides these components. A `/door` `messages`
launch does **not** enroll, bind or cover `native_chat`.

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
  management binding, **not** a door launch. The live server must recognize the ordinary key,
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

One JSON object per LF-terminated line, at most 16 KiB including LF. Closed field sets, no
optional keys. UUID means canonical lowercase UUIDv4 with RFC variant. N is a JSON integer
0–9007199254740991; P is 1–9007199254740991. A nullable field remains present.

Every record: `schema:"splice.gym-requests.v1"`, `run_id:UUID`, `episode_id:UUID`,
`producer_epoch:UUID` (fresh on restart), `event_id:UUID` (unique), `seq:P`, `kind`.
All nonterminals add `decision:1..4096`, `attempt:1..4`, `request_id:UUID`, `turn_id:UUID`.

| kind | Additional fields |
| --- | --- |
| `request` | None. One per observed physical request, with a fresh turn ID. |
| `upstream` | `upstream_attempt:P` contiguous from 1 **per request**, `transport:http\|ws`, `status:100..599\|null`, `elapsed_ms:N`. Zero to 262141 per request. No HTTP headers or WS means null status. |
| `turn_complete` | `outcome:ok\|stopped\|error\|empty`, `usage:{input:N,output:N,cacheRead:N,cacheWrite:N}\|null`. One per settled request. |
| `terminal` | `coverage:complete\|interrupted\|lost\|revoked\|unsupported`, `last_seq:P` equal to this record's seq, `request_count:N`, `upstream_count:N`, `turn_count:N`. At most one, always last. |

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
