// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 1 + door chat).
// Antigravity as a provider only Claude Desktop runs: its catalog is what `agy acp` offers the
// account signed in to it (AgyModels), published with every other provider's so Desktop's picker
// lists its models with their reasoning levels. Code starts seatd-pipe --agy instead of Claude Code.
// Authenticated gateway turns (Chat, Cowork and Projects) use [AntigravityDoorEngine] with agy ACP
// and a virtual loopback MCP bridge, even when the host loop itself runs Claude Code.
package splice.app.provider

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.prompt.ParagraphStrip
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.usage.QuotaFull
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.desktop.AntigravityDoorAdapter
import splice.desktop.ProviderLogin
import splice.desktop.steer.ActiveDesktopInput
import splice.head.GatewayTurn
import splice.head.wire.direct.DirectModes
import splice.http.RefusalVoice
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.AgentStarted
import splice.provider.antigravity.AgyModels
import splice.provider.antigravity.AgyRead
import splice.provider.antigravity.AgyRoster
import splice.provider.antigravity.agyCommand
import splice.provider.antigravity.door.AgyChatFolder
import splice.provider.antigravity.door.AntigravityDoorEngine
import splice.provider.antigravity.door.DoorInput
import splice.provider.antigravity.door.doorLimitWaits
import splice.storage.config.ConfigService
import splice.storage.io.FileStateRecords
import splice.storage.process.AgentScope
import splice.upstream.LifecycleScope
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.io.IOException
import kotlin.time.Duration

/** Called when Antigravity's periodic agy refresh discovers a changed model list. */
internal fun interface AntigravityChanged {
    suspend fun changed()
}

/** Antigravity from the last good roster until agy answers again. Read with [config]'s limits; what each
 *  try came to goes to [log]. [enabled] is whether Antigravity is on (DesktopHarnesses): false never asks agy.
 *  [declared] is whether splice.toml has a provider named antigravity: this one never stands in for it, off or not. */
