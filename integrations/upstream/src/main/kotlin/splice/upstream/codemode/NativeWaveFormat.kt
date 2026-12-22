package splice.upstream.codemode

/** The fields of a `fmt ` chunk that turn a byte count into a number of audio frames. */
internal class NativeWaveFormat(private val data: NativeAudioBytes, private val payload: Int, private val length: Int) {
    private val encoding = field(0, SHORT)
    private val channels = field(CHANNELS, SHORT)
    private val sampleRate = field(SAMPLE_RATE_OFFSET, WORD)
    private val byteRate = field(BYTE_RATE, WORD)
    private val blockBytes = field(BLOCK_BYTES_OFFSET, SHORT)
    private val bits = field(BITS, SHORT)
    private val measuredFloat = bits == FLOAT_SINGLE || bits == FLOAT_DOUBLE

    /** A stated length counts whole blocks, each of one frame unless the format is compressed. */
    fun declared(bytes: Long): NativeAudioTime? = block()
        ?.takeIf { it.bytes > 0 && sampleRate > 0 }
        ?.let { NativeAudioTime(bytes / it.bytes * it.frames, sampleRate) }

    private fun block(): Block? = when (encoding) {
        PCM -> frame(bits in BITS_PER_BYTE..PCM_LARGEST && bits % BITS_PER_BYTE == 0L)
        FLOAT -> frame(measuredFloat)
        EXTENSIBLE -> frame(bits % BITS_PER_BYTE == 0L)
        A_LAW, MU_LAW -> Block(channels, 1)
        MS_ADPCM -> adpcm(MS_HEADER, MS_HEADER_FRAMES)
        IMA_ADPCM -> adpcm(IMA_HEADER, IMA_HEADER_FRAMES)
        else -> null
    }

    private data class Block(val bytes: Long, val frames: Long)

    private fun frame(supported: Boolean): Block? =
        if (supported) Block(channels * (bits / BITS_PER_BYTE), 1) else null

    /** An ADPCM block opens with a header for each channel, which itself holds the block's first frames. */
    private fun adpcm(header: Int, headerFrames: Long): Block? {
        val body = blockBytes - header * channels
        val blocks = channels > 0 && body >= 0
        if (bits != ADPCM_BITS || !blocks) return null
        return Block(blockBytes, body * BITS_PER_BYTE / (ADPCM_BITS * channels) + headerFrames)
    }

    /** With no stated length, the bytes present count only if they are whole frames of a self-consistent format. */
    fun streamed(bytes: Int): NativeAudioTime? {
        val sample = if (encoding == EXTENSIBLE) subtype() else encoding
        val known = sample == PCM || (sample == FLOAT && measuredFloat)
        val whole = bytes > 0 && consistent() && bytes % blockBytes == 0L
        return if (known && whole) NativeAudioTime(bytes / blockBytes, sampleRate) else null
    }

    private fun consistent(): Boolean {
        val sampleBytes = (bits + BITS_PER_BYTE - 1) / BITS_PER_BYTE
        val blocks = blockBytes > 0 && channels * sampleBytes == blockBytes
        return blocks && sampleRate > 0 && sampleRate * blockBytes == byteRate
    }

    /** An extensible format names its samples in the first word of a GUID whose other bytes are fixed. */
    private fun subtype(): Long? {
        if (length < SUBTYPE_TAIL + SUBTYPE_GUID.length / 2) return null
        val tail = (0 until SUBTYPE_GUID.length / 2).joinToString("") { index ->
            data.byte(payload + SUBTYPE_TAIL + index).toString(GUID_RADIX).padStart(2, '0')
        }
        return field(SUBTYPE_OFFSET, SHORT).takeIf { tail == SUBTYPE_GUID }
    }

    private fun field(offset: Int, bytes: Int): Long = data.little(payload + offset, bytes)
}

// why: The fmt payload is format, channels, sample rate, byte rate, block size and bits per sample, in that order.
private const val CHANNELS = 2
private const val SAMPLE_RATE_OFFSET = 4
private const val BYTE_RATE = 8
private const val BLOCK_BYTES_OFFSET = 12
private const val BITS = 14
private const val SHORT = 2
private const val WORD = 4
private const val BITS_PER_BYTE = 8
private const val GUID_RADIX = 16

// why: Microsoft's mmreg.h assigns these numbers to the wave formats Symphonia reads.
private const val PCM = 1L
private const val MS_ADPCM = 2L
private const val FLOAT = 3L
private const val A_LAW = 6L
private const val MU_LAW = 7L
private const val IMA_ADPCM = 0x11L
private const val EXTENSIBLE = 0xfffeL

// why: Microsoft ADPCM opens a block with 7 bytes and 2 frames for each channel, IMA ADPCM with 4 bytes and 1;
// both write the rest at 4 bits a sample.
private const val MS_HEADER = 7
private const val MS_HEADER_FRAMES = 2L
private const val IMA_HEADER = 4
private const val IMA_HEADER_FRAMES = 1L
private const val ADPCM_BITS = 4L

// why: Symphonia reads PCM of 8, 16, 24 or 32 bits only.
private const val PCM_LARGEST = 32L

// why: codex-utils-audio measures only 32- and 64-bit float; Symphonia decodes no other width.
private const val FLOAT_SINGLE = 32L
private const val FLOAT_DOUBLE = 64L

// why: The extensible fmt payload holds its subtype GUID at byte 24; bytes 26 to 39 are the same for every subtype.
private const val SUBTYPE_OFFSET = 24
private const val SUBTYPE_TAIL = 26
private const val SUBTYPE_GUID = "000000001000800000aa00389b71"
