// NEW: desktop-door (docs/specs/desktop-door.md, decision 4); desktop-full (docs/specs/desktop-full.md). `splice
// desktop`: put Claude Desktop on splice, or take it back off, and say what is so. The daemon holds the door, the key and
// the heads, so every verb but `credential`, `launch`, `acp`, and `wrapper` asks the running daemon (DoorClient) and
// prints its answer: what changed, which model Desktop starts on and why, or what made it refuse.
package splice.app.cli.desktop

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.LifecycleWiring
import splice.app.cli.hook.StreamDevice
import splice.app.cli.hook.StreamTerminal
import splice.app.cli.setup.ManagedPolicyOutcome
import splice.app.desktop.acp.DesktopAcpCommand
import splice.app.seatd.SeatdAdvice
import splice.app.seatd.SeatdChoice
import splice.app.seatd.SeatdConsent
import splice.core.config.StatePaths
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

internal const val DESKTOP_USAGE =
    "[--json] | on [--model <id>] [--yes] | off | rotate-key | credential | launch <command> [args...] | " +
        "acp [claude args...] | wrapper [--print | --check | --install | --uninstall]"

/** Whether the person said yes to a question asked on the terminal. */
internal fun interface DesktopConfirm {
    fun yes(question: String): Boolean
}

internal class DesktopCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput = TerminalOutput { println(it) },
    private val err: TerminalOutput = TerminalOutput(System.err::println),
    daemon: DaemonUp = DaemonUp(LifecycleWiring::ensureDaemon),
    private val stdin: StreamTerminal = StreamDevice(),
    private val confirm: DesktopConfirm = DesktopConfirm(DefaultDesktopHooks::confirmAnswer),
    private val seatd: SeatdCompanion = SeatdInstaller(env),
) {
    internal var hooks: DesktopCommandHooks = DefaultDesktopHooks.create(env, out, err, stdin, seatd)
    private val said = DesktopSaid(out)
    private var lastError: String? = null
    private val trackingErr = TerminalOutput { line ->
        lastError = line
        err.line(line)
    }
    private val client = DoorClient("desktop", env, trackingErr, daemon)
    private val verbs = DoorVerbs(
        client,
        out,
        said,
        opens = "on",
        plain = setOf("off", "rotate-key"),
        usage = "splice desktop $DESKTOP_USAGE",
    )

    suspend fun run(args: List<String>): Int = when {
        args.firstOrNull() == "acp" -> DesktopAcpCommand(env, err).run(args.drop(1))
        args == listOf("credential") -> DesktopCredential(out, err).run(StatePaths(envReader = env).desktopKeyFile)
        args.firstOrNull() == "launch" -> DesktopLaunch(env, err).run(args.drop(1))
        args.firstOrNull() == "wrapper" -> DesktopWrapper(env, out, err).run(args.drop(1))
        args.firstOrNull() == "on" -> on(args)
        args == listOf("off") -> off(args)
        else -> verbs.run(args)
    }

    private fun off(args: List<String>): Int {
        val code = verbs.run(args)
        if (code == 0) hooks.afterDisabled(allowSudo = stdin.isTerminal())
        return code
    }

    private suspend fun on(args: List<String>): Int {
        val open = args - "--yes"
        if (!verbs.canOpen(open)) return verbs.run(open)
        return when (val gate = resolveCompanion()) {
            is CompanionGate.Stop -> gate.exitCode
            is CompanionGate.Proceed -> confirmAndEnable(open, "--yes" in args, gate.allowWithoutSeatd)
        }
    }

    private fun resolveCompanion(): CompanionGate {
        if (seatd.installed() != null) return CompanionGate.Proceed(allowWithoutSeatd = false)
        if (!acceptCompanion()) return recoverCompanion(failedMessage = null)
        return runCompanionInstall()
    }

    private fun runCompanionInstall(): CompanionGate {
        val result = seatd.install(SeatdAdvice.DESKTOP)
        if (result is SeatdInstaller.Result.Failed) {
            return recoverCompanion(failedMessage = result.message)
        }
        SeatdAdvice.lines(result).forEach(out::line)
        return CompanionGate.Proceed(allowWithoutSeatd = false)
    }

    private fun recoverCompanion(failedMessage: String?): CompanionGate {
        if (!stdin.isTerminal()) return CompanionGate.Stop(client.refused(failedMessage ?: NO_TERMINAL_FOR_SEATD))
        return when (hooks.chooseCompanionRecovery(failedMessage)) {
            0 -> {
                SeatdConsent(env).save(SeatdChoice.OPTED_IN)?.let(err::line)
                runCompanionInstall()
            }
            1 -> CompanionGate.Proceed(allowWithoutSeatd = true)
            else -> stopCompanion(failedMessage)
        }
    }

    private fun stopCompanion(failedMessage: String?): CompanionGate {
        if (failedMessage != null) return CompanionGate.Stop(client.refused(failedMessage))
        out.line(
            "splice desktop: left Desktop unchanged. To install seatd and enable Desktop later, " +
                "run `${SeatdAdvice.DESKTOP}` in a terminal.",
        )
        return CompanionGate.Stop(0)
    }

    /** The Desktop mode confirmation cannot authorize installing another program. */
    private fun acceptCompanion(): Boolean {
        out.line(SeatdAdvice.about)
        out.line(SeatdAdvice.WITHOUT)
        if (!stdin.isTerminal()) return false
        val accepted = confirm.yes("${SeatdAdvice.SEATD_INSTALL_QUESTION} [y/N] ")
        val choice = if (accepted) SeatdChoice.OPTED_IN else SeatdChoice.DECLINED
        SeatdConsent(env).save(choice)?.let(err::line)
        return accepted
    }

    private suspend fun confirmAndEnable(open: List<String>, skipPrompt: Boolean, allowWithoutSeatd: Boolean): Int {
        if (!skipPrompt) {
            out.line("splice: $DESKTOP_REASSURANCE")
            out.line("splice: $APP_COSTS")
            if (!stdin.isTerminal()) return client.refused(NO_TERMINAL_TO_ASK)
            if (!confirm.yes(DESKTOP_QUESTION)) {
                out.line("splice: nothing was changed.")
                return 1
            }
        }
        return postDesktopOn(open.drop(1), allowWithoutSeatd)
    }

    private suspend fun postDesktopOn(rest: List<String>, allowWithoutSeatd: Boolean): Int {
        val model = rest.takeIf { it.size == 2 && it.first() == "--model" }?.last()
        val body = buildJsonObject {
            if (model != null) put("model", model)
            if (allowWithoutSeatd) put("allow_without_seatd", true)
        }.toString()
        lastError = null
        val reply = client.posted("on", body) ?: return hooks.recoverRefusal(lastError.orEmpty(), out)
        val state = client.parsed(reply) ?: return client.refused(UNREADABLE)
        JsonScalars.str(state, "said")?.let { out.line("splice: $it.") }
        JsonScalars.str(state, "default_from")?.let { out.line("splice: a session starts on $it.") }
        said.acted(state)
        val policyOutcome = hooks.afterEnabled(allowSudo = stdin.isTerminal())
        return if (policyOutcome == ManagedPolicyOutcome.FAILED) 1 else 0
    }

    private sealed class CompanionGate {
        data class Proceed(val allowWithoutSeatd: Boolean) : CompanionGate()

        data class Stop(val exitCode: Int) : CompanionGate()
    }
}

