// NEW: LAYOUT-01 — the sessions capability's routes: the Claude Code session registry, its history, edges and
// transcripts (features/sessions). V4-444: the team and project routes moved to TeamsMount and ProjectsMount.
package splice.app.control.mount

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.withContext
import splice.app.control.ManagedHead
import splice.app.control.ProcessReads
import splice.app.control.RelaunchCommands
import splice.app.control.SessionMountPorts
import splice.app.control.mount.fallback.SessionFallbackRoute
import splice.app.mods.ui.ModSessionRows
import splice.core.session.transcript.SessionTranscriptViewEnabled
import splice.head.live.LiveRepliesSource
import splice.head.live.LiveRoute
import splice.launch.recipe.LaunchService
import splice.launch.wrap.WrappedClaudeLaunch
import splice.sessions.end.SessionEnd
import splice.sessions.http.KeptActivity
import splice.sessions.http.SessionHistoryRoute
import splice.sessions.http.SessionRepoNameOf
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.moves.MovingSessionModel
import splice.sessions.http.moves.SessionContinue
import splice.sessions.note.PeerNoteSocket
import splice.sessions.note.SessionNoteRoute
import splice.sessions.registry.SessionSource
import splice.storage.config.ConfigService
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter

private const val KEPT_EDGES_PATH = "/api/kept/edges"
private const val KEPT_LABELS_PATH = "/api/kept/labels"

/** Every route here is registered only when a session registry is wired, as /api/sessions always was. The team and
 *  project routes over the same registry are [TeamsMount] and [ProjectsMount]. */
