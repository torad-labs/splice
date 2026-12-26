// NEW: V4-286 — the daemon-start sweep of a removed head's files says what it did. A trace day it could
// not delete was logged as deleted, a trace dir it could not list was read as empty in silence, and a
// file named for a date not on the calendar threw out of ofRemovedHeads, which Daemon.start calls
// outside any try, so the daemon did not start.
package splice.app.head

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.kept.CodeModeLiveStores
import splice.app.control.kept.NoLiveCodeModeStores
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.core.util.LogSink
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.StatePaths
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList

class HeadKeptFilesTest {

    @TempDir
    lateinit var tmp: Path

    private val lines = CopyOnWriteArrayList<String>()
    private val paths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }

    private fun kept(liveCodeMode: CodeModeLiveStores = NoLiveCodeModeStores()) =
        HeadKeptFiles(paths, LogSink { lines += it }, liveCodeMode)

    private fun seed(file: Path): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, "{}\n")
        return file
    }

    /** [block] with [dir] held at [mode], restored to owner rwx after; skipped where the mode does not bind. */
    private fun withMode(dir: Path, mode: String, block: () -> Unit) {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(mode))
        try {
            assumeFalse(Files.isWritable(dir) && Files.isReadable(dir), "root reads and writes whatever the mode")
            block()
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun stubLiveStore(): CodeModeKeptStore = object : CodeModeKeptStore {
        override fun census(): CodeModeKeptCensus = CodeModeKeptCensus(0, 0, null)
        override fun trimBefore(beforeMs: Long) = Unit
        override fun clear() = Unit
    }

    @Test
    fun `a removed head's trace day that could not be deleted is logged as still there, never as deleted`() {
        val day = seed(paths.traceDir.resolve("gone-2026-09-18.jsonl"))
        // The lock exists before chmod, so this control reaches deletion, not lock creation.
        Files.createFile(paths.traceDir.resolve("gone.days.lock"))
        Files.createFile(paths.traceDir.resolve("directory.days.lock"))

        withMode(paths.traceDir, "r-x------") { kept().ofRemovedHeads(emptySet()) }

        assertTrue(Files.exists(day))
        assertFalse(lines.any { it.contains("trace day file(s) deleted") }, "nothing was deleted: $lines")
        assertTrue(lines.any { it.startsWith("[gone] trace file $day could not be deleted (") }, "$lines")
    }

    @Test
    fun `a trace dir that cannot be listed is logged at the start, never read as holding nothing`() {
        seed(paths.traceDir.resolve("gone-2026-09-18.jsonl"))

        withMode(paths.traceDir, "-wx------") { kept().ofRemovedHeads(emptySet()) }

        assertTrue(lines.any { it.startsWith("[kept-files] ${paths.traceDir} could not be listed (") }, "$lines")
    }

    @Test
    fun `a removed head's own state dir goes whole at the start, and a head still in splice toml keeps its own`() {
        val gone = seed(paths.headsDir.resolve("gone/reasoning/splice-0123.jsonl"))
        val kept = seed(paths.headsDir.resolve("claudex/reasoning/splice-4567.jsonl"))

        kept().ofRemovedHeads(setOf("claudex"))

        assertFalse(Files.exists(paths.headsDir.resolve("gone")), "the removed head's dir stayed: $lines")
        assertTrue(Files.exists(kept))
        assertTrue(lines.contains("[gone] head state deleted: the head is no longer in splice.toml\n"), "$lines")
        assertFalse(Files.exists(gone))
    }

    @Test
    fun `while a part of splice toml is off nothing of a missing head is deleted, and a clean file sweeps it`() {
        val state = seed(paths.headsDir.resolve("work/reasoning/splice-0123.jsonl"))
        val day = seed(paths.traceDir.resolve("work-2026-09-18.jsonl"))
        val scripts = seed(paths.stateDir.resolve("work$CODE_MODE_STATE_SUFFIX"))
        val holding = HeadKeptFiles(paths, LogSink { lines += it }, keeps = true)

        holding.ofRemovedHeads(setOf("claudex"))
        holding.atStart("work", codeMode = false, trace = false, traceWritten = null)

        listOf(state, day, scripts).forEach { assertTrue(Files.exists(it), "$it: $lines") }
        assertTrue(lines.any { "because a part of splice.toml is off" in it }, "$lines")

        kept().ofRemovedHeads(setOf("claudex"))
        listOf(state, day, scripts).forEach { assertFalse(Files.exists(it), "$it: $lines") }
    }

    @Test
    fun `a file named for a date not on the calendar does not stop the start, and the head's days still go`() {
        val notADay = seed(paths.traceDir.resolve("gone-2026-02-29.jsonl"))
        val day = seed(paths.traceDir.resolve("gone-2026-09-18.jsonl"))

        kept().ofRemovedHeads(emptySet())

        assertFalse(Files.exists(day), "the removed head's trace day went: $lines")
        assertTrue(Files.exists(notADay), "a name that is no day is not a trace day")
    }

    @Test
    fun `booksAtStart refuses to delete a code-mode store that is open in-process`() {
        val dir = paths.headsDir.resolve("claudex").resolve(CODE_MODE_DIR)
        val db = seed(dir.resolve("code-mode.db"))
        val wal = seed(dir.resolve("code-mode.db-wal"))
        val shm = seed(dir.resolve("code-mode.db-shm"))
        val legacy = seed(paths.stateDir.resolve("claudex$CODE_MODE_STATE_SUFFIX"))
        val live = object : CodeModeLiveStores {
            override fun open(): Map<String, CodeModeKeptStore> = mapOf("claudex" to stubLiveStore())
        }

        kept(live).booksAtStart("claudex", codeMode = false)

        assertTrue(Files.exists(db) && Files.exists(wal) && Files.exists(shm), "open DB and sidecars must stay")
        assertTrue(Files.exists(legacy), "legacy file stays when store removal is refused")
        assertTrue(lines.any { it.contains("[claudex] code-mode state kept (code-mode store is open)") }, "$lines")
    }

    @Test
    fun `ofRemovedHeads spares a handover-held code-mode store while still removing sibling head state`() {
        val dir = paths.headsDir.resolve("gone").resolve(CODE_MODE_DIR)
        val digest = "a".repeat(64)
        val journal = seed(dir.resolve("$digest.jsonl"))
        val db = seed(dir.resolve("code-mode.db"))
        val wal = seed(dir.resolve("code-mode.db-wal"))
        val hold = dir.resolve("$digest.held")
        val reasoning = seed(paths.headsDir.resolve("gone/reasoning/splice-0123.jsonl"))

        FileChannel.open(hold, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = checkNotNull(channel.tryLock())
            try {
                kept().ofRemovedHeads(emptySet())
            } finally {
                lock.release()
            }
        }

        assertTrue(Files.exists(journal) && Files.exists(db) && Files.exists(wal), "held code-mode store must stay")
        assertFalse(Files.exists(reasoning), "sibling non-code-mode state of the removed head still goes")
        assertTrue(lines.any { it.contains("[gone] code-mode state kept (") }, "$lines")
        assertFalse(lines.any { it.contains("[gone] head state deleted:") }, "must not claim full head deletion")
    }

    @Test
    fun `closed code-mode store removal cleans up journals, sidecars, backups, downgrade copies, and legacy file`() {
        val dir = paths.headsDir.resolve("plain").resolve(CODE_MODE_DIR)
        val legacy = seed(paths.stateDir.resolve("plain$CODE_MODE_STATE_SUFFIX"))
        seed(dir.resolve("${"b".repeat(64)}.jsonl"))
        seed(dir.resolve("${"b".repeat(64)}.jsonl.lock"))
        seed(dir.resolve("let-go.json"))
        seed(dir.resolve("history/${"b".repeat(64)}.jsonl"))
        seed(dir.resolve("code-mode.db"))
        seed(dir.resolve("code-mode.db-wal"))
        seed(dir.resolve("code-mode.db-shm"))
        seed(dir.resolve("code-mode.db-journal"))
        seed(dir.resolve("backups/snap.db"))
        seed(dir.resolve("backups/snap.db-wal"))
        seed(dir.resolve("downgrade/export.json"))

        kept().booksAtStart("plain", codeMode = false)

        assertFalse(Files.exists(legacy), "legacy file removed")
        assertFalse(Files.exists(dir), "closed store dir and all sidecars/backups/downgrade copies removed")
        assertTrue(lines.contains("[plain] code-mode state deleted: code mode is off\n"), "$lines")
        assertTrue(lines.contains("[plain] code-mode conversations deleted: code mode is off\n"), "$lines")
    }
}
