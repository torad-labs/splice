package splice.upstream.codemode

/** The two facts of an MPEG-4 AudioSpecificConfig that time its access units. */
internal data class NativeAacConfig(val sampleRate: Long, val frameSamples: Long)

/** Finds the AAC configuration in an MP4 track's sample description: ISO 14496-14's `esds` inside `mp4a`. */
internal class NativeAacDescription(private val data: NativeAudioBytes) {
    /** Whether the track is AAC, with its [config] null when Codex could not time that kind of AAC. */
    data class Aac(val config: NativeAacConfig?)

    /** Null for a track in any other codec. */
    fun read(description: NativeIsoBox): Aac? {
        val entries = NativeIsoBox(description.payload + SAMPLE_ENTRIES_OFFSET, description.end)
        val entry = NativeIsoBoxes.child(data, entries, "mp4a") ?: return null
        if (!data.has(entry.payload, SOUND_ENTRY)) return null
        val extension = when (data.big(entry.payload + SOUND_VERSION, 2).toInt()) {
            0 -> 0
            1 -> QUICKTIME_1_BYTES
            2 -> QUICKTIME_2_BYTES
            else -> return null
        }
        val fields = NativeIsoBox(entry.payload + SOUND_ENTRY + extension, entry.end)
        val stream = NativeIsoBoxes.child(data, fields, "esds") ?: return null
        return stream(stream.payload + ENTRY_FLAGS, stream.end)
    }

    private fun stream(offset: Int, end: Int): Aac? {
        val decoder = descriptor(offset, end)?.let(::decoder) ?: return null
        val specific = descriptor(decoder.payload + DECODER_FIELDS, decoder.end)?.takeIf { it.tag == SPECIFIC }
        return Aac(specific?.let(::config))
    }

    /** The decoder an elementary stream names, when that is AAC. */
    private fun decoder(stream: Descriptor): Descriptor? {
        if (stream.tag != STREAM_DESCRIPTOR || !data.has(stream.payload, STREAM_FIELDS)) return null
        val decoder = optionalFieldsEnd(stream)?.let { descriptor(it, stream.end) } ?: return null
        if (decoder.tag != DECODER || decoder.payload >= decoder.end) return null
        val codec = data.byte(decoder.payload)
        return decoder.takeIf { codec == MPEG4_AAC || codec in MPEG2_AAC_MAIN..MPEG2_AAC_SSR }
    }

    private fun optionalFieldsEnd(stream: Descriptor): Int? {
        val flags = data.byte(stream.payload + 2)
        var at = stream.payload + STREAM_FIELDS
        if (flags and STREAM_DEPENDS != 0) at += 2
        if (flags and STREAM_URL != 0) at += if (data.has(at, 1)) data.byte(at) + 1 else return null
        if (flags and STREAM_CLOCK != 0) at += 2
        return at
    }

    private fun config(specific: Descriptor): NativeAacConfig? {
        val bits = Bits(specific.payload, specific.end)
        var type = bits.objectType()
        val rate = bits.sampleRate()
        val channels = bits.take(CHANNEL_BITS)
        if (type == SPECTRAL_BAND || type == PARAMETRIC_STEREO) {
            bits.sampleRate()
            type = bits.objectType()
        }
        val short = bits.take(1)
        // Without a channel layout the decoder reads a program description that Symphonia does not support.
        val timed = !bits.exhausted && type in AAC_MAIN..AAC_SSR && channels != 0
        return if (timed && rate > 0) NativeAacConfig(rate, if (short == 1) SHORT_FRAME else LONG_FRAME) else null
    }

    private data class Descriptor(val tag: Int, val payload: Int, val end: Int)

    /** A tag byte, then a length in groups of seven bits. */
    private fun descriptor(offset: Int, end: Int): Descriptor? {
        val limit = minOf(end, data.size, offset + 1 + LENGTH_BYTES)
        var at = offset + 1
        var size = 0
        var more = true
        while (more && at < limit) {
            val byte = data.byte(at++)
            size = (size shl LENGTH_BITS) or (byte and DESCRIPTOR_LENGTH_MASK)
            more = byte > DESCRIPTOR_LENGTH_MASK
        }
        return if (more || at + size > end) null else Descriptor(data.byte(offset), at, at + size)
    }

