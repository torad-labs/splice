// NEW: server mode (docs/specs/server-mode.md, F1, F3, F4, F5 and F12): `splice server`, the operator's verbs on a
// team's keys, people, teams, usage and budgets. Every verb is a call on the daemon's control plane with the management
// key, since the daemon holds what the listener answers by: a key minted or revoked here is the listener's on its next
// request.
package splice.server.command

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlCall
import splice.daemonclient.command.VerbExit

public const val SERVER_USAGE: String =
    "key create --person <owner-id> [--name <name> | --device <name>] [--expires <duration>] [--json] | " +
        "key list [--person <owner-id>] [--json] | key revoke <prefix> | key revoke-person <owner-id> | " +
        "person set <owner-id> [--inflight N|default] [--rpm N|default] [--tpm N|default] [--upstream NAME] " +
        "[--team NAME] [--commands a,b|all|default] | team set <team> --commands a,b|default | " +
        "usage rows [--since D | --from T --to T] [--person <owner-id>] [--json] | usage export --now | " +
        "usage report [--by person|team|current-team|day|model|command|device] [--since D | --from T --to T] " +
        "[--format json|csv|md] | budget set --person <owner-id>|--team <name> [--daily-usd N|none] " +
        "[--monthly-usd N|none] [--action block|warn] | budget remove --person <owner-id>|--team <name> | " +
        "budget list [--json] | audit [--tail N] [--json] | backup --now [--json]"

internal const val SERVER_HOSTED_SUBSCRIPTION_WARNING =
    "WARNING: Don't use your subscriptions with a hosted Splice server. If you run Splice server in a data " +
        "center, on AWS, or on any other hosted machine, use API keys, not Claude/ChatGPT/Gemini subscriptions. " +
        "Using subscriptions from data-center servers can get your accounts banned, and we are not responsible " +
        "for what happens to your account."

/** One verb: its exit code for the words after its name, or null when they are no use of it. */
internal fun interface ServerVerb {
    fun run(args: List<String>): Int?
}

/** `splice server <key|person|team|usage|budget> <verb>`. [out] is stdout, [err] stderr, so `--json | jq` never
 *  reads a refusal. */
public class ServerCommand(
    out: TerminalOutput,
    private val err: TerminalOutput,
    env: EnvReader,
) {
    private val ask = ControlAsk(ControlCall(env, err, "server"), out)
    private val keys = ServerKeyVerbs(ask)
    private val people = ServerPersonVerbs(ask)
    private val teams = ServerTeamVerbs(ask)
    private val usage = ServerUsageVerbs(ask)
    private val budgets = ServerBudgetVerbs(ask)
    private val audit = ServerAuditVerbs(ask)
    private val backup = ServerBackupVerbs(ask)

    // Each verb by the two words that name it.
    private val verbs: Map<String, ServerVerb> = mapOf(
        "key create" to ServerVerb(keys::create),
        "key list" to ServerVerb(keys::list),
        "key revoke" to ServerVerb(keys::revoke),
        "key revoke-person" to ServerVerb(keys::revokePerson),
        "person set" to ServerVerb(people::set),
        "team set" to ServerVerb(teams::set),
        "usage rows" to ServerVerb(usage::rows),
        "usage report" to ServerVerb(usage::report),
        "usage export" to ServerVerb(usage::export),
        "budget set" to ServerVerb(budgets::set),
        "budget remove" to ServerVerb(budgets::remove),
        "budget list" to ServerVerb(budgets::list),
    )

    public fun run(args: List<String>): Int {
        val code = when (args.firstOrNull()) {
            "audit" -> audit.list(args.drop(1))
            "backup" -> backup.now(args.drop(1))
            else -> verbs[args.take(2).joinToString(" ")]?.run(args.drop(2))
        }
        if (code == null) {
            err.line("usage: splice server $SERVER_USAGE")
            err.line(SERVER_HOSTED_SUBSCRIPTION_WARNING)
        }
        return code ?: VerbExit.BAD_USAGE
    }
}