internal class SessionsMount(
    sessions: SessionSource?,
    private val wiring: SessionsWiring,
    heads: Map<String, ManagedHead>,
    config: ConfigService,
    private val guard: ControlGuard,
    private val ports: SessionMountPorts,
    /** Where the wrapped `claude` is, which a session started through it is relaunched on. */
    launch: LaunchService?,
) {
    private val fileIo = ProcessDispatchers().io()
    private val changes = RetainedChanges(fileIo)
    private val historyRoutes = sessions?.let { registry ->
        val routes = checkNotNull(wiring.routes)
        SessionHistoryRoute(
            registry,
            wiring.historyIndex,
            wiring.historyRoots,
            routes.historyRows,
            SessionTranscriptViewEnabled { config.getConfig().transcriptView },
            SessionRepoNameOf { record -> routes.repoOf(record)?.root },
        )
    }

    /** Continue on: the session ended where it runs and resumed on another command (SessionContinue). */
    private val continueOn = SessionContinue(
        drive = wiring.drive,
        commands = HeadStartCommands(heads),
        handover = RegistryHandover(sessions, ProcessWaiter()),
        // the listing Sessions draws, so a session Claude Code forgot on a clean exit still moves from its Ended card
        registry = wiring.listed,
        home = wiring.home,
        ledger = wiring.moveLedger,
        // what a relaunch starts a session on: the command it was started with, and the model its row reports
        relaunches = RelaunchCommands(
            heads,
            launch?.wrap?.let(::WrappedClaudeLaunch),
            ProcessReads { ports.processes?.current() },
            config.statePaths.stateDir,
            MovingSessionModel { record -> wiring.routes?.modelOf(record) },
        ),
    )

    /** End: the session closed where it runs, armed by what it would lose (SessionEnd). */
    private val ends = SessionEnd(wiring.drive, RegistryHandover(sessions, ProcessWaiter()), sessions)

    /** V4-444: the console's note to one live session, written to its inbox socket. */
    private val noteRoute = sessions?.let { SessionNoteRoute(it, PeerNoteSocket(fileIo)) }

    /** Nov 13, 2026: the model a session falls back to while the one it asks for is held on every login. */
    private val fallbackRoute = sessions?.let { SessionFallbackRoute(it, heads, ports) }

    /** reply-stream: one session's reply as it streams to Claude Code, read off the hub the daemon wires after boot. */
    private val liveRoute = LiveRoute(LiveRepliesSource { ports.turns.replies })

    fun register(route: Route) {
        wiring.routes?.let { sessionRoutes(route, it) }
        // reply-stream: beside the transcript, but registered with or without a session registry: it reads only what
        // the heads stream. GET alone, so nothing can be sent to a session through it.
        route.get("/api/sessions/{id}/live") {
            guard.guarded(call) { liveRoute.follow(call, call.parameters["id"].orEmpty()) }
        }
    }

    /** v0.4.0 /api/sessions and V4-130's three session reads beside it. */
    private fun sessionRoutes(route: Route, routes: SessionsRoutes) {
        route.get("/api/sessions") { guard.guarded(call) { list(call, routes) } }
        historyRoutes?.let { history ->
            route.get("/api/sessions/history") {
                guard.guarded(call) {
                    val query = call.request.queryParameters
                    withContext(fileIo) {
                        history.page(query["query"], query["cursor"], query["limit"]?.toIntOrNull())
                    }.send(call)
                }
            }
        }
        route.get(KEPT_EDGES_PATH) {
            guard.guarded(call) {
                changes.read(call, KEPT_EDGES_PATH) { routes.edgeRoutes.kept(KeptActivity.EDGES) }
            }
        }
        route.delete(KEPT_EDGES_PATH) {
            guard.guarded(call) {
                changes.change(call, KEPT_EDGES_PATH) { routes.edgeRoutes.deleteKept(KeptActivity.EDGES) }
            }
        }
        route.get(KEPT_LABELS_PATH) {
            guard.guarded(call) {
                changes.read(call, KEPT_LABELS_PATH) { routes.edgeRoutes.kept(KeptActivity.LABELS) }
            }
        }
        route.delete(KEPT_LABELS_PATH) {
            guard.guarded(call) {
                changes.change(call, KEPT_LABELS_PATH) { routes.edgeRoutes.deleteKept(KeptActivity.LABELS) }
            }
        }
        noteRoute?.let { notes ->
            route.post("/api/sessions/{id}/message") {
                guard.guarded(call) { notes.post(call.parameters["id"].orEmpty(), call.receiveText()).send(call) }
            }
        }
        fallbackRoute?.let { fallbacks -> fallbackRoutes(route, fallbacks) }
        driveRoutes(route)
        route.get("/api/sessions/{id}/transcript") {
            guard.guarded(call) {
                val id = call.parameters["id"].orEmpty()
                val query = call.request.queryParameters
                withContext(fileIo) {
                    routes.transcript(id, query["cursor"], query["limit"]?.toIntOrNull(), query["before"])
                }.send(call)
            }
        }
    }

    private suspend fun list(call: ApplicationCall, routes: SessionsRoutes) {
        val query = call.request.queryParameters
        if (query["kind"] == "all") {
            withContext(fileIo) { ModSessionRows(ports).answer(call, guard.managementOwner(call)) }
        } else {
            ControlReplies.respond(call, withContext(fileIo) { routes.sessionsJson(query["gone"]) })
        }
    }

    private fun fallbackRoutes(route: Route, fallbacks: SessionFallbackRoute) {
        route.get("/api/sessions/fallbacks") { guard.guarded(call) { fallbacks.list().send(call) } }
        route.put("/api/sessions/{id}/fallback") {
            guard.guarded(call) {
                val body = call.receiveText()
                withContext(fileIo) { fallbacks.set(call.parameters["id"].orEmpty(), body) }.send(call)
            }
        }
        route.delete("/api/sessions/{id}/fallback") {
            guard.guarded(call) { withContext(fileIo) { fallbacks.clear(call.parameters["id"].orEmpty()) }.send(call) }
        }
    }

    // Driving one session from the console: write to it, answer what it waits on, stop its turn, read its prompt.
    // Only a session splice can reach has a pane to act in; any other is refused in words (SessionDrive).
    private fun driveRoutes(route: Route) {
        val drive = wiring.drive
        route.post("/api/sessions/{id}/say") {
            guard.guarded(call) { drive.sayJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call) }
        }
        route.post("/api/sessions/{id}/answer") {
            guard.guarded(call) { drive.answerJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call) }
        }
        route.post("/api/sessions/{id}/stop") {
            guard.guarded(call) { drive.stop(call.parameters["id"].orEmpty()).send(call) }
        }
        route.get("/api/sessions/{id}/screen") {
            guard.guarded(call) { drive.screen(call.parameters["id"].orEmpty()).send(call) }
        }
        route.post("/api/sessions/{id}/end") {
            guard.guarded(call) { ends.endJson(call.parameters["id"].orEmpty(), call.receiveText()).send(call) }
        }
        route.post("/api/sessions/{id}/continue") {
            // a move waits on tmux and on the old client's exit, and closes a terminal that did not come back: blocking
            guard.guarded(call) {
                val session = call.parameters["id"].orEmpty()
                val body = call.receiveText()
                withContext(fileIo) { continueOn.moveJson(session, body) }.send(call)
            }
        }
        route.post("/api/sessions/{id}/relaunch") {
            // key rotation: the session launched anew on the command and model it runs on, waited on as a move is
            guard.guarded(call) {
                val session = call.parameters["id"].orEmpty()
                val owner = call.request.queryParameters["owner"]
                withContext(fileIo) { continueOn.relaunch(session, owner) }.send(call)
            }
        }
    }
}
