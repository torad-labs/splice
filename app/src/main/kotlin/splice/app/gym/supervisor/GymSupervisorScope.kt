package splice.app.gym.supervisor

import splice.app.gym.gymUuid
import splice.core.turn.ToolSurfacePolicy

// why: count-only runs retain both identities and ordinals for their whole lifetime.
private const val MAX_EPISODES = 10_000

/** Admission belongs to the packet loop. Closing an episode never makes its ID or ordinal reusable. */
internal sealed class GymSupervisorScope(val runId: String, private val defaultPolicy: ToolSurfacePolicy?) {
    open fun toolPolicy(episodeId: String): ToolSurfacePolicy? = defaultPolicy

    private val episodes = mutableSetOf<String>()
    private val ordinals = mutableSetOf<ULong>()

    init {
        require(gymUuid.matches(runId)) { "Expected a canonical run UUID" }
    }

    fun admit(runId: String, episodeId: String, ordinal: ULong): Boolean {
        if (runId != this.runId || !gymUuid.matches(episodeId)) return false
        val duplicate = episodeId in episodes || ordinal in ordinals
        if (duplicate || !allowed(episodeId, ordinal, episodes.size)) return false
        episodes.add(episodeId)
        ordinals.add(ordinal)
        return true
    }

    protected abstract fun allowed(episodeId: String, ordinal: ULong, seen: Int): Boolean

    class AllowList(
        runId: String,
        allowed: Map<String, ULong?>,
        defaultPolicy: ToolSurfacePolicy? = null,
        policies: Map<String, ToolSurfacePolicy> = emptyMap(),
    ) : GymSupervisorScope(runId, defaultPolicy) {
        private val overrides = policies.toMap()
        override fun toolPolicy(episodeId: String): ToolSurfacePolicy? =
            overrides[episodeId] ?: super.toolPolicy(episodeId)

        private val pins = allowed.toMap()

        init {
            require(pins.isNotEmpty() && pins.keys.all(gymUuid::matches)) { "Expected episode UUIDs" }
            val fixed = pins.values.filterNotNull()
            require(fixed.distinct().size == fixed.size) { "Duplicate episode ordinal" }
        }

        override fun allowed(episodeId: String, ordinal: ULong, seen: Int): Boolean =
            episodeId in pins && (pins[episodeId] ?: ordinal) == ordinal
    }

    class BoundedCount(
        runId: String,
        private val maxEpisodes: Int,
        private val maxOrdinal: ULong = maxEpisodes.toULong(),
        defaultPolicy: ToolSurfacePolicy? = null,
    ) : GymSupervisorScope(runId, defaultPolicy) {
        init {
            require(maxEpisodes in 1..MAX_EPISODES) { "Invalid episode limit" }
        }

        override fun allowed(episodeId: String, ordinal: ULong, seen: Int): Boolean =
            seen < maxEpisodes && ordinal <= maxOrdinal
    }
}
