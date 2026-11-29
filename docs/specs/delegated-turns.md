# Delegated server turns

An operator can issue a service credential with an explicit, per-key target grant. Use the existing key-create JSON endpoint, `POST /api/server/keys` on the guarded local control plane or `POST /server/api/keys` with an ordinary server admin key from an approved address:

```json
{"person":"docs-bot","kind":"service","allowed_targets":["alice","bob@team.example"],"expires":"30d"}
```

The grant is stored on that key, not on the owner's name. Supply 1–32 distinct canonical owner IDs. They must already be in canonical form, bounded to 128 printable ASCII characters without spaces, commas or path separators. Leaving out `kind` keeps the existing ordinary key behavior; imports and sign-in never create grants. Revoke a service key to remove its grant. A service key cannot use an ordinary key route, even when its owner is also an administrator. Revoke service keys before downgrading to a server that predates this key type.

## Listener wiring

- Delegate only after alias and target resolution establishes a POST Messages or Chat Completions turn. Inspect all values of `X-Splice-On-Behalf-Of`. If present on any other route, refuse it; a service key without the header cannot authenticate through ordinary admission.
- For a canonical turn carrying the header, call `parts.keys.delegation(presentedCredential, headerValues)` before any routing policy, accounting or relay work. Send `DelegationVerdict.Refused` using that route's error voice and do not dispatch. An ordinary key or an out-of-grant or unavailable target returns 403; a malformed target returns 400 for a service key; an invalid bearer returns 401. A target must have a live ordinary inference key. The result is decided against one committed key snapshot.
- On success, install `TurnIdentity.attach(call, principal)` and pass `principal.actor` unchanged wherever a credential is required. Use `TurnIdentity.of(call, key).person` for the effective owner's route preference and applicable client notice policy. `TurnAdmission` applies the effective owner to command access, limits, budget and usage. It writes the restricted `turn.delegate` audit entry before proceeding, and refuses delegated work if that audit cannot be written. Ordinary routes need no new attribute.
- Reserve the delegation header by name, case-insensitively, in both direct OpenAI and the Messages relay/door forwarding projections, even when a provider's header allowlist names it. Never forward the header, actor credential or actor audit fields.
- Dispatch `KeyLifecycleRoute.answered(call, canonicalPath)` before the consuming ordinary-key gate. The lifecycle routes do their own read-only admin/CIDR check. Before stopping an ordinary listener, close revocation subscriptions; before a handover lets a successor own state, call `keys.sealForHandover()` on the retired listener.
