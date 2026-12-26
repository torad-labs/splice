// Code mode's half of the Codex arm: each codex head's bridge and model lists, and the session liveness poller,
// one per daemon, that every head's cell lease reads. CodexResponsesArm builds the provider around it.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import splice.app.provider.codex.CodeModeBridgeRoutes
import splice.app.provider.codex.CodeModeMcpCatalogs
import splice.app.provider.codex.CodeModeMcpReplies
import splice.app.provider.codex.CodeModeNativeRuntimes
import splice.app.provider.codex.CodeModeSessionLiveness
import splice.app.provider.codex.CodeModeStoragePolicy
import splice.app.provider.codex.HeadCodeModeControls
import splice.codemode.DEFAULT_HEAP_MB
import splice.codemode.DEFAULT_MAX_WORKERS
import splice.codemode.DEFAULT_POOL_MEMORY_MB
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeJournaling
import splice.codemode.bridge.CodeModeOnlyModels
import splice.codemode.bridge.CodeModeOriginalImageModels
import splice.codemode.bridge.CodeModeReplayReasoning
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeConfiguration
import splice.codemode.bridge.CodexCodeModeWiring
import splice.codemode.bridge.catalog.CodeModeModelCatalog
import splice.codemode.bridge.catalog.CodeModeModelMetadata
import splice.codemode.bridge.state.lease.CodeModeCellLease
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.codemode.bridge.state.lease.CodeModeSessionIdle
import splice.codemode.host.PoolLimits
import splice.core.util.Cancellables
import splice.core.util.HeadScopedLogs
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.StatePaths
import splice.storage.mcp.McpToolResultStore
import java.util.concurrent.ConcurrentHashMap

internal class CodexCodeModeAssembly(
    private val statePaths: StatePaths,
    private val probeScope: CoroutineScope,
    private val log: LogSink,
    /** The heads that run code mode. The liveness poller is one per daemon, so each of its lines carries every
     *  such head's tag, and each head's log view keeps it (gap 480). */
    private val codeModeHeads: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    served: splice.sessions.registry.ServedLaunchRows? = null,
    private val sessionAlive: CodeModeSessionAlive = CodeModeSessionLiveness(
        probeScope,
        served = served,
        log = LogSink { line ->
            codeModeHeads.fold(log) { sink, head -> HeadScopedLogs.headScopedLog(head, sink) }(line)
        },
    ),
    private val sessionIdle: CodeModeSessionIdle =
        (sessionAlive as? CodeModeSessionLiveness)?.idle ?: CodeModeSessionIdle { false },
    private val performance: splice.usage.observability.PerfTelemetry? = null,
    private val catalogs: CodeModeMcpCatalogs = CodeModeMcpCatalogs { null },
) {
    internal val controls: HeadCodeModeControls = HeadCodeModeControls()

    private val owners = ConcurrentHashMap<String, CodeModeBridgeRoutes>()

    fun wiring(ctx: ProviderBuild): CodexCodeModeWiring {
        val owner = if (ctx.providerCfg.codeModeEnabled) owners.computeIfAbsent(ctx.key) { own(ctx) } else null
        return CodexCodeModeWiring(
            bridge = owner?.bridge,
            models = ctx.providerCfg.quirks.codeModeModels,
            onlyModels = backendCodeModeOnly(ctx),
            originalImageModels = CodeModeOriginalImageModels {
                ctx.roster.discovered.metadataForHead(ctx.key).filter { it.supportsImageDetailOriginal }
                    .flatMap { it.spellings }
            },
            settings = CodexCodeModeConfiguration.read(ctx.cfg).copy(
                modelCatalog = CodeModeModelCatalog {
                    ctx.roster.discovered.metadataForHead(ctx.key).flatMap { model ->
                        val metadata = CodeModeModelMetadata(
                            model.modelMessages,
                            model.supportsImageDetailOriginal,
                            model.useResponsesLite,
                        )
                        model.spellings.map { it to metadata }
                    }.toMap()
                },
            ),
            lifetime = owner?.route(ctx.cfg),
        )
    }

    private fun own(ctx: ProviderBuild): CodeModeBridgeRoutes {
        val storage = CodeModeStoragePolicy(ctx.cfg)
        val bridge = codeModeBridge(ctx, storage)
        codeModeHeads += ctx.key
        return CodeModeBridgeRoutes(bridge, storage)
    }

    /** V4-441: the models the backend marks `code_mode_only`, read from the head's roster at each turn so a
     *  refresh while the daemon runs reaches the next one. With none known at start (no answer and no kept
     *  list) only `code_mode_models` runs code mode, and the head's log says so once. */
    private fun backendCodeModeOnly(ctx: ProviderBuild): CodeModeOnlyModels {
        val port = CodeModeOnlyModels {
            ctx.roster.discovered.forHead(ctx.key).filter { it.codeModeOnly }.flatMap { it.spellings }
        }
        if (port.ids().isEmpty()) {
            HeadScopedLogs.headScopedLog(ctx.key, log).invoke(
                "[code-mode] no model is marked code_mode_only by the backend's list (none was discovered or " +
                    "kept), so only code_mode_models runs code mode\n",
            )
        }
        return port
    }

    private fun codeModeBridge(ctx: ProviderBuild, storage: CodeModeStoragePolicy): CodexCodeModeBridge =
        CodexCodeModeBridge(
            CodeModeBridgeConfig(
                runtimes = CodeModeNativeRuntimes(
                    enabled = ctx.providerCfg.codeModeEnabled,
                    limits = PoolLimits(
                        maxWorkers = ctx.providerCfg.quirks.codeModeWorkers ?: DEFAULT_MAX_WORKERS,
                        memoryBudgetMb = ctx.providerCfg.quirks.codeModeMemoryMb ?: DEFAULT_POOL_MEMORY_MB,
                    ),
                    cellHeapMb = ctx.providerCfg.quirks.codeModeHeapMb ?: DEFAULT_HEAP_MB,
                    performance = performance,
                ),
                state = CodeModeStateLocation(
                    dir = statePaths.headsDir.resolve(ctx.key).resolve(CODE_MODE_DIR),
                    legacyFile = statePaths.stateDir.resolve("${ctx.key}$CODE_MODE_STATE_SUFFIX"),
                    journaling = CodeModeJournaling(storage::keepWork),
                    replayReasoning = CodeModeReplayReasoning(storage::replayReasoning),
                    mcpResults = CodeModeMcpReplies(
                        McpToolResultStore(statePaths),
                        HeadScopedLogs.headScopedLog(ctx.key, log),
                    ),
                    mcpSearch = catalogs.forHead(ctx.key),
                ),
                log = HeadScopedLogs.headScopedLog(ctx.key, log),
                cellLease = CodeModeCellLease(sessionAlive = sessionAlive, sessionIdle = sessionIdle),
            ),
        ).also { bridge ->
            controls.register(ctx.key, bridge)
            checkNotNull(probeScope.coroutineContext[Job]).invokeOnCompletion {
                controls.remove(ctx.key, bridge)
                Cancellables.runCatchingBestEffort { bridge.onProviderStop() }.exceptionOrNull()?.let { failure ->
                    HeadScopedLogs.headScopedLog(ctx.key, log).invoke(
                        "[code-mode] terminal save needs its retained retry owner " +
                            "(${SafeFailureText.render(failure)})",
                    )
                }
            }
        }
}
