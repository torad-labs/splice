package splice.app.server

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import splice.app.models.MemberModelPublication
import splice.app.models.MemberModelWatch
import splice.app.models.UpstreamMemberSnapshot
import splice.app.models.UpstreamModelProbe
import splice.app.models.UpstreamModelSnapshot
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamPool
import splice.core.pool.UpstreamReadyEpoch
import splice.models.list.ListedModel
import splice.models.list.ModelList
import splice.upstream.Ticker

/** Reads and publishes model evidence from the existing member watches; it owns no roster copy. */
internal class PoolModelObservations(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val ticker: Ticker,
) {
    private val revision = MutableStateFlow(0L)

    /** A coalescing notice to reread the pool's evidence, not a stream of rosters. */
    val changes = revision.asStateFlow()

    /** Directory-backed providers publish model changes even when a pool's current membership is empty. */
    @Volatile
    private var directoryProviders = emptySet<String>()

    fun configureDirectoryProviders(keys: Set<String>) {
        directoryProviders = keys.toSet()
    }

    fun isDirectoryBacked(key: String): Boolean = key in directoryProviders

    private fun changed() {
        revision.update { it + 1 }
    }

    inner class Watched(
        val pool: UpstreamPool,
        val check: PoolCheck,
        private val probe: UpstreamModelProbe?,
    ) {
        // The pool monitor guards both the members and their checked-ready epochs.
        val members = HashMap<UpstreamIdentity, MemberWatch>()

        private val publishesChanges: Boolean get() = isDirectoryBacked(pool.provider)

        fun watchModels(identity: UpstreamIdentity): MemberModelWatch? =
            probe?.let { MemberModelWatch(scope, dispatcher, identity, it, ticker, Publication(identity)) }

        fun snapshot(): UpstreamModelSnapshot = synchronized(pool) {
            val observed = pool.probeStates.map { state ->
                val models = members[state.identity]?.models?.current(state.readyEpoch)
                UpstreamMemberSnapshot(state, models)
            }
            UpstreamModelSnapshot(observed)
        }

        fun membershipChanged() {
            if (publishesChanges) changed()
        }

        private inner class Publication(private val identity: UpstreamIdentity) : MemberModelPublication {
            override fun roster(epoch: UpstreamReadyEpoch, models: List<ListedModel>) {
                val visibleChange = synchronized(pool) {
                    val member = members[identity] ?: return
                    // A health check or a refused lease can end an epoch while a sample is in flight.
                    if (!identity.isReady(epoch)) return
                    val before = if (publishesChanges) usableRows() else null
                    checkNotNull(member.models).record(epoch, models)
                    before != null && before != usableRows()
                }
                if (visibleChange) changed()
            }

            override fun epochInvalidated() {
                // Directory changes already announce retirement; only a retained member can lose readiness.
                if (publishesChanges && pool.probeStates.any { it.identity === identity }) changed()
            }
        }

        // Compare the actual ordered union: an earlier row can shadow another member's row of the same ID.
        private fun usableRows() = ModelList.discoveryModels(snapshot().models)
    }

    class MemberWatch(var health: Job, val models: MemberModelWatch?) {
        fun cancel() {
            health.cancel()
            models?.cancel()
        }
    }
}
