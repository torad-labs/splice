// NEW: V4-444 — what the sessions, teams and projects mounts share: the session reads built once over the
// registry, the heads as sessions see them, and the transcript history's index and roots. Split from
// SessionsMount so each capability's routes sit in their own mount and read the same instances.
package splice.app.control.mount

import splice.app.control.LiveBooks
import splice.app.control.ManagedHead
import splice.app.control.SessionAccountLabels
import splice.app.control.SessionHeadAdapter
import splice.app.control.SessionHeadPooled
import splice.app.control.SessionMountPorts
import splice.app.control.SessionPerfFacts
import splice.app.control.SessionWake
import splice.app.control.SessionWakeObservers
import splice.app.control.SessionWakeOut
import splice.app.control.SessionWakeSetting
import splice.app.control.TranscriptLimitEnding
import splice.app.control.wake.HeadServes
import splice.app.control.wake.LimitTail
import splice.app.control.wake.SESSION_WAKES_FILE
import splice.app.control.wake.SeatdWakeSender
import splice.app.control.wake.SessionWakePolicy
import splice.app.control.wake.StoppedSessions
import splice.app.control.wake.WakeLedger
import splice.client.resume.ModelMoves
import splice.client.resume.MovingTrust
import splice.client.transcript.MovedTranscripts
import splice.client.transcript.TranscriptHistoryIndex
import splice.client.transcript.TranscriptReader
import splice.client.transcript.capture.CapturedTranscripts
import splice.core.perf.KeptHistory
import splice.core.session.transcript.SessionTranscriptViewEnabled
import splice.core.util.LogSink
import splice.head.trace.TraceSessionSent
import splice.head.turn.LiveTurnsSource
import splice.sessions.http.ActivitySource
import splice.sessions.http.ConfigSessionSettings
import splice.sessions.http.LaunchedTerminal
import splice.sessions.http.LaunchedTerminals
import splice.sessions.http.ProjectSessions
import splice.sessions.http.SessionActed
import splice.sessions.http.SessionDrive
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.TranscriptRoots
import splice.sessions.http.moves.MoveLedger
import splice.sessions.http.teams.TeamSource
import splice.sessions.http.teams.TerminalSource
import splice.sessions.manager.ManagerPointerStore
import splice.sessions.note.PeerNoteSocket
import splice.sessions.peercontrol.ProcessSeatdCommandRunner
import splice.sessions.registry.FeedbackDrafts
import splice.sessions.registry.RecordedSessions
import splice.sessions.registry.SEEN_SESSIONS_DIR
import splice.sessions.registry.SeenSessions
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionSource
import splice.storage.config.ConfigService
import splice.storage.process.LaunchOwners
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.memory.JvmHeap

