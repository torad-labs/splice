package splice.sessions.peer.helper

import kotlinx.coroutines.CoroutineDispatcher
import splice.core.util.WallClock
import splice.sessions.note.PeerTargets
import splice.sessions.peer.journal.PeerInbox
import java.nio.file.Path

/** Start the real socket helper without exposing its bootstrap protocol to application modules. */
object PeerHelperFixture {
    fun start(
        name: String,
        dir: Path,
        registryDir: Path,
        sockets: PeerSockets,
        anchor: Long? = null,
    ): StartedPeerHelper {
        val setup = HelperSetup(
            name,
            dir.resolve("settings"),
            dir.resolve("state"),
            listOf(registryDir),
            sockets,
            "test",
            anchor,
        )
        return when (val result = PeerHelper(setup, WallClock(System::currentTimeMillis)).start()) {
            is HelperStart.Started -> StartedPeerHelper(result.helper)
            is HelperStart.Failed -> error(result.reason)
            HelperStart.AlreadyRunning -> error("A helper already holds the test peer lock")
            HelperStart.Unregistered -> error("The test peer was never registered")
        }
    }
}

/** A real helper that started, as far as another module's test needs it. */
class StartedPeerHelper internal constructor(private val helper: RunningHelper) {
    val name: String = helper.config.name
    val socket: Path = helper.parts.socket
    val dir: Path = helper.files.dir

    suspend fun serve(inbox: PeerInbox, targets: PeerTargets, io: CoroutineDispatcher, user: String): Unit =
        helper.server(inbox, targets, io, user).serve()

    fun close(): Unit = helper.close()
}
