# Remote server readiness

`GET /server/readiness` on the team listener reads the daemon's current pool observations. It never probes an
upstream, admits a turn, records key use, or triggers key rotation. Use an existing live admin key as
`Authorization: Bearer …` or `x-api-key`. The listener applies the usual admin CIDR and trusted-proxy rules.
Missing, unknown, revoked, and expired keys receive 401; a live non-admin key or a denied address receives 403.
The response carries `Cache-Control: no-store`.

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

- HTTP **200** means the listener is not draining and every registered pool has a checked-ready member
  with a known current roster that lists at least one displayable model ID. A pool with model discovery
  explicitly disabled needs only a checked-ready member. With no pools, only listener drain affects readiness;
  this endpoint does not assert
  health for providers that are not pooled.
- HTTP **503** for an authorized caller returns the **same document** with `ready: false`, including during drain
  while the listener can still respond. Each pool's `ready` is independent of listener drain. Neither readiness
  value guarantees spare capacity, that the external admission state is up, or that a particular model is served.
- Pools and members are in their current daemon order. The `provider` and `name` labels can be null if unsafe to
  publish. `generation` identifies a member in this daemon process:
  it survives reordering and health checks, but changes if the member is replaced or removed and re-added.
- `readiness` is `not_checked`, `down`, or `ready`. `healthy` can be true before the first probe under
  optimistic startup; that does not count as readiness.
- `models: null` means there is no reportable current roster; `models: []` is a valid empty upstream answer.
  Only safe model IDs are shown, in upstream order without duplicates. URLs, raw model fields, probe errors and
  credentials are not shown.

For scheduler handoff, check that the member's generation is the one you meant to provision, its
`readiness` is `ready`, and its list includes the expected model IDs. A passing health check by itself
does not prove that a new generation can serve a particular model. A completion probe tests only its
configured model. Do not compare generation numbers across daemon restarts.

`/health` retains its existing unauthenticated liveness response. The loopback upstream list is unchanged.

## Native OpenAI routes on a pool

For a provider with a live pool, native `/v1/models` and model lookup read these same observations, in pool then
upstream row order, considering checked-healthy members only. The first original upstream row for each ID supplies its
public fields. When all members are down, Chat, list, and lookup return 503 naming the upstreams, with
`Retry-After`. Otherwise, no known current roster returns 503 with `Retry-After`; a known union with no rows
returns an empty list. Lookup of an absent ID returns 404 when all ready member rosters are known, or
503 with `Retry-After` when coverage is incomplete. Providers without a pool, or with model discovery explicitly
disabled, keep their native metadata relay.

After the normal grant and model-independent admission checks, pooled Chat first takes a place against
`inflight_total` and then a refundable `inflight_per_person` place for the effective person (the target on a
delegated turn). The server returns the total place if the person cap refuses, before reading the request body.
Once the model is parsed, placement and retries are limited to checked-healthy members that list it. The server
takes a lease on an eligible member before charging `rpm_per_person`. An exhausted cohort is busy even if a
server for a different model has room; a parse or placement refusal releases the held places without spending RPM.
The member identity and checked-health period are revalidated before forwarding; replacement or recovery does
not let an old lease cross onto a newly eligible member. Native request and response wire formats are unchanged.
