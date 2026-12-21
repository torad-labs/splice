package splice.app.cli.peer

import splice.app.cli.AdminSupport
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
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
    processes: PeerStdioProcesses = LivePeerStdioProcesses(),
    post: PeerMcpPost = PeerMcpPost(ControlPlaneClient::post),
    seatd: SeatdCommandRunner = ProcessSeatdCommandRunner(env),
) {
    private val bridge = PeerMcpBridge(
        processes,
        post,
        PeerStdioPlace(
            settings = KeyStorePath.defaultPath(env).toAbsolutePath().parent,
            controlBase = "http://127.0.0.1:${AdminSupport.controlPort(env)}",
            mgmtKey = StdioMgmtKey { (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key },
            cwd = Path.of(""),
            codexThread = env(CODEX_THREAD_ENV),
        ),
        work = FleetCurrentWork(env, seatd),
    )

    suspend fun run(args: List<String>): Int? {
        if (args.isNotEmpty()) return null
        System.`in`.bufferedReader(Charsets.UTF_8).use { input ->
            while (true) answer(input.readLine() ?: break)?.let(::println)
        }
        return PeerExit.DONE
    }

    suspend fun answer(line: String): String? = bridge.answer(line)
}
