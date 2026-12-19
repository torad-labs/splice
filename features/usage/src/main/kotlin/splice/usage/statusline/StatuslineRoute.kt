// PORT-OF: ControlServer.kt (statusline) @ a77531a — invariants unchanged: the wire-plumbing half of a
// concern whose rendering half (StatuslineRenderer.kt) was already extracted. The bounded body read is
// StatuslineBodyRead.kt's (LAYOUT-01).
package splice.usage.statusline

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import splice.core.config.UserHome
import splice.core.session.SessionLines
import splice.core.util.JsonScalars
import splice.core.version.ClientVersionTracker
import splice.storage.config.ConfigService
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.perf.HeadPerfSkipSource
import splice.usage.perf.HeadSessionPerfSource

// why: what a session started under a head splice no longer has (renamed or removed) sees as its status line.
private const val UNKNOWN_HEAD_LINE =
    "splice: this session's command is no longer configured; start it again for its status line"

public class StatuslineRoute(
    private val heads: UsageHeadLookup,
    private val config: ConfigService,
    private val clientVersions: ClientVersionTracker = ClientVersionTracker(),
    /** Where each tick's figures are kept for the console's composer: the model, the effort, how full the context is. */
    private val lines: SessionLines = SessionLines(),
) {
    private val renderers = RendererCache()
    private val usageOwner = StatuslineUsageOwner()
    private val json = Json { ignoreUnknownKeys = true }

    public suspend fun statusline(call: ApplicationCall) {
        val key = call.parameters["head"].orEmpty()
        val managed = heads.byName(key).singleOrNull()
        if (managed == null) {
            // A session launched under a command splice no longer has (the Claude head was keyed `claude-splice` until
            // Nov 13, 2026) keeps that name in its status-line command until it is started again: say so, rather than
            // print a name nothing else uses.
            call.respondText(UNKNOWN_HEAD_LINE, ContentType.Text.Plain)
            return
        }
        val stdin = StatuslineBodyRead.readOrRespond(call) ?: return
        // getConfig(KEY), not the global view: everything else here is this head's (label, usage,
        // warn thresholds) and statuslineGitRoots is per-head overridable, so the unkeyed read
        // silently ignored [heads.<key>.overrides].statuslineGitRoots. Found by
        // kt-head-scoped-config-must-be-keyed on its first tree scan (2026-07-26). `key` is
        // non-empty here — the managed == null early return above guarantees it resolved.
        val roots = config.getConfig(key).statuslineGitRoots
        val renderer = renderers.get(managed.key, managed.label, roots, managed.statusline.catalog) {
            StatuslineRenderer(
                managed.label,
                StatuslineGit(roots, home = UserHome.dir()),
                catalog = managed.statusline.catalog,
                clientWindows = managed.statusline.clientWindows,
                accountPool = managed.sinks.accountPool,
                spend = StatuslineSpend(
                    sessionCostOf(managed),
                    // V4-45: the same checked-cast bridge sessionCostOf uses below, and captured the
                    // same way — the SOURCE, never a count, so the cached renderer reads it live.
                    managed.sinks.perf as? HeadPerfSkipSource,
                    managed.anthropicUpstream,
                ),
            )
        }
        val sessionId = sessionId(stdin)
        // V4-274: the usage a post carries is another head's last turn until this head answers the session.
        val unanswered = usageOwner.unanswered(managed.key, sessionId, managed.sinks.perf as? HeadSessionPerfSource)
        val warn = StatuslineWarn(managed.warn.warnPct, managed.warn.warnTokens5h)
        // A held turn shows the session its spinner alone, so its bar says what the turn says; only this session's.
        val held = sessionId?.let { own -> managed.statusline.held?.now()?.filter { it.session == own } }.orEmpty()
        val line = renderer.led(renderer.render(stdin, managed.usage, warn, sessionId, unanswered), held)
        JsonScalars.objectOrNull(json, stdin)?.let {
            val status = StatuslineFacts(managed.statusline.catalog, managed.statusline.clientWindows?.replies)
            lines.record(sessionId, status.read(it, unanswered))
        }
        val warning = clientVersions.statuslineWarning(sessionId)
        call.respondText(warning?.let { "$line · $it" } ?: line, ContentType.Text.Plain)
    }

    /** V4-37: the per-session cost, when this head can price one at all.
     *
     *  `perf` is typed [splice.usage.perf.HeadPerfSource] and the session-aware reader is its SIBLING
     *  interface, so this bridge is a checked cast. A head whose perf source cannot answer per
     *  session — every test double, and any future sink that keeps no session column — renders the
     *  client's own number, exactly as today. The head-level rate override is null here because the
     *  TOML field that populates it is stage two (HeadConfig, V4-36's file). */
    private fun sessionCostOf(managed: UsageHead): SessionCostSource? =
        (managed.sinks.perf as? HeadSessionPerfSource)?.let { perf -> SessionCost(perf, managed.statusline.catalog) }

    // A statusline payload splice did not author and cannot answer to: a missing session id is the
    // absence of an OPTIONAL field, not a failure, and the render path has no sink — it degrades to
    // the no-session view.
    // A missing optional session id is absence, not a failure.
    private fun sessionId(stdin: String): String? =
        JsonScalars.objectOrNull(json, stdin)?.let { JsonScalars.str(it, "session_id") }
}
