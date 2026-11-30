// NEW: V4-457 bounded content-addressed daily trace body pack.
// 2026-10-05: it writes the v2 store only, each chunk a zstd frame, deduplicated on the raw chunk's digest. A pack
// that reaches its budget says so once in daemon.log.
// 2026-10-25: a chunk is stored from its chunker's buffer under the digest the chunker took, and copied only when
// the pack does not hold it yet. Every chunk was copied before put looked it up, and the pack holds nearly every chunk
// of a conversation's history.
package splice.head.trace.body

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import splice.core.memory.HeapCapacityException
import splice.core.storage.DayBodyBudget
import splice.core.storage.DayBodyCapacityException
import splice.core.storage.TRACE_BODY_MAX_BYTES
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

private val FORMAT = TracePackFormat.V2
private val HEADER_BYTES = FORMAT.headerBytes

// why: the single file lane must not wait indefinitely for another process's pack writer.
private const val TRACE_PACK_LOCK_WAIT_MS = 1_000L

// why: a ten-millisecond poll bounds lock acquisition overhead on the single file lane.
private const val TRACE_PACK_LOCK_POLL_MS = 10L

// why: one read of a reused entry's stored bytes; a chunk larger than this is checked in several reads.
private const val TRACE_PACK_SCRATCH_BYTES = 16_384
private val HEX = HexFormat.of()

/** Capacity is a stored omission marker, not an I/O failure or a successful partial literal. */
internal class TracePackFull(
    val reason: String = "shared rolling trace body budget exhausted",
    cause: Throwable? = null,
) : IOException(reason, cause)

/** Says once per pack file why new bodies were refused, while already stored bodies remain reusable. */
internal class TracePackFullLog(private val log: LogSink, private val maxBytes: Long) {
    private var logged: Path? = null

    fun full(file: Path, reason: String) {
        if (file == logged) return
        logged = file
        log(
            "[trace] $file: $reason; shared body budget ${maxBytes}B, stored bodies remain reusable\n",
        )
    }
}

