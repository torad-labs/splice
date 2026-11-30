package splice.control.mcp.hub.records

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** An executable inode remains stable when its installed pathname is atomically replaced or marked deleted. */
internal class HubExecutableIdentity {
    fun of(path: Path): String? = try {
        Files.readAttributes(path, "unix:dev,ino").let { attributes ->
            val device = attributes["dev"]
            val inode = attributes["ino"]
            if (device == null || inode == null) null else "$device:$inode"
        }
    } catch (failure: IOException) {
        HandledFailures.record("mcp.hub_executable_identity.io", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("mcp.hub_executable_identity.security", failure)
        null
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("mcp.hub_executable_identity.unsupported", failure)
        null
    }
}