    private inner class Bits(start: Int, private val end: Int) {
        private var position = start.toLong() * Byte.SIZE_BITS
        val exhausted: Boolean get() = position > end.toLong() * Byte.SIZE_BITS

        fun take(count: Int): Int {
            var value = 0
            repeat(count) {
                val at = (position / Byte.SIZE_BITS).toInt()
                val shift = Byte.SIZE_BITS - 1 - (position % Byte.SIZE_BITS).toInt()
                val bit = if (at < end) data.byte(at) shr shift else 0
                value = (value shl 1) or (bit and 1)
                position++
            }
            return value
        }

        fun objectType(): Int {
            val type = take(OBJECT_BITS)
            return if (type == OBJECT_ESCAPE) OBJECT_ESCAPE + 1 + take(OBJECT_EXTENSION_BITS) else type
        }

        fun sampleRate(): Long {
            val index = take(RATE_BITS)
            if (index == RATE_ESCAPE) return take(RATE_EXPLICIT_BITS).toLong()
            return SampleRate.entries.getOrNull(index)?.hertz ?: 0
        }
    }
}

// why: An stsd payload holds version/flags and an entry count before its entries (ISO 14496-12 8.5.2).
private const val SAMPLE_ENTRIES_OFFSET = 8

// why: An audio sample entry has 28 fixed bytes; QuickTime version 1 adds 16 to them and version 2 adds 36.
private const val SOUND_ENTRY = 28
private const val SOUND_VERSION = 8
private const val QUICKTIME_1_BYTES = 16
private const val QUICKTIME_2_BYTES = 36

// why: esds is a full box: four bytes of version and flags precede the descriptors.
private const val ENTRY_FLAGS = 4

// why: ISO 14496-1 7.2.6.5: an ES descriptor (tag 3) is an id and a flags byte whose top bits add optional fields.
private const val STREAM_DESCRIPTOR = 3
private const val STREAM_FIELDS = 3
private const val STREAM_DEPENDS = 0x80
private const val STREAM_URL = 0x40
private const val STREAM_CLOCK = 0x20

// why: ISO 14496-1 7.2.6.6: a decoder descriptor (tag 4) has 13 fixed bytes; its codec setup is tag 5.
private const val DECODER = 4
private const val DECODER_FIELDS = 13
private const val SPECIFIC = 5

// why: The registered object types for MPEG-4 AAC and for MPEG-2 AAC Main, LC and SSR.
private const val MPEG4_AAC = 0x40
private const val MPEG2_AAC_MAIN = 0x66
private const val MPEG2_AAC_SSR = 0x68

// why: ISO 14496-1 8.3.3 writes a descriptor length in at most four bytes, seven bits each.
private const val LENGTH_BYTES = 4
private const val LENGTH_BITS = 7
private const val DESCRIPTOR_LENGTH_MASK = 0x7f

// why: ISO 14496-3 1.6.2.1 gives the widths of AudioSpecificConfig and the escape value of each index.
private const val OBJECT_BITS = 5
private const val OBJECT_ESCAPE = 31
private const val OBJECT_EXTENSION_BITS = 6
private const val RATE_BITS = 4
private const val RATE_ESCAPE = 15
private const val RATE_EXPLICIT_BITS = 24
private const val CHANNEL_BITS = 4
private const val SPECTRAL_BAND = 5
private const val PARAMETRIC_STEREO = 29

/** ISO 14496-3 table 1.18: the sample rates an index stands for, in index order. */
private enum class SampleRate(val hertz: Long) {
    KHZ_96(96_000),
    KHZ_88_2(88_200),
    KHZ_64(64_000),
    KHZ_48(48_000),
    KHZ_44_1(44_100),
    KHZ_32(32_000),
    KHZ_24(24_000),
    KHZ_22_05(22_050),
    KHZ_16(16_000),
    KHZ_12(12_000),
    KHZ_11_025(11_025),
    KHZ_8(8_000),
    KHZ_7_35(7_350),
}

// why: codex-utils-audio times AAC Main (1), LC (2) and SSR (3), whose access units hold 1024 or 960 samples.
private const val AAC_MAIN = 1
private const val AAC_SSR = 3
private const val LONG_FRAME = 1_024L
private const val SHORT_FRAME = 960L
