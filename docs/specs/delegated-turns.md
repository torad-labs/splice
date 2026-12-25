# Delegated server turns

An operator can issue a service credential with an explicit, per-key target grant. Use the existing key-create JSON endpoint, `POST /api/server/keys` on the guarded local control plane or `POST /server/api/keys` with an ordinary server admin key from an approved address:

```json
{"person":"docs-bot","kind":"service","allowed_targets":["alice","bob@team.example"],"expires":"30d"}
```

The grant is stored on that key, not on the owner's name. Supply 1–32 distinct canonical owner IDs. They must already be in canonical form, bounded to 128 printable ASCII characters without spaces, commas or path separators, and each must meet its owner ID format. Leaving out `kind` keeps the existing ordinary key behavior. There is no TOML grant, CLI flag, import or sign-in enrollment; keep the issued key out of TOML. Revoke a service key to remove its grant. A service key cannot use an ordinary key route (including admin or forward auth), even when its owner is also an administrator. Revoke service keys before downgrading to a server that predates this key type.

## Listener behavior

Present the service key in `Authorization: Bearer` or `x-api-key` and send one `X-Splice-On-Behalf-Of` header naming the target on a POST Messages or Chat Completions turn. The listener resolves aliases and accepts delegation only on actual inference routes. A request that sends the header anywhere else is refused; a service key without it cannot authenticate.

A missing or invalid bearer on a model turn returns 401. An ordinary key attempting delegation, an out-of-grant target, or a target without a live ordinary inference key returns 403. A service key with a malformed or duplicate target header returns 400. The listener checks the service credential and target against the same committed key snapshot.

The target's access, upstream preference, client notice settings, caps, budget and team apply. The usage ledger shows the target and a generic `delegated` device. Before model work starts, the restricted audit records the actor and target under `turn.delegate` in `<state>/server/delegated-turns.jsonl`, beside `audit.jsonl` so these rows never bury an administrative action; if the audit cannot be written, the turn is refused. New audit rows retain the existing `actor` ID and identify its source as `actor_kind`: `control`, `user`, or `service`. Older rows are returned unchanged. The delegation header and actor credential stay at the listener even if the provider allowlists their headers.

## Key status and live revocation events

Both listener routes require a live ordinary admin key in `Authorization: Bearer` or `x-api-key` and apply `admin_cidrs` and trusted-proxy rules. Do not supply keys in a URL. These are read-only checks: they do not record use or rotate keys, and the responses use `Cache-Control: no-store`. A missing or invalid key gets 401; a live ordinary key lacking admin access from the requesting address gets 403.

`GET /server/people/{person}/status` accepts an email or plain owner ID as one URL path segment. For a valid owner ID with no recorded keys it returns the same JSON shape, with `live: false` and both other fields null.

```json
{"live":true,"active_generation":12,"revoked_at":null}
```

- `live` is whether the owner has an unexpired, unrevoked ordinary inference key; browser sessions and service keys do not count.
- `active_generation` is the highest generation of the owner's live ordinary keys, or null. It identifies an issuance, not a secret or an event cursor; revoking the newest key can expose an older live generation.
- `revoked_at` is the most recent recorded revocation of an ordinary key for this owner, in Unix epoch milliseconds, or null. It can be non-null while another key is live. Expiry alone does not set it or emit a revocation.

`GET /server/keys/events` is an SSE feed of committed revocations. It begins with `resync` (empty JSON object) and then emits live `revoke` events. A revoke event means something changed for the named owner, not that all of their keys are now inactive.

```text
event: resync
data: {}

event: revoke
data: {"person":"alice","revoked_at":1767225600000}

```

On every connection, use `resync` to fetch status for the owners you track. On each revoke, read status again for that owner. There is no replay or cursor. Reconcile on reconnect after a slow-client disconnect, restart or drain, and check current status when expiry matters.

Status can still be read during a drain while the listener authorizes checks. The feed refuses new subscriptions once draining and closes existing subscriptions on shutdown before waiting for clients. During handover, the retiring listener must seal its key writer before releasing exclusive state ownership to the successor. This does not change `[server.forward_auth] record_key_use`: it defaults to true, and only false opts direct or legacy-cookie dashboard key checks out of recording use. Dashboard GET/HEAD can still check identity during drain while the listener answers; browser login/callback and new turns remain refused.
