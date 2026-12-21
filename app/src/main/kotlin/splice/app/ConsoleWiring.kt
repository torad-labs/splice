package splice.app

import kotlinx.coroutines.CoroutineScope
import splice.app.sources.mcp.McpSessionsByPid
import splice.core.config.Knob
import splice.core.prompt.SessionAddress
import splice.core.util.LogSink
import splice.sessions.activity.ALL_HEADS
import splice.sessions.activity.ActivityStores
import splice.sessions.activity.EdgesStored
import splice.sessions.activity.LiveEdges
import splice.sessions.activity.NameHolders
import splice.sessions.teams.TEAMS_FILE
import splice.sessions.teams.TeamStore
import splice.storage.ACTIVITY_DIRECTORY
import splice.storage.RetentionDays
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.upstream.memory.JvmHeap
import splice.usage.alerts.ALERTS_FILE
import splice.usage.alerts.AlertDelivery
import splice.usage.alerts.AlertStore
import splice.usage.alerts.WebhookClient
import splice.usage.budgets.BUDGETS_FILE
import splice.usage.budgets.BudgetEnforcement
import splice.usage.budgets.BudgetStore
import splice.usage.budgets.HeadPerfHistory

internal object ConsoleWiring {
    /** V4-130: the daemon's ONE pair of activity stores, under the state dir's activity directory. The edge window and
     *  the edge switch are read live from the config (S9 #13), so a change on Settings reaches the next write; the
     *  store-heads list is read once and stays restart-only. A retention below one day would keep nothing, including
     *  today, so it is read as one. */
    internal fun activityStores(statePaths: StatePaths, config: ConfigService): ActivityStores {
        val knobs = config.getConfig().asMap()
        val days = (knobs[Knob.ACTIVITY_RETENTION_DAYS.key] as? Long ?: Knob.ACTIVITY_RETENTION_DAYS.count())
        val heads = knobs[Knob.ACTIVITY_STORE_HEADS.key] as? String ?: ALL_HEADS
        val edges = knobs[Knob.MESSAGE_EDGES.key] as? Boolean ?: true
        return ActivityStores(
            statePaths.stateDir.resolve(ACTIVITY_DIRECTORY),
            days.coerceAtLeast(1L).toInt(),
            heads,
            messageEdges = edges,
            heap = JvmHeap.budget,
            live = LiveEdges(
                RetentionDays { config.getConfig().activityRetentionDays },
                EdgesStored { config.getConfig().messageEdges },
            ),
        )
    }

    /** V4-131: the daemon's ONE team store, `teams.json` under the state dir. */
    internal fun teamStore(statePaths: StatePaths, log: LogSink = LogSink { }): TeamStore =
        TeamStore(statePaths.stateDir.resolve(TEAMS_FILE), log = log)

    /** V4-133: the daemon's ONE budget store, `budgets.json` under the state dir. */
    internal fun budgetStore(statePaths: StatePaths): BudgetStore =
        BudgetStore(statePaths.stateDir.resolve(BUDGETS_FILE))

    /** V4-133: the daemon's ONE alert-settings store, `alerts.json` under the state dir. */
    internal fun alertStore(statePaths: StatePaths): AlertStore =
        AlertStore(statePaths.stateDir.resolve(ALERTS_FILE))

    /** V4-133 review: the daemon's ONE budget enforcement, over the SAME stores the budget and alert
     *  routes edit, so a PUT is enforced on the next turn with no restart. A `warn` alert is posted
     *  on [scope] (the control plane's own, cancelled at stop); a budgeted head's spend from before
     *  this boot is read from its perf files, archive included. */
    internal fun budgetEnforcement(
        history: HeadPerfHistory,
        budgets: BudgetStore,
        alerts: AlertStore,
        scope: CoroutineScope,
        log: LogSink,
        webhooks: WebhookClient = WebhookClient(),
    ): BudgetEnforcement = BudgetEnforcement(
        budgets,
        AlertDelivery(alerts, log, scope, webhooks),
        history,
        log,
        seed = splice.usage.budgets.BudgetSeedRuntime(scope),
    )

    internal fun sessionAddress(statePaths: StatePaths): SessionAddress =
        ConsoleSessionWiring.sessionAddress(statePaths)

    internal fun nameHolders(statePaths: StatePaths): NameHolders = ConsoleSessionWiring.nameHolders(statePaths)

    internal fun sessionsByPid(statePaths: StatePaths): McpSessionsByPid =
        ConsoleSessionWiring.sessionsByPid(statePaths)
}
