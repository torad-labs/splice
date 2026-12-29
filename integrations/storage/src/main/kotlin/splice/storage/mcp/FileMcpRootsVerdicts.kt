// NEW: v0.4.0 FEATURES.md §8 (8c) — which launch tuples asked their client for roots, remembered across restarts.
// A hosted server that asks depends on its client's roots, which one shared copy cannot have; the planner refuses its
// tuple from then on. Held only in memory, the first session after every restart would wake the server shared, see it
// ask, and lose it mid-work, so the verdict is kept on disk. Each tuple is kept as a SHA-256 digest: an env value is
// often a key, and the file never holds one.
package splice.storage.mcp

import splice.core.mcp.McpRootsVerdicts
import splice.core.mcp.McpServerSpec
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** The tuples seen asking for roots; [file] null keeps them in memory only (tests, a host with no state dir). */
public class FileMcpRootsVerdicts(private val file: Path? = null, private val log: LogSink = LogSink { }) :
    McpRootsVerdicts {
    private val digests: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { addAll(read()) }

    override fun asked(spec: McpServerSpec): Boolean = spec.tupleDigest() in digests

    override fun record(spec: McpServerSpec) {
        if (digests.add(spec.tupleDigest())) write()
    }

    private fun read(): Set<String> {
        val path = file?.takeIf { Files.exists(it) } ?: return emptySet()
        return try {
            lines(path)
        } catch (e: IOException) {
            log("splice: could not read the MCP roots verdicts (${SafeFailureText.render(e)}); probing servers again\n")
            emptySet()
        }
    }

    private fun lines(path: Path): Set<String> =
        Files.readAllLines(path).map(String::trim).filter(String::isNotEmpty).toSet()

    /** Adds this holder's verdicts to the file's: a retiring daemon and the one after it share the file. */
    private fun write() {
        val path = file ?: return
        try {
            Files.createDirectories(path.parent)
            TopologyFileLock.held(path) {
                if (!Files.notExists(path)) digests.addAll(lines(path))
                SecureFile.writeAtomic0600(path, digests.sorted().joinToString("\n", postfix = "\n"))
            }
        } catch (e: IOException) {
            log("splice: could not keep the MCP roots verdicts (${SafeFailureText.render(e)}); restarts probe again\n")
        }
    }
}
