// PORT-OF: codex-rs/utils/audio/src/mp4.rs @ rust-v0.179.0.
package splice.upstream.codemode

/**
 * A fragmented file may state no length, or only its first fragment's, so its AAC access units are counted. A file
 * cut short is not measured at all.
 */
internal class NativeAacFragments(private val data: NativeAudioBytes, private val audioTracks: Int) {
    private data class Counted(val movie: NativeIsoBox, val fragments: Long?, val mediaBytes: Long)

    fun read(declared: NativeAudioTime?, track: Long, aac: NativeAacDescription.Aac): NativeAudioTime? {
        val counted = count(track) ?: return null
        val fragments = counted.fragments ?: return declared
        val samples = initial(counted.movie, track)?.let { it + fragments } ?: return null
        val config = aac.config
        // The decoder may choose another stream when there are several, and every access unit takes at least a byte.
        val usable = samples in 1..counted.mediaBytes && audioTracks == 1 && config != null
        return if (usable) NativeAudioTime(samples * config.frameSamples, config.sampleRate) else null
    }

    private fun count(track: Long): Counted? {
        val boxes = NativeIsoBoxes.whole(data, NativeIsoBox(0, data.size))?.takeIf(::complete) ?: return null
        val movie = boxes.singleOrNull { NativeIsoBoxes.type(data, it) == "moov" } ?: return null
        val fragments = named(boxes, "moof").map { fragment(it, track) ?: return null }
        val mediaBytes = named(boxes, "mdat").sumOf { (it.end - it.payload).toLong() }
        return Counted(movie, fragments.takeIf { it.isNotEmpty() }?.sum(), mediaBytes)
    }

    /** Whether each fragment's media follows it before the next fragment starts. */
    private fun complete(boxes: List<NativeIsoBox>): Boolean {
        val order = boxes.map { NativeIsoBoxes.type(data, it) }.filter { it == "moof" || it == "mdat" }
        return order.indices.none { order[it] == "moof" && order.getOrNull(it + 1) != "mdat" }
    }

    private fun fragment(fragment: NativeIsoBox, track: Long): Long? {
        val parts = NativeIsoBoxes.whole(data, fragment) ?: return null
        return named(parts, "traf").sumOf { runs(it, track) ?: return null }
    }

    /** The access units one part of a fragment adds to the track, or null when it cannot be read. */
    private fun runs(part: NativeIsoBox, track: Long): Long? {
        val owner = NativeIsoBoxes.child(data, part, "tfhd")?.let { word(it, FIELD) } ?: return null
        if (owner != track) return 0
        val boxes = NativeIsoBoxes.whole(data, part) ?: return null
        return named(boxes, "trun").sumOf { word(it, FIELD) ?: return null }
    }

    private fun named(boxes: List<NativeIsoBox>, type: String): List<NativeIsoBox> =
        boxes.filter { NativeIsoBoxes.type(data, it) == type }

    /** The access units the movie itself holds, before any fragment. */
    private fun initial(movie: NativeIsoBox, track: Long): Long? {
        val box = NativeIsoBoxes.children(data, movie)
            .firstOrNull { NativeIsoBoxes.type(data, it) == "trak" && NativeIsoBoxes.trackId(data, it) == track }
        val table = box?.let { NativeIsoBoxes.descend(data, it, listOf("mdia", "minf", "stbl")) } ?: return null
        // Several sample descriptions may differ in rate or frame length.
        val described = NativeIsoBoxes.child(data, table, "stsd")?.let { word(it, FIELD) }
        val sizes = NativeIsoBoxes.child(data, table, "stsz") ?: NativeIsoBoxes.child(data, table, "stz2")
        return if (described == 1L && sizes != null) word(sizes, SAMPLE_COUNT) else null
    }

    private fun word(box: NativeIsoBox, offset: Int): Long? =
        if (box.end - box.payload >= offset + FIELD) data.big(box.payload + offset, FIELD) else null
}

// why: tfhd's track id, trun's sample count and stsd's entry count all follow four bytes of version and flags.
private const val FIELD = 4

// why: stsz and stz2 put their sample count after version, flags and a second four-byte field.
private const val SAMPLE_COUNT = 8
