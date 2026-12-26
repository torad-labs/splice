package splice.server.pool

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import splice.core.server.UpstreamDirectoryParse
import splice.core.server.UpstreamDirectoryParser
import splice.core.topology.ServerUpstreamSource
import splice.core.topology.UpstreamConfig
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.upstream.LifecycleScope
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Polls one provider's external upstream directory (`[server.upstreams.<provider>]`), applies valid updates without
 *  restarting the daemon, and keeps the last-known-good server list whenever a read or parse fails. */
public class UpstreamDirectoryPoll(
    private val provider: String,
    private val config: ServerUpstreamSource,
    configDir: Path,
    private val pools: UpstreamPools,
    private val log: LogSink,
    private val ticker: Ticker = ProcessTicker(),
    dispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    private val source = UpstreamDirectorySource(config, configDir)
    private val scope = LifecycleScope(dispatcher)

    @Volatile
    private var lastText: String? = null

    @Volatile
    private var lastError: String? = null

    public fun open() {
        scope.launch {
            do {
                refresh()
            } while (isActive && ticker.awaitTick(TimeUnit.SECONDS.toMillis(config.everySeconds.toLong())))
        }
    }

    public suspend fun close() {
        scope.coroutineContext.job.cancelAndJoin()
        source.close()
    }

    internal suspend fun refresh() {
        val output = Cancellables.runCatchingBestEffort { source.read() }
        output.fold(
            onSuccess = ::applyText,
            onFailure = { recordError(source.diagnosis(it)) },
        )
    }

    private fun applyText(text: String) {
        if (lastError == null && text == lastText) return
        when (val parsed = UpstreamDirectoryParser.parse(text)) {
            is UpstreamDirectoryParse.Parsed -> applyServers(text, parsed.upstreams)
            is UpstreamDirectoryParse.Failed -> recordError(parsed.reason)
        }
    }

    private fun applyServers(text: String, upstreams: List<UpstreamConfig>) {
        val recovered = lastError != null
        lastError = null
        lastText = text
        if (recovered) log("[$provider] upstream source recovered\n")
        val diff = pools.update(provider, upstreams)
        if (diff?.changed == true) {
            val summary = if (upstreams.isEmpty()) {
                "none"
            } else {
                upstreams.joinToString(", ") { "${it.name}=${it.url}" }
            }
            log("[$provider] upstreams updated (${upstreams.size}): $summary\n")
        }
    }

    private fun recordError(reason: String) {
        if (lastError == reason) return
        lastError = reason
        log("[$provider] upstream source failed ($reason); keeping current upstreams\n")
    }
}
