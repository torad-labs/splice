// NEW: Oct 12, 2026 — a session with no registry name is known by its transcript title or work summary
// (custom-title, agent-name, ai-title, summary), falling back to the first line of the first real message
// its person sent, cut to a readable length and held by file stamp.
package splice.client.transcript

import splice.core.session.transcript.KIND_TAKEN_BACK
import splice.core.session.transcript.TranscriptRole
import splice.storage.io.FileIdentity
import splice.storage.io.FileStat
import java.nio.file.Path
import java.nio.file.attribute.FileTime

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
        val stamp = stamp(key)
        val cached = synchronized(held) { held[key] }
        if (cached != null && cached.stamp == stamp) return cached.title?.text
        val next = if (cached != null && grew(cached.stamp, stamp)) {
            refresh(key, cached, stamp)
        } else {
            scan(key, stamp.size)
        }
        val entry = Held(stamp, next)
        synchronized(held) {
            held.remove(key)
            held[key] = entry
            if (held.size > TITLE_HELD_FILES) held.remove(held.keys.first())
        }
        return entry.title?.text
    }

    private fun grew(previous: Stamp, now: Stamp): Boolean =
        previous.identity != null && previous.identity == now.identity && now.size > previous.size

    private fun stamp(file: Path): Stamp {
        val attrs = FileStat(file, "size,lastModifiedTime")
        return Stamp(attrs["size"] as Long, attrs["lastModifiedTime"] as FileTime, attrs.identity)
    }

    /** Reads only the newly appended bytes (capped at [TITLE_TAIL_BYTES]) to catch live renames or summaries;
     *  falls back to a full scan only when no title has been found yet. */
    private fun refresh(file: Path, cached: Held, now: Stamp): PickedTitle? {
        val start = maxOf(cached.stamp.size, now.size - TITLE_TAIL_BYTES)
        val delta = readSlice(file, start, (now.size - start).toInt(), skipPartial = start > cached.stamp.size)
            ?: return cached.title
        val merged = records.prefer(records.metadataIn(delta), cached.title)
        return merged ?: scan(file, now.size)
    }

    private fun scan(file: Path, size: Long): PickedTitle? = when {
        size <= 0L -> null
        size <= TITLE_FIRST_WINDOW_BYTES -> scanWhole(file, size.toInt())
        else -> scanTailThenHead(file, size)
    }

    private fun scanWhole(file: Path, size: Int): PickedTitle? {
        val bytes = readSlice(file, 0L, size, skipPartial = false) ?: return null
        return records.metadataIn(bytes) ?: promptIn(bytes)
    }

    private fun scanTailThenHead(file: Path, size: Long): PickedTitle? {
        val tailBytes = readSlice(file, size - TITLE_TAIL_BYTES, TITLE_TAIL_BYTES, skipPartial = true)
        val tailMeta = tailBytes?.let(records::metadataIn)
        return if (tailMeta?.source == TitleSource.CUSTOM_TITLE) {
            tailMeta
        } else {
            records.prefer(tailMeta, scanHead(file, size, needPrompt = tailMeta == null))
        }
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

    private fun readSlice(file: Path, offset: Long, count: Int, skipPartial: Boolean): ByteArray? {
        if (count <= 0) return ByteArray(0)
        val bytes = opener.open(file, offset).use { it.readNBytes(count) }
        return if (bytes.size != count) {
            null
        } else if (!skipPartial) {
            bytes
        } else {
            val nl = bytes.indexOf('\n'.code.toByte())
            if (nl < 0) ByteArray(0) else bytes.copyOfRange(nl + 1, bytes.size)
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

    private data class Stamp(val size: Long, val modified: FileTime, val identity: FileIdentity?)
    private data class Held(val stamp: Stamp, val title: PickedTitle?)
}
