// PORT-OF: codex-rs/utils/audio/src/lib.rs opus_packet_samples @ rust-v0.179.0.
package splice.upstream.codemode

/** Adds up the length of every Opus packet of one WebM track, or gives nothing for a file it cannot read to its end. */
internal class NativeOpusPackets(private val data: NativeAudioBytes, private val reader: NativeEbml) {
    fun read(segment: NativeEbml.Element, track: Long): NativeAudioTime? {
        val samples = walk(segment.payload, segment.end) { member ->
            // Symphonia cannot tell where a cluster without a stated size ends, and gives up on the file there.
            when {
                member.id != CLUSTER -> 0
                member.sized -> cluster(member, track)
                else -> null
            }
        } ?: return null
        // It then reads on to the end of the file, so anything unreadable after the segment also ends the count.
        walk(segment.end, data.size) { 0 } ?: return null
        return if (samples > 0) NativeAudioTime(samples, OPUS_RATE) else null
    }

    private fun cluster(cluster: NativeEbml.Element, track: Long): Long? =
        walk(cluster.payload, cluster.end) { member ->
            when (member.id) {
                SIMPLE_BLOCK -> block(member, track)
                BLOCK_GROUP -> reader.children(member).firstOrNull { it.id == BLOCK_ELEMENT }?.let { block(it, track) }
                else -> 0
            }
        }

    /** Adds up [count] over the elements in a range. One that says it runs past the range ends it, as in Symphonia. */
    private fun walk(start: Int, end: Int, count: SamplesInElement): Long? {
        var total = 0L
        var offset = start
        while (end - offset >= SMALLEST_ELEMENT) {
            val element = reader.element(offset, end)?.takeIf { it.id <= LARGEST_ID } ?: return null
            if (!element.whole) break
            total += count(element) ?: return null
            offset = element.end
        }
        return total
    }

    /** The samples one element adds, or nothing when the recording cannot be measured. */
    private fun interface SamplesInElement {
        operator fun invoke(element: NativeEbml.Element): Long?
    }

    private fun block(block: NativeEbml.Element, track: Long): Long? {
        val number = reader.integer(block.payload, marker = false) ?: return null
        val flags = block.payload + number.second + BLOCK_TIME_BYTES
        if (flags >= block.end) return null
        if (number.first != track) return 0
        // WebM's Opus muxers put one packet in a block; a laced block leaves the recording unmeasured.
        return if (data.byte(flags) and BLOCK_LACING == 0) packet(flags + 1, block.end) else null
    }

    /** RFC 6716 sections 3.1 and 3.2.5: the first byte gives the frame length and how the frames are counted. */
    private fun packet(offset: Int, end: Int): Long? {
        if (offset >= end) return null
        val header = data.byte(offset)
        val frames = when (header and COUNT_MASK) {
            0 -> 1
            1, 2 -> 2
            else -> if (offset + 1 < end) data.byte(offset + 1) and FRAME_COUNT_MASK else return null
        }
        return (frames.toLong() * frameSamples(header shr CONFIG_SHIFT)).takeIf { it in 1..MAX_PACKET_SAMPLES }
    }

    private fun frameSamples(config: Int): Int {
        val length = config % CONFIG_LENGTHS
        return when {
            config >= CELT_CONFIGS -> SHORTEST_CELT shl length
            config >= HYBRID_CONFIGS -> SHORTEST_SILK shl (config % 2)
            length == CONFIG_LENGTHS - 1 -> LONGEST_SILK
            else -> SHORTEST_SILK shl length
        }
    }
}

// why: Matroska assigns these identifiers to Cluster, SimpleBlock, BlockGroup and Block.
private const val CLUSTER: Long = 0x1f43b675
private const val SIMPLE_BLOCK: Long = 0xa3
private const val BLOCK_GROUP: Long = 0xa0
private const val BLOCK_ELEMENT: Long = 0xa1

// why: An element is at least a one-byte identifier and a one-byte size, and an identifier has at most four bytes.
private const val SMALLEST_ELEMENT = 2
private const val LARGEST_ID: Long = 0xffffffff

// why: A block is its track number, a two-byte time and a flags byte whose bits 1 and 2 select lacing.
private const val BLOCK_TIME_BYTES = 2
private const val BLOCK_LACING = 0x06

// why: Opus always runs at 48 kHz inside WebM.
private const val OPUS_RATE: Long = 48_000

// why: RFC 6716 table 2 lists 32 configurations. SILK 0-11 repeats 10, 20, 40 and 60 ms, hybrid 12-15 repeats 10 and
// 20 ms, and CELT 16-31 repeats 2.5, 5, 10 and 20 ms, here in samples at 48 kHz.
private const val CONFIG_SHIFT = 3
private const val HYBRID_CONFIGS = 12
private const val CELT_CONFIGS = 16
private const val CONFIG_LENGTHS = 4
private const val SHORTEST_SILK = 480
private const val LONGEST_SILK = 2_880
private const val SHORTEST_CELT = 120

// why: RFC 6716 3.2: the low two bits count one frame, two frames, or the low six bits of the next byte.
private const val COUNT_MASK = 3
private const val FRAME_COUNT_MASK = 0x3f

// why: RFC 6716 3.2.5 limits a packet to 120 ms, which is 5,760 samples at 48 kHz.
private const val MAX_PACKET_SAMPLES = 5_760L
