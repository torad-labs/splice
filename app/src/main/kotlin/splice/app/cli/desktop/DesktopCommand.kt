// NEW: desktop-door (docs/specs/desktop-door.md, decision 4); desktop-full (docs/specs/desktop-full.md). `splice
// desktop`: put Claude Desktop on splice, or take it back off, and say what is so. The daemon holds the door, the key and
// the heads, so every verb but `credential`, `launch`, `acp`, and `wrapper` asks the running daemon (DoorClient) and
// prints its answer: what changed, which model Desktop starts on and why, or what made it refuse.
// desktop-remote-door (docs/specs/door-network.md, decision 6): `on --door <address>` puts Claude (Splice) on another
// machine's door, read as `splice remote add` reads an address and asked before anything here changes.
package splice.app.cli.desktop

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.LifecycleWiring
import splice.app.cli.hook.StreamDevice
import splice.app.cli.hook.StreamTerminal
import splice.app.cli.setup.ManagedPolicyOutcome
import splice.app.cli.share.ShareAddress
import splice.app.desktop.acp.DesktopAcpCommand
import splice.app.desktop.setup.NOT_A_DOOR
import splice.app.desktop.setup.REMOTE_BESIDE_ONLY
import splice.app.desktop.setup.RemoteDoorAsk
import splice.app.desktop.setup.SharedRemoteDoors
import splice.app.seatd.SeatdAdvice
import splice.app.seatd.SeatdChoice
import splice.app.seatd.SeatdConsent
import splice.core.server.RemoteAnswer
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.topology.TopologyStatePaths

internal const val DESKTOP_USAGE =
    "[--json] | on [--model <id>] [--replace-default | --door <address>] [--yes] | off | rotate-key | credential | " +
        "launch <command> [args...] | acp [claude args...] | wrapper [--print | --check | --install | --uninstall]"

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
    internal var hooks: DesktopCommandHooks = DefaultDesktopHooks.create(env, out, stdin, seatd)

    /** How another machine's door is asked before `on --door` changes anything (desktop-remote-door). */
    internal var remoteDoors: RemoteDoorAsk = SharedRemoteDoors()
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
        args == listOf("credential") ->
            DesktopCredential(out, err).run(TopologyStatePaths(env).current().desktopKeyFile)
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
        val replaceDefault = "--replace-default" in args
        val at = args.indexOf("--door")
        val rest = if (at < 0) args else args.filterIndexed { i, _ -> i != at && i != at + 1 }
        val open = rest.filterNot { it == "--yes" || it == "--replace-default" }
        if (!verbs.canOpen(open)) return verbs.run(open)
        // desktop-remote-door: another machine's door is read and asked before anything here changes.
        val remote = if (at < 0) null else remoteDoor(args.getOrNull(at + 1), replaceDefault) ?: return 1
        return when (val gate = resolveCompanion()) {
            is CompanionGate.Stop -> gate.exitCode
            is CompanionGate.Proceed ->
                confirmAndEnable(open, "--yes" in args, gate.allowWithoutSeatd, replaceDefault, remote)
        }
    }

    /** [text] read as another machine's door, as `splice remote add` reads an address, once that machine answers its
     *  door's launch; null, with why said and nothing changed, when it can't be used: none given, beside
     *  --replace-default, an address that names no machine's door, or a machine that does not answer one. */
    private suspend fun remoteDoor(text: String?, replaceDefault: Boolean): String? {
        val door = text?.let { ShareAddress().door(it) }
        val why = when {
            text == null -> "usage: splice desktop $DESKTOP_USAGE"
            replaceDefault -> REMOTE_BESIDE_ONLY
            door == null -> "$text $NOT_A_DOOR"
            else -> (remoteDoors.launch(door) as? RemoteAnswer.Refused)?.let { "${it.why}; nothing was changed" }
        }
        if (why != null) client.refused(why)
        return door.takeIf { why == null }
    }

    /** Setup already asked for companion consent. Never ask a second time. */
    suspend fun enableBasic(): Int = postDesktopOn(emptyList(), allowWithoutSeatd = true, replaceDefault = false)

    private fun resolveCompanion(): CompanionGate {
        if (seatd.ready()) return CompanionGate.Proceed(allowWithoutSeatd = false)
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
        return CompanionGate.Stop(1)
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

    private suspend fun confirmAndEnable(
        open: List<String>,
        skipPrompt: Boolean,
        allowWithoutSeatd: Boolean,
        replaceDefault: Boolean,
        remote: String? = null,
    ): Int {
        if (replaceDefault && !skipPrompt) {
            out.line("splice: $DESKTOP_REASSURANCE")
            out.line("splice: $APP_COSTS")
            if (!stdin.isTerminal()) return client.refused(NO_TERMINAL_TO_ASK)
            if (!confirm.yes(DESKTOP_QUESTION)) {
                out.line("splice: nothing was changed.")
                return 1
            }
        }
        return postDesktopOn(open.drop(1), allowWithoutSeatd, replaceDefault, remote)
    }

    private suspend fun postDesktopOn(
        rest: List<String>,
        allowWithoutSeatd: Boolean,
        replaceDefault: Boolean,
        remote: String? = null,
    ): Int {
        val body = buildOnBody(rest, allowWithoutSeatd, replaceDefault, remote)
        lastError = null
        val reply = client.posted("on", body) ?: return hooks.recoverRefusal(lastError.orEmpty(), out)
        val state = client.parsed(reply) ?: return client.refused(UNREADABLE)
        JsonScalars.str(state, "said")?.let { out.line("splice: $it.") }
        JsonScalars.str(state, "default_from")?.let { out.line("splice: a session starts on $it.") }
        said.acted(state)
        val policyOutcome = hooks.afterEnabled(allowSudo = stdin.isTerminal())
        return if (policyOutcome == ManagedPolicyOutcome.FAILED) 1 else 0
    }

    private fun buildOnBody(
        rest: List<String>,
        allowWithoutSeatd: Boolean,
        replaceDefault: Boolean,
        remote: String?,
    ): String {
        val model = rest.takeIf { it.size == 2 && it.first() == "--model" }?.last()
        return buildJsonObject {
            if (model != null) put("model", model)
            if (allowWithoutSeatd) put("allow_without_seatd", true)
            if (replaceDefault) put("replace_default", true)
            if (remote != null) put("door", remote)
        }.toString()
    }

    private sealed class CompanionGate {
        data class Proceed(val allowWithoutSeatd: Boolean) : CompanionGate()

        data class Stop(val exitCode: Int) : CompanionGate()
    }
}

