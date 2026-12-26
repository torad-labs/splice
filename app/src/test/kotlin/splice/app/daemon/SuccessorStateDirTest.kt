// The unsupervised successor daemon reads the same management key from the same state directory.
package splice.app.daemon

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.ControlPlane
import splice.app.DaemonEnvironment
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

class SuccessorStateDirTest {
    @Test
    fun `the unsupervised successor reads the same management key from the same state directory`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("chosen-state"))
        val mgmtKey = MgmtKey(paths)
        val before = mgmtKey.get()
        val plane = ControlPlane(
            daemon = DaemonEnvironment(
                statePaths = paths,
                config = ConfigService(paths),
                mgmtKey = mgmtKey,
                log = {},
            ),
            shutdownDaemon = {},
        )
        try {
            val successor = plane.successorStateDir()
            assertEquals(paths.stateDir, successor, "SPLICE_STATE_DIR points at the state directory, not its root")
            assertEquals(before, MgmtKey(StatePaths(baseOverride = successor)).get())
        } finally {
            plane.cancelProbes()
            runBlocking { plane.performance.close() }
        }
    }
}
