// NEW: V4-444 — the routes behind `splice trace` and `splice wire` (V4-239): a head's kept turns, the wire tap's
// ring, and the trace files the operator may count or delete. Split from TurnsMount, which keeps compaction,
// capture and the live turns.
package splice.app.control.mount

import io.ktor.http.encodeURLPathPart
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import splice.app.control.ObservationPorts
import splice.app.control.TurnsHeadAdapter
import splice.app.control.api.HeadResolver
import splice.app.head.RetiredTurnsHeads
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.head.trace.TraceDirPort
import splice.head.trace.TraceDocumentQuery
import splice.head.trace.TraceRoute
import splice.head.trace.TraceSearchQuery
import splice.head.wire.TraceDeleteRoutes
import splice.head.wire.WireRoutes
import splice.head.wire.WireTapsSource
import splice.storage.config.ConfigService
import splice.storage.retired.RetiredHeads
import splice.upstream.codemode.ProcessDispatchers

/** A turn's performance row still names the shared books. Only an explicitly registered split
 *  permits activity and transcript reads to consult the companion trace. Purges always name one store. */
internal class TraceFiles(private val ports: ObservationPorts) : TraceDirPort {
    override fun invoke() = ports.traceDir

    override fun keysFor(key: String): List<String> {
        val provider = "$PROVIDER_LAYER_PREFIX$key"
        return if (provider in ports.turns.providerTraces) listOf(key, provider) else listOf(key)
    }
}

internal class TraceMount(
    resolver: HeadResolver,
    config: ConfigService,
    private val ports: ObservationPorts,
    private val guard: ControlGuard,
) {
    private val traces = TurnsHeadAdapter.traces(resolver, ports)
    private val fileIo = ProcessDispatchers().io()
    private val changes = RetainedChanges(fileIo)
    private val traceRoute = TraceRoute(
        RetiredTurnsHeads(RetiredHeads(config.statePaths.stateDir), traces),
        TraceFiles(ports),
        fileIo,
    )
    private val traceDeleteRoutes = TraceDeleteRoutes(
        TurnsHeadAdapter.traceStores(resolver, ports),
        TraceFiles(ports),
        config,
    )
    private val wireRoutes = WireRoutes(TurnsHeadAdapter.wires(resolver), WireTapsSource { ports.wires })

    fun register(route: Route) {
        registerKeptTrace(route)
        // V4-239: the verbs' reads, the trace's files and the wire tap's ring, under the same key.
        route.get("/api/heads/{head}/trace") {
            guard.guarded(call) {
                val query = call.request.queryParameters
                val head = call.parameters["head"].orEmpty()
                traceRoute.read(head, query["turn"], outline = query["view"] == "outline").send(call)
            }
        }
        route.get("/api/heads/{head}/trace/document") {
            guard.guarded(call) {
                val query = call.request.queryParameters
                val asked = TraceDocumentQuery(
                    query["turn"],
                    query["record"],
                    query["section"],
                    query["path"],
                    query["offset"],
                )
                traceRoute.read(call.parameters["head"].orEmpty(), asked.turn, document = asked).send(call)
            }
        }
        route.get("/api/heads/{head}/trace/search") {
            guard.guarded(call) {
                val query = call.request.queryParameters
                val asked = TraceSearchQuery(q = query["q"], since = query["since"], limit = query["limit"])
                traceRoute.search(call.parameters["head"].orEmpty(), asked).send(call)
            }
        }
        route.get("/api/heads/{head}/wire") {
            guard.guarded(call) {
                wireRoutes.read(call.parameters["head"].orEmpty(), call.request.queryParameters["last"]).send(call)
            }
        }
    }

    /** The configured head names the only trace prefix these reads may count or delete. */
    private fun registerKeptTrace(route: Route) {
        route.get("/api/heads/{head}/trace/kept") {
            guard.guarded(call) {
                val head = call.parameters["head"].orEmpty()
                changes.read(call, "/api/heads/${head.encodeURLPathPart()}/trace/kept") { traceDeleteRoutes.kept(head) }
            }
        }
        route.delete("/api/heads/{head}/trace/kept") {
            guard.guarded(call) {
                val head = call.parameters["head"].orEmpty()
                changes.change(call, "/api/heads/${head.encodeURLPathPart()}/trace/kept") {
                    traceDeleteRoutes.delete(head)
                }
            }
        }
    }
}