internal class AntigravityJoin(
    private val config: ConfigService,
    private val log: LogSink,
    private val enabled: Boolean = true,
    private val waiter: Waiter = ProcessWaiter(),
    private val policies: ToolSurfacePolicyResolver? = null,
    private val command: List<String> = agyCommand,
    private val declared: Boolean = false,
    private val modes: DirectModes? = null,
    private val limitWaits: List<Duration> = doorLimitWaits,
    private val systemStrip: ParagraphStrip? = null,
) : ServingProviders {
    private val stateLock = Any()
    private var readers: LifecycleScope? = null
    private val home get() = UserHome.dir(config.statePaths.envReader)

    fun retire(): Int = doorEngine?.retire() ?: 0

    suspend fun finish(withinMs: Long) {
        try {
            doorEngine?.drain(withinMs)
        } finally {
            close()
        }
    }

    private val saved by lazy {
        FileStateRecords(
            config.statePaths.stateDir.resolve("antigravity-acp-roster.json"),
            AgyRoster.serializer(),
            AgyRoster(emptyList(), 0, null),
            ANTIGRAVITY_KEY,
            log,
        )
    }

    @Volatile
    private var closed = false

    @Volatile
    private var doorEngine: AntigravityDoorEngine? = null

    @Volatile
    private var joined: ServedProvider? = null

    override fun invoke(): List<ServedProvider> = listOfNotNull(joined)

    private fun awaitingJoin(): Boolean = skipReason() == null && !closed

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
        readers?.cancel()
    }

    /** Keep the picker available while the session bus or keyring is coming up. */
    fun restore(scope: CoroutineScope) {
        if (closed || skipReason() != null) return
        val catalog = saved.get().catalog() ?: return
        if (publish(catalog, scope)) log("[antigravity] restored ${catalog.models.size} models; checking agy\n")
    }

    suspend fun join(scope: CoroutineScope): Boolean {
        val skip = skipReason()
        if (skip != null) {
            log("$skip\n")
            return false
        }
        val offered = RETRY_WAITS_MS.firstNotNullOfOrNull { wait ->
            waiter.wait(wait)
            if (closed) return false
            read(scope)
        }
        return offered?.let { publish(it.catalog, scope, it.roster) } ?: false
    }

    private fun skipReason(): String? = when {
        !enabled -> "[antigravity] off (Desktop harnesses or splice.toml's [daemon] antigravity): agy is not asked"
        declared ->
            "[antigravity] not served: splice.toml has a provider of its own named '$ANTIGRAVITY_KEY'"
        else -> null
    }

    /** Refresh never replaces a known roster with a failed read. */
    suspend fun refresh(scope: CoroutineScope): Boolean {
        if (closed || skipReason() != null) return false
        return read(scope)?.let { publish(it.catalog, scope, it.roster) } ?: false
    }

    private suspend fun read(scope: CoroutineScope): AgyRead.Offered? {
        val read = AgyModels(log, scope, ProcessDispatchers().io(), command, home).read()
        val reason = when (read) {
            is AgyRead.Offered -> return read
            is AgyRead.Absent -> read.reason
            is AgyRead.Failed -> read.reason
            AgyRead.SignedOut ->
                "agy requires authentication (ACP auth_required); unlock the keyring or run agy acp --login"
        }
        val status = if (joined == null) "no roster yet" else "keeping last known models"
        log("[antigravity] $reason; $status; will retry\n")
        return null
    }

    private fun keep(roster: AgyRoster) {
        try {
            saved.update { roster }
        } catch (failure: IOException) {
            log("[antigravity] could not save roster: ${SafeFailureText.render(failure)}\n")
        }
    }

    private fun publish(catalog: ModelCatalog, scope: CoroutineScope, live: AgyRoster? = null): Boolean =
        synchronized(stateLock) {
            if (closed) return false
            live?.let(::keep)
            val previous = joined?.catalog
            if (previous?.models == catalog.models && previous.pinnedModel == catalog.pinnedModel) return false
            val engine = doorEngine ?: AntigravityDoorEngine(
                readers ?: LifecycleScope(scope.coroutineContext).also { readers = it },
                ProcessDispatchers().io(),
                log,
                chatCommand(),
                resumeDir = config.statePaths.stateDir.resolve("agy-chat-resume"),
                home = home,
                started = AgentStarted { agent -> AgentScope(log).adopt(agent) },
                limitWaits = limitWaits,
                systemStrip = systemStrip,
            )
                .also { doorEngine = it }
            joined = AntigravityProvider(catalog, config, engine, policies, modes)
            if (live != null) log("[antigravity] served: ${catalog.models.size} models from agy\n")
            true
        }

    /** agy for Desktop's chats, on a folder without the MCP servers it starts itself: a chat brings Desktop's. */
    private fun chatCommand(): List<String> {
        val paths = config.statePaths
        val folder = AgyChatFolder(paths.stateDir.resolve("agy-chat"), UserHome.dir(paths.envReader)).lay()
        return command + "--gemini-dir=$folder"
    }

    /** Periodically re-reads agy so new Antigravity models appear without restarting the daemon. */
    fun startRefresh(scope: CoroutineScope, onChanged: AntigravityChanged): Job =
        scope.launch {
            while (isActive) {
                waiter.wait(ANTIGRAVITY_REFRESH_MS)
                if (!isActive) break
                if (refresh(scope)) onChanged.changed()
            }
        }
}

/** Antigravity's models, read from agy as [catalog], under the limits [config] sets for every provider. */
internal class AntigravityProvider(
    override val catalog: ModelCatalog,
    private val config: ConfigService,
    private val doorEngine: AntigravityDoorEngine? = null,
    policies: ToolSurfacePolicyResolver? = null,
    modes: DirectModes? = null,
) : ServedProvider, ActiveDesktopInput {
    override fun forSession(session: String): DoorInput? = doorEngine?.inputFor(session)

    override fun matches(session: String): List<DoorInput> = doorEngine?.inputsFor(session).orEmpty()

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
    private val adapter = doorEngine?.let { AntigravityDoorAdapter(catalog, it, policies, modes) }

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
