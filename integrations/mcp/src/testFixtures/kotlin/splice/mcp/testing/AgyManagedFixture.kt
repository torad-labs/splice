package splice.mcp.testing

import splice.mcp.harness.AgyMcpManagedState
import splice.storage.config.StatePaths
import java.nio.file.Path

/** Observe the managed names recorded by a real sync, without exposing the writer. */
class AgyManagedFixture(paths: StatePaths) {
    private val managed = AgyMcpManagedState(paths)
    val file: Path get() = managed.file

    fun read(): Set<String> = managed.read()
}
