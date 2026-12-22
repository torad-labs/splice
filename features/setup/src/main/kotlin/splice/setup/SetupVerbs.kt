// The commands that put splice on this machine and point its programs at it, as :app's command table calls them.
package splice.setup

import splice.core.util.EnvReader
import splice.setup.beside.SideBySideDesktop
import splice.setup.claude.ClaudeCommand
import splice.setup.desktop.DesktopCommand
import splice.setup.mcp.McpServiceCommand
import splice.setup.wizard.DesktopOfferCommand
import splice.setup.wizard.SeatdInstallCommand
import splice.setup.wizard.SetupCommand
import splice.setup.wizard.SetupPrompts

public class SetupVerbs(private val host: SetupHost, private val env: EnvReader) {
    /** The wizard, or with [update] the checkup of an existing install. */
    public suspend fun setup(update: Boolean): Boolean = SetupCommand(host, env).setup(update)

    public suspend fun desktop(args: List<String>): Int =
        DesktopCommand(env, host.out, host.err, host.daemon).run(args)

    /** Claude Desktop beside the person's own, on splice. */
    public fun launchDesktop(args: List<String>): Int =
        SideBySideDesktop(env, host.out, host.err, host.daemon).launch(args)

    /** The offer to turn Claude Desktop on, or with [showOnly] how to; [quiet] says nothing where no one can answer. */
    public suspend fun offerDesktop(showOnly: Boolean, quiet: Boolean = false): Int =
        DesktopOfferCommand(host, env).run(showOnly, quiet)

    public fun claude(args: List<String>): Int = ClaudeCommand(env, host.out, host.err, host.daemon).run(args)

    public suspend fun mcp(args: List<String>): Int = McpServiceCommand(host.out, host.err, env).run(args)

    /** The runtime every install includes, laid unless the person refused it. */
    public fun requireSeatd(): Int = seatd().requireRuntime()

    public suspend fun offerSeatd(showOnly: Boolean): Int = seatd().run(showOnly)

    private fun seatd() = SeatdInstallCommand(env, SetupPrompts(host.err))
}
