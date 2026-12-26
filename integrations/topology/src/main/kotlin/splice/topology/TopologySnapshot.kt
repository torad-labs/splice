package splice.topology

import splice.core.topology.Topology
import java.nio.file.Files
import java.nio.file.Path

/**
 * One parsed declaration per file revision, shared by a daemon's readers and writer.
 * Always read the bytes: editors can preserve both length and mtime. A failed read or
 * parse propagates to the caller, never substituting the last good declaration. This is
 * what the file declares; the served topology, without the parts a check refused, and its
 * live-window rules are separate from this on-disk view.
 */
public class TopologySnapshot(
    public val path: Path,
    boot: TopologyLoader.LoadedTopology? = null,
) : TopologyParse {
    private var last = boot

    public fun read(): Topology = invoke(Files.readString(path))

    @Synchronized
    override fun invoke(text: String): Topology {
        val digest = TopologyLoader.sha256Hex(text.toByteArray())
        last?.takeIf { it.digest == digest }?.let { return it.declared }
        val parsed = TopologyLoader.parse(text)
        last = TopologyLoader.LoadedTopology(parsed, digest)
        return parsed
    }
}
