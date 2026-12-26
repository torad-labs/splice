package splice.server.pool

import splice.core.topology.ServerState
import java.nio.file.Path

/** A state read has no caller credentials; neither stderr nor malformed source text enters diagnostics. */
internal class UpstreamStateSource(config: ServerState, configDir: Path) {
    private val source = BoundedTextSource(
        BoundedTextSpec(
            file = config.file,
            url = config.url,
            command = config.command,
            noun = "state",
            maxBytes = MAX_STATE_BYTES,
            timeoutSeconds = STATE_TIMEOUT_S,
        ),
        configDir,
    )

    suspend fun read(): String = source.read()

    fun diagnosis(failure: Throwable): String = source.diagnosis(failure)

    fun close() = source.close()
}

// why: the source says only a state; a stalled check must not hold up the next sample or daemon shutdown.
private const val STATE_TIMEOUT_S = 5L

// why: bound every state source while leaving room for an operator's JSON message.
private const val MAX_STATE_BYTES = 16_384