// The two ways to run Claude Desktop on Splice, said up front whenever Splice offers to turn on Claude Desktop
// support, the separate app first: a person who is offered `splice desktop on` has to know there is a way that
// leaves their own Claude Desktop alone, and what each of the two changes.
internal const val DESKTOP_REASSURANCE: String =
    "There are two ways to run Claude Desktop on Splice. `splice launch claude-desktop` opens Claude (Splice), a " +
        "separate Claude Desktop on Splice's gateway with its own conversations; your own Claude Desktop and its " +
        "claude.ai sign-in stay exactly as they are. `splice desktop on` puts your own Claude Desktop on the " +
        "gateway instead, and `splice desktop off` puts it back in one command. Either way your existing " +
        "conversations and settings are kept, and Splice backs up managed settings before it installs the " +
        "Code-tab wrapper and seatd."

// What putting Desktop on splice costs, said before it changes anything (desktop-full, outcome 1).
internal const val APP_COSTS: String =
    "all of Claude Desktop will run on splice: Chat and Cowork too, not only the Code tab. " +
        "Your conversations are kept on this computer, not in your claude.ai account. Remote Control and " +
        "Anthropic's cloud environments are not offered, and SSH sessions can't reach splice, which listens on " +
        "this computer only. `splice desktop off` puts it back."

private const val DESKTOP_QUESTION = "Put Claude Desktop on splice? [y/N] "

private const val NO_TERMINAL_TO_ASK = "there is no terminal to ask on, so nothing was changed; run " +
    "`splice desktop on --yes` to go on"

private const val NO_TERMINAL_FOR_SEATD = "there is no terminal to ask about seatd on, so nothing was changed; run " +
    "`splice desktop on` in a terminal, or `splice setup --update` first"
