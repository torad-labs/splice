// PORT-OF: ControlServer.kt (HeadResolver) @ a77531a — invariants unchanged: head lookup by the
// name a route carries — the three name->head resolutions the control routes share. Widened
// private -> internal: it now serves headAction, authAction, logsJson and launch across HeadRoutes,
// the accounts routes (through AccountHeadAdapter), LaunchRoutes and StatuslineRoute, not just members
// of ControlServer.
//
// control-acts-by-provider (Nov 30, 2026): a name resolves to a provider the gateway serves too (ServedTargets), so
// every act a route offers by key reaches a provider with no head. A head's key keeps its precedence, then a provider's
// key, then a head's command, then the command a person types for a provider (`claude`). The heads list and /launch
// stay the heads' own.
package splice.app.control.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.app.control.ManagedHead
import splice.app.provider.ServedTargets
import splice.core.topology.TopologyMessages
import splice.lifecycle.heads.HeadStatus

internal class HeadResolver(
    private val heads: Map<String, ManagedHead>,
    private val signals: HeadSignals,
    /** The providers the gateway serves, which a name reaches after a head's key; none for a control plane that acts
     *  on heads alone. */
    private val served: ServedTargets = ServedTargets { emptyList() },
) {
    /** The same lookup over the heads alone, for the acts that are a head's only: starting, stopping and restarting
     *  it from the console, where a stop cuts the turns it carries. A provider's runtime stops with the daemon. */
    fun headsOnly(): HeadResolver = HeadResolver(heads, signals)

    // The shim names a head by its wrapper command (argv[0]); the topology keys heads independently
    // (starter: head `openrouter`, command `claude-openrouter`). Accept either name — a map-KEY match (unique)
    // comes first for precedence, then every LABEL (wrapper command) match. Two label matches mean a
    // misconfigured topology sharing one command; callers decide unknown-vs-ambiguous from the size.
    // A served provider's key is a key: it answers where no head's key does, ahead of the commands.
    fun headByName(name: String): List<ManagedHead> {
        val byKey = byKey(name)
        val byLabel = byCommand(name).filter { it !== byKey }
        return listOfNotNull(byKey) + byLabel
    }

    // One head for a by-name /api route, or null after answering the error itself: an exact KEY match
    // wins outright (the dashboard always sends keys, and a key must never be shadowed by another
    // head's colliding command); otherwise wrapper-command matches — none is a 404, and 2+ is a 409
    // naming the colliding heads so a shared-command misconfiguration never reads as a typo.
    suspend fun resolveHeadOrRespond(call: ApplicationCall, name: String): ManagedHead? {
        byKey(name)?.let { return it }
        val byLabel = byCommand(name)
        return when {
            byLabel.size > 1 -> {
                call.respondText(
                    ControlBodies.errorJson(TopologyMessages.ambiguousHeadMessage(name, byLabel.map { it.head.key })),
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                null
            }
            byLabel.isEmpty() -> {
                call.respondText(
                    ControlBodies.errorJson("unknown head"),
                    ContentType.Application.Json,
                    HttpStatusCode.NotFound,
                )
                null
            }
            else -> byLabel.single()
        }
    }

    /** Wire taps are addressed by the route layer even when both routes share the same books. */
    fun wireTarget(name: String): ManagedHead? =
        served().firstOrNull { it.configLayer == name }?.managed ?: headByName(name).firstOrNull()

    /** Whether [managed] is a provider the gateway serves rather than one of the heads. */
    fun isServed(managed: ManagedHead): Boolean = heads[managed.head.key] !== managed

    /** The config layer [managed]'s turns read: a provider's own (`providers.<name>`), else the head's key. */
    fun configLayer(managed: ManagedHead): String =
        served().firstOrNull { it.managed === managed }?.configLayer ?: managed.head.key

    /** The head keyed [name], else the provider the gateway serves under that key. */
    private fun byKey(name: String): ManagedHead? =
        heads[name] ?: served().firstOrNull { it.managed.head.key == name }?.managed

    /** The heads whose command is [name], else the providers the gateway serves that a person reaches by it
     *  (ServedTarget.command): `claude` reaches the provider that forwards Claude Code's login on an install with no
     *  head of that command, as `splice login claude` does, and two such providers are as ambiguous as two heads. */
    private fun byCommand(name: String): List<ManagedHead> =
        heads.values.filter { it.head.label == name }
            .ifEmpty { served().filter { it.command == name }.map { it.managed } }

    // The launchable heads a `/launch/<name>` resolves to, with precedence applied so the launchable
    // filter runs across BOTH key- and label-matched candidates: a launchable KEY match wins outright
    // (fixes the latent case where a bare key match with no launchSpec shadowed a launchable command);
    // otherwise every launchable LABEL match — 0 = unknown, 1 = ready, 2+ = ambiguous (shared command).
    fun launchTargets(name: String): List<ManagedHead> {
        heads[name]?.takeIf { it.launchSpec != null }?.let { return listOf(it) }
        return headByName(name).filter { it.launchSpec != null }
    }

    /** The command a person types to reach [managed], which is what the screens name it by (HeadSignals.shown). */
    fun shown(managed: ManagedHead): String = signals.shown(managed.head)

    /** One head's status as the heads route serves it, with the client pids of its live sessions. */
    fun status(managed: ManagedHead): JsonObject =
        HeadStatus.json(
            managed.head,
            managed.authSurface.authKind,
            managed.authSurface.dialect,
            signals.clientPids()[managed.head.key].orEmpty(),
            shown(managed),
        )

    /** Each head's status. Two readings ride on it that the head's own health does not say: for a local
     *  head whose runtime is silent (V4-417) the endpoint it was asked on as `runtimeNotAnswering`, from
     *  the daemon's held probe; and for a running head whose provider refuses turns until a known instant
     *  (V4-429) that instant in epoch seconds as `quotaResetAtEpochSeconds`, the figure /health carries.
     *  The console reads the first as down and the second as out of quota. A local head the watch holds no
     *  reading for (before its first probe, or after it died) carries `runtimeUnread`, read as checking, never
     *  as ready. A provider reading that names a
     *  window fully used rides apart as `quotaFull` (V4-452): a reading, beside a head that stays ready. A head that
     *  refuses every request before any upstream turn carries `refusing` (2026-11-09 audit), as /health does. */
    fun headStatuses(nowEpochMillis: Long = System.currentTimeMillis()): List<JsonObject> {
        val silent = signals.silentRuntimes()
        val unread = signals.unreadRuntimes()
        val quotaResets = signals.quotaResets(nowEpochMillis)
        val quotaFull = signals.quotaFull()
        val refusing = signals.refusing()
        val pids = signals.clientPids()
        return heads.values.map { managed ->
            val key = managed.head.key
            val marks = listOfNotNull(
                silent[key]?.let { "runtimeNotAnswering" to JsonPrimitive(it) },
                if (key in unread) "runtimeUnread" to JsonPrimitive(true) else null,
                quotaResets[key]?.let { "quotaResetAtEpochSeconds" to JsonPrimitive(it) },
                quotaFull[key]?.let { "quotaFull" to signals.quotaFullJson(it) },
                refusing[key]?.let { "refusing" to signals.refusingJson(it) },
            )
            val status = HeadStatus.json(
                managed.head,
                managed.authSurface.authKind,
                managed.authSurface.dialect,
                pids[key].orEmpty(),
                shown(managed),
            )
            JsonObject(status + marks)
        }
    }
}
