// The two kept stores Settings > Your data counts and clears: code mode work and parked compaction summaries.
// Each is counted, cleared and counted again, on files written the way their stores write them. The history cut that
// reaches the files kept beside them (reasoning, assistant phases) is read here too, by what it leaves on the disk.
package splice.app.control.kept

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.mount.KeptHistoryStores
import splice.codemode.bridge.state.kept.CodeModeKeptCensus
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.storage.config.ASSISTANT_PHASES_DIR
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.REASONING_DIR
import splice.storage.config.StatePaths
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime

class KeptStoresTest {
    private fun write(file: Path, text: String, modifiedMs: Long): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMs))
        return file
    }

    @Test
    fun `code mode work is counted across heads, including a head no longer configured, then cleared`(
        @TempDir tmp: Path,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        write(paths.headsDir.resolve("claudex").resolve(CODE_MODE_DIR).resolve("a.json"), "12345", 2_000)
        write(paths.headsDir.resolve("claudex").resolve(CODE_MODE_DIR).resolve("b.json"), "123", 5_000)
        write(paths.headsDir.resolve("gone-head").resolve(CODE_MODE_DIR).resolve("c.json"), "12", 3_000)
        write(paths.stateDir.resolve("claudex$CODE_MODE_STATE_SUFFIX"), "1234", 1_000)
        // Not code mode work: the same head's other kept store must be left alone.
        val reasoning = write(paths.headsDir.resolve("claudex").resolve("reasoning").resolve("r.json"), "zz", 1_000)
        val store = CodeModeKept(paths)

        assertEquals(StoreHeld(files = 4, bytes = 14, oldestMs = 1_000), store.held())
        assertNull(store.clear())
        assertEquals(StoreHeld(files = 0, bytes = 0, oldestMs = null), store.held())
        assertTrue(Files.exists(reasoning), "clearing code mode work must not touch reasoning")
    }

    @Test
    fun `live open code mode stores handle census, clear, and trim via repository without external unlinking`(
        @TempDir tmp: Path,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val liveDir = paths.headsDir.resolve("claudex").resolve(CODE_MODE_DIR)
        val liveDb = write(liveDir.resolve("code-mode.db"), "12345", 1_000)
        val liveWal = write(liveDir.resolve("code-mode.db-wal"), "123", 1_000)
        val closedOld = write(paths.headsDir.resolve("gone").resolve(CODE_MODE_DIR).resolve("old.json"), "12", 1_000)
        val trimmedAt = mutableListOf<Long>()
        var cleared = false
        val liveRepo = object : CodeModeKeptStore {
            // Unlike what the head's own files on disk add up to, so a count taken from the disk reads differently.
            override fun census(): CodeModeKeptCensus = CodeModeKeptCensus(files = 7, bytes = 700, oldestMs = 500)

            override fun trimBefore(beforeMs: Long) {
                trimmedAt += beforeMs
            }

            override fun clear() {
                cleared = true
            }
        }
        val liveLookup = object : CodeModeLiveStores {
            override fun open(): Map<String, CodeModeKeptStore> = mapOf("claudex" to liveRepo)
        }

        val kept = CodeModeKept(paths, liveLookup)
        assertEquals(StoreHeld(files = 8, bytes = 702, oldestMs = 500), kept.held(), "live census plus closed file")

        val history = KeptHistoryStores(paths, liveLookup)
        assertNull(history.trimBefore(5_000))
        assertEquals(listOf(5_000L), trimmedAt, "live head trim routes through repository")
        assertTrue(Files.exists(liveDb) && Files.exists(liveWal), "live DB and WAL are never unlinked externally")
        assertTrue(Files.notExists(closedOld), "closed head's old file is still trimmed")

        assertNull(kept.clear())
        assertTrue(cleared, "live head clear routes through repository")
        assertTrue(Files.exists(liveDb) && Files.exists(liveWal), "clear delegates to live repository without unlink")
    }

    @Test
    fun `closed-store trim keeps SQLite DB and WAL sidecars atomic and spares handover-held conversations`(
        @TempDir tmp: Path,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val dir = paths.headsDir.resolve("offline").resolve(CODE_MODE_DIR)
        val db = write(dir.resolve("code-mode.db"), "db", 1_000)
        val wal = write(dir.resolve("code-mode.db-wal"), "wal", 9_000)
        val shm = write(dir.resolve("code-mode.db-shm"), "shm", 1_000)
        val digest = "c".repeat(64)
        val heldJournal = write(dir.resolve("$digest.jsonl"), "held", 1_000)
        val hold = dir.resolve("$digest.held")
        val stores = KeptHistoryStores(paths)

        FileChannel.open(hold, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = checkNotNull(channel.tryLock())
            try {
                assertNull(stores.trimBefore(5_000))
                assertTrue(Files.exists(db) && Files.exists(wal) && Files.exists(shm), "newer WAL keeps whole DB unit")
                assertTrue(Files.exists(heldJournal), "active .held lock spares held conversation")

                assertNull(CodeModeKept(paths).clear())
                assertFalse(Files.exists(db) || Files.exists(wal) || Files.exists(shm), "clear removes closed DB unit")
                assertTrue(Files.exists(heldJournal), "clear still spares actively held conversation")
            } finally {
                lock.release()
            }
        }
    }

    @Test
    fun `a history cut removes the assistant phases it removes the reasoning of, and a clear leaves none`(
        @TempDir tmp: Path,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val claudex = paths.headsDir.resolve("claudex")
        val oldPhases = write(claudex.resolve(ASSISTANT_PHASES_DIR).resolve("splice-a.jsonl"), "12345", 1_000)
        val oldLock = write(claudex.resolve(ASSISTANT_PHASES_DIR).resolve("splice-a.jsonl.lock"), "", 1_000)
        val newPhases = write(claudex.resolve(ASSISTANT_PHASES_DIR).resolve("splice-b.jsonl"), "123", 9_000)
        val oldReasoning = write(claudex.resolve(REASONING_DIR).resolve("splice-a.jsonl"), "12", 1_000)
        val gone = paths.headsDir.resolve("gone-head").resolve(ASSISTANT_PHASES_DIR).resolve("c.jsonl")
        val goneHead = write(gone, "1", 2_000)
        val stores = KeptHistoryStores(paths)

        assertNull(stores.trimBefore(5_000))
        assertTrue(Files.notExists(oldPhases) && Files.notExists(oldLock), "phases last written before the cut go")
        assertTrue(Files.notExists(goneHead), "a head no longer in splice.toml is cut too")
        assertTrue(Files.notExists(oldReasoning))
        assertTrue(Files.exists(newPhases), "phases written after the cut stay")

        assertNull(stores.trimBefore(Long.MAX_VALUE))
        assertTrue(Files.notExists(newPhases), "a clear leaves no phase file")
    }

    @Test
    fun `a install that never used code mode holds nothing and clears without a failure`(@TempDir tmp: Path) {
        val store = CodeModeKept(StatePaths(baseOverride = tmp.resolve("state")))

        assertEquals(StoreHeld(0, 0, null), store.held())
        assertNull(store.clear())
    }

    @Test
    fun `parked compaction summaries are counted per head, then cleared`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        write(paths.compactionRecordingsDir("claudex").resolve("one.json"), "abcd", 4_000)
        write(paths.compactionRecordingsDir("claudex").resolve("two.json"), "ef", 9_000)
        write(paths.compactionRecordingsDir("gone-head").resolve("three.json"), "ghi", 6_000)
        val store = CompactionSummariesKept(paths)

        assertEquals(StoreHeld(files = 3, bytes = 9, oldestMs = 4_000), store.held())
        assertNull(store.clear())
        assertEquals(StoreHeld(files = 0, bytes = 0, oldestMs = null), store.held())
    }

    @Test
    fun `a store that cannot be read says so instead of counting part of it`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val dir = paths.compactionRecordingsDir("claudex")
        write(dir.resolve("one.json"), "abcd", 1_000)
        Files.setPosixFilePermissions(dir, emptySet())
        try {
            assumeFalse(Files.isReadable(dir), "this account reads a folder whatever its mode")
            val store = CompactionSummariesKept(paths)
            val failure = runCatching { store.held() }.exceptionOrNull()
            assertTrue(failure != null, "an unreadable directory must throw, not count zero")
            assertTrue(store.clear()?.startsWith("compaction summaries:") == true)
        } finally {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }
}
