// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 1 + door chat).
// Antigravity as a provider only Claude Desktop runs: its catalog is what `agy acp` offers the
// account signed in to it (AgyModels), published with every other provider's so Desktop's picker
// lists its models with their reasoning levels. Code-tab sessions run `agy acp` directly through
// `splice desktop acp`; Desktop Chat turns arriving at `/door/v1/messages` run through
// [AntigravityDoorEngine] (unmodified `agy acp` + virtual loopback MCP bridge for Desktop Chat's
// tools, never Claude Code CLI).
package splice.app.provider

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.app.desktop.AntigravityDoorAdapter
import splice.core.config.ConfigService
import splice.core.model.ModelCatalog
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.usage.QuotaFull
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.head.GatewayTurn
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.AgyModels
import splice.provider.antigravity.AgyProgram
import splice.provider.antigravity.AgyRead
import splice.provider.antigravity.door.AntigravityDoorEngine
import splice.share.RefusalVoice
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

/** Called when Antigravity's periodic agy refresh discovers a changed model list. */
internal fun interface AntigravityChanged {
    suspend fun changed()
}

/** Antigravity once agy has said what it offers ([join]); no provider before. Read with [config]'s limits; what each
 *  try came to goes to [log]. [enabled] is whether Antigravity is on (DesktopHarnesses): false never asks agy. */
internal class AntigravityJoin(
    private val config: ConfigService,
    private val log: LogSink,
    private val enabled: Boolean = true,
    private val waiter: Waiter = ProcessWaiter(),
    private val policies: ToolSurfacePolicyResolver? = null,
    private val program: AgyProgram = AgyProgram(),
) : ServingProviders {
    private val stateLock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var doorEngine: AntigravityDoorEngine? = null

    @Volatile
    private var joined: ServedProvider? = null

    override fun invoke(): List<ServedProvider> = listOfNotNull(joined)

    private fun awaitingJoin(): Boolean = enabled && !closed

    override fun pendingKeys(): Set<String> =
        if (awaitingJoin() && joined == null) setOf(ANTIGRAVITY_KEY) else emptySet()

    /** Closes any pooled `agy acp` door chat sessions on daemon shutdown. */
    fun close() {
        val engine = synchronized(stateLock) {
            closed = true
            joined = null
            doorEngine.also { doorEngine = null }
        }
        engine?.close()
    }

    /** Asks agy, reading its output in [scope], and joins Antigravity when it offers models: true when it joined. It
     *  does not join beside a provider of [door] that already has its key, whose selectors it would share. A try
     *  that fails, including an unavailable executable, is retried on [RETRY_WAITS_MS]. Sign-in needs a person. */
    suspend fun join(scope: CoroutineScope, door: ServingProviders): Boolean {
        val skip = skipReason(door)
        if (skip != null) {
            log("$skip\n")
            return false
        }
        val io = ProcessDispatchers().io()
        val read = ask(AgyModels(log, scope, io, program = program))
        return applyJoin(read, scope, io)
    }

    private fun skipReason(door: ServingProviders): String? = when {
        !enabled -> "[antigravity] off (Desktop harnesses or splice.toml's [daemon] antigravity): agy is not asked"
        door().any { it.key == ANTIGRAVITY_KEY } ->
            "[antigravity] not served: splice.toml has a provider of its own named '$ANTIGRAVITY_KEY'"
        else -> null
    }

    private fun applyJoin(read: AgyRead, scope: CoroutineScope, io: CoroutineDispatcher): Boolean = when (read) {
        is AgyRead.Offered -> publish(read, scope, io).also { updated ->
            if (updated) log("[antigravity] served: ${read.catalog.models.size} models from agy\n")
        }
        AgyRead.SignedOut -> false.also {
            log("[antigravity] not served: agy is signed in to no account; sign in with `agy`, then restart\n")
        }
        is AgyRead.Absent, is AgyRead.Failed -> false
    }

    /** Re-asks agy once and updates the served catalog when its model list changed. Preserves any active door
     *  engine so open Chat turns are undisturbed. */
    suspend fun refresh(scope: CoroutineScope, door: ServingProviders): Boolean {
        if (closed || skipReason(door) != null) return false
        val io = ProcessDispatchers().io()
        val read = AgyModels(log, scope, io, program = program).read() as? AgyRead.Offered ?: return false
        return publish(read, scope, io).also { updated ->
            if (updated) log("[antigravity] refreshed: ${read.catalog.models.size} models from agy\n")
        }
    }

    private fun publish(read: AgyRead.Offered, scope: CoroutineScope, io: CoroutineDispatcher): Boolean =
        synchronized(stateLock) {
            if (closed || joined?.catalog?.models == read.catalog.models) {
                false
            } else {
                val engine = doorEngine ?: AntigravityDoorEngine(scope, io, log, program = program)
                    .also { doorEngine = it }
                joined = AntigravityProvider(read.catalog, config, engine, policies)
                true
            }
        }

    /** Periodically re-reads agy so new Antigravity models appear without restarting the daemon. */
    fun startRefresh(scope: CoroutineScope, door: ServingProviders, onChanged: AntigravityChanged): Job =
        scope.launch {
            while (isActive) {
                waiter.wait(ANTIGRAVITY_REFRESH_MS)
                if (!isActive) break
                if (refresh(scope, door)) onChanged.changed()
            }
        }

    /** What [agy] offers, asked again after each of [RETRY_WAITS_MS] while a try fails. */
    private suspend fun ask(agy: AgyModels): AgyRead {
        var read: AgyRead = AgyRead.Failed("agy was not asked")
        for ((tried, wait) in RETRY_WAITS_MS.withIndex()) {
            waiter.wait(wait)
            read = agy.read()
            val reason = when (read) {
                is AgyRead.Absent -> read.reason
                is AgyRead.Failed -> read.reason
                is AgyRead.Offered, AgyRead.SignedOut -> return read
            }
            log("[antigravity] not served (try ${tried + 1} of ${RETRY_WAITS_MS.size}): $reason\n")
        }
        return read
    }
}

