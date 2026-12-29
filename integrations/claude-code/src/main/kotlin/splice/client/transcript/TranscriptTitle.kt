// NEW: Oct 12, 2026 — a session with no registry name is known by its transcript title or work summary
// (custom-title, agent-name, ai-title, summary), falling back to the first line of the first real message
// its person sent, cut to a readable length and held by file stamp.
package splice.client.transcript

import splice.core.session.transcript.KIND_TAKEN_BACK
import splice.core.session.transcript.TranscriptRole
import java.nio.file.Path

// why: the first message is at the head of the file; the head is read in doubling windows so a transcript whose first
// line is a large paste is still read whole, and no card poll ever walks past the ceiling.
private const val TITLE_FIRST_WINDOW_BYTES = 64 shl 10

// why: custom-title, agent-name, ai-title and summary records are appended near the tail; a bounded 64 KiB tail read
// catches live renames and auto-generated summaries without ever scanning a multi-megabyte transcript middle.
private const val TITLE_TAIL_BYTES = 64 shl 10

// why: the ceiling on that doubling: a first message larger than this is not a heading worth the read, and the
// card simply has no title rather than a poll that walks megabytes.
private const val TITLE_MAX_BYTES = 2 shl 20

// why: only recent sessions are retained, but at least every unnamed row one /api/sessions listing reads. The rows are
// read in the same order every 5 s poll, and a first-in-first-out hold smaller than the list drops each title just
// before it is asked for again: at 256 for over 256 unnamed rows, every title was read from its file every poll, the
// class 137738b02 fixed for the tail (Oct 13). An entry is one title of at most 80 characters.
private const val TITLE_HELD_FILES = 1024

/** The title of one transcript. Unchanged polls read zero bytes; grown files scan only the newly appended tail
 *  window for newer custom-title / agent-name / ai-title / summary records without re-reading the head. */