// Upfront reassurance shown whenever Splice offers Claude Desktop support: default `splice desktop on` configures the
// isolated `Claude (Splice)` gateway app while leaving regular Claude Desktop and its claude.ai sign-in untouched.
internal const val DESKTOP_REASSURANCE: String =
    "`splice desktop on` sets up Claude (Splice) gateway mode: an isolated Claude Desktop app on Splice's gateway " +
        "(with its own launcher in Applications, or `splice launch claude-desktop`) while your regular Claude " +
        "Desktop and claude.ai sign-in stay untouched. Your existing conversations and settings are kept, Splice " +
        "backs up managed settings before installing the Code-tab wrapper and seatd, and `splice desktop off` turns " +
        "it off in one command."

// What replacing regular Claude Desktop (`--replace-default`) costs, said only when explicitly requested.
internal const val APP_COSTS: String =
    "all of your default Claude Desktop will run on splice: Chat and Cowork too, not only the Code tab. " +
        "Your conversations are kept on this computer, not in your claude.ai account. Remote Control and " +
        "Anthropic's cloud environments are not offered, and SSH sessions can't reach splice, which listens on " +
        "this computer only. `splice desktop off` puts it back."

private const val DESKTOP_QUESTION = "Put your default Claude Desktop on splice? [y/N] "

private const val NO_TERMINAL_TO_ASK = "there is no terminal to ask on, so nothing was changed; run " +
    "`splice desktop on --replace-default --yes` to go on"

private const val NO_TERMINAL_FOR_SEATD = "there is no terminal to ask about seatd on, so nothing was changed; run " +
    "`splice desktop on` in a terminal, or `splice setup --update` first"
