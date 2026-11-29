# Delegated server turns

An operator can issue a service credential with an explicit, per-key target grant. Use the existing key-create JSON endpoint, `POST /api/server/keys` on the guarded local control plane or `POST /server/api/keys` with an ordinary server admin key from an approved address:

```json
{"person":"docs-bot","kind":"service","allowed_targets":["alice","bob@team.example"],"expires":"30d"}
```

The grant is stored on that key, not on the owner's name. Supply 1–32 distinct canonical owner IDs. They must already be in canonical form, bounded to 128 printable ASCII characters without spaces, commas or path separators. Leaving out `kind` keeps the existing ordinary key behavior; imports and sign-in never create grants. Revoke a service key to remove its grant. A service key cannot use an ordinary key route, even when its owner is also an administrator. Revoke service keys before downgrading to a server that predates this key type.

## Listener behavior

Send one `X-Splice-On-Behalf-Of` header naming the target on a POST Messages or Chat Completions turn. The listener resolves aliases and accepts delegation only on actual inference routes. A request that sends the header anywhere else is refused; a service key without it cannot authenticate.

A missing or invalid bearer on a model turn returns 401. An ordinary key attempting delegation, an out-of-grant target, or a target without a live ordinary inference key returns 403. A service key with a malformed or duplicate target header returns 400. The listener checks the service credential and target against the same committed key snapshot.

The target's access, upstream preference, client notice settings, caps, budget and team apply. The usage ledger shows the target and a generic `delegated` device. Before model work starts, the restricted audit records the actor and target under `turn.delegate`; if the audit cannot be written, the turn is refused. New audit rows retain the existing `actor` ID and identify its source as `actor_kind`: `control`, `user`, or `service`. Older rows are returned unchanged. The delegation header and actor credential stay at the listener even if the provider allowlists their headers.

The ordinary admin key and client CIDR check for `GET /server/people/{person}/status` and `GET /server/keys/events` is read-only. The event feed cannot accept a key in the URL. Listener shutdown closes revocation subscriptions before waiting on clients. During handover, the retiring listener must seal its key writer before releasing exclusive state ownership to the successor.
