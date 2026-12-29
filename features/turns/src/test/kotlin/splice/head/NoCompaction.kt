package splice.head

import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource

/** The compaction source of a head that has compacted nothing. */
internal object NoCompaction : HeadCompactSource {
    override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
}
