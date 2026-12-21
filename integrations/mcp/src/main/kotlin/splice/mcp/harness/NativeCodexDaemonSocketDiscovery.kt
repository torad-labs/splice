package splice.mcp.harness

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** A path the bridge may reach, plus the recorded Linux daemon generation that must answer that connection. */
public data class NativeCodexSocketEndpoint(
    public val path: Path,
    public val binding: NativeCodexSocketBinding?,
)

/** The daemon generation and its listener's procfs socket identity, never a filesystem inode. */
public data class NativeCodexSocketBinding(
    public val identity: NativeCodexDaemonIdentity,
    public val listenerKernelInode: Long,
)

internal data class NativeCodexListener(public val path: Path, public val kernelInode: Long)

/** Finds one listener held by the daemon generation registered in this CODEX_HOME. */
public class NativeCodexDaemonSocketDiscovery {
    private val identityReader = NativeCodexDaemonIdentityReader()
    private val listeners = NativeCodexDaemonListeners()
    private val socketPath = NativeCodexSocketPath()

    public fun find(home: Path): NativeCodexSocketEndpoint? = try {
        findOwnedSocket(home)
    } catch (failure: IOException) {
        HandledFailures.record("native_codex_socket_discovery.find_io", failure)
        null
    } catch (failure: SecurityException) {
        HandledFailures.record("native_codex_socket_discovery.find_security", failure)
        null
    } catch (failure: InvalidPathException) {
        HandledFailures.record("native_codex_socket_discovery.find_path", failure)
        null
    } catch (failure: DirectoryIteratorException) {
        HandledFailures.record("native_codex_socket_discovery.find_dir", failure)
        null
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("native_codex_socket_discovery.find_unsupported", failure)
        null
    }

    /** Older non-Linux Codex builds provide only a socket path, which is separately vetted before use. */
    public fun legacy(path: Path): NativeCodexSocketEndpoint? =
        path.takeIf { !linux() && socketPath.present(it) }?.let { NativeCodexSocketEndpoint(it, null) }

    private fun findOwnedSocket(home: Path): NativeCodexSocketEndpoint? {
        val identity = identityReader.read(home) ?: return null
        val listener = listeners.forDaemon(identity.pid).singleOrNull() ?: return null
        return if (socketPath.present(listener.path) && identityReader.isCurrent(identity)) {
            NativeCodexSocketEndpoint(
                listener.path,
                NativeCodexSocketBinding(identity, listener.kernelInode),
            )
        } else {
            null
        }
    }

    private fun linux(): Boolean = System.getProperty("os.name").equals("linux", ignoreCase = true)
}
