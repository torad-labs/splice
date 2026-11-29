# Remote server readiness

`GET /server/readiness` on the team listener reads the daemon's current pool observations. It never probes an
upstream, admits a turn, records key use, or triggers key rotation. Use an existing live admin key as
`Authorization: Bearer …` or `x-api-key`. The listener applies the usual admin CIDR and trusted-proxy rules.
Missing, unknown, revoked, and expired keys receive 401; a live non-admin key or a denied address receives 403.
The response is not cacheable.

An authorized response is a JSON document:

```json
{
  "ready": true,
  "draining": false,
  "pools": [{
    "provider": "box",
    "ready": true,
    "members": [{
      "name": "gpu-1",
      "generation": 12,
      "readiness": "ready",
      "healthy": true,
      "models": ["team-model"]
    }]
  }]
}
```

- HTTP **200** means the listener is not draining and every registered pool has at least one checked healthy
  member. Pools with no members or no checked healthy members are not ready. With no pools, only listener drain
  affects readiness; this endpoint does not assert health for providers that are not pooled.
- HTTP **503** for an authorized caller returns the **same document** with `ready: false`, including during drain
  while the listener can still respond. Capacity and model availability are separate from the health predicate.
- Pools and members are in their current daemon order. `generation` identifies a member in this daemon process:
  it survives reordering and health checks, but changes if the member is replaced or removed and re-added.
- `readiness` is `not_checked`, `down`, or `ready`. `healthy` can be true before the first probe under
  optimistic startup; that does not count as readiness.
- `models: null` means there is no reportable current roster; `models: []` is a valid empty upstream answer.
  Only safe model IDs are shown, in upstream order without duplicates. URLs, raw model fields, probe errors and
  credentials are not shown.

`/health` retains its existing unauthenticated liveness response. The loopback upstream list is unchanged.
