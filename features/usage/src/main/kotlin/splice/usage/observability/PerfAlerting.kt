package splice.usage.observability

import kotlinx.coroutines.CoroutineScope
import splice.core.util.LogSink
import splice.storage.io.PerfWorkBudget
import splice.usage.alerts.AlertDelivery
import splice.usage.alerts.AlertStore
import splice.usage.alerts.PerfWebhookDelivery
import splice.usage.alerts.WebhookClient
import splice.usage.perf.objectives.PerfAlertEngine
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfQueryService

/** Owns alert evaluation and delivery; stop delivery before shared-scope cancellation, then close its HTTP transport. */
internal class PerfAlerting(
    query: PerfQueryService,
    objectives: PerfObjectiveStore,
    alerts: AlertStore,
    log: LogSink,
    scope: CoroutineScope,
) : AutoCloseable {
    private val webhooks = WebhookClient()
    private val delivery = PerfWebhookDelivery(AlertDelivery(alerts, log, scope, webhooks), scope, objectives)
    val engine = PerfAlertEngine(query, objectives, delivery)

    fun evaluate(nowMs: Long) { PerfWorkBudget.release(engine.evaluate(nowMs)) }

    fun stopDelivery(cleanup: PerfCleanup) = cleanup.finish(
        { cleanup.run("alerts") { engine.close() } },
        { cleanup.run("delivery") { delivery.close() } },
    )

    /** The app calls this after stopDelivery and cancellation of the shared delivery/telemetry scope. */
    override fun close() { webhooks.close() }
}
