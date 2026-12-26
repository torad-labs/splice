package splice.server.pool

import splice.core.topology.ServerUpstreamSource
import java.nio.file.Path

/** Reads a provider's live upstream directory from a file, HTTP(S) URL, or shell-free command. No caller credentials
 *  are forwarded and neither stderr nor raw source text enters diagnostics. */
internal class UpstreamDirectorySource(config: ServerUpstreamSource, configDir: Path) {
    private val source = BoundedTextSource(
        BoundedTextSpec(
            file = config.file,
            url = config.url,
            command = config.command,
            noun = "upstreams",
            maxBytes = MAX_DIRECTORY_BYTES,
            timeoutSeconds = DIRECTORY_TIMEOUT_S,
        ),
        configDir,
    )

    suspend fun read(): String = source.read()

    fun diagnosis(failure: Throwable): String = source.diagnosis(failure)

    fun close() = source.close()
}

// why: a stalled directory read must not delay the next poll or daemon shutdown.
private const val DIRECTORY_TIMEOUT_S = 5L

// why: bound external upstream directory payloads while leaving ample room for dozens of server entries.
private const val MAX_DIRECTORY_BYTES = 65_536
