// NEW: V4-226 — a code-mode script's deadline is the script's, never the worker JVM's start.
package splice.codemode

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

// No method carries a wall-clock limit: these tests boot real JVMs, and how long a boot takes is how busy the machine
// is (a build box at load 114 ran the methods past a fixed 60 s with none of this code changed). What a hung worker
// would block is bounded by the runtime's own deadlines (the start budget, the advance deadline) and by a probe
// process that has already answered, so a stuck test still ends, with the failure that names what it waited for.
class CodeModeWorkerBootTest {
    private val testClasspath: String = checkNotNull(System.getProperty("codeMode.testClasspath"))

    @Test
    fun `worker archive identity is pinned independently of its filename extension`(@TempDir root: Path) {
        for (name in listOf("worker.JAR", "worker.zip", "worker.archive")) {
            val archive = SwappedWorkerArchive(root, testClasspath, name)
            val pinned = Path.of(referenceWorker.pinClasspath(archive.classpath).substringBefore(File.pathSeparator))
            assertTrue(pinned != archive.jar)
            assertEquals(archive.hash(archive.jar), archive.hash(pinned))
        }
    }
}
