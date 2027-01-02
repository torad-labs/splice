// The commands that put splice on this machine and point its programs at it, as :app's command table calls them.
package splice.setup

import splice.core.util.EnvReader
import splice.setup.beside.ChatGptDesktop
import splice.setup.beside.SideBySideDesktop
import splice.setup.claude.ClaudeCommand
import splice.setup.desktop.DesktopCommand
import splice.setup.harness.HarnessCommand
import splice.setup.mcp.McpServiceCommand
import splice.setup.wizard.DesktopOfferCommand
import splice.setup.wizard.SeatdStep
import splice.setup.wizard.SetupCommand
import splice.setup.wizard.SetupPrompts

public class SetupVerbs(private val host: SetupHost, private val env: EnvReader) {
    /** The wizard, or with [update] the checkup of an existing install. */
    public suspend fun setup(update: Boolean): Int {
        val wizard = SetupCommand(host, env)
        return if (wizard.setup(update)) 0 else wizard.failureExit
    }

    public suspend fun desktop(args: List<String>): Int = DesktopCommand(env, host).run(args)

    /** Claude Desktop beside the person's own, on splice. */
    public fun launchDesktop(args: List<String>): Int =
        SideBySideDesktop(env, host.out, host.err, host.daemon).launch(args)

    /** The ChatGPT app beside the person's own, on splice's gateway. */
    public fun launchChatGpt(args: List<String>): Int =
        ChatGptDesktop(env, host.out, host.err, host.daemon).launch(args)

    /** The offer to turn Claude Desktop on, or with [showOnly] how to; [quiet] says nothing where no one can answer. */
    public suspend fun offerDesktop(showOnly: Boolean, quiet: Boolean = false): Int =
        DesktopOfferCommand(host, env).run(showOnly, quiet)

    public fun claude(args: List<String>): Int = ClaudeCommand(env, host.out, host.err, host.recovery).run(args)

    /** `splice harness`: the coding harnesses other than Claude Code that run on the gateway. */
    public fun harness(args: List<String>): Int = HarnessCommand(env, host.out, host.err).run(args)

    public suspend fun mcp(args: List<String>): Int = McpServiceCommand(host.out, host.err, env).run(args)

    /** The installer uses the bundled pin unless the person opted out. */
    public fun installSeatd(): Int {
        val step = SetupPrompts(host.err).seatd(env)
        return if (step.apply(step.answer(SeatdStep.INSTALLER))) 0 else step.failureExit
    }

    public fun offerSeatd() {
        val step = SetupPrompts(host.err).seatd(env)
        step.apply(step.answer(SeatdStep.AFTERCARE))
    }
}
