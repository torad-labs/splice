// PORT-OF: ControlServer.kt (headAction, logsJson) @ a77531a — invariants unchanged: the two
// by-name head routes that share HeadResolver. logsJson's tail clamp moved OUT to ControlServer's
// shared `tail(call, default)` helper — the value now arrives already clamped.
//
// control-acts-by-provider (Nov 30, 2026): a provider's logs are read by its key as a head's are. Starting, stopping and
// restarting stay a head's: a stop cuts the turns its target carries, and a provider's runtime stops with the daemon.
package splice.app.control.api.fleet

import io.ktor.server.application.ApplicationCall
import splice.app.control.api.ControlAudit
import splice.app.control.api.ControlBodies
import splice.app.control.api.HeadResolver
import splice.lifecycle.heads.HeadAudit
import splice.lifecycle.heads.HeadOperations

internal class HeadRoutes(
    resolver: HeadResolver,
    audit: ControlAudit,
) {
    private val headAudit = HeadAudit { name, action -> audit.headAction(name, action) }
    private val lifecycle: HeadOperations =
        HeadOperations(HeadFeatureAdapter(resolver.headsOnly()), headAudit, ControlBodies.errorJson("unknown action"))
    private val reads: HeadOperations =
        HeadOperations(HeadFeatureAdapter(resolver), headAudit, ControlBodies.errorJson("unknown action"))

    suspend fun headAction(call: ApplicationCall) {
        lifecycle.action(call)
    }

    suspend fun logsJson(call: ApplicationCall, tail: Int) {
        reads.logsJson(call, tail)
    }
}
