package splice.head.perf

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.storage.io.PerfWorkBudget
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.math.abs

/** Owner methods run under RequestEvidenceFiles' admission monitor; only commit performs file I/O. */
internal class RequestEvidenceCoverage(
    private val directory: Path,
    private val clock: WallClock,
    private val elapsed: ElapsedClock,
) : AutoCloseable {
    private val active = LinkedHashMap<String, EvidenceProducer>()
    private val intervals = ArrayList<RequestEvidenceInterval>()

    /** The heads this writer was asked to collect, whether or not each could start. */
    private val collected = LinkedHashSet<String>()
    private var bootId = ""
    private val lossEpochs = LinkedHashMap<String, Long>()
    private val retentionEpochs = LinkedHashMap<String, Long>()
    private var lease: PerfWorkBudget.Lease? = null
    private var lock: FileChannel? = null
    private var restored = false
    private var scopeComplete = true
    private var lastAsOf = 0L

    /** Per head, the time before which expiry took evidence away since the last checkpoint. */
    private val expiredBefore = LinkedHashMap<String, Long>()
    private val expiredBeforeRestore = LinkedHashSet<String>()
    private val prefixes = RequestEvidencePrefixes()
    private val expected = LinkedHashSet<String>()

    @Synchronized
    fun start(head: String, bootId: String): Boolean {
        if (collected.size >= RequestEvidenceProofFormat.MAX_HEADS && head !in collected) {
            scopeComplete = false
            return false
        }
        // A head refused below stays in scope without an interval, so its missing coverage is not hidden.
        collected += head
        if (bootId.length > RequestEvidenceProofFormat.MAX_PROOF_BOOT_CHARS || head in active) {
            scopeComplete = false
            return false
        }
        if (lease == null) {
            lease = PerfWorkBudget.acquire(STATE_BYTES, PerfWorkBudget.Kind.EVIDENCE_COVERAGE) ?: return false
            checkNotNull(lease).retain(this, STATE_BYTES)
        }
        this.bootId = bootId
        active[head] = EvidenceProducer(bootId, clock(), elapsed())
        return true
    }

    @Synchronized
    fun fault(head: String?) {
        val selected = active.filterKeys { head == null || it == head }
        for ((name, producer) in selected) {
            lossEpochs[name] = (lossEpochs[name] ?: 0L) + 1L
            intervals.removeAll { it.head == name && it.bootId == producer.bootId }
            producer.fromMs = clock()
            producer.monotonicMs = elapsed()
            producer.faulted = true
        }
    }

    /** [file] is gone, and with it events of its head from before [eventsBeforeMs]. What came later stays covered. */
    @Synchronized
    fun retired(file: Path, eventsBeforeMs: Long) {
        if (lease == null) return
        val name = file.fileName.toString()
        expected.remove(name)
        if (!restored) expiredBeforeRestore += name
        val head = checkNotNull(RequestEvidenceFormat.headOf(name))
        retentionEpochs[head] = (retentionEpochs[head] ?: 0L) + 1L
        expiredBefore[head] = maxOf(expiredBefore[head] ?: 0L, minOf(eventsBeforeMs, clock()))
    }

    @Synchronized
    fun stop(head: String) { active[head]?.stopMs = clock() }
    fun appended(path: Path, line: String) {
        if (lease != null) {
            expected += path.fileName.toString()
            prefixes.appended(path, line)
        }
    }

    @Synchronized
    fun enabled(): Boolean = active.isNotEmpty()

    @Synchronized
    fun boundary(): Long {
        val now = clock()
        for ((head, producer) in active) {
            val drift = abs((now - producer.fromMs) - (elapsed() - producer.monotonicMs))
            if (now < producer.fromMs || drift > CLOCK_DRIFT_MS) fault(head)
        }
        return now
    }

    fun commit(untilMs: Long, files: List<Path>) {
        open()
        restore()
        val available = files.map { it.fileName.toString() }.toSet()
        // Another process deleted these, and when each was last written went with it.
        expected.filter { it !in available }.forEach { retired(directory.resolve(it), clock()) }
        val proof = snapshot(untilMs, prefixes.capture(files))
        val encoded = Json.encodeToString(proof)
        // The limit is the one the reader holds a proof to, in bytes (RequestEvidenceProofFormat.decode). Three bytes
        // a character is the most UTF-8 takes, so a proof under that bound is written uncounted, and one over it is
        // counted. The bound alone used to refuse: a proof is ASCII, so it was refused at a third of the limit,
        // 43,690 characters, and the format's own 256 intervals and 128 segments come to about 53,600 at the name
        // lengths of Nov 13, 2026. That day coverage.json was last written at 43,388 characters with
        // 253 intervals and 71 segments. The folder held 77 segments two hours later, and every hand-over from then
        // said `[perf] cleanup failed: evidence_unsettled`, as 14 had the day before. Nothing else in the journal
        // told of it.
        val oversize = encoded.length * UTF8_BYTES > RequestEvidenceProofFormat.MAX_BYTES &&
            encoded.encodeToByteArray().size > RequestEvidenceProofFormat.MAX_BYTES
        if (oversize) throw IOException("evidence proof size limit")
        SecureFile.writeAtomic0600(directory.resolve(RequestEvidenceProofFormat.COVERAGE_FILE), encoded)
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        synchronized(this) { active.entries.removeIf { (it.value.stopMs ?: Long.MAX_VALUE) <= untilMs } }
    }

    @Synchronized
    private fun snapshot(untilMs: Long, captured: List<RequestEvidencePrefix>): RequestEvidenceProof {
        val heads = scope(captured.map { checkNotNull(RequestEvidenceFormat.headOf(it.fileName)) })
        if (untilMs < lastAsOf) {
            intervals.clear()
            fault(null)
        }
        dropExpired()
        for ((head, producer) in active) {
            if (producer.faulted) intervals.removeAll { it.head == head && it.bootId == producer.bootId }
            val end = minOf(untilMs, producer.stopMs ?: untilMs)
            if (end > producer.fromMs) replace(head, producer, end)
        }
        lastAsOf = untilMs
        return RequestEvidenceProof(
            asOfMs = untilMs,
            heads = heads.toList(),
            intervals = intervals.toList(),
            prefixes = captured,
            lossEpochs = lossEpochs.toMap(),
            retentionEpochs = retentionEpochs.toMap(),
            scopeComplete = scopeComplete,
        )
    }

    /**
     * The collected heads and every other head that still has segments. A name splice.toml no longer has receives no
     * request, so from here on its evidence is whole: it is certified as an idle head until its last segment expires.
     */
    private fun scope(owners: List<String>): Set<String> {
        val heads = collected + owners
        require(heads.size <= RequestEvidenceProofFormat.MAX_HEADS)
        active.keys.retainAll(heads)
        (heads - collected - active.keys).forEach { active[it] = EvidenceProducer(bootId, clock(), elapsed()) }
        intervals.removeAll { it.head !in heads }
        lossEpochs.keys.retainAll(heads)
        retentionEpochs.keys.retainAll(heads)
        return heads
    }

    private fun dropExpired() {
        for ((head, before) in expiredBefore) {
            intervals.replaceAll { if (it.head == head) it.copy(fromMs = maxOf(it.fromMs, before)) else it }
            active[head]?.startNoEarlierThan(before)
        }
        intervals.removeAll { it.untilMs <= it.fromMs }
        expiredBefore.clear()
    }

    private fun replace(head: String, producer: EvidenceProducer, untilMs: Long) {
        intervals.removeAll { it.head == head && it.bootId == producer.bootId && it.fromMs == producer.fromMs }
        intervals += RequestEvidenceInterval(head, producer.bootId, producer.fromMs, untilMs)
        while (intervals.size > RequestEvidenceProofFormat.MAX_INTERVALS) intervals.removeAt(0)
        producer.faulted = false
    }

    private fun open() {
        if (lock != null) return
        if (SecureFile.ownerOnlyDirectory(
                directory,
            ) != null
        ) {
            throw IOException("evidence coverage directory permissions")
        }
        val opened = FileChannel.open(
            directory.resolve("coverage.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        )
        try {
            var overlap: OverlappingFileLockException? = null
            val held = try {
                opened.tryLock() != null
            } catch (failure: OverlappingFileLockException) {
                overlap = failure
                false
            }
            if (!held) throw IOException("evidence coverage writer busy", overlap)
            lock = opened
        } finally {
            if (lock !== opened) opened.close()
        }
    }

    private fun restore() {
        if (restored) return
        val path = directory.resolve(RequestEvidenceProofFormat.COVERAGE_FILE)
        if (Files.exists(path)) {
            val bytes = Files.newInputStream(path).use { it.readNBytes(RequestEvidenceProofFormat.MAX_BYTES + 1) }
            if (bytes.size > RequestEvidenceProofFormat.MAX_BYTES) throw IOException("evidence proof size limit")
            val old = RequestEvidenceProofFormat.decode(bytes)
            require(old.schemaVersion == 1 && old.intervals.size <= RequestEvidenceProofFormat.MAX_INTERVALS)
            restore(old)
        }
        restored = true
    }

    private fun restore(old: RequestEvidenceProof) {
        synchronized(this) {
            old.lossEpochs.forEach { (head, count) -> lossEpochs[head] = count + (lossEpochs[head] ?: 0L) }
            old.retentionEpochs.forEach { (head, count) ->
                retentionEpochs[head] = count + (retentionEpochs[head] ?: 0L)
            }
            intervals.addAll(old.intervals)
            expected.addAll(old.prefixes.map { it.fileName } - expiredBeforeRestore)
            expiredBeforeRestore.clear()
            lastAsOf = old.asOfMs
        }
    }

    @Synchronized
    override fun close() {
        lock?.close()
        lock = null
        prefixes.clear()
        expected.clear()
        active.clear()
        intervals.clear()
        collected.clear()
        lossEpochs.clear()
        retentionEpochs.clear()
        expiredBefore.clear()
        expiredBeforeRestore.clear()
        PerfWorkBudget.release(this)
        lease = null
    }
}

private data class EvidenceProducer(
    val bootId: String,
    var fromMs: Long,
    var monotonicMs: Long,
    var stopMs: Long? = null,
    var faulted: Boolean = false,
) {
    /** The two clocks move together, so the drift between them still reads the same. */
    fun startNoEarlierThan(ms: Long) {
        val skipped = (ms - fromMs).coerceAtLeast(0L)
        fromMs += skipped
        monotonicMs += skipped
    }
}

// Reserve 512 KiB for producer intervals, head membership and loss epochs until the evidence owner closes.
private const val STATE_BYTES = 512L * 1_024

// Invalidate coverage when wall and monotonic progress disagree by more than one second instead of filling a clock gap.
private const val CLOCK_DRIFT_MS = 1_000L

// why: three UTF-8 bytes per UTF-16 code unit is the most an encoded receipt takes, so a receipt under the limit at
// that rate needs no count of its bytes.
private const val UTF8_BYTES = 3L
