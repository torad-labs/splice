// Plans Splice's unified MCP server catalog (registry + ~/.claude.json + registered services) and syncs it
// to every harness the user chose to connect: Claude Code (launch overlay; Desktop gateway profiles keep Claude
// Desktop connectors and Desktop-only modes via McpDesktopSync), Antigravity (agy), and Codex.
package splice.setup.mcp.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.mcp.McpHarness
import splice.core.mcp.McpPlan
import splice.core.mcp.McpServerInput
import splice.core.mcp.McpSharing
import splice.core.mcp.PEER_MCP_SERVER
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.desktop.mcp.McpDesktopSync
import splice.mcp.harness.AgyMcpConfigWriter
import splice.mcp.harness.AgyMcpStaleEntries
import splice.mcp.harness.CodexMcpTomlWriter
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.HarnessSyncOutcome
import splice.mcp.harness.McpHarnessDiscovery
import splice.mcp.harness.McpHarnessSharing
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.McpStrictSyncSnapshot
import splice.mcp.harness.McpSyncReport
import splice.mcp.harness.McpUrlAuthNormalizer
import splice.mcp.harness.NativeCodexMcp
import splice.sessions.peerhost.PeerMcpLaunch
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.io.IOException
import java.nio.file.Path

/** Coordinates planning and syncing Splice MCP servers across Claude, Antigravity (agy), and Codex. */
public class McpHarnessSync(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader,
    private val log: LogSink = LogSink {},
    private val seams: McpHarnessSyncSeams = McpHarnessSyncSeams(),
) {
    private val discovery = McpHarnessDiscovery(home, env, seams.osName)
    private val staleEntries = AgyMcpStaleEntries()
    private val agyWriter = AgyMcpConfigWriter(paths, staleEntries, log)
    private val codexFallback = CodexMcpTomlWriter(paths)
    private val registry = McpUserRegistry(paths)
    private val snapshotReader = McpStrictSyncSnapshot(home, paths, env, registry)
    private val sharingFactory = McpHarnessSharing(paths, env, log, seams)
    private val urlAuth = McpUrlAuthNormalizer()

    /** Syncs all Splice MCP servers to each harness in [harnesses] and remembers connected harnesses. */
    public suspend fun sync(harnesses: Set<McpHarness>, adoptUnmanaged: Boolean = false): McpSyncReport =
        syncInputs(harnesses, snapshotReader.read().inputs, adoptUnmanaged)

    /** Syncs pre-read strict [inputs] (single snapshot without re-reading `~/.claude.json`) to [harnesses]. */
    public suspend fun syncInputs(
        harnesses: Set<McpHarness>,
        inputs: List<McpServerInput>,
        adoptUnmanaged: Boolean = false,
    ): McpSyncReport {
        val endpointPrefix = sharingFactory.endpointPrefix()
        val sharing = try {
            sharingFactory.planner(endpointPrefix)
        } catch (failure: IOException) {
            val failures = harnesses.sortedBy { it.wire }.map { refused(it, inputs.size, failure) }
            return McpSyncReport(inputs.size, 0, endpointPrefix, failures)
        }
        val basePlan = sharing.plan(inputs)
        val outcomes = harnesses.sortedBy { it.wire }.map { harness ->
            syncOne(harness, inputs, sharing, basePlan, adoptUnmanaged)
        }
        val succeeded = outcomes.filter { it.ok }.map { it.harness }.toSet()
        val registrySaveError = if (succeeded.isNotEmpty()) {
            try {
                registry.rememberHarnesses(succeeded)
                null
            } catch (failure: IOException) {
                failure::class.simpleName ?: "IOException"
            }
        } else {
            null
        }
        return McpSyncReport(inputs.size, basePlan.hosted.size, endpointPrefix, outcomes, registrySaveError)
    }

    private fun refused(harness: McpHarness, count: Int, failure: IOException): HarnessSyncOutcome {
        HandledFailures.record("mcp_harness_sync.sharing", failure, log)
        return HarnessSyncOutcome(harness, false, false, count, 0, "Cannot read MCP sharing policy from splice.toml")
    }

    private suspend fun syncOne(
        harness: McpHarness,
        inputs: List<McpServerInput>,
        sharing: McpSharing,
        basePlan: McpPlan,
        adoptUnmanaged: Boolean,
    ): HarnessSyncOutcome = when (harness) {
        McpHarness.CLAUDE -> syncClaude(inputs, basePlan)
        McpHarness.AGY -> syncAgy(inputs, sharing, adoptUnmanaged)
        McpHarness.CODEX -> syncCodex(inputs, sharing)
    }

    /** Claude Code sessions load Splice MCP servers through Splice's launch overlay; `claude_desktop_config.json` in
     *  each Claude Desktop gateway profile holds Claude Desktop connectors and Desktop-only MCP modes while pruning
     *  any previously duplicated Splice MCP bridge entries (McpDesktopSync). */
    private fun syncClaude(inputs: List<McpServerInput>, basePlan: McpPlan): HarnessSyncOutcome {
        val profiles = McpDesktopSync(home, paths, env, seams.osName).sync()
        val desktop = profiles.joinToString(", ") { (profile, changed, failed) ->
            val verb = failed?.let { "could not write it ($it)" } ?: if (changed) "updated" else UP_TO_DATE
            "$profile ($verb)"
        }.ifEmpty { "no gateway profile found" }
        val detail = "Claude Code sessions load Splice MCP servers through Splice's launch overlay; " +
            "Claude Desktop (connectors and Desktop-only modes): $desktop"
        return HarnessSyncOutcome(
            harness = McpHarness.CLAUDE,
            ok = profiles.none { it.failed != null },
            changed = profiles.any { it.changed },
            serverCount = inputs.size,
            hostedCount = basePlan.hosted.size,
            detail = detail,
        )
    }

    /** Synchronous Antigravity-only sync for non-suspending lifecycle hooks (desktop enable, upgrade aftercare). */
    public fun syncAgyNow(adoptUnmanaged: Boolean = false): HarnessSyncOutcome {
        val inputs = snapshotReader.read().inputs
        val sharing = try {
            sharingFactory.planner(sharingFactory.endpointPrefix())
        } catch (failure: IOException) {
            return refused(McpHarness.AGY, inputs.size, failure)
        }
        val outcome = syncAgy(inputs, sharing, adoptUnmanaged)
        if (outcome.ok) {
            Cancellables.runCatchingBestEffort { registry.rememberHarnesses(setOf(McpHarness.AGY)) }
                .onFailure { HandledFailures.record("mcp_harness_sync.remember_agy", it, log) }
        }
        return outcome
    }

    private fun syncAgy(
        inputs: List<McpServerInput>,
        sharing: McpSharing,
        adoptUnmanaged: Boolean,
    ): HarnessSyncOutcome {
        val plan = sharing.plan(inputs, McpHarness.AGY.wire)
        val entries = buildAgyEntries(plan, sharing)
        val sourceEntries = buildAgySourceEntries(inputs)
        val target = discovery.agyConfigFile()
        return try {
            val result = agyWriter.syncDetailed(
                target,
                entries,
                adoptUnmanaged = adoptUnmanaged,
                sourceEntries = sourceEntries,
            )
            val verb = if (result.changed) "updated" else UP_TO_DATE
            val detail = agyOutcomeDetail(target, verb, result.unmanagedCollisions)
            HarnessSyncOutcome(
                McpHarness.AGY,
                true,
                result.changed,
                entries.size,
                plan.hosted.size,
                detail,
                result.unmanagedCollisions,
            )
        } catch (failure: IOException) {
            val detail = "could not write $target (${failure::class.simpleName})"
            HarnessSyncOutcome(McpHarness.AGY, false, false, entries.size, plan.hosted.size, detail)
        }
    }

    private fun buildAgySourceEntries(inputs: List<McpServerInput>): Map<String, JsonObject> = buildMap {
        inputs.forEach { input -> (input.entry as? JsonObject)?.let { put(input.name, it) } }
        if (McpHarness.AGY.definition.peer?.autoSubscribe == true) {
            put(PEER_MCP_SERVER, PeerMcpLaunch(env).entry())
        }
    }

    private fun buildAgyEntries(plan: McpPlan, sharing: McpSharing): Map<String, JsonObject> {
        val entries = LinkedHashMap<String, JsonObject>()
        val compact = sharingFactory.compactEndpoint()
        val token = lazy {
            try {
                compact.entry("_probe", null)
                true
            } catch (failure: IOException) {
                splice.core.util.HandledFailures.record("mcp_harness_sync.compact_bearer", failure, log)
                false
            }
        }
        plan.rewritten.forEach { (name, elem) ->
            val obj = elem as? JsonObject ?: return@forEach
            val useCompact = sharing.enabled && (name in plan.hosted || isHttpServerEntry(obj)) && token.value
            entries[name] = if (useCompact) compact.entry(name, McpHarness.AGY.wire) else obj
        }
        if (McpHarness.AGY.definition.peer?.autoSubscribe == true) {
            entries[PEER_MCP_SERVER] = PeerMcpLaunch(env).entry()
        }
        return entries
    }

    private fun isHttpServerEntry(obj: JsonObject): Boolean {
        val type = JsonScalars.str(obj, "type")
        val url = JsonScalars.str(obj, "url")
        return !url.isNullOrBlank() && (type == null || type == "http" || type == "sse")
    }

    private fun agyOutcomeDetail(target: Path, verb: String, collisions: List<String>): String =
        if (collisions.isEmpty()) {
            "$target ($verb)"
        } else {
            "$target ($verb; unmanaged native collision(s) preserved: ${collisions.joinToString(", ")} " +
                "- run `splice mcp sync --to agy --adopt` to route them through Splice compact projection)"
        }

    private fun codexEntries(rewritten: JsonObject): Map<String, JsonObject> {
        val codexEntries = LinkedHashMap<String, JsonObject>()
        rewritten.forEach { (name, elem) ->
            val obj = elem as? JsonObject ?: return@forEach
            toCodexEntry(obj)?.let { codexEntries[name] = it }
        }
        if (McpHarness.CODEX.definition.peer?.autoSubscribe == true) {
            toCodexEntry(PeerMcpLaunch(env).entry())?.let { codexEntries[PEER_MCP_SERVER] = it }
        }
        return codexEntries
    }

    private suspend fun syncCodex(inputs: List<McpServerInput>, sharing: McpSharing): HarnessSyncOutcome {
        val plan = sharing.plan(inputs, McpHarness.CODEX.wire)
        val codexEntries = codexEntries(plan.rewritten)
        val configFile = discovery.codexConfigFile()
        val rpc = seams.codexRpc ?: CodexRpcSync { dir, map ->
            NativeCodexMcp(paths, log).installAllWithStatus(dir, map)
        }
        val count = codexEntries.size
        val hosted = plan.hosted.size
        return when (val result = rpc(discovery.codexHomeDir(), codexEntries)) {
            CodexRpcSyncResult.Offline -> syncCodexFallback(configFile, codexEntries, hosted)
            is CodexRpcSyncResult.Failed ->
                HarnessSyncOutcome(McpHarness.CODEX, false, false, count, hosted, result.reason)
            is CodexRpcSyncResult.Synced -> {
                val verb = if (result.changed) "synced" else UP_TO_DATE
                val detail = "$configFile ($verb via Codex config API)"
                HarnessSyncOutcome(McpHarness.CODEX, true, result.changed, count, hosted, detail)
            }
        }
    }

    private fun syncCodexFallback(
        configFile: Path,
        codexEntries: Map<String, JsonObject>,
        hostedCount: Int,
    ): HarnessSyncOutcome = try {
        val changed = codexFallback.sync(configFile, codexEntries)
        val verb = if (changed) "updated" else UP_TO_DATE
        HarnessSyncOutcome(McpHarness.CODEX, true, changed, codexEntries.size, hostedCount, "$configFile ($verb)")
    } catch (failure: IOException) {
        val detail = "could not update $configFile (${failure::class.simpleName})"
        HarnessSyncOutcome(McpHarness.CODEX, false, false, codexEntries.size, hostedCount, detail)
    }

    /** Converts a Splice-planned canonical MCP entry into Codex's `mcp_servers.<name>` shape. */
    public fun toCodexEntry(canonical: JsonObject): JsonObject? {
        val url = JsonScalars.str(canonical, "url")
        val command = JsonScalars.str(canonical, "command")
        return when {
            !url.isNullOrBlank() -> encodeCodexHttp(url, canonical["headers"] as? JsonObject)
            !command.isNullOrBlank() -> buildJsonObject {
                put("command", command)
                (canonical["args"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { put("args", it) }
                JsonScalars.str(canonical, "cwd")?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
                (canonical["env"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { put("env", it) }
            }
            else -> null
        }
    }

    private fun encodeCodexHttp(url: String, headers: JsonObject?): JsonObject {
        val headerMap = LinkedHashMap<String, String>()
        headers?.forEach { (k, v) -> JsonScalars.str(v)?.let { headerMap[k] = it } }
        val normalized = urlAuth.normalize(url, headerMap)
        return buildJsonObject {
            put("url", normalized.url)
            if (normalized.headers.isNotEmpty()) {
                putJsonObject("http_headers") {
                    normalized.headers.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
                }
            }
        }
    }
}

// How a harness config that needed no change is named in its outcome.
private const val UP_TO_DATE = "already up to date"
