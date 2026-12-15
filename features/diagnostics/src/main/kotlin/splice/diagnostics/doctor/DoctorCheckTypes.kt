// NEW: (split from DoctorCommand.kt, which sits at detekt's 14-function file budget) the doctor
// vocabulary — the types every section speaks in, plus the constants more than one section file
// names. CHECK_DAEMON, FIX_RESTART and FIX_LOGS MUST be internal rather than private: `private const
// val` is FILE-private in Kotlin, and after the split their readers live in several files
// (DoctorCommand.kt, DoctorDaemonChecks.kt, DoctorAuth.kt, AccountPools.kt). CHECK_TOPOLOGY has
// exactly one reader and stayed file-private, next to it, in DoctorConfigChecks.kt.
package splice.diagnostics.doctor

import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.DaemonProbe
import splice.daemonclient.gateway.GatewayRead
import splice.diagnostics.doctor.codemode.CodeModeHostRead

/** What only the executable can read, handed to the doctor together (Dec 15, 2026: one holder, because the doctor's
 *  constructor was at its parameter ceiling when code mode's host joined the lane and the tools). Each one defaults to
 *  "nothing reads it", which leaves its rows out. */
public data class ExecutableReads(
    val lane: ClaudeLaneRead = ClaudeLaneRead { _, _ -> null },
    val tools: ToolsRead = ToolsRead { _, _ -> emptyList() },
    val codeModeHost: CodeModeHostRead = CodeModeHostRead { null },
)

internal const val CHECK_DAEMON = "daemon"
internal const val FIX_RESTART = "splice restart"
internal const val FIX_LOGS = "splice logs"

/** [fixId] names a fix the daemon can run itself (POST /api/doctor/fix/{id}); [fix] stays the
 *  sentence an operator reads, and a row whose remedy is theirs alone (edit a shell rc, fix access,
 *  move a foreign file) carries no id. [fixKind] says what [fix] is, set where the remedy is written:
 *  a [FixKind.COMMAND] is one shell line safe to paste as it stands, and anything else is advice, which
 *  is the default, so a remedy nobody marked is never offered to paste. */
internal data class DoctorCheck(
    val name: String,
    val status: CheckStatus,
    val detail: String,
    val fix: String? = null,
    val fixId: DoctorFix? = null,
    val fixKind: FixKind? = fix?.let { FixKind.ADVICE },
    /** Restart drift and supporting counts, shown beside the finding. */
    val notes: DoctorCheckNotes = DoctorCheckNotes(),
)

/** What a check says beside its finding. [pendingRestart]: the declared restart-required value differs
 *  from the running daemon's value. [details]: supporting counts shown separately from the finding. [command]: the
 *  command the finding is about, on a check whose name covers every command (a command's link). [cause]: why a
 *  sign-in check is not ok, by name. A page reads these two; it never matches the finding's sentence. */
internal data class DoctorCheckNotes(
    val pendingRestart: Boolean = false,
    val details: String? = null,
    val command: String? = null,
    val cause: CheckCause? = null,
)

/** Why a command's sign-in check is not ok: `cause` on the wire, absent on every other row. */
internal enum class CheckCause(val wire: String) {
    /** The provider answered the credential splice holds with a refusal. */
    PROVIDER_REFUSED("provider_refused"),

    /** The provider rejected the login the client forwards; only the client can sign in again. */
    LOGIN_REJECTED("login_rejected"),

    /** Nobody has signed this command in. */
    NOT_SIGNED_IN("not_signed_in"),

    /** The variable its key is read from is not set. */
    KEY_NOT_SET("key_not_set"),
}

/** What a check's `fix` is: `fix_kind` on the wire (absent with no fix). */
internal enum class FixKind(val wire: String) {
    /** One shell line, complete and safe to paste: no placeholder, no trailing note. */
    COMMAND("command"),

    /** A sentence about what to change, which a console prints and never offers to copy. */
    ADVICE("advice"),
}

/** V4-220 item 4: the fixes the console may ask the daemon to run, each one the CLI verb it runs.
 *  Only a verb that is safe unattended belongs here — it creates or relinks splice's own files and
 *  refuses rather than replacing anything else. */
public enum class DoctorFix(public val wire: String) {
    /** `splice install --all`: links every head's wrapper and `splice` onto the installed shim. */
    INSTALL_ALL("install_all"),
}

/** Resolved control port + the version the listener there reports (null = nothing answering).
 *  Computed ONCE in doctor() and threaded into both the daemon and auth sections so the port is
 *  resolved a single time and /health is probed a single time (was: twice each). */

/** JW-02 payload shape now lives on DaemonProbe (concentration, 2026-08-19). The CLI
 *  name stays so same-package FQCN and the one test import do not churn. */
internal typealias HealthView = DaemonProbe.HealthView

/** V4-230: [probe] is what /health found, each case its own; a daemon too slow to answer is not a
 *  stopped one. [gateway] is the lineup the daemon serves (GET /api/gateway), read once /health answered; null when
 *  it was not asked (Nov 30, 2026). */
internal data class DaemonSnapshot(
    val port: Int,
    val probe: DaemonProbe.HealthProbe,
    val gateway: GatewayRead? = null,
) {
    val health: HealthView? get() = (probe as? DaemonProbe.HealthProbe.Up)?.view
    val healthVersion: String? get() = health?.version

    /** A daemon holds the port: it answered, or it accepted the probe and was too slow to answer. */
    val running: Boolean get() = probe is DaemonProbe.HealthProbe.Up || probe is DaemonProbe.HealthProbe.Slow

    /** Why the daemon's other reads are not asked, or null when /health answered and they are. */
    val unanswered: String? get() = when (probe) {
        is DaemonProbe.HealthProbe.Up -> null
        DaemonProbe.HealthProbe.Down -> "daemon stopped"
        is DaemonProbe.HealthProbe.Slow -> "daemon slow to answer: /health waited ${probe.waitedMs}ms"
        is DaemonProbe.HealthProbe.Odd -> "the listener on :$port is not splice's daemon: ${probe.detail}"
    }

    /** This snapshot with the lineup [reads] gives, asked only once /health answered. */
    fun withGateway(reads: DaemonReads, env: EnvReader): DaemonSnapshot =
        if (unanswered == null) copy(gateway = reads.gateway(port, env)) else this
}

/** The topology as doctor sees it: not written yet, readable, or broken (with the parse error, and for a
 *  type error the fix boot prints, V4-424). */
internal sealed class DoctorTopology {
    data object Absent : DoctorTopology()
    data class Parsed(val topology: Topology) : DoctorTopology()
    data class Broken(val problem: String, val fix: String? = null) : DoctorTopology()
}
