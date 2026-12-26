// NEW: the seam between the control plane and the lifecycle heads slice — adapts the control-plane
// resolver to the feature-owned resolver so the feature owns lifecycle and log-retrieval sequences
// without importing ManagedHead or any other control-plane record.
package splice.app.control.api.fleet

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import splice.app.control.api.HeadResolver
import splice.lifecycle.heads.HeadTarget
import splice.lifecycle.heads.HeadResolver as FeatureHeadResolver

/** Adapts the shared lookup without exposing control-plane records to the feature. */
internal class HeadFeatureAdapter(
    private val resolver: HeadResolver,
) : FeatureHeadResolver {
    override suspend fun resolveOrRespond(call: ApplicationCall, name: String): HeadTarget? {
        val managed = resolver.resolveHeadOrRespond(call, name) ?: return null
        return object : HeadTarget {
            override suspend fun start(): Unit = managed.head.start()

            override suspend fun stop(): Unit = managed.head.stop()

            override suspend fun restart(): Unit = managed.head.restart()

            override fun status(): JsonObject = resolver.status(managed)

            override fun tailLogs(tail: Int): List<String> = managed.sources.logs.tailLines(tail)

            override fun logPath(): String = managed.sources.logs.path()
        }
    }
}
