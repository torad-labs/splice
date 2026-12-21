package splice.mcp.harness

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

// why: unix:mode stores the file type in its upper four bits.
private const val UNIX_MODE_TYPE_MASK = 0xF000

// why: S_IFSOCK is the 0xC000 file-type value encoded in unix:mode.
private const val UNIX_MODE_SOCKET_TYPE = 0xC000

/** Vets the filesystem object named by a discovered Unix socket path. */
public class NativeCodexSocketPath {
    public fun present(path: Path): Boolean = try {
        val mode = Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as? Int
        mode != null && mode and UNIX_MODE_TYPE_MASK == UNIX_MODE_SOCKET_TYPE
    } catch (failure: IOException) {
        HandledFailures.record("native_codex_socket_path.stat_io", failure)
        false
    } catch (failure: SecurityException) {
        HandledFailures.record("native_codex_socket_path.stat_security", failure)
        false
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("native_codex_socket_path.stat_unsupported", failure)
        false
    }
}
