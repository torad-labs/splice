// The end of a log that may have grown to any size: only its last bytes are read, so neither a long log nor one giant
// line costs more memory than that.
package splice.lifecycle

import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

// why: a couple of hundred long lines fit in it, and a run or a failed start read at every poll stays cheap.
private const val LAST_LINES_BYTES = 256 * 1024

internal class LastLines(private val lines: Int) {
    /** The last lines of [file], or the end of its last one when that alone is longer than what is read. */
    fun read(file: Path): List<String> {
        val (text, cut) = Files.newByteChannel(file, StandardOpenOption.READ).use { channel ->
            val from = maxOf(0L, channel.size() - LAST_LINES_BYTES)
            channel.position(from)
            String(Channels.newInputStream(channel).readNBytes(LAST_LINES_BYTES)) to (from > 0)
        }
        val read = text.removeSuffix("\n").lines()
        val whole = if (cut && read.size > 1) read.drop(1) else read
        return if (text.isEmpty()) emptyList() else whole.takeLast(lines)
    }
}
