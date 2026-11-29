package splice.server

import kotlinx.serialization.json.JsonObject
import splice.core.pool.UpstreamProbeState

/** Published rows and exact member probe state at one captured point, in current pool order. */
public data class PoolObservation(val provider: String, val members: List<PoolMemberObservation>)

/** Null means unknown, not an upstream answer with no models. */
public data class PoolMemberObservation(val probe: UpstreamProbeState, val models: List<PoolModelRow>?)

/** The accepted ID and the original public fields the upstream listed for it. */
public data class PoolModelRow(val id: String, val fields: JsonObject)
