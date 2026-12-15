// NEW: Dec 15, 2026. A jar built on a Mac without -Psplice.allPlatforms=true was installed on a Linux server. It held
// no code-mode host for that machine, install.sh installed it, `splice doctor` showed every check passing, and from the
// next turn every tool call on the ChatGPT provider failed. Whether a build can run code mode here is a fact of the
// build, which the turn path already reads (NativeHostArtifact.availability); the executable hands the doctor that
// same answer, and this file says it: as a doctor row, and alone for an installer that asks a jar before it goes live
// (`splice check-code-mode`).
package splice.diagnostics.doctor.codemode

import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.diagnostics.doctor.CheckStatus
import splice.diagnostics.doctor.DoctorCheck
import splice.topology.TopologyStatePaths
import splice.upstream.codemode.availability.CodeModeAvailability

/** Code mode's host in the build that is running: [availability], the answer a turn gets, and [anotherBuildHolds],
 *  whether a build made for this machine would hold the host this one lacks (false where none exists for it). */
public data class CodeModeHostReading(val availability: CodeModeAvailability, val anotherBuildHolds: Boolean)

/** The running build's reading; null where nothing reads it. */
public fun interface CodeModeHostRead {
    public operator fun invoke(): CodeModeHostReading?
}

/** The exit code that says "this build cannot run the code mode your splice.toml turns on". Distinct from 1 and 2,
 *  which a jar from before this verb answers an unknown verb with, so an installer can tell a refusal from a jar that
 *  cannot say. */
internal const val CODE_MODE_REFUSED_EXIT: Int = 3

private const val CODE_MODE_CHECK = "code mode"
private const val CODE_MODE_FIX =
    "install this machine's release build (the release installer takes it), " +
        "or build the jar with -Psplice.allPlatforms=true"

/** The doctor's row for code mode: none while no provider has it on, since a build with no host then fails nothing. */
internal class DoctorCodeModeCheck(private val read: CodeModeHostRead) {
    fun checks(topology: Topology?): List<DoctorCheck> {
        val providers = topology?.providers.orEmpty().filterValues { it.codeModeEnabled }.keys
        // The build is asked only while a provider has code mode on.
        val reading = providers.takeIf { it.isNotEmpty() }?.let { read() } ?: return emptyList()
        return listOf(row(reading, providers.joinToString(", ")))
    }

    /** The row for a build read as [reading], with code mode [on] for the providers named. */
    private fun row(reading: CodeModeHostReading, on: String): DoctorCheck {
        val absent = reading.availability as? CodeModeAvailability.Unavailable
            ?: return DoctorCheck(CODE_MODE_CHECK, CheckStatus.OK, "this build holds this machine's host ($on)")
        val fails = "Models that run tools only through code mode fail every tool call on $on."
        return if (reading.anotherBuildHolds) {
            DoctorCheck(
                CODE_MODE_CHECK,
                CheckStatus.FAIL,
                "this build cannot run code mode on this machine: ${absent.reason}. $fails",
                CODE_MODE_FIX,
            )
        } else {
            // No build holds a host for this machine (an Intel Mac), so there is nothing to install instead: said,
            // without a fix that does not exist and without turning the report red for good.
            DoctorCheck(
                CODE_MODE_CHECK,
                CheckStatus.WARN,
                "code mode cannot run on this machine, in this or any build: ${absent.reason}. $fails",
            )
        }
    }
}

/** `splice check-code-mode`: the doctor's code-mode row alone, against the person's splice.toml, printed for an
 *  installer that asks the jar it is about to make live. It reads and reports, and writes nothing. */
public class CodeModePreflight(private val read: CodeModeHostRead, private val said: TerminalOutput) {
    /** [CODE_MODE_REFUSED_EXIT] where splice.toml turns code mode on and this build lacks the host a build made for
     *  this machine holds; 0 otherwise, with a line where there is something to know. */
    public fun check(env: EnvReader): Int {
        val row = DoctorCodeModeCheck(read).checks(TopologyStatePaths(env).onDisk()).firstOrNull()
        if (row == null) {
            unused()
            return 0
        }
        return when (row.status) {
            CheckStatus.FAIL -> refused(row)
            CheckStatus.WARN -> {
                said.line("splice: warning: ${row.detail}")
                0
            }
            CheckStatus.OK, CheckStatus.INFO -> 0
        }
    }

    private fun refused(row: DoctorCheck): Int {
        said.line("splice: ${row.detail}")
        said.line("splice:   fix: ${row.fix}")
        said.line(
            "splice:   to install this build as it is, turn code mode off first: " +
                "code_mode = false under [providers.<name>.quirks] in splice.toml",
        )
        return CODE_MODE_REFUSED_EXIT
    }

    /** With code mode on for no provider splice.toml gives (or no splice.toml yet), a build that lacks a host another
     *  build holds still gets a line: the day a provider has code mode on, its tool calls fail on this build. It says
     *  nothing of what splice.toml holds, which an absent or unreadable file leaves unknown. */
    private fun unused() {
        val reading = read()?.takeIf { it.anotherBuildHolds } ?: return
        val absent = reading.availability as? CodeModeAvailability.Unavailable ?: return
        said.line(
            "splice: note: ${absent.reason}. On this build, a provider with code mode on fails every tool call " +
                "of the models that run tools only through it.",
        )
        said.line("splice:   fix: $CODE_MODE_FIX")
    }
}
