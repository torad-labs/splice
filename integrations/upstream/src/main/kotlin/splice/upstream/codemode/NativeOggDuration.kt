package splice.upstream.codemode

// why: An Ogg page has a 27-byte fixed header before its segment table.
private const val OGG_HEADER_BYTES: Int = 27

// why: The last octet of the fixed Ogg page header gives the number of lacing segments.
private const val OGG_SEGMENT_COUNT: Int = 26

// why: The Ogg logical-stream serial number begins at byte fourteen of a page header.
private const val OGG_SERIAL_OFFSET: Int = 14

// why: The Ogg granule position begins at byte six of a page header.
private const val OGG_GRANULE_OFFSET: Int = 6

// why: Byte five of a page header holds its flags, where bit 2 marks a logical stream's last page.
private const val OGG_FLAGS_OFFSET: Int = 5
private const val OGG_LAST_PAGE: Int = 4

// why: An Ogg stream serial number and Vorbis sample rate occupy four bytes.
private const val OGG_WORD_BYTES: Int = 4

// why: An Ogg granule position occupies eight bytes.
private const val OGG_LONG_BYTES: Int = 8

// why: The Vorbis identification packet puts sample rate after signature, version and channel count.
private const val OGG_VORBIS_RATE: Int = 12

// why: The fixed OpusHead identification header occupies nineteen bytes.
private const val OGG_OPUS_HEADER_BYTES: Int = 19

// why: Opus Ogg granule positions always use a 48 kHz timebase, independently of input sample rate.
private const val OGG_OPUS_RATE: Int = 48_000

// why: A lacing value below 255 ends its packet; 255 says the packet goes on in the next segment.
private const val OGG_FULL_SEGMENT: Int = 255

internal object NativeOggDuration {
    fun read(data: NativeAudioBytes): NativeAudioTime? {
        var offset = 0
        var track: Track? = null
        while (data.has(offset, OGG_HEADER_BYTES)) {
            val page = page(data, offset) ?: break
            if (track == null) track = track(data, page)
            val ended = track?.takeIf { page.last && it.serial == page.serial }
            if (ended != null) {
                // Symphonia's declared track duration retains codec delay; token estimates do not trim Opus preskip.
                return page.granule.takeIf { it >= 0 }?.let { NativeAudioTime(it, ended.rate) }
            }
            offset = page.end
        }
        // Only a stream's marked last page states its length, so a recording that was cut short has none.
        return null
    }

    private fun page(data: NativeAudioBytes, offset: Int): Page? {
        if (!data.ascii(offset, "OggS")) return null
        val segments = data.byte(offset + OGG_SEGMENT_COUNT)
        val payload = offset + OGG_HEADER_BYTES + segments
        if (!data.has(offset, OGG_HEADER_BYTES + segments)) return null
        val lacing = (0 until segments).map { data.byte(offset + OGG_HEADER_BYTES + it) }
        val size = lacing.sum()
        val ending = lacing.indexOfFirst { it < OGG_FULL_SEGMENT }
        return if (data.has(payload, size)) {
            Page(
                payload,
                payload + size,
                if (ending < 0) size else lacing.take(ending + 1).sum(),
                data.little(offset + OGG_SERIAL_OFFSET, OGG_WORD_BYTES),
                data.little(offset + OGG_GRANULE_OFFSET, OGG_LONG_BYTES),
                data.byte(offset + OGG_FLAGS_OFFSET) and OGG_LAST_PAGE != 0,
            )
        } else {
            null
        }
    }

    /** The track the page's first packet identifies, or null when that packet is too short to be a whole header. */
    private fun track(data: NativeAudioBytes, page: Page): Track? = when {
        data.ascii(page.payload + 1, "vorbis") && page.packet >= OGG_VORBIS_RATE + OGG_WORD_BYTES ->
            data.little(page.payload + OGG_VORBIS_RATE, OGG_WORD_BYTES).takeIf { it > 0 }
                ?.let { Track(page.serial, it) }
        data.ascii(page.payload, "OpusHead") && page.packet >= OGG_OPUS_HEADER_BYTES ->
            Track(page.serial, OGG_OPUS_RATE.toLong())
        else -> null
    }

    private data class Track(val serial: Long, val rate: Long)

    /** [packet] is the length of the page's first packet. */
    private data class Page(
        val payload: Int,
        val end: Int,
        val packet: Int,
        val serial: Long,
        val granule: Long,
        val last: Boolean,
    )
}
