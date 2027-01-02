// The verbs that name, start, read and message this machine's sessions, as the command line runs them.
package splice.sessions.command

import splice.accounts.command.DaemonAvailabilitySource
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.sessions.command.hook.StreamDevice
import splice.sessions.command.launch.DefaultLaunchDependencies
import splice.sessions.command.launch.DesktopApps
import splice.sessions.command.launch.LaunchCommand
import splice.sessions.command.peer.PeerCommand
import splice.sessions.command.peer.PeerStdin
import splice.sessions.command.relaunch.SessionsRelaunchCommand
import splice.sessions.command.seat.ControlPlanePeerBridge
import splice.sessions.command.seat.DefaultSeatdLocator
import splice.sessions.command.seat.SeatdCli
import splice.sessions.command.seat.SessionCommand

/** Each verb over the words after its name, and its exit code. [out] is stdout, [err] stderr, so `--json | jq` never
 *  reads a refusal. */
public class SessionVerbs(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
) {
    /** `splice peer <verb>`. */
    public suspend fun peer(args: List<String>): Int =
        PeerCommand(out, err, env, PeerStdin { System.`in`.readBytes().decodeToString() }, StreamDevice()).run(args)

    /** `splice launch <claude|claude-desktop|chatgpt-desktop>`; [desktop] opens the desktop apps. */
    public fun launch(args: List<String>, desktop: DesktopApps): Int =
        LaunchCommand(out, err, desktop, DefaultLaunchDependencies.create(env, err)).run(args)

    /** `splice session <list|read|screen|stop|resume>`. */
    public fun session(args: List<String>): Int = SessionCommand(
        out,
        err,
        SeatdCli(DefaultSeatdLocator(env)),
        ControlPlanePeerBridge(env, err),
        DaemonAvailabilitySource(env, err),
    ).run(args)

    /** `splice sessions relaunch`. */
    public fun relaunch(whenIdle: Boolean = false): Int = SessionsRelaunchCommand(env, out, err).run(whenIdle)
}