/** Append-only content-addressed binary entries. The OS page cache, not per-entry force, owns durability. */
internal class TraceBodyPack(
    val file: Path,
    private val index: TracePackIndex,
    maxBytes: Long = TRACE_BODY_MAX_BYTES,
    private val budget: DayBodyBudget = DayBodyBudget(maxBytes),
) : AutoCloseable {
    private val channel = FileChannel.open(
        file,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS,
    )
    private var held: FileLock? = null

    // The read buffer for checking a reused entry's stored bytes; the file lock makes this pack one writer's.
    private val scratch = ByteBuffer.allocate(TRACE_PACK_SCRATCH_BYTES)

    init {
        var ready = false
        Cancellables.withCleanup({ if (!ready) close() }) {
            held = acquire()
            refresh()
            ready = true
        }
    }

    /** Weakly cached literals are reusable only while every referenced entry still matches its bytes. */
    fun cached(text: String): JsonArray? =
        index.literals[text]?.takeIf { parts -> parts.all { current(it as JsonObject) } }

    /** Where [text] resumes after the stored chunks it shares with a recent literal, or null to encode it whole. */
    fun resume(text: String): TraceLiteralResume? = index.recent.resume(text, this)

    /** [part] still names a whole entry of this pack under its digest, after any truncate and regrow, and the entry's
     *  stored payload is intact. Trace cost (Oct 13): an entry this writer appended, or already decoded and verified,
     *  is checked by the CRC32C of its stored bytes against the one the index took then, never decoded and hashed
     *  again; any other is decoded and hashed once, which records its CRC32C. A payload that changed under its header
     *  is not current, so the dedup write that asked appends a fresh copy, and the index names that copy from then on. */
    fun current(part: JsonObject): Boolean {
        val offset = part.getValue("offset").jsonPrimitive.long
        val hash = checkNotNull(JsonScalars.str(part["hash"]))
        val entry = TracePackBytes.entry(channel, FORMAT, offset, part.getValue("bytes").jsonPrimitive.int, hash)
            ?: return false
        val known = index.check(hash, offset)
        if (known != 0) return TracePackBytes.checksum(channel, offset, entry.stored, scratch) == known
        val stored = TracePackBytes.read(channel, offset, entry.stored)
        val check = TracePackBytes.checksum(stored)
        val intact = FORMAT.decode(stored, entry.raw)?.let(TracePackBytes::hashOf) == hash
        if (intact) index.verified(hash, offset, check)
        return intact
    }

    /** Stores bytes[0, length), whose SHA-256 is [digest], as one entry, or names the current entry that already holds
     *  them, with no copy. A new chunk is copied for its zstd frame under a heap reservation of its length, so the
     *  caller may refill [bytes] once this returns. */
    fun put(bytes: ByteArray, length: Int = bytes.size, digest: ByteArray = sha256(bytes, length)): JsonObject {
        val hash = HEX.formatHex(digest)
        index.offset(hash)?.let { offset -> reference(hash, offset, length).takeIf(::current)?.let { return it } }
        val copy = index.heap.reserve(length.toLong()) ?: throw HeapCapacityException()
        val (header, stored) = copy.use { FORMAT.encode(bytes.copyOf(length), digest) }
        val offset = index.end + HEADER_BYTES
        try {
            budget.admit(file, HEADER_BYTES + stored.size.toLong())
        } catch (capacity: DayBodyCapacityException) {
            throw TracePackFull(capacity.reason, capacity)
        }
        index.admit()
        channel.position(index.end)
        TracePackBytes.write(channel, header)
        TracePackBytes.write(channel, stored)
        val part = reference(hash, offset, length)
        index.end = offset + stored.size
        index.tail = part
        if (!index.full) index.put(hash, offset, TracePackBytes.checksum(stored))
        return part
    }

    /** Records that the chunk [length] bytes long digesting to [digest] followed [previous]'s (TracePackIndex). */
    fun follow(previous: String, digest: ByteArray, length: Int) {
        index.follow(previous, digest, length)
    }

    /** The follower last recorded for [hash]'s chunk, or 0 for none (TracePackIndex.follower). */
    fun follower(hash: String): Long = index.follower(hash)

    override fun close() {
        Cancellables.withCleanup({ channel.close() }) { held?.release() }
    }

    private fun acquire(): FileLock {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TRACE_PACK_LOCK_WAIT_MS)
        while (true) {
            val lock = try {
                channel.tryLock()
            } catch (failure: OverlappingFileLockException) {
                HandledFailures.record("trace_body_pack.try_lock", failure, LogSink {})
                null
            }
            if (lock != null) return lock
            if (System.nanoTime() >= until) throw IOException("trace body chunk writer lock timed out: $file")
            Thread.sleep(TRACE_PACK_LOCK_POLL_MS)
        }
    }

    private fun refresh() {
        val generation = TracePackBytes.initialize(channel, FORMAT)
        val tailLost = index.tail?.let { !current(it) } == true
        val changed = generation != index.generation || index.end > channel.size()
        if (changed || tailLost) {
            index.clear()
            index.end = TRACE_PACK_START_BYTES.toLong()
            index.tail = null
            index.generation = generation
        }
        while (index.end < channel.size()) {
            if (!scanEntry()) break
        }
    }

    /** An unreferenced incomplete final entry is healed before the next append, never fused into it. */
    private fun scanEntry(): Boolean {
        val offset = index.end + HEADER_BYTES
        val entry = FORMAT.entry(channel, offset)
        if (entry == null) {
            channel.truncate(index.end)
            return false
        }
        val part = reference(entry.hash, offset, entry.raw)
        if (!index.full) {
            index.admit()
            index.putIfAbsent(entry.hash, offset)
        }
        index.end = offset + entry.stored
        index.tail = part
        return true
    }

    private fun reference(hash: String, offset: Long, length: Int): JsonObject = buildJsonObject {
        put("hash", hash)
        put("offset", offset)
        put("bytes", length)
    }

    /** The SHA-256 of bytes[0, length), for a caller that has not taken it. */
    private fun sha256(bytes: ByteArray, length: Int): ByteArray =
        MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest()
}
