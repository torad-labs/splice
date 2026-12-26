// NEW: LAYOUT-01 — the launch capability's routes: the /launch exec recipe, the SessionStart resume hook,
// and the Claude head's wrap state (features/launch). V4-320 adds the resume recipe, the read that says
// what `<command> -r <id>` on a head would do.
package splice.app.control.mount

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import splice.app.control.LaunchHeadAdapter
import splice.app.control.ManagedHead
import splice.app.control.api.ControlAudit
import splice.app.control.api.HeadResolver
import splice.client.resume.TranscriptModelRewrite
import splice.client.resume.originals.TranscriptOriginals
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.http.JsonBody
import splice.launch.recipe.DesktopMcpRoute
import splice.launch.recipe.DoorNow
import splice.launch.recipe.LaunchRoutes
import splice.launch.recipe.LaunchService
import splice.launch.resume.ForegroundHookRoute
import splice.launch.resume.ResumeHookRoute
import splice.launch.speed.SpeedHookRoute
import splice.launch.wrap.ClaudeHeadRoutes
import splice.storage.process.LaunchOwners

internal class LaunchMount(
    heads: Map<String, ManagedHead>,
    resolver: HeadResolver,
    launchService: LaunchService?,
    audit: ControlAudit,
    log: LogSink,
    private val guard: ControlGuard,
    sessions: LaunchSessions,
    peerLaunch: LaunchService.PeerLaunch? = null,
    private val topology: Topology? = null,
) {
    private val launchHeads = LaunchHeadAdapter.heads(heads, resolver)
    private val foregroundRoute = ForegroundHookRoute(launchHeads, sessions.activity)
    private val launchAudit = LaunchHeadAdapter.audit(audit)
    private val launchRoutes = LaunchRoutes(
        launchHeads,
        launchService,
        launchAudit,
        JsonBody(),
        proof = sessions.proof(guard),
        peerLaunch = peerLaunch,
    )

    // V4-129 review: the wrap routes act on the SAME wrap the launch route resolves a wrapped
    // `claude` through (LaunchService.wrap), so what /api/claude-head/wrap writes is what /launch
    // reads. A server built without a LaunchService launches nothing, and keeps the default wrap.
    private val claudeHeadRoutes =
        launchService?.let { ClaudeHeadRoutes(launchHeads, wrappedHead = it.wrap, door = DoorNow { it.door }) }
            ?: ClaudeHeadRoutes(launchHeads)

    // V4-169: the SessionStart resume hook's receiving end — session-guarded like the statusline, and
    // reachable only from loopback, because the daemon binds there.
    private val resumeHookRoute = ResumeHookRoute(
        launchHeads,
        log,
        launchService?.transcriptRewriter
            ?: TranscriptModelRewrite(originals = TranscriptOriginals(sessions.statePaths)),
        sessions.activity,
        sessions.starts,
        ResumeHookRoute.RemoteSessionTrees { command -> launchService?.remotes?.ownTree(command) },
        notices = launchService?.launchNotices,
    )

    // gpt-speed: /fast and /ultrafast, caught by the hook a head signed in with ChatGPT carries. A server built without a
    // LaunchService lays down no such hook, and serves no route for one.
    private val speedRoute = launchService?.speeds?.let { SpeedHookRoute(launchHeads, it, log) }

    // Dec 21, 2026: Claude Desktop's launcher asks which servers the MCP hub runs for the session it is starting.
    private val desktopMcp = DesktopMcpRoute(launchService, LaunchOwners(sessions.statePaths.stateDir), log)

    // head-catalog (gw-retire): a retired command is refused before its head is read, saying how to come back.
    private val stateDir = sessions.statePaths.stateDir

    private suspend fun launch(call: ApplicationCall) {
        val name = call.parameters["head"].orEmpty()
        val reason = topology?.offReason(name) ?: LaunchHeadAdapter.retired(name, stateDir)
        if (reason == null) return launchRoutes.launch(call)
        launchRoutes.refuse(call, name, reason, HttpStatusCode.Conflict)
    }

    fun register(route: Route) {
        route.post("/launch/{head}") { guard.guarded(call) { launch(call) } }
        route.post("/hooks/resume/{head}") { guard.guarded(call, Door.SESSION) { resumeHookRoute.resume(call) } }
        route.post("/hooks/foreground/{head}") { guard.guarded(call, Door.SESSION) { foregroundRoute.receive(call) } }
        route.post("/hooks/desktop-mcp") {
            guard.guarded(call, Door.SESSION) { desktopMcp.words(call, call.request.local.localPort) }
        }
        route.post("/hooks/speed/{head}") {
            guard.guarded(call, Door.SESSION) {
                speedRoute?.speed(call) ?: call.respond(HttpStatusCode.NotFound)
            }
        }
        route.get("/api/claude-head") { guard.guarded(call) { claudeHeadRoutes.status(call) } }
        route.post("/api/claude-head/use") { guard.guarded(call) { claudeHeadRoutes.use(call) } }
        route.post("/api/claude-head/wrap") { guard.guarded(call) { claudeHeadRoutes.wrap(call) } }
        route.post("/api/claude-head/unwrap") { guard.guarded(call) { claudeHeadRoutes.unwrap(call) } }
    }
}
