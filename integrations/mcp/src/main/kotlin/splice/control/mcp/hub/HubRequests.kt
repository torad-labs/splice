package splice.control.mcp.hub

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpHandshakeBudget
import splice.control.mcp.McpResult
import splice.core.mcp.McpSharing
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.wire.HttpStatus

internal class HubRequests(
    private val targets: HubTargets,
    private val holders: HubHolders,
    private val listings: HubListings,
    private val sharing: McpSharing,
    private val startBound: McpHandshakeBudget,
    private val log: LogSink,
    private val front: HubFront,
) : HubRequestCalls {
    private val codec = JsonRpcCodec()

    override fun resolve(body: String): McpHubReply {
        val targeted = targets.target(body)
        return targeted.target?.let(targets::found) ?: targets.refused(targeted)
    }

    /** Attestation reads only the recorded holder owner and never reconstructs a target from current configuration. */
    override fun attest(body: String): McpHubReply {
        val socket = JsonScalars.str(codec.parse(body), HubFields.SOCKET)?.takeIf { it.isNotEmpty() }
            ?: return targets.error(HttpStatus.BAD_REQUEST, "the attestation names no holder socket")
        val generation = holders.generation(socket)
            ?: return targets.error(HttpStatus.SERVICE_UNAVAILABLE, "the holder socket has no live owner generation")
        return McpHubReply(
            HttpStatus.OK,
            JsonWire.string(
                buildJsonObject {
                    put(HubFields.SOCKET, socket)
                    put(HubFields.GENERATION, generation)
                },
            ),
        )
    }

    override suspend fun start(body: String): McpHubReply {
        val targeted = targets.target(body)
        val target = targeted.target ?: return targets.refused(targeted)
        return when (val configured = targets.launch(target)) {
            is McpResult.Served -> start(target, configured.value)
            is McpResult.Refused -> targets.error(HttpStatus.INTERNAL_SERVER_ERROR, configured.reason)
        }
    }

    override fun listing(body: String): McpHubReply {
        val targeted = targets.target(body)
        val target = targeted.target ?: return targets.refused(targeted)
        val parsed = codec.parse(body)
        val initialize = parsed?.get("initialize") as? JsonObject
            ?: return targets.error(HttpStatus.BAD_REQUEST, "the listing names no initialize result")
        if (answersFor(target, JsonScalars.str(parsed, HubFields.LAUNCH).orEmpty())) {
            listings.keep(target.listing, initialize, parsed["tools"] as? JsonObject)
        }
        return McpHubReply(HubResponses.NO_CONTENT, null)
    }

    /** The front saves a route's holder before it sends that holder a call. When the saved one is not [target]'s, the
     *  configuration changed after the holder started, and its tools are not the ones [target] serves. */
    private fun answersFor(target: HubTarget, launch: String): Boolean {
        val route = front.report()?.routes?.firstOrNull { it.server == target.spec.name && it.launch == launch }
        return route == null || route.socket == holders.socket(target.key).toString()
    }

    override fun roots(body: String): McpHubReply {
        val targeted = targets.target(body)
        val target = targeted.target ?: return targets.refused(targeted)
        if (target.shared) rootsAsked(target)
        return McpHubReply(HubResponses.NO_CONTENT, null)
    }

    fun attached(): Map<String, Set<String>> {
        val bindings = front.report()?.bindings ?: return emptyMap()
        val names = holders.records.files.serverBySocket()
        return bindings.filter { it.launch.isNotEmpty() }
            .mapNotNull { binding -> binding.socket?.let { names[it] }?.let { it to binding.launch } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, launches) -> launches.toSet() }
    }

    private suspend fun start(target: HubTarget, run: HubLaunchSpec): McpHubReply {
        val holder = HubStart(target.key, target.spec.name, target.launch, run, targets.fingerprint(run))
        return when (val result = holders.start(holder, startBound())) {
            is McpResult.Served -> targets.found(target)
            is McpResult.Refused -> targets.error(HttpStatus.INTERNAL_SERVER_ERROR, result.reason)
        }
    }

    private fun rootsAsked(target: HubTarget) {
        sharing.rootsAsked(target.spec)
        log(
            "[mcp-hub] ${LogSafe.str(target.spec.name)}: asks its client for roots, " +
                "so each later session starts its own\n",
        )
    }
}
