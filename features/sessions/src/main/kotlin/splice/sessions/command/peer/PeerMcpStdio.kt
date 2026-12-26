package splice.sessions.command.peer

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.LocalDaemon
import splice.daemonclient.command.VerbExit
import splice.sessions.peercontrol.ProcessSeatdCommandRunner
import splice.sessions.peercontrol.SeatdCommandRunner
import splice.sessions.peerhost.FleetCurrentWork
import splice.sessions.peerhost.LivePeerStdioProcesses
import splice.sessions.peerhost.PeerMcpBridge
import splice.sessions.peerhost.PeerMcpPost
import splice.sessions.peerhost.PeerStdioPlace
import splice.sessions.peerhost.PeerStdioProcesses
import splice.sessions.peerhost.StdioMgmtKey
import splice.storage.config.KeyStorePath
import java.nio.file.Path

internal class PeerMcpStdio(
    env: EnvReader,
    errors: TerminalOutput,
    processes: PeerStdioProcesses = LivePeerStdioProcesses(),
    post: PeerMcpPost = PeerMcpPost(ControlPlaneClient::post),
    seatd: SeatdCommandRunner = ProcessSeatdCommandRunner(env),
) {
    private val daemon = LocalDaemon(env, errors)
    private val bridge = PeerMcpBridge(
        processes,
        post,
        PeerStdioPlace(
            settings = KeyStorePath.defaultPath(env).toAbsolutePath().parent,
            controlBase = daemon.url(""),
            mgmtKey = StdioMgmtKey(daemon::key),
            cwd = Path.of(""),
            codexThread = env(CODEX_THREAD_ENV),
        ),
        work = FleetCurrentWork(env, seatd),
    )

    suspend fun run(args: List<String>, out: TerminalOutput): Int? {
        if (args.isNotEmpty()) return null
        System.`in`.bufferedReader(Charsets.UTF_8).use { input ->
            while (true) answer(input.readLine() ?: break)?.let(out::line)
        }
        return VerbExit.DONE
    }

    suspend fun answer(line: String): String? = bridge.answer(line)
}
