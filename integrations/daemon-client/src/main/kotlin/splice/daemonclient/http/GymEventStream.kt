package splice.daemonclient.http

import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

// why: Gym v1 bounds one wire record, including its LF, in bytes rather than decoded characters.
private const val LINE_BYTES = 16_384

/** One reader per stream. Closing from any thread cancels the HTTP body without waiting on the reader. */
public class GymEventStream internal constructor(
    body: InputStream,
    private val active: MutableSet<GymEventStream>,
) : AutoCloseable {
    private val input = body.buffered()
    private val line = ByteArray(LINE_BYTES)
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    private var terminal: GymStreamChunk? = null

    /** Returns on LF without probing for another byte. EOF, protocol and I/O errors are terminal. */
    public fun readNextLine(): GymStreamChunk {
        terminal?.let { return it }
        val chunk = try {
            readLineBytes()
        } catch (failure: IOException) {
            GymStreamChunk.IoError(SafeFailureText.render(failure))
        }
        if (chunk !is GymStreamChunk.Line) {
            terminal = chunk
            close()
        }
        return chunk
    }

    private fun readLineBytes(): GymStreamChunk {
        for (index in line.indices) {
            val byte = input.read()
            if (byte == -1) return end(index)
            line[index] = byte.toByte()
            if (byte == '\n'.code) return decode(index)
        }
        return GymStreamChunk.ProtocolError("Gym record exceeds $LINE_BYTES bytes including LF")
    }

    private fun end(size: Int): GymStreamChunk = when {
        this !in active -> GymStreamChunk.IoError("Gym stream closed")
        size == 0 -> GymStreamChunk.Eof
        else -> GymStreamChunk.ProtocolError("Gym record ended without LF")
    }

    private fun decode(length: Int): GymStreamChunk = try {
        val text = decoder.decode(ByteBuffer.wrap(line, 0, length)).toString()
        GymStreamChunk.Line(line.copyOf(length + 1), text)
    } catch (failure: CharacterCodingException) {
        HandledFailures.record("gym.stream.invalid_encoding", failure)
        GymStreamChunk.ProtocolError("Invalid UTF-8 in Gym record")
    }

    public override fun close() {
        if (active.remove(this)) {
            try {
                input.close()
            } catch (failure: IOException) {
                HandledFailures.record("gym.stream.close", failure)
            }
        }
    }
}
