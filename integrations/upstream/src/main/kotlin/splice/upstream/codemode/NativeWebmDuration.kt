// PORT-OF: codex-rs/utils/audio/src/lib.rs decoded_sample_count @ rust-v0.179.0, after Symphonia 0.6.0's reader.
package splice.upstream.codemode

// why: Matroska assigns this element identifier to Segment.
private const val EBML_SEGMENT: Long = 0x18538067

// why: Matroska assigns this element identifier to Segment Info.
private const val EBML_INFO: Long = 0x1549a966

// why: Matroska assigns this element identifier to the floating-point Segment duration.
private const val EBML_DURATION: Long = 0x4489

// why: Matroska assigns this element identifier to TimestampScale.
private const val EBML_TIMECODE_SCALE: Long = 0x2ad7b1

// why: Matroska defaults TimestampScale to one million nanoseconds per duration tick.
private const val EBML_DEFAULT_SCALE: Long = 1_000_000

// why: Matroska states times in nanoseconds.
private const val EBML_NANOS_PER_SECOND: Long = 1_000_000_000

// why: An EBML variable-length size can occupy at most eight bytes.
private const val EBML_MAX_INTEGER_BYTES: Int = 8

// why: The first set high bit of an EBML integer selects its encoded byte width.
private const val EBML_HIGH_BIT: Int = 0x80

// why: Each subsequent EBML integer octet contributes eight bits.
private const val EBML_BYTE_BITS: Int = 8

// why: An EBML size spends one bit of each byte on its own width, which leaves seven for the value.
private const val EBML_SIZE_BITS: Int = 7

// why: Matroska assigns these identifiers to Tracks, a TrackEntry, and its number, type and codec.
private const val EBML_TRACKS: Long = 0x1654ae6b
private const val EBML_TRACK: Long = 0xae
private const val EBML_TRACK_NUMBER: Long = 0xd7
private const val EBML_TRACK_TYPE: Long = 0x83
private const val EBML_TRACK_CODEC: Long = 0x86

// why: Matroska track type 2 is audio.
private const val EBML_AUDIO: Long = 2

internal object NativeWebmDuration {
    fun read(data: NativeAudioBytes): NativeAudioTime? {
        val reader = NativeEbml(data)
        val segment = reader.children(NativeEbml.Element(0, 0, data.size)).firstOrNull { it.id == EBML_SEGMENT }
            // Symphonia skips a segment that says it runs past the file, which leaves a cut recording unmeasured.
            ?.takeIf { it.whole } ?: return null
        val info = reader.children(segment).firstOrNull { it.id == EBML_INFO } ?: return null
        val audio = audio(reader, segment)
        val opus = audio.firstOrNull()?.takeIf { it.codec == "A_OPUS" } ?: return declared(data, reader, info)
        // The stated length may be missing or cover only the first cluster, so Opus is always counted. A recording
        // streamed with no segment size has no end Symphonia can reach cleanly, and Codex then leaves it unmeasured.
        val countable = audio.size == 1 && segment.sized
        return if (countable) NativeOpusPackets(data, reader).read(segment, opus.number) else null
    }

    private data class Track(val number: Long, val codec: String)

    private fun audio(reader: NativeEbml, segment: NativeEbml.Element): List<Track> {
        val tracks = reader.children(segment).firstOrNull { it.id == EBML_TRACKS } ?: return emptyList()
        return reader.children(tracks).filter { it.id == EBML_TRACK }.mapNotNull { track ->
            val fields = reader.children(track).associateBy { it.id }
            val number = fields[EBML_TRACK_NUMBER]?.let(reader::unsigned)
            val codec = fields[EBML_TRACK_CODEC]?.let(reader::text).orEmpty()
            val sound = fields[EBML_TRACK_TYPE]?.let(reader::unsigned) == EBML_AUDIO
            if (sound && number != null) Track(number, codec) else null
        }.toList()
    }

    private fun declared(data: NativeAudioBytes, reader: NativeEbml, info: NativeEbml.Element): NativeAudioTime? {
        val values = reader.children(info).associateBy { it.id }
        val scale = values[EBML_TIMECODE_SCALE]?.let(reader::unsigned) ?: EBML_DEFAULT_SCALE
        val ticks = values[EBML_DURATION]?.let { data.float(it.payload, it.end - it.payload) }
            ?.takeIf { it.isFinite() && it >= 0 }
        return ticks?.let { NativeAudioTime(Math.round(it), EBML_NANOS_PER_SECOND, scale) }
    }
}

/** Bounded reads of the EBML tree WebM is written in. */
internal class NativeEbml(private val data: NativeAudioBytes) {
    /** [whole] is false where an element says it runs past the end of its container, [sized] where it gives no size. */
    data class Element(
        val id: Long,
        val payload: Int,
        val end: Int,
        val whole: Boolean = true,
        val sized: Boolean = true,
    )

    fun children(parent: Element): Sequence<Element> = sequence {
        var offset = parent.payload
        while (offset < parent.end) {
            val element = element(offset, parent.end) ?: break
            yield(element)
            offset = element.end
        }
    }

    /** An element of unknown size, which a live recorder writes, runs to [end]. */
    fun element(offset: Int, end: Int): Element? {
        val id = integer(offset, marker = true) ?: return null
        val length = integer(offset + id.second, marker = false) ?: return null
        val payload = offset + id.second + length.second
        val remaining = end - payload
        val unknown = length.first == (1L shl (length.second * EBML_SIZE_BITS)) - 1
        val over = length.first < 0 || length.first > remaining
        val size = if (over) remaining else length.first.toInt()
        return Element(id.first, payload, payload + size, unknown || !over, !unknown).takeIf { remaining >= 0 }
    }

    fun unsigned(element: Element): Long? {
        val size = element.end - element.payload
        return if (size in 1..EBML_MAX_INTEGER_BYTES) data.big(element.payload, size) else null
    }

    fun text(element: Element): String =
        String(CharArray(element.end - element.payload) { data.byte(element.payload + it).toChar() }).trimEnd('\u0000')

    fun integer(offset: Int, marker: Boolean): Pair<Long, Int>? {
        if (!data.has(offset, 1)) return null
        var mask = EBML_HIGH_BIT
        var length = 1
        while (mask > 0 && data.byte(offset) and mask == 0) {
            mask = mask shr 1
            length++
        }
        if (length > EBML_MAX_INTEGER_BYTES || !data.has(offset, length)) return null
        val value = data.big(offset, length)
        val raw = if (marker) value else value and (mask.toLong() shl ((length - 1) * EBML_BYTE_BITS)).inv()
        return raw to length
    }
}
