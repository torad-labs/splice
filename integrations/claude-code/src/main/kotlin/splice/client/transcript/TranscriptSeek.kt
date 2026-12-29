// NEW: Oct 12, 2026 - where in a transcript a moment falls, without reading the file.
//
// A door from a request opens its agent's conversation at that request's place. A week-long agent's transcript runs
// past a gigabyte (1.4 GB seen in practice), so paging back from the end to last Friday is hundreds of reads.
// Records are written in time order, so the place is found by halving the file: each probe reads one record's top-level
// `timestamp` at a line start, and a final window is walked line by line. A record with no timestamp (mode,
// last-prompt and the other bookkeeping kinds) is passed over; one too long to read is treated as no timestamp.
package splice.client.transcript

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

// why: below this many bytes left to halve, walking the lines is cheaper than another probe.
private const val SEEK_WINDOW_BYTES = 256L shl 10

// why: the longest record a probe reads whole; a longer one (a huge tool result) is passed over, not parsed.
private const val SEEK_LINE_BYTES = 8 shl 20

// why: the read-ahead each probe's stream keeps, so one line of a few kilobytes is one read.
private const val SEEK_BUFFER_BYTES = 1 shl 16

/** When a record was written: its top-level timestamp, or null for a record with none or one too long to read. */
private fun interface RecordStamp {
    fun at(bytes: ByteArray?): Long?
}

internal class TranscriptSeek(private val opener: TranscriptOpener, private val parser: TranscriptLineParser) {
    private val records = TranscriptRecords()

    /** The byte offset of the first record in [file] written after [atMs], or the file's end when none was. It is
     *  always a line start, so it is a cursor the page before it reads exactly up to.
     *
     *  The answer so far is always a line start or the file's end. The place probing stops short of is kept apart from
     *  it, because half of a stretch can be any byte: every line that starts between the two has no timestamp. */
    fun after(file: Path, atMs: Long): Long {
        var lo = 0L
        var top = Files.size(file)
        var answer = top
        while (top - lo > SEEK_WINDOW_BYTES) {
            val mid = lo + (top - lo) / 2
            val probe = dated(file, mid, top)
            if (probe != null && probe.atMs <= atMs) {
                lo = probe.end
            } else {
                answer = probe?.start ?: answer
                top = mid
            }
        }
        return walk(file, lo, top, atMs) ?: answer
    }

    /** The first dated record whose line starts at or after [from] and before [limit]. */
    private fun dated(file: Path, from: Long, limit: Long): Dated? = lines(file, from).use { lines ->
        generateSequence(lines::next).takeWhile { it.start < limit }
            .firstNotNullOfOrNull { line -> line.atMs?.let { Dated(line.start, line.end, it) } }
    }

    /** The start of the first record after [atMs] among the lines starting in [from, limit), or null. */
    private fun walk(file: Path, from: Long, limit: Long, atMs: Long): Long? = lines(file, from).use { lines ->
        generateSequence(lines::next).takeWhile { it.start < limit }
            .firstOrNull { line -> line.atMs?.let { it > atMs } == true }?.start
    }

    /** The lines whose start is at or after [from]: read from the byte before it through the end of that byte's line,
     *  so a [from] that is itself a line start keeps its line. The caller closes it; a failure while passing the
     *  partial line closes it here. */
    private fun lines(file: Path, from: Long): Lines {
        val start = (from - 1).coerceAtLeast(0L)
        val lines = Lines(opener.open(file, start), start, RecordStamp(::stamp))
        if (from == 0L) return lines
        try {
            lines.skipPartial()
        } catch (failed: IOException) {
            lines.close()
            throw failed
        }
        return lines
    }

    private fun stamp(bytes: ByteArray?): Long? = bytes?.let(parser::parse)?.let(records::timestamp)

    private data class Dated(val start: Long, val end: Long, val atMs: Long)

    /** A whole line: where it starts, where the next begins, and its record's timestamp when it has one. */
    private data class Line(val start: Long, val end: Long, val atMs: Long?)

    /** The lines of a file from a byte offset, each with where it starts and where the next begins. */
    private class Lines(
        stream: InputStream,
        private var at: Long,
        private val stampOf: RecordStamp,
    ) : AutoCloseable {
        private val input = BufferedInputStream(stream, SEEK_BUFFER_BYTES)

        /** Passes the rest of the line [at] falls inside, so the next line read starts a record. */
        fun skipPartial() {
            var b = input.read()
            while (b >= 0) {
                at += 1
                if (b == '\n'.code) return
                b = input.read()
            }
        }

        /** The next whole line, undated when it is longer than a probe reads; null at the file's end. */
        fun next(): Line? {
            val start = at
            val buffer = ByteArrayOutputStream()
            var kept = true
            var b = input.read()
            while (b >= 0 && b != '\n'.code) {
                at += 1
                if (kept && buffer.size() < SEEK_LINE_BYTES) buffer.write(b) else kept = false
                b = input.read()
            }
            if (b < 0 && at == start) return null
            if (b >= 0) at += 1
            return Line(start, at, stampOf.at(if (kept) buffer.toByteArray() else null))
        }

        override fun close() = input.close()
    }
}
