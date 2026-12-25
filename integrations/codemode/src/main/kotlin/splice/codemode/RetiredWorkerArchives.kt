// NEW: before Dec 24, 2026 every daemon kept a link or copy of its whole jar here for the JVM code-mode worker that the
// bundled native host replaced, so the jar of a release long upgraded past stayed on disk.
package splice.codemode

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** The jars earlier releases pinned in [stateDir] for a worker process no release starts any more. */
public class RetiredWorkerArchives(stateDir: Path) {
    private val root = stateDir.resolve("worker-artifacts")

    /** Does nothing once they are gone. A daemon still running from an earlier release does not read its own. */
    @OptIn(ExperimentalPathApi::class)
    public fun remove(): Unit = root.deleteRecursively()
}