/** [routes] is null when no session registry is wired, and every mount built over it then registers nothing. */
internal class SessionsWiring(
    sessions: SessionSource?,
    heads: Map<String, ManagedHead>,
    config: ConfigService,
    private val ports: SessionMountPorts,
    log: LogSink,
) {
    val home = config.statePaths.homeDir
    private val vanilla = config.statePaths.claudeDir
    val sessionHeads = SessionHeadAdapter.adapt(heads)
    val historyIndex = TranscriptHistoryIndex(heap = JvmHeap.budget)
    val historyRoots = SessionHeadAdapter.historyRoots(sessionHeads, config.statePaths.stateDir)

    /** The registry joined with durable transcript history: every session the project views and request rows know. */
    fun projectSessions(sessions: SessionSource, config: ConfigService): ProjectSessions {
        val viewEnabled = SessionTranscriptViewEnabled { config.getConfig().transcriptView }
        return ProjectSessions(sessions, historyIndex, historyRoots, viewEnabled)
    }

    val books = LiveBooks(heads, ports)
    val startCommands = GatewayStartCommands(HeadStartCommands(heads), books, LiveTurnsSource { ports.turns.live }) {
        ports.desktop?.opened?.lineup()
    }
    private val perfFacts = SessionPerfFacts(heads, books, ports)

    /** The launch records splice-launch writes: a session started from the person's own tmux names its pane there. */
    private val launchOwners = LaunchOwners(config.statePaths.stateDir)

    /** One session's terminal, by its id: say, answer, stop and its screen (Sessions). Read per call, the [ports] rule.
     *  A session splice did not open is reached through the pane its own launch recorded, while its process runs. */
    val drive = SessionDrive(
        TerminalSource { ports.sessionDriver },
        acted = SessionActed { sessionWake?.acted(it) },
        launched = LaunchedTerminals { id ->
            sessions?.read()
                ?.firstOrNull { it.sessionId == id && it.availability != SessionAvailability.GONE }
                ?.process?.pid?.let { pid ->
                    launchOwners.read(pid)?.takeIf { it.kind == "session" }?.terminal
                        ?.let { LaunchedTerminal(pid, it.pane, it.socket) }
                }
        },
        // the config folder its client runs in, read from its process as a relaunch reads the command it was started on
        feedback = FeedbackDrafts { record ->
            record.process.pid?.let { pid -> ports.processes?.current()?.configHome(pid, vanilla) }
        },
    )

    /** Wakes the sessions a plan limit stopped once it is over. Null with no session registry. */
    val sessionWake = sessions?.let {
        val io = ProcessDispatchers().io()
        val reader = TranscriptReader()
        val roots = TranscriptRoots(sessionHeads)
        SessionWake(
            StoppedSessions(
                it,
                perfFacts.endingOf(includeExpired = true),
                LimitTail(config, reader, roots, log),
                HeadServes(perfFacts::standing),
            ),
            SessionWakeOut(
                SeatdWakeSender(ProcessSeatdCommandRunner(config.statePaths.envReader, io)),
                PeerNoteSocket(io),
                WakeLedger(config.statePaths.stateDir.resolve(SESSION_WAKES_FILE)),
                SessionWakeSetting { config.getConfig().sessionWake },
            ),
            LifecycleScope(io),
            log,
            SessionWakePolicy(
                TranscriptLimitEnding(config, reader, roots),
                pooled = SessionHeadPooled { head ->
                    (books.all()[head]?.accounts?.view(null)?.accounts?.size ?: 0) > 1
                },
            ),
            observers = SessionWakeObservers(perfFacts::observe),
        )
    }

    /** Where each session's moves are kept: the transcript route serves them and Continue on completes them. The
     *  daemon's own state root, never the process default: the launch's rewrite records them under the configured
     *  one. */
    private val moves = ModelMoves(config.statePaths.modelMovesDir)

    /** Which moves are in flight, and the folder each carries his trust for while it is (MovingTrust). The daemon's
     *  own state root too, the one the boot sweep clears and the launch reads. */
    private val moving = MovingTrust(config.statePaths.movingTrustDir)

    /** The listing Sessions and Requests read: the registry, with the sessions Claude Code already forgot kept as
     *  ended under the one history window (SeenSessions). */
    val listed = sessions?.let {
        // the daemon's own state root, never the process default: a daemon on another root keeps its record there
        val dir = config.statePaths.stateDir.resolve(SEEN_SESSIONS_DIR)
        RecordedSessions(it, SeenSessions(dir, KeptHistory { config.getConfig().historyWindow }, heap = JvmHeap.budget))
    }
    private val traceSent = TraceSessionSent(TraceFiles(ports))
    val routes: SessionsRoutes? = listed?.let {
        SessionsRoutes(
            perfFacts.listingSource(it),
            // a session whose transcript file is gone reads from the request the trace kept for it (gap 423)
            CapturedTranscripts(MovedTranscripts(TranscriptReader(), moves), SessionCaptures(it, traceSent)),
            TranscriptRoots(sessionHeads),
            ConfigSessionSettings(config),
            ActivitySource { ports.activity },
            teams = TeamSource { ports.teams },
            facts = perfFacts.rowFacts(SessionAccountLabels(books, ports), moves),
        )
    }

    /** Continue on's ledger: what a move leaves behind while it is in flight, and nothing after it (ContinueLedger). */
    val manager = ManagerPointerStore(config.statePaths.stateDir)
    val moveLedger: MoveLedger = ContinueLedger(moves, moving, manager, modelOf = { routes?.modelOf(it) })
}
