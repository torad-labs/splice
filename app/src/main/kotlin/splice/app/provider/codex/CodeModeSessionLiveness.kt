// NEW: refreshes positive session-liveness evidence off the code-mode request and registry locks.
package splice.app.provider.codex

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splice.codemode.bridge.state.lease.CodeModeOwnerExit
import splice.codemode.bridge.state.lease.CodeModeSessionAlive
import splice.codemode.bridge.state.lease.CodeModeSessionIdle
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.ServedLaunchRows
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker

/** The daemon-owned scope polls registrations; a turn only reads the immutable published map.
 *  A stale registration still names a live process. Missing or unreadable evidence stays unknown. */
internal class CodeModeSessionLiveness(
    scope: CoroutineScope,
    private val source: SessionSource = SessionRegistry(
        UserHome.claudeDir().resolve("sessions"),
        RouteOfPid { SessionRoute.Unknown },
    ),
    private val ticker: Ticker = ProcessTicker(),
    private val ioDispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
    private val log: LogSink = LogSink { },
    private val served: ServedLaunchRows? = null,
) : CodeModeSessionAlive {
    /** One poll's reading, published together so a turn never pairs one poll's liveness with another's idleness. */
    private data class Sample(
        val alive: Map<String, Boolean>,
        val idle: Set<String>,
        val owners: Map<String, List<ProcessHandle>>,
        val running: Set<ProcessHandle>,
    )

    // A normal exit can unlink the registration before the next scan. Keep identity-bearing handles,
    // not just pids, while the processes live. No process or file probes run under a registry lock.
    private val tracked = mutableSetOf<ProcessHandle>()

    // The first sample is taken here, on the constructing thread. The registry's start trim reads this
    // port in its own init, right after the daemon builds the probe, and an unknown conversation is
    // evictable by design; a first sample launched onto the scope had not landed by then, so a live
    // conversation over its bounds was trimmed as unknown (2026-10-04).
    @Volatile private var latest = sample()

    /** Live sessions every registration of which says Claude Code sits at its prompt. Busy, waiting (a permission
     *  prompt) and shell sessions are not idle, and neither is a session the registry does not list. */
    val idle: CodeModeSessionIdle = CodeModeSessionIdle { sessionId -> latest?.idle?.contains(sessionId) == true }

    init {
        scope.launch {
            while (isActive && ticker.awaitTick(SESSION_POLL_MS)) {
                Cancellables.runCatchingBestEffort {
                    latest = withContext(ioDispatcher) { sample() }
                }.onFailure { HandledFailures.record("provider.codex.session_liveness_poll", it) }
            }
        }
    }

    override fun invoke(sessionId: String): Boolean? = latest?.alive?.get(sessionId)

    override fun owner(sessionId: String): CodeModeOwnerExit? {
        val owners = latest?.owners?.get(sessionId) ?: return null
        return CodeModeOwnerExit {
            val now = latest
            now != null && sessionId !in now.alive && owners.none(now.running::contains)
        }
    }

    private fun sample(): Sample? {
        val listing = Cancellables.runCatchingBestEffort { source.list() }.getOrElse { failure ->
            log("[code-mode] session liveness unavailable (${SafeFailureText.render(failure)}); remains unknown")
            return null
        }
        if (listing.error != null) {
            log("[code-mode] session registry unavailable; liveness remains unknown")
            return null
        }
        // Only join positively live, birth-checked launches. A missing launch or unknown birth is
        // not death evidence; the process witnessed at callback delivery must itself exit.
        val launched = served?.rows().orEmpty().filter { it.availability == SessionAvailability.LIVE }
        val bySession = (listing.sessions + launched).filter { it.sessionId != null && (it.process.pid ?: 0) > 0 }
            .groupBy { checkNotNull(it.sessionId) }
        val alive = bySession.mapValues { (_, sessions) ->
            sessions.any { it.availability != SessionAvailability.GONE }
        }
        val idle = bySession.filterValues { sessions ->
            val owners = sessions.filter { it.availability != SessionAvailability.GONE }
            owners.any { it.availability == SessionAvailability.LIVE } && owners.all { it.status.state == IDLE_STATE }
        }.keys
        return Sample(alive, idle, witnesses(bySession), tracked.toSet())
    }

    private fun witnesses(
        bySession: Map<String, List<splice.sessions.registry.SessionRecord>>,
    ): Map<String, List<ProcessHandle>> {
        val owners = bySession.mapNotNull { (id, sessions) ->
            val clients = sessions.filter { it.availability != SessionAvailability.GONE }
            val handles = clients.mapNotNull { ProcessHandle.of(checkNotNull(it.process.pid)).orElse(null) }
            // If even one owner could not be witnessed we cannot later prove all owners exited.
            if (handles.isEmpty() || handles.size != clients.size) null else id to handles
        }.toMap()
        tracked.removeIf { !it.isAlive }
        owners.values.forEach(tracked::addAll)
        return owners
    }
}

// Claude Code's own word, in its registration's status block, for a session at its prompt with no turn in flight.
private const val IDLE_STATE: String = "idle"

// Polling is daemon-owned background work, not a deadline on a script or an idle client.
private const val SESSION_POLL_MS: Long = 5_000
