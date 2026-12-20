package splice.app.cli.peer

import splice.app.cli.AdminSupport
import splice.app.peer.LivePeerStdioProcesses
import splice.app.peer.PeerMcpBridge
import splice.app.peer.PeerMcpPost
import splice.app.peer.PeerStdioPlace
import splice.app.peer.PeerStdioProcesses
import splice.app.peer.StdioMgmtKey
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.MgmtKeyRead
import splice.storage.config.KeyStorePath
import java.nio.file.Path

internal class PeerMcpStdio(
    env: EnvReader,
    processes: PeerStdioProcesses = LivePeerStdioProcesses(),
    post: PeerMcpPost = PeerMcpPost(ControlPlaneClient::post),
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
