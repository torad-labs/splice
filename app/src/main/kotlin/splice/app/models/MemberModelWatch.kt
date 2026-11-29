package splice.app.models

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamReadyEpoch
import splice.models.list.ListedModel
import splice.upstream.Ticker
import kotlin.time.Duration.Companion.seconds

private const val MODEL_REFRESH_SECONDS = 60

/** Samples immediately on checked health, then periodically until health is lost or the generation is retired. */
internal class MemberModelWatch(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    private val identity: UpstreamIdentity,
    probe: UpstreamModelProbe,
    private val ticker: Ticker,
) {
    @Volatile
    private var observed: Observation? = null

    private val job = scope.launch(dispatcher) {
        val url = probe.url(identity.config)
        identity.readyEpoch.collectLatest { epoch ->
            observed = null
            if (epoch != null) sampleWhileReady(epoch, probe, url)
        }
    }

    fun current(epoch: UpstreamReadyEpoch?): List<ListedModel>? {
        if (epoch == null || !identity.isReady(epoch)) return null
        return observed?.takeIf { it.epoch === epoch }?.models
    }

    fun cancel() = job.cancel()

    private suspend fun sampleWhileReady(epoch: UpstreamReadyEpoch, probe: UpstreamModelProbe, url: String) {
        do {
            val models = probe.sample(url)
            currentCoroutineContext().ensureActive()
            observed = Observation(epoch, models)
        } while (ticker.awaitTick(MODEL_REFRESH_SECONDS.seconds.inWholeMilliseconds))
    }

    private data class Observation(val epoch: UpstreamReadyEpoch, val models: List<ListedModel>?)
}
