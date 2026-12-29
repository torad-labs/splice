package splice.control.mcp.hub

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonObject
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.McpHandshakeBudget
import splice.core.mcp.McpServerSpec
import splice.core.mcp.McpSharing
import splice.core.util.LogSink

/** The daemon-facing MCP hub composes focused target, request, replacement, and holder owners. */
public class McpHub(
    sharing: McpSharing,
    servers: McpLaunchServers,
    places: McpLaunchPlaces,
    paths: McpHubPaths,
    startBound: McpHandshakeBudget,
    io: CoroutineDispatcher,
    log: LogSink,
) : McpHubCalls by HubAssembly(sharing, servers, places, paths, startBound, io, log).calls

private class HubAssembly(
    sharing: McpSharing,
    servers: McpLaunchServers,
    places: McpLaunchPlaces,
    paths: McpHubPaths,
    startBound: McpHandshakeBudget,
    io: CoroutineDispatcher,
    log: LogSink,
) {
    private val codec = JsonRpcCodec()
    private val tuple = HubTuple(paths.home)
    private val holders = HubHolders(paths.stateDir.resolve(HubStorage.DIRECTORY), paths.holder, paths.slice, io, log)
    private val listings = HubListings(paths.stateDir.resolve(HubStorage.LISTINGS), log)
    private val front = HubFront(paths.stateDir.resolve(HubStorage.DIRECTORY).resolve(HubStorage.FRONT_STATE))
    private val targets = HubTargets(sharing, servers, places, tuple, holders, listings)
    private val sweep = HubSweep(sharing, servers, places, tuple, holders, front)
    private val requests = HubRequests(targets, holders, listings, sharing, startBound, log, front)
    private val replacements = McpHubReplacements(codec, targets, tuple, holders, front, startBound)
    private val pins = McpHubDrainPins(codec, targets, holders, front)
    val calls: McpHubCalls = HubMcpCalls(
        requests,
        HubReplacementDelegates(replacements, pins),
        HubMaintenanceDelegates(sweep, requests, HubSharedCatalog(listings, tuple)),
    )
}

private class HubMcpCalls(
    requests: HubRequestCalls,
    replacements: HubReplacementCalls,
    maintenance: HubMaintenanceCalls,
) :
    McpHubCalls,
    HubRequestCalls by requests,
    HubReplacementCalls by replacements,
    HubMaintenanceCalls by maintenance

private class HubReplacementDelegates(
    private val replacements: McpHubReplacements,
    private val pins: McpHubDrainPins,
) : HubReplacementCalls {
    override suspend fun replacementStart(body: String): McpHubReply = replacements.start(body)

    override fun replacementCommit(body: String): McpHubReply = replacements.commit(body)

    override fun replacementRetire(body: String): McpHubReply = replacements.retire(body)

    override fun replacementRollback(body: String): McpHubReply = replacements.rollback(body)

    override fun replacementExit(body: String): McpHubReply = replacements.exit(body)

    override fun replacementPinAcquire(body: String): McpHubReply = pins.acquire(body)

    override fun replacementPinConfirm(body: String): McpHubReply = pins.confirm(body)

    override fun replacementPinRelease(body: String): McpHubReply = pins.release(body)
}

private class HubMaintenanceDelegates(
    private val sweeps: HubSweep,
    private val requests: HubRequests,
    private val catalogs: HubSharedCatalog,
) : HubMaintenanceCalls {
    override fun sweep(now: Long, idleMs: Long) = sweeps.sweep(now, idleMs)

    override fun attached(): Map<String, Set<String>> = requests.attached()

    override fun sharedTools(specs: Map<String, McpServerSpec>): Map<String, JsonObject> = catalogs.read(specs)
}
