package splice.provider.antigravity.door

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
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
 * agy can retry HTTP 429s for minutes before returning a generic failure over ACP. A live retry
 * only warrants a progress notice. Only the terminal diagnostic or ACP reply can schedule a new
 * prompt. Read the private log for this prompt alone and never forward its contents.
 */
internal class DoorThrottle(
    private val log: LogSink,
    private val io: CoroutineDispatcher,
    private val waits: List<Duration>,
) {
    private var notified = false
    private var file: Path? = null
    private var offset = 0L
    private var paused = 0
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

    /** Check during a quiet prompt only. Never race a second prompt against agy's own retry. */
    val probeAfter: Duration? get() = if (waiting || notified) null else file?.let { PROBE_INTERVAL }

    suspend fun reportRetry(sink: DoorAgySink): Boolean {
        val retrying = withContext(io) {
            diagnostic().lineSequence().any { RETRY.containsMatchIn(it) && LIMIT.containsMatchIn(it) }
        }
        if (retrying) {
            notified = true
            log("[antigravity] door upstream rate limit, agy is retrying the current prompt\n")
            sink.onNotice("[Splice] Gemini is limiting requests. Retrying in this chat. You can still steer or stop.")
        }
        return retrying
    }

    fun limited(reply: JsonObject): Boolean {
        val error = reply["error"] as? JsonObject
        if (JsonScalars.int(error, "code") == HttpStatus.TOO_MANY_REQUESTS) return true
        if (error != null && LIMIT.containsMatchIn(JsonWire.string(error))) return true
        val terminal = diagnostic().lineSequence().lastOrNull { "agent executor error:" in it }
        return terminal != null && LIMIT.containsMatchIn(terminal)
    }

    private fun diagnostic(): String {
        val path = file ?: return ""
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return ""
        return try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use(::promptTail)
        } catch (error: IOException) {
            log("[antigravity] missing rate limit diagnostic (${SafeFailureText.render(error)}), using ACP reply\n")
            ""
        }
    }

    private fun promptTail(channel: FileChannel): String {
        val size = channel.size()
        if (size <= offset) return ""
        channel.position(maxOf(offset, size - AGY_DIAGNOSTIC_TAIL_BYTES))
        val bytes = ByteBuffer.allocate(AGY_DIAGNOSTIC_TAIL_BYTES)
        channel.read(bytes)
        val text = String(bytes.array(), 0, bytes.position(), Charsets.UTF_8)
        return text.substringAfterLast("ACP Request received: $SESSION_PROMPT_METHOD")
    }

    /** The wait before agy is asked to go on; null once the turn has used every wait it gets. */
    fun pause(): Duration? {
        val wait = waits.getOrNull(paused)
        if (wait == null) {
            log("[antigravity] door still rate limited after ${waits.size} waits, ending the turn\n")
            return null
        }
        paused += 1
        retryAt = TimeSource.Monotonic.markNow() + wait
        log("[antigravity] door rate limited, continuing in the same session in $wait\n")
        return wait
    }

    fun recovered() {
        notified = false
        paused = 0
    }
}

// why: the tail includes the terminal diagnostic even with unrelated MCP housekeeping.
private const val AGY_DIAGNOSTIC_TAIL_BYTES = 8192
private val LIMIT = Regex(
    """\b(RESOURCE_?EXHAUSTED|HTTP ${HttpStatus.TOO_MANY_REQUESTS}|Individual quota reached)\b""",
    RegexOption.IGNORE_CASE,
)

// Match agy's generation diagnostic, not a quoted error in a title or an unrelated tool failure.
private val RETRY = Regex("""^I\d{4} [\d:.]+ +\d+ machine_generate\.go:\d+] Run: attempt \d+ failed .+, retrying in """)

// why: report a quiet 429 before agy's first four-second retry without reading the log per token.
private val PROBE_INTERVAL = 1.seconds

/** How long a rate-limited turn waits before each time agy is asked to go on. agy already did its own retries
 *  before each of these. Every wait stays well under Desktop's 900 second stream idle limit, where Claude Code
 *  gives up on the reply and sends the turn again. After the last one the turn ends, so a spent quota cannot keep
 *  a chat prompting for hours. */
public val doorLimitWaits: List<Duration> = listOf(30.seconds, 2.minutes, 8.minutes)