internal class TranscriptTitle(
    private val opener: TranscriptOpener,
    private val parser: TranscriptLineParser,
    private val redaction: TranscriptRedaction,
) {
    private val records = TranscriptTitleRecords(parser, redaction)
    private val held = LinkedHashMap<Path, Held>()

    fun read(file: Path): String? {
        val key = file.toRealPath()
        val stamp = ReadStat(key).stamp
        val cached = synchronized(held) { held[key] }
        if (cached != null && cached.stamp == stamp) return cached.found.title?.text
        val found = if (cached != null && grew(cached.stamp, stamp)) {
            refresh(key, cached, stamp)
        } else {
            scan(key, stamp.size)
        }
        val entry = Held(stamp, found)
        synchronized(held) {
            held.remove(key)
            held[key] = entry
            if (held.size > TITLE_HELD_FILES) held.remove(held.keys.first())
        }
        return entry.found.title?.text
    }

    private fun grew(previous: ReadStamp, now: ReadStamp): Boolean =
        previous.identity != null && previous.identity == now.identity && now.size > previous.size

    /** Reads only the bytes after the last whole row read (capped at [TITLE_TAIL_BYTES]) to catch live renames or
     *  summaries; falls back to a full scan only when no title has been found yet. A row the last poll caught half
     *  written is read again from its start. */
    private fun refresh(file: Path, cached: Held, now: ReadStamp): Reading {
        val held = cached.found
        val start = maxOf(held.next, now.size - TITLE_TAIL_BYTES)
        val rows = readSlice(file, start, (now.size - start).toInt(), skipPartial = start > held.next) ?: return held
        val title = records.prefer(records.metadataIn(rows.bytes), held.title) ?: return scan(file, now.size)
        return Reading(title, rows.next ?: held.next)
    }

    private fun scan(file: Path, size: Long): Reading = when {
        size <= 0L -> Reading(null, 0L)
        size <= TITLE_FIRST_WINDOW_BYTES -> scanWhole(file, size.toInt())
        else -> scanTailThenHead(file, size)
    }

    private fun scanWhole(file: Path, size: Int): Reading {
        val rows = readSlice(file, 0L, size, skipPartial = false) ?: return Reading(null, 0L)
        return Reading(records.metadataIn(rows.bytes) ?: promptIn(rows.bytes), rows.next ?: 0L)
    }

    private fun scanTailThenHead(file: Path, size: Long): Reading {
        val tail = readSlice(file, size - TITLE_TAIL_BYTES, TITLE_TAIL_BYTES, skipPartial = true)
        val tailMeta = tail?.let { records.metadataIn(it.bytes) }
        val title = if (tailMeta?.source == TitleSource.CUSTOM_TITLE) {
            tailMeta
        } else {
            records.prefer(tailMeta, scanHead(file, size, needPrompt = tailMeta == null))
        }
        return Reading(title, tail?.next ?: 0L)
    }

    private fun scanHead(file: Path, size: Long, needPrompt: Boolean): PickedTitle? {
        var window = TITLE_FIRST_WINDOW_BYTES.toLong()
        var found: PickedTitle? = null
        var exhausted = false
        while (found == null && !exhausted) {
            val count = minOf(size, window, TITLE_MAX_BYTES.toLong()).toInt()
            val clean = readHeadWindow(file, count, whole = count.toLong() == size)
            if (clean == null) {
                exhausted = true
            } else {
                found = pickFromHead(clean, needPrompt)
                exhausted = count.toLong() == size || count >= TITLE_MAX_BYTES
                window *= 2
            }
        }
        return found
    }

    private fun readHeadWindow(file: Path, count: Int, whole: Boolean): ByteArray? {
        val bytes = opener.open(file, 0).use { it.readNBytes(count) }
        return if (bytes.size != count) {
            null
        } else if (whole) {
            bytes
        } else {
            bytes.copyOf(bytes.lastIndexOf('\n'.code.toByte()) + 1)
        }
    }

    private fun pickFromHead(clean: ByteArray, needPrompt: Boolean): PickedTitle? =
        records.metadataIn(clean) ?: if (needPrompt) promptIn(clean) else null

    /** The rows in [count] bytes from [offset], or null when the file was cut short. With [skipPartial] a row that began
     *  before [offset] is left out; the byte before it says whether one did. */
    private fun readSlice(file: Path, offset: Long, count: Int, skipPartial: Boolean): Rows? {
        val before = if (skipPartial) 1 else 0
        val bytes = opener.open(file, offset - before).use { it.readNBytes(count + before) }
        if (bytes.size != count + before) return null
        val last = bytes.lastIndexOf(TRANSCRIPT_NEWLINE)
        val next = if (last < 0) null else offset - before + last + 1
        val first = bytes.indexOf(TRANSCRIPT_NEWLINE)
        return when {
            !skipPartial -> Rows(bytes, next)
            first < 0 -> Rows(ByteArray(0), null)
            else -> Rows(bytes.copyOfRange(first + 1, bytes.size), next)
        }
    }

    private fun promptIn(bytes: ByteArray): PickedTitle? {
        val assembly = PageAssembly(0, Int.MAX_VALUE, redaction)
        bytes.toString(Charsets.UTF_8).lineSequence()
            .forEach { assembly.accept(parser.parse(it.toByteArray(Charsets.UTF_8))) }
        return assembly.finish()
            .firstOrNull { it.role == TranscriptRole.USER && it.source.kind != KIND_TAKEN_BACK && it.text.isNotBlank() }
            ?.let { records.line(it.text) }
            ?.let { PickedTitle(TitleSource.PROMPT, it) }
    }

    /** The bytes of whole rows and of the one still being written; [next] is where that one starts, or null when no row
     *  ends among them. */
    private data class Rows(val bytes: ByteArray, val next: Long?)

    /** A title, and the offset after the last whole row read for it; 0 when none was. */
    private data class Reading(val title: PickedTitle?, val next: Long)

    private data class Held(val stamp: ReadStamp, val found: Reading)
}
