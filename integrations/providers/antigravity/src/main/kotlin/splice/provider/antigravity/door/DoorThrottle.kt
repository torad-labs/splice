package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.provider.antigravity.SESSION_PROMPT_METHOD
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * agy sometimes returns a generic generation failure over ACP after eight HTTP 429s. Only its
 * terminal executor diagnostic counts, never an intermediate retry, another process or an older
 * prompt. The private log goes away with the session. No log text is sent to the client.
 */
internal class DoorThrottle(private val log: LogSink) {
    private var file: Path? = null
    private var offset = 0L
    private var delay = FIRST_WAIT
    private var retryAt: TimeMark? = null

    val waiting: Boolean get() = retryAt != null
    val remaining: Duration? get() = retryAt?.let { -it.elapsedNow() }

    fun command(argv: List<String>, folder: Path): List<String> {
        if ("acp" !in argv) return argv
        if (argv.any { it.startsWith("--log-file") || it.startsWith("--cli_log_file") }) return argv
        file = folder.resolve("acp.log")
        return argv + "--log-file=$file"
    }

    fun begin() {
        retryAt = null
        offset = file?.toFile()?.length() ?: 0L
    }

    fun limited(reply: JsonObject): Boolean {
        val error = reply["error"] as? JsonObject
        if (JsonScalars.int(error, "code") == HttpStatus.TOO_MANY_REQUESTS) return true
        if (error != null && LIMIT.containsMatchIn(JsonWire.string(error))) return true
        val path = file ?: return false
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use(::limitedInTail)
        } catch (error: IOException) {
            log("[antigravity] missing rate limit diagnostic (${SafeFailureText.render(error)}), using ACP reply\n")
            false
        }
    }

    private fun limitedInTail(channel: FileChannel): Boolean {
        val size = channel.size()
        if (size <= offset) return false
        channel.position(maxOf(offset, size - AGY_DIAGNOSTIC_TAIL_BYTES))
        val bytes = ByteBuffer.allocate(AGY_DIAGNOSTIC_TAIL_BYTES)
        channel.read(bytes)
        val text = String(bytes.array(), 0, bytes.position(), Charsets.UTF_8)
        val terminal = text.substringAfterLast("ACP Request received: $SESSION_PROMPT_METHOD")
            .lineSequence().lastOrNull { "agent executor error:" in it }
        return terminal != null && LIMIT.containsMatchIn(terminal)
    }

    fun pause(): Duration {
        val wait = delay
        retryAt = TimeSource.Monotonic.markNow() + wait
        delay = minOf(wait * BACKOFF, MAX_WAIT)
        log("[antigravity] door rate limited, continuing in the same session in $wait\n")
        return wait
    }

    fun recovered() {
        delay = FIRST_WAIT
    }
}

// why: the tail includes the terminal diagnostic even with unrelated MCP housekeeping.
private const val AGY_DIAGNOSTIC_TAIL_BYTES = 8192
private val LIMIT = Regex(
    """\b(RESOURCE_?EXHAUSTED|HTTP ${HttpStatus.TOO_MANY_REQUESTS}|Individual quota reached)\b""",
    RegexOption.IGNORE_CASE,
)

// why: agy already did its own retries. Space out further attempts while the client stays connected.
private val FIRST_WAIT = 30.seconds
private const val BACKOFF = 4
private val MAX_WAIT = 15.minutes
