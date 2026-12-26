package splice.http.listen

// Response-write stall cap. Netty's WriteTimeoutHandler ticks only while a write is
// PENDING — an upstream-idle lull writes nothing (apart from keepalives), so this
// never races the watchdog's 180s streamIdle. A pending write that cannot complete in 60s
// means the client drained ZERO bytes for a full minute (coalesced frames clear in seconds
// on even a slow-but-alive pipe): that is a dead reader pinning an admission slot, not a
// slow one. The 300s bump quintupled dead-reader slot pinning for no live-client benefit
// (review 2026-07-22); 60s already carries 6x headroom over the default-10s load-test
// truncations (52/1000 stream tails).
public const val RESPONSE_WRITE_TIMEOUT_S: Int = 60
