// NEW: custom-provider (issue #680, cp-diagnostics). `splice doctor` names each provider whose key a command supplies, in
// its accounts section: signed in (until when), not signed in, or failed in the credential command's own words, with
// how to sign in; and under it, what `splice claude` says of that provider's heads: whether they are in /model and the
// last error the provider answered. It reads the daemon's own `splice claude` state (GET /api/claude), so both commands
// say the same thing.
package splice.diagnostics.doctor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.auth.COMMAND_STATE_FAILED
import splice.core.auth.COMMAND_STATE_HELD
import splice.core.auth.COMMAND_STATE_NONE
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars

/** The `providers` of `splice claude --json`, as the daemon answers them. */
internal class ClaudeStateRead {
    fun providers(body: String): DaemonRead<List<JsonObject>> =
        Cancellables.runCatchingCancellable { Json.parseToJsonElement(body).jsonObject.getValue("providers").jsonArray }
            .fold(
                onSuccess = { rows -> DaemonRead.Answered(rows.filterIsInstance<JsonObject>()) },
                onFailure = { failure ->
                    HandledFailures.record("doctor_command_providers.parse_claude_state", failure)
                    DaemonRead.Unreadable
                },
            )
}

internal class DoctorCommandProviders {
    private val lines = HeadLines()

    /** One check per provider on command auth in [topology], from what the daemon said of its [heads]; none without
     *  any. A daemon that was not asked ([unanswered] says why) or gave no answer proves nothing of a sign-in. */
    fun checks(
        topology: Topology?,
        heads: DaemonRead<List<JsonObject>>?,
        unanswered: String?,
    ): List<DoctorCheck> {
        val providers = topology?.providers.orEmpty().filterValues { it.auth.isCommand }.keys
        val missed = unanswered ?: heads?.missed(CLAUDE_ROUTE)
        if (missed != null) {
            return providers.map {
                DoctorCheck("provider:$it", CheckStatus.INFO, "$it: sign-in not read ($missed)")
            }
        }
        val rows = (heads as? DaemonRead.Answered)?.value.orEmpty()
        return providers.flatMap { provider ->
            val own = rows.filter { JsonScalars.str(it, "provider") == provider }
            val head = topology?.heads?.entries?.firstOrNull { it.value.provider == provider }?.key ?: provider
            check(provider, head, own)
        }
    }

    private fun check(provider: String, head: String, own: List<JsonObject>): List<DoctorCheck> {
        val name = "provider:$provider"
        val credential = own.firstNotNullOfOrNull { it["credential"] as? JsonObject }
        val signIn = when (JsonScalars.str(credential, "state")) {
            COMMAND_STATE_HELD -> {
                val until = JsonScalars.str(credential, "expires_at")
                DoctorCheck(name, CheckStatus.OK, "$provider: ${lines.signedIn(until)}")
            }
            COMMAND_STATE_NONE ->
                DoctorCheck(name, CheckStatus.INFO, "$provider: credential command has not run yet")
            COMMAND_STATE_FAILED -> DoctorCheck(
                name,
                CheckStatus.FAIL,
                "$provider: ${JsonScalars.str(credential, "error").orEmpty()}",
                "run splice login $head, or /login in a claude session",
            )
            else -> DoctorCheck(
                name,
                CheckStatus.INFO,
                "$provider: the running daemon says nothing of its sign-in; it may have started without this provider",
                FIX_RESTART,
                fixKind = FixKind.COMMAND,
            )
        }
        return listOf(signIn) + own.flatMap(::underLines).map { DoctorCheck(name, CheckStatus.INFO, it.trim()) }
    }

    /** What `splice claude` says of one head of the provider, in short. */
    private fun underLines(head: JsonObject): List<String> = listOfNotNull(
        "  ${lines.inModel(head)}",
        lines.lastError(head)?.let { "  $it" },
    )
}
