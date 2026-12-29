package splice.server.pool

import splice.core.topology.ServerState
import splice.core.topology.ServerUpstreamSource
import java.nio.file.Path

/** The texts the operator's own sources say of a provider's servers, each from a file, an HTTP(S) URL or a shell-free
 *  command, a relative file being under [configDir]. No caller credentials are forwarded, and neither stderr nor raw
 *  source text enters diagnostics. */
internal class UpstreamTexts(private val configDir: Path) {
    /** A provider's live upstream directory. */
    fun directory(config: ServerUpstreamSource) = BoundedTextSource(
        BoundedTextSpec(
            file = config.file,
            url = config.url,
            command = config.command,
            noun = "upstreams",
            maxBytes = MAX_DIRECTORY_BYTES,
            timeoutSeconds = SOURCE_TIMEOUT_S,
        ),
        configDir,
    )

    /** The server's state. */
    fun state(config: ServerState) = BoundedTextSource(
        BoundedTextSpec(
            file = config.file,
            url = config.url,
            command = config.command,
            noun = "state",
            maxBytes = MAX_STATE_BYTES,
            timeoutSeconds = SOURCE_TIMEOUT_S,
        ),
        configDir,
    )
}

// why: a source says only a short text; a stalled one must not hold up the next poll or daemon shutdown.
private const val SOURCE_TIMEOUT_S = 5L

// why: bound external upstream directory payloads while leaving ample room for dozens of server entries.
private const val MAX_DIRECTORY_BYTES = 65_536

// why: bound every state source while leaving room for an operator's JSON message.
private const val MAX_STATE_BYTES = 16_384
