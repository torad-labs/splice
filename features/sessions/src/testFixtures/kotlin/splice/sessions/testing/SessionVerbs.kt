package splice.sessions.testing

import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.sessions.command.peer.PeerLines
import splice.sessions.command.relaunch.SessionsRelaunchCommand
import splice.sessions.registry.ProcessEnvironment
import splice.sessions.registry.SessionSource

/** The session and peer commands as a person runs them, with what each prints. */
public class SessionVerbs {
    /** `splice sessions relaunch` from a shell that is in none of the sessions: its exit code, said into [out]. */
    public fun relaunch(
        env: EnvReader,
        sessions: SessionSource,
        environment: ProcessEnvironment,
        out: TerminalOutput,
    ): Int = SessionsRelaunchCommand(
        env = env,
        out = out,
        sessions = sessions,
        environment = environment,
        ancestors = SessionsRelaunchCommand.Ancestors { emptySet() },
        err = TerminalOutput {},
    ).run()

    /** The lines `splice peer list` prints for the daemon's answer. */
    public fun peerList(answer: JsonObject): List<String> = buildList {
        PeerLines(TerminalOutput { add(it) }).peers(answer)
    }
}