/** Antigravity's models, read from agy as [catalog], under the limits [config] sets for every provider. */
internal class AntigravityProvider(
    override val catalog: ModelCatalog,
    private val config: ConfigService,
    private val doorEngine: AntigravityDoorEngine? = null,
    policies: ToolSurfacePolicyResolver? = null,
) : ServedProvider {
    override val key: String = ANTIGRAVITY_KEY
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = catalog.pinnedModel.ifEmpty { null }
    override val dialect: String? = null
    override val usage: HeadUsageSource = HeadUsageSource { UsageView(0, 0, null) }
    override val usesLogin: Boolean = true
    override val forwardsClientAuth: Boolean = false
    override val maxRequestBytes: Int get() = config.getConfig().maxRequestBytes
    override val requestReadTimeoutMs: Long get() = config.getConfig().requestReadTimeoutMs
    private val voice = RefusalVoice("splice: ")
    private val adapter = doorEngine?.let { AntigravityDoorAdapter(catalog, it, policies) }

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin = ProviderLogin.Ready

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        val active = adapter ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, DESKTOP_ONLY)
        active.serve(call, turn)
    }

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
        val active = adapter ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, DESKTOP_ONLY)
        active.countTokens(call, turn)
    }
}

/** The waits before each try of agy: at once, then after half a minute, then after two minutes. */
private val RETRY_WAITS_MS = listOf(0L, HALF_A_MINUTE_MS, TWO_MINUTES_MS)

/** Long enough for a network that was not up at boot to come up. */
private const val HALF_A_MINUTE_MS = 30_000L

/** The last try, for an outage longer than that. */
private const val TWO_MINUTES_MS = 120_000L

// why: match ModelRosters' 15-minute discovery cadence so newly released Antigravity models join without a restart.
private const val ANTIGRAVITY_REFRESH_MS = 900_000L

private const val DESKTOP_ONLY = "Antigravity models run only in Claude Desktop (Chat or Code tab)."
