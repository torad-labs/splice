package splice.provider.antigravity.door

import splice.storage.io.SecureFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Only the interval without an HTTP response needs storage. Larger answers use a
 * private delete-on-close handle. Nothing can look up a reply by conversation ID. */
internal class PausedOutput : AutoCloseable {
    private val memory = ByteArrayOutputStream()
    private var file: FileChannel? = null
    private var stream = DataOutputStream(memory)
    private var closed = false
    private var count = 0

    enum class Kind { TEXT, THOUGHT, NOTICE }

    @Synchronized
    fun append(kind: Kind, text: String) {
        if (text.isEmpty() || closed) return
        val bytes = text.encodeToByteArray()
        if (file == null && memory.size() + bytes.size + FRAME_BYTES > MEMORY_BYTES) spill()
        stream.writeByte(kind.ordinal)
        stream.writeInt(bytes.size)
        stream.write(bytes)
        count++
    }

    private fun spill() {
        val path = Path.of(System.getProperty("java.io.tmpdir"), "splice-reply-${UUID.randomUUID()}")
        val options = setOf(
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.DELETE_ON_CLOSE,
        )
        val owner = SecureFile.CREATE_0600
        val channel = if (owner == null) FileChannel.open(path, options) else FileChannel.open(path, options, owner)
        file = channel
        stream = DataOutputStream(Channels.newOutputStream(channel))
        memory.writeTo(stream)
        memory.reset()
    }

    private inline fun visit(consume: (Kind, String) -> Unit) {
        val source = file?.let { Channels.newInputStream(it.position(0)) }
            ?: ByteArrayInputStream(memory.toByteArray())
        val input = DataInputStream(source)
        repeat(count) {
            val kind = Kind.entries[input.readUnsignedByte()]
            val bytes = ByteArray(input.readInt()).also(input::readFully)
            consume(kind, bytes.decodeToString())
        }
    }

    @Synchronized
    fun answer(): String = buildString {
        if (!closed) visit { kind, text -> if (kind == Kind.TEXT) append(text) }
    }

    suspend fun replay(sink: DoorAgySink, said: StringBuilder) {
        use {
            visit { kind, text ->
                when (kind) {
                    Kind.TEXT -> {
                        said.append(text)
                        sink.onText(text)
                    }
                    Kind.THOUGHT -> sink.onThinking(text)
                    Kind.NOTICE -> sink.onNotice(text)
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        file?.close()
        memory.reset()
    }
}

// why: one type byte and a four-byte length for each complete UTF-8 fragment.
private const val FRAME_BYTES = 5

// why: keep small corrections in memory. Larger output has no predictable completion deadline.
private const val MEMORY_BYTES = 64 * 1024
