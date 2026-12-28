// NEW: agy <-> Claude Desktop readiness check for `splice setup`, `splice setup --update`, and `splice desktop on`.
// Verifies seatd, managed processWrapper + merge policy, Gemini shim, and best-effort non-hanging agy auth status.
package splice.setup.wizard

import splice.client.ManagedSettings
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonRestart
import splice.launch.install.GeminiShim
import splice.launch.install.GeminiShimLaid
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.terminal.Choice
import splice.terminal.ChoicePrompt
import java.nio.file.Files
import java.nio.file.Path

/** Summary of agy <-> Claude Desktop readiness checks. */
internal data class AgyCheckReport(
    val agyBinary: Path?,
    val seatdReady: Boolean = false,
    val managedPolicyReady: Boolean = false,
    val geminiShimReady: Boolean = false,
    val authStatus: AgyAuthStatus = AgyAuthStatus.UNKNOWN,
    val loginRan: Boolean = false,
) {
    val openCount: Int
        get() = if (agyBinary == null) {
            0
        } else {
            listOf(
                !seatdReady,
                !managedPolicyReady,
                !geminiShimReady,
                authStatus == AgyAuthStatus.SIGNED_OUT && !loginRan,
            ).count { it }
        }
}

internal class SetupAgyCheck(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val recovery: ChoicePrompt,
    private val seatd: SeatdCompanion = SeatdInstaller(env),
    private val managed: ManagedSettings = ManagedSettings(),
    private val restart: DaemonRestart,
    private val probes: AgyProbes = AgyProbes(),
) {
    /** Detects `agy` on PATH (or uses [knownAgy]) and verifies all four Desktop readiness items. */
    suspend fun check(knownAgy: Path? = findAgy()): AgyCheckReport {
        val agy = knownAgy ?: return AgyCheckReport(agyBinary = null)
        if (SetupManagedPolicy(env, out, recovery, managed).native()) {
            out.line("Native Code sessions do not run Antigravity. Use code_launcher = \"managed\" for Gemini.")
            return AgyCheckReport(agyBinary = null)
        }
        out.line("Checking agy readiness for Claude Desktop ($agy):")
        val seatdReady = checkSeatd()
        val policyReady = checkManagedPolicy()
        val shimReady = checkGeminiShim()
        val auth = Cancellables.runCatchingCancellable { probes.auth(agy) }
            .onFailure { out.line("  ! agy sign-in probe failed (${SafeFailureText.render(it)})") }
            .getOrDefault(AgyAuthStatus.UNKNOWN)
        val loginRan = handleAuth(agy, auth)
        return AgyCheckReport(agy, seatdReady, policyReady, shimReady, auth, loginRan)
    }

    internal fun findAgy(): Path? = env("PATH").orEmpty()
        .split(':')
        .filter { it.isNotBlank() }
        .map { Path.of(it, AGY_EXECUTABLE) }
        .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

    private fun checkSeatd(): Boolean {
        val ok = seatd.ready()
        out.line(
            if (ok) {
                "  ok: seatd is installed"
            } else {
                "  ! seatd is not installed (run `splice setup --update`)"
            },
        )
        return ok
    }

    private fun checkManagedPolicy(): Boolean {
        val ok = SetupManagedPolicy(env, out, recovery, managed).isCurrent()
        out.line(
            if (ok) {
                "  ok: managed processWrapper and parentSettingsBehavior \"merge\" are set"
            } else {
                "  ! managed settings missing processWrapper or merge policy (run `splice desktop wrapper --install`)"
            },
        )
        return ok
    }

    private fun checkGeminiShim(): Boolean {
        val shim = GeminiShim(env)
        val ok = when (val laid = shim.lay()) {
            GeminiShimLaid.Current -> true
            is GeminiShimLaid.Written -> {
                out.line("  ok: laid Gemini shim at ${laid.path}")
                return true
            }
            is GeminiShimLaid.Failed -> {
                out.line("  ! Gemini shim could not be laid (${laid.why})")
                return false
            }
        }
        out.line("  ok: Gemini shim is laid at ${shim.path()}")
        return ok
    }

    private fun handleAuth(agy: Path, status: AgyAuthStatus): Boolean = when (status) {
        AgyAuthStatus.SIGNED_IN -> {
            out.line("  ok: agy is signed in")
            false
        }
        AgyAuthStatus.UNKNOWN -> {
            out.line("  ! agy sign-in could not be checked now (run `agy acp --login` if Gemini models do not appear)")
            false
        }
        AgyAuthStatus.SIGNED_OUT -> offerLogin(agy)
    }

    private fun offerLogin(agy: Path): Boolean {
        val picked = recovery.choose(
            "  ! agy is not signed in yet:",
            listOf(
                Choice("Run 'agy acp --login' now & restart daemon"),
                Choice("Skip for later"),
            ),
            defaultIndex = 0,
        )
        if (picked != 0) {
            out.line("  Run `agy acp --login` and `splice restart` later to activate Gemini models.")
            return false
        }
        val loggedIn = probes.login(agy)
        if (!loggedIn) {
            out.line("  `agy acp --login` did not complete; run it later followed by `splice restart`.")
            return false
        }
        val restarted = restart()
        if (!restarted) {
            out.line("  agy signed in, but daemon restart failed; run `splice restart`.")
        } else {
            out.line("  ok: agy signed in and daemon restarted")
        }
        return true
    }
}

private const val AGY_EXECUTABLE = "agy"
