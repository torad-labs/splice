package splice.sessions.peer.helper

import splice.core.util.WallClock
import java.nio.file.Path

/** Start the real socket helper without exposing its bootstrap protocol to application modules. */
object PeerHelperFixture {
    fun start(
        name: String,
        dir: Path,
        registryDir: Path,
        sockets: PeerSockets,
        anchor: Long? = null,
    ): RunningHelper {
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
            is HelperStart.Started -> result.helper
            is HelperStart.Failed -> error(result.reason)
            HelperStart.AlreadyRunning -> error("A helper already holds the test peer lock")
            HelperStart.Unregistered -> error("The test peer was never registered")
        }
    }
}
