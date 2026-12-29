// NEW: Oct 11, 2026 — the whole rows behind a window's compact ones, read back from the lines they were kept from.
package splice.usage.sources

import splice.usage.perf.PerfRow
import splice.usage.sources.dense.PerfLineSpot
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.IdentityHashMap

/** [rows] and [spots] stand in step: the spot of each is where its line lies. A line that no longer reads as the row
 *  it was kept for means the file moved under the read, which the caller answers by reading again. */
internal class PerfWholeRows(
    private val rows: List<PerfRow>,
    private val spots: List<PerfLineSpot?>,
    private val decode: PerfLineDecode,
) {
    fun of(wanted: List<PerfRow>): List<PerfRow> {
        val asked = Collections.newSetFromMap(IdentityHashMap<PerfRow, Boolean>()).apply { addAll(wanted) }
        val found = IdentityHashMap<PerfRow, PerfRow>()
        PerfOpenGenerations().use { opened ->
            try {
                rows.forEachIndexed { index, row ->
                    val spot = spots[index]
                    if (spot != null && row in asked) found[row] = read(opened, spot, row)
                }
            } catch (failure: IOException) {
                throw PerfProjectionChanged(failure)
            }
        }
        return wanted.map { found[it] ?: it }
    }

    private fun read(opened: PerfOpenGenerations, spot: PerfLineSpot, kept: PerfRow): PerfRow {
        val channel = opened.at(spot.generation.path)
        val line = PerfLineReader(channel, spot.start, spot.end).next() ?: throw PerfProjectionChanged()
        val row = decode.decode(line).row
        if (row == null || row.ts != kept.ts) throw PerfProjectionChanged()
        return row
    }
}

/** The generations one read has opened. Closing closes them all, the last opened first: one that fails to close is
 *  reported once the others are closed. */
private class PerfOpenGenerations : AutoCloseable {
    private val channels = LinkedHashMap<Path, FileChannel>()

    fun at(path: Path): FileChannel = channels.getOrPut(path) { FileChannel.open(path, StandardOpenOption.READ) }

    override fun close() = closeEach(channels.values.iterator())

    private fun closeEach(rest: Iterator<FileChannel>) {
        if (rest.hasNext()) rest.next().use { closeEach(rest) }
    }
}
