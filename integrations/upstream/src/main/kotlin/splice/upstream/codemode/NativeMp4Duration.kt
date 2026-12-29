// PORT-OF: codex-rs/utils/audio/src/mp4.rs @ rust-v0.179.0, after Symphonia 0.6.0's own ISO media reader.
package splice.upstream.codemode

// why: An ISO BMFF atom starts with a four-byte length and a four-byte type.
private const val ISO_HEADER_BYTES: Int = 8

// why: ISO BMFF type identifiers and ordinary unsigned integer fields occupy four bytes.
private const val ISO_WORD_BYTES: Int = 4

// why: Extended atom sizes and version-one media durations use eight-byte integers.
private const val ISO_LONG_BYTES: Int = 8

// why: In a version-one mdhd payload, version/flags and two 64-bit timestamps precede the timescale.
private const val ISO_VERSION_ONE_TIMESCALE: Int = 20

// why: In a version-zero mdhd payload, version/flags and two 32-bit timestamps precede the timescale.
private const val ISO_VERSION_ZERO_TIMESCALE: Int = 12

// why: An hdlr payload places handler_type after version/flags and the pre_defined word.
private const val ISO_HANDLER_TYPE: Int = 8

// why: An stts payload holds version/flags and an entry count, then pairs of sample count and sample duration.
private const val ISO_TIME_ENTRIES: Int = 8

internal object NativeMp4Duration {
    fun read(data: NativeAudioBytes): NativeAudioTime? {
        val movie = NativeIsoBoxes.child(data, NativeIsoBox(0, data.size), "moov") ?: return null
        val tracks = NativeIsoBoxes.children(data, movie)
            .filter { NativeIsoBoxes.type(data, it) == "trak" && audio(data, it) }.toList()
        val track = tracks.firstOrNull() ?: return null
        val declared = declared(data, track, NativeIsoBoxes.child(data, movie, "mvex") != null)
        val aac = NativeIsoBoxes.descend(data, track, listOf("mdia", "minf", "stbl", "stsd"))
            ?.let { NativeAacDescription(data).read(it) } ?: return declared
        val id = NativeIsoBoxes.trackId(data, track) ?: return null
        return NativeAacFragments(data, tracks.size).read(declared, id, aac)
    }

    private fun audio(data: NativeAudioBytes, track: NativeIsoBox): Boolean =
        NativeIsoBoxes.descend(data, track, listOf("mdia", "hdlr"))
            ?.let { data.ascii(it.payload + ISO_HANDLER_TYPE, "soun") } == true

    /** A whole file is as long as its samples; a fragmented one states a length for the track. */
    private fun declared(data: NativeAudioBytes, track: NativeIsoBox, fragmented: Boolean): NativeAudioTime? {
        val header = NativeIsoBoxes.descend(data, track, listOf("mdia", "mdhd"))
            ?.takeIf { it.payload < it.end } ?: return null
        val version = data.byte(header.payload)
        val scaleOffset = header.payload + if (version == 1) ISO_VERSION_ONE_TIMESCALE else ISO_VERSION_ZERO_TIMESCALE
        val durationBytes = if (version == 1) ISO_LONG_BYTES else ISO_WORD_BYTES
        if (scaleOffset + ISO_WORD_BYTES + durationBytes > header.end) return null
        val scale = data.big(scaleOffset, ISO_WORD_BYTES).takeIf { it > 0 } ?: return null
        val ticks = if (fragmented) data.big(scaleOffset + ISO_WORD_BYTES, durationBytes) else samples(data, track)
        return ticks?.takeIf { it >= 0 }?.let { NativeAudioTime(it, scale) }
    }

    private fun samples(data: NativeAudioBytes, track: NativeIsoBox): Long? {
        val table = NativeIsoBoxes.descend(data, track, listOf("mdia", "minf", "stbl", "stts"))
            ?.takeIf { it.end - it.payload >= ISO_TIME_ENTRIES } ?: return null
        val entries = data.big(table.payload + ISO_WORD_BYTES, ISO_WORD_BYTES)
        if (entries * ISO_LONG_BYTES > table.end - table.payload - ISO_TIME_ENTRIES) return null
        // Counted unsigned and checked, as Symphonia counts them: a total that overflows is no length.
        var total = 0UL
        repeat(entries.toInt()) { index ->
            val at = table.payload + ISO_TIME_ENTRIES + index * ISO_LONG_BYTES
            val ticks = data.big(at, ISO_WORD_BYTES).toULong() * data.big(at + ISO_WORD_BYTES, ISO_WORD_BYTES).toULong()
            if (total > ULong.MAX_VALUE - ticks) return null
            total += ticks
        }
        return total.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
    }
}

internal data class NativeIsoBox(val payload: Int, val end: Int, val start: Int = 0)

internal object NativeIsoBoxes {
    fun children(data: NativeAudioBytes, parent: NativeIsoBox): Sequence<NativeIsoBox> = sequence {
        var offset = parent.payload
        while (offset < parent.end) {
            val box = next(data, offset, parent.end) ?: break
            yield(box)
            offset = box.end
        }
    }

    /** Every box of [parent], or null where a header or payload is cut short. */
    fun whole(data: NativeAudioBytes, parent: NativeIsoBox): List<NativeIsoBox>? =
        children(data, parent).toList().takeIf { (it.lastOrNull()?.end ?: parent.payload) == parent.end }

    fun child(data: NativeAudioBytes, parent: NativeIsoBox, type: String): NativeIsoBox? =
        children(data, parent).firstOrNull { type(data, it) == type }

    fun type(data: NativeAudioBytes, box: NativeIsoBox): String = String(
        CharArray(ISO_WORD_BYTES) { data.byte(box.start + ISO_WORD_BYTES + it).toChar() },
    )

    /** tkhd's track id follows version/flags and two timestamps, which version one widens to eight bytes. */
    fun trackId(data: NativeAudioBytes, track: NativeIsoBox): Long? {
        val header = child(data, track, "tkhd")?.takeIf { it.payload < it.end } ?: return null
        val offset = header.payload + when (data.byte(header.payload)) {
            0 -> ISO_VERSION_ZERO_TIMESCALE
            1 -> ISO_VERSION_ONE_TIMESCALE
            else -> return null
        }
        return if (offset + ISO_WORD_BYTES <= header.end) data.big(offset, ISO_WORD_BYTES) else null
    }

    fun descend(data: NativeAudioBytes, parent: NativeIsoBox, path: List<String>): NativeIsoBox? =
        path.fold<String, NativeIsoBox?>(parent) { box, type -> box?.let { child(data, it, type) } }

    private fun next(data: NativeAudioBytes, offset: Int, end: Int): NativeIsoBox? {
        if (!data.has(offset, ISO_HEADER_BYTES)) return null
        val shortSize = data.big(offset, ISO_WORD_BYTES)
        val header = if (shortSize == 1L) ISO_HEADER_BYTES + ISO_LONG_BYTES else ISO_HEADER_BYTES
        if (!data.has(offset, header)) return null
        val size = when (shortSize) {
            0L -> (end - offset).toLong()
            1L -> data.big(offset + ISO_HEADER_BYTES, ISO_LONG_BYTES)
            else -> shortSize
        }
        return if (size < header || size > end - offset) {
            null
        } else {
            NativeIsoBox(
                offset + header,
                offset + size.toInt(),
                offset,
            )
        }
    }
}
