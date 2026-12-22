// PORT-OF: codex-rs/utils/audio/src/wav.rs @ rust-v0.179.0, after Symphonia 0.6.0's own RIFF reader.
package splice.upstream.codemode

// why: RIFF WAVE starts with the RIFF identifier, size word and WAVE form identifier.
private const val WAVE_HEADER_BYTES: Int = 12

// why: Each RIFF chunk has a four-byte identifier and a four-byte payload length.
private const val WAVE_CHUNK_HEADER_BYTES: Int = 8

// why: RIFF WAVE chunk lengths, sample rates and average bytes-per-second fields occupy four bytes.
private const val WAVE_WORD_BYTES: Int = 4

// why: The base WAVE fmt payload occupies sixteen bytes before optional extensions.
private const val WAVE_MIN_FORMAT_BYTES: Int = 16

// why: A writer that cannot seek back, such as FFmpeg on a pipe, leaves both lengths at the largest 32-bit value.
private const val WAVE_UNKNOWN_LENGTH: Long = 0xffff_ffffL

internal object NativeWaveDuration {
    fun read(data: NativeAudioBytes): NativeAudioTime? {
        if (!data.ascii(0, "RIFF") || !data.ascii(WAVE_CHUNK_HEADER_BYTES, "WAVE")) return null
        val chunks = chunks(data)
        val samples = chunks.lastOrNull()?.takeIf { data.ascii(it.offset, "data") } ?: return null
        val formats = chunks.filter { data.ascii(it.offset, "fmt ") }
            .map { format(data, it.payload, it.size) ?: return null }
        return formats.lastOrNull()?.let { measured(data, it, samples.payload, samples.size) }
    }

    /** The chunks up to the one holding the samples, or fewer when one of them cannot be read. */
    private fun chunks(data: NativeAudioBytes): List<Chunk> {
        val riff = data.little(WAVE_WORD_BYTES, WAVE_WORD_BYTES)
        val riffEnd = if (riff == WAVE_UNKNOWN_LENGTH) Long.MAX_VALUE else riff + WAVE_CHUNK_HEADER_BYTES
        val found = mutableListOf<Chunk>()
        var chunk = chunk(data, WAVE_HEADER_BYTES.toLong(), riffEnd)
        while (chunk != null) {
            found += chunk
            chunk = if (data.ascii(chunk.offset, "data")) null else chunk(data, chunk.next, riffEnd)
        }
        return found
    }

    /** A chunk longer than the file it is in makes the whole recording unreadable. */
    private fun chunk(data: NativeAudioBytes, start: Long, riffEnd: Long): Chunk? {
        val offset = start.takeIf { it <= data.size }?.toInt() ?: return null
        if (!data.has(offset, WAVE_CHUNK_HEADER_BYTES)) return null
        val size = data.little(offset + WAVE_WORD_BYTES, WAVE_WORD_BYTES)
        return Chunk(offset, offset + WAVE_CHUNK_HEADER_BYTES, size).takeIf { it.payload + size <= riffEnd }
    }

    private data class Chunk(val offset: Int, val payload: Int, val size: Long) {
        val next: Long get() = payload + size + size % 2
    }

    private fun format(data: NativeAudioBytes, payload: Int, size: Long): NativeWaveFormat? =
        if (size < WAVE_MIN_FORMAT_BYTES || !data.has(payload, WAVE_MIN_FORMAT_BYTES)) {
            null
        } else {
            NativeWaveFormat(data, payload, minOf(size, (data.size - payload).toLong()).toInt())
        }

    /** An unknown length is measured to the end of the file; a file of known length cannot hold one. */
    private fun measured(data: NativeAudioBytes, format: NativeWaveFormat, payload: Int, size: Long): NativeAudioTime? =
        if (size == WAVE_UNKNOWN_LENGTH) format.streamed(data.size - payload) else format.declared(size)
}
