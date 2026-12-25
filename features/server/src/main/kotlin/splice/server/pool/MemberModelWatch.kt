package splice.server.pool

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamReadyEpoch
import splice.models.list.ListedModel
import splice.upstream.Ticker
import kotlin.time.Duration.Companion.seconds

// why: readiness samples immediately; waiting a minute between later lists finds in-place model changes
// without making more than one steady-state list GET per member per minute.
private const val MODEL_REFRESH_SECONDS = 60

// why: native chat refuses a member until its first list lands, so a server still busy starting is asked again soon.
private const val MODEL_FIRST_LIST_SECONDS = 5

/** Applies model facts only while the member and its checked-ready period still belong to the pool. */
internal interface MemberModelPublication {
    fun roster(epoch: UpstreamReadyEpoch, models: List<ListedModel>)

    fun epochInvalidated()
}

/** Samples immediately on checked health, every few seconds until a list lands, then every minute until health is lost
 *  or the generation is retired. */
internal class MemberModelWatch(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    private val identity: UpstreamIdentity,
    probe: UpstreamModelProbe,
    private val ticker: Ticker,
    private val publication: MemberModelPublication,
) {
    @Volatile
    private var observed: Observation? = null

    private val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
        val url = probe.url(identity.config)
        var previous: UpstreamReadyEpoch? = null
        identity.readyEpoch.collectLatest { epoch ->
            observed = null
            // A down/up transition may deliver the new epoch without delivering null in between.
            if (previous != null && previous !== epoch) publication.epochInvalidated()
            previous = epoch
            if (epoch != null) sampleWhileReady(epoch, probe, url)
        }
    }

    fun start() = job.start()

    fun current(epoch: UpstreamReadyEpoch?): List<ListedModel>? {
        if (epoch == null || !identity.isReady(epoch)) return null
        return observed?.takeIf { it.epoch === epoch }?.models
    }

    /** Called by the pool publication under the same lock that protects [epoch]. */
    fun record(epoch: UpstreamReadyEpoch, models: List<ListedModel>) {
        observed = Observation(epoch, models)
    }

    fun cancel() = job.cancel()

    private suspend fun sampleWhileReady(epoch: UpstreamReadyEpoch, probe: UpstreamModelProbe, url: String) {
        do {
            val models = probe.sample(url)
            currentCoroutineContext().ensureActive()
            // A failed fetch says nothing about a successful list from this same ready epoch.
            if (models != null && observed?.models != models) publication.roster(epoch, models)
        } while (ticker.awaitTick(untilNext()))
    }

    /** The wait before the next sample: a minute once this ready period has a list, seconds until then. */
    private fun untilNext(): Long =
        (if (observed == null) MODEL_FIRST_LIST_SECONDS else MODEL_REFRESH_SECONDS).seconds.inWholeMilliseconds

    private data class Observation(val epoch: UpstreamReadyEpoch, val models: List<ListedModel>)
}
