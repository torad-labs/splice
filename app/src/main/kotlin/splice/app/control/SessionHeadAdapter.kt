// NEW: LAYOUT-01 — control-owned adapters from ManagedHead into the narrow sessions query contract.
package splice.app.control

import splice.core.config.UserHome
import splice.core.session.transcript.SessionHistoryRoot
import splice.sessions.http.teams.TeamGatewayBooks
import splice.sessions.projects.SessionAccountPlans
import splice.sessions.projects.SessionHead
import splice.sessions.projects.SessionPerfRow
import splice.sessions.projects.SessionPerfSource
import splice.sessions.projects.SessionPerfWindow
import splice.storage.retired.RetiredHeads
import splice.usage.AccountPlanLookup
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.PerfRowsWindow
import splice.usage.perf.ProjectedPerfRowsSource
import java.nio.file.Path

internal object SessionHeadAdapter {
    fun adapt(heads: Map<String, ManagedHead>): Map<String, SessionHead> =
        heads.mapValues { (_, head) -> adapt(head) }

    /** The door opens after the mounts are built. Use one snapshot for both the rows and Usage's billing decision. */
    fun gateway(ports: ObservationPorts): TeamGatewayBooks {
        val served = UsageHeadAdapter.consoleBooks(ports)
        return TeamGatewayBooks { sessions ->
            val books = served()
            if (books.isEmpty()) return@TeamGatewayBooks emptyMap()
            val paths = checkNotNull(ports.turnStatistics)
            val snapshot = GatewayBooksSource { books }
            val lookup = UsageHeadAdapter.lookup(snapshot, RetiredHeads(paths.stateDir), paths)
            UsageHeadAdapter.providers(snapshot).all().associate { provider ->
                val plans = AccountPlanLookup(lookup.billing(provider.key), provider.sinks.accountPool) {
                    provider.usage.snapshot().quota?.plan
                }
                provider.key to SessionHead(
                    perfRows = provider.sinks.perfRows?.let { rows(it, sessions) },
                    catalog = provider.statusline.catalog,
                    plans = SessionAccountPlans(plans::covers),
                )
            }
        }
    }

    /** Native, configured and retired transcript roots, kept in their existing discovery order. */
    fun historyRoots(heads: Map<String, SessionHead>, stateDir: Path): List<SessionHistoryRoot> =
        listOf(SessionHistoryRoot(null, UserHome.claudeDir())) +
            heads.mapNotNull { (head, source) -> source.transcriptRoot?.let { SessionHistoryRoot(head, it) } } +
            // A removed command's sessions stay readable: its config directory is on the retired record.
            RetiredHeads(stateDir).all().mapNotNull { retired ->
                retired.configDir?.let { SessionHistoryRoot(retired.key, Path.of(it)) }
            }

    private fun adapt(head: ManagedHead): SessionHead = SessionHead(
        transcriptRoot = head.launchSpec?.trees?.own,
        perfRows = head.sources.perfRows?.let { rows(it) },
        catalog = head.statusline.catalog,
        plans = SessionAccountPlans { head.authSurface.plans(it) },
    )

    /** The compact window already has every billing counter. Only materialize the team's rows across providers. */
    private fun rows(source: PerfRowsSource, sessions: Set<String>? = null) = SessionPerfSource { since ->
        if (source is ProjectedPerfRowsSource) {
            source.projected(since) { adapt(it.window, sessions) }
        } else {
            adapt(source.window(since), sessions)
        }
    }

    private fun adapt(window: PerfRowsWindow, sessions: Set<String>?) = SessionPerfWindow(
        rows = window.rows.mapNotNull { row ->
            val id = row.transcript.sessionId ?: row.facts.session ?: return@mapNotNull null
            if (sessions != null && id !in sessions) return@mapNotNull null
            SessionPerfRow(
                ts = row.ts,
                outcome = row.outcome,
                fields = row.fields,
                model = row.facts.model,
                session = id,
                account = row.facts.account,
            )
        },
        oldestHeldTs = window.oldestHeldTs ?: window.rows.minOfOrNull { it.ts },
    )
}
