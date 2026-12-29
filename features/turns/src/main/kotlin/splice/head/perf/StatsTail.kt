package splice.head.perf

import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** The last [byteLimit] bytes of one JSONL statistics file, for a reader that shows what it can. [tag] names the
 *  statistics in the log. */
internal class StatsTail(
    private val file: Path,
    private val byteLimit: Int,
    private val tag: String,
    private val log: LogSink,
) {
    private val unreadableLogged = AtomicBoolean(false)

    /** The committed lines, or none when the file cannot be read. Only a file proven absent (no such file and no
     *  entry under its name) is quiet: any other failure is logged once, until a read works again. */
    fun lines(): List<String> = Cancellables.runCatchingCancellable { JsonlSink.readTail(file, byteLimit) }
        .onSuccess { unreadableLogged.set(false) }
        .getOrElse { failure ->
            val absent = failure is NoSuchFileException && !Files.exists(file, LinkOption.NOFOLLOW_LINKS)
            if (absent) {
                unreadableLogged.set(false)
            } else if (unreadableLogged.compareAndSet(false, true)) {
                log("[$tag] $file unreadable (${SafeFailureText.render(failure)}); stats rendered empty\n")
            }
            emptyList()
        }
}
