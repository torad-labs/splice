// NEW: what the Playground page shows of a provider's answer: its first bytes, kept while the rest streams past, so an
// answer of any length costs the daemon no more memory than the page can show.
package splice.diagnostics.probe

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import java.io.ByteArrayOutputStream

internal class ReplyPreview(private val limit: Int) {
    private val kept = ByteArrayOutputStream()
    private var cut = false

    /** [body] again, its first [limit] bytes kept on the way. The copy is done once it has been read to its end. */
    fun copy(scope: CoroutineScope, body: ByteReadChannel): ByteReadChannel = scope.writer {
        val buffer = ByteArray(COPY_BYTES)
        var read = body.readAvailable(buffer)
        while (read >= 0) {
            val room = minOf(read, limit - kept.size())
            kept.write(buffer, 0, room)
            cut = cut || room < read
            channel.writeFully(buffer, 0, read)
            read = body.readAvailable(buffer)
        }
    }.channel

    fun text(): String = kept.toString(Charsets.UTF_8)

    /** [text], and that it is not the whole answer when it is not. */
    fun shown(): String = if (cut) "${text()}\n[cut here: the answer is longer than $limit bytes]" else text()
}

private const val COPY_BYTES = 8_192
