// NEW: W3-Cleanup — unit tests for repository-level census, trim, clear, and closed-store removal.
package splice.codemode.bridge.state.kept

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeJournaling
import splice.codemode.bridge.CodeModeRecords
import splice.codemode.bridge.CodeModeRetention
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong

/** Another process on a store: it locks the file it is given, says so, and keeps the lock until its input ends. */
internal object StoreLockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(Path.of(args.single()), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            checkNotNull(channel.tryLock())
            println("locked")
            System.out.flush()
            System.`in`.read()
        }
    }
}

class CodeModeKeptStoreTest {
    private val nowMs = 1_790_000_100_000L

    private class SteppingClock(initialMs: Long) : Clock() {
        private val current = AtomicLong(initialMs)

        fun set(epochMs: Long) {
            current.set(epochMs)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(current.get())
    }

    private fun bridge(
        dir: Path,
        legacy: Path,
        clock: Clock,
        keepWork: () -> Boolean = { true },
    ): CodexCodeModeBridge = CodexCodeModeBridge(
        CodeModeBridgeConfig(
            runtimes = { error("no script execution expected in kept-store unit test") },
            state = CodeModeStateLocation(dir, legacy, CodeModeJournaling(keepWork)),
            retention = CodeModeRetention(),
            clock = clock,
        ),
    )

    private fun write(file: Path, text: String, modifiedMs: Long): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMs))
        return file
    }

    private fun completeRecord(bridge: CodexCodeModeBridge, key: String, updatedAt: Long) {
        val record = CodeModeRecords.of(key, 1, updatedAt = updatedAt)
        assertTrue(bridge.registry.add(record))
        bridge.registry.complete(record, "done")
    }

    @Test
    fun `live store trims older idle conversations while sparing newer, active, and admitting conversations`(
        @TempDir tmp: Path,
    ) {
        val dir = tmp.resolve("code-mode")
        val legacy = tmp.resolve("head-code-mode.json")
        val clock = SteppingClock(nowMs - 20_000L)
        val bridge = bridge(dir, legacy, clock)
        try {
            completeRecord(bridge, "conv-old", nowMs - 20_000L)
            completeRecord(bridge, "conv-active", nowMs - 20_000L)
            val admittingRecord = CodeModeRecords.of("conv-admitting", 1, updatedAt = nowMs - 20_000L)
            assertTrue(bridge.registry.add(admittingRecord))
            clock.set(nowMs - 2_000L)
            completeRecord(bridge, "conv-fresh", nowMs - 2_000L)

            val kept = bridge.keptStore()
            assertTrue(kept.census().files >= 4L, "all four conversations are durable on disk")

            clock.set(nowMs)
            runBlocking {
                val lock = bridge.controller.locks.acquire("branch-active", "conv-active")
                try {
                    kept.trimBefore(nowMs - 10_000L)
                } finally {
                    bridge.controller.locks.release("branch-active", "conv-active", lock)
                }
            }

            assertTrue(bridge.registry.recordsFor("conv-old").isEmpty(), "old idle conversation was trimmed")
            assertTrue(Files.notExists(bridge.registry.files.path("conv-old")), "old conversation journal removed")
            assertEquals(1, bridge.registry.recordsFor("conv-fresh").size, "newer conversation survives trim")
            assertTrue(Files.exists(bridge.registry.files.path("conv-fresh")), "newer conversation journal survives")
            assertEquals(1, bridge.registry.recordsFor("conv-active").size, "active turn's conversation survives trim")
            assertEquals(1, bridge.registry.recordsFor("conv-admitting").size, "admitting record survives trim")

            bridge.registry.complete(admittingRecord, "done")
            kept.clear()
            assertTrue(bridge.registry.recordsFor("conv-fresh").isEmpty(), "clear drops remaining idle conversations")
            assertTrue(bridge.registry.recordsFor("conv-active").isEmpty(), "clear drops conversation once turn ended")
            assertTrue(bridge.registry.recordsFor("conv-admitting").isEmpty(), "clear drops once admission completed")
            assertEquals(0L, kept.census().files, "no durable files remain after clear")
        } finally {
            bridge.onProviderStop()
        }
    }

    @Test
    fun `live clear respects keepCodeModeWork opt-out without writing new files to disk`(@TempDir tmp: Path) {
        val dir = tmp.resolve("code-mode")
        val legacy = tmp.resolve("head-code-mode.json")
        var keepWork = true
        val clock = SteppingClock(nowMs - 20_000L)
        val bridge = bridge(dir, legacy, clock, keepWork = { keepWork })
        try {
            completeRecord(bridge, "conv-old", nowMs - 20_000L)
            assertTrue(Files.exists(bridge.registry.files.path("conv-old")))

            keepWork = false
            clock.set(nowMs - 1_000L)
            completeRecord(bridge, "conv-mem", nowMs - 1_000L)
            assertTrue(Files.notExists(bridge.registry.files.path("conv-mem")), "opt-out writes no journal")

            clock.set(nowMs)
            bridge.keptStore().trimBefore(nowMs - 10_000L)
            assertTrue(Files.notExists(bridge.registry.files.path("conv-old")), "prior disk file cleared cleanly")
            assertTrue(
                Files.notExists(bridge.registry.files.path("conv-mem")),
                "opt-out conversation stays memory-only",
            )
            assertEquals(1, bridge.registry.recordsFor("conv-mem").size, "newer memory-only conversation preserved")
        } finally {
            bridge.onProviderStop()
        }
    }

    @Test
    fun `closed store refuses removal when open in-process or locked by another process`(@TempDir tmp: Path) {
        val dir = tmp.resolve("code-mode")
        val legacy = tmp.resolve("head-code-mode.json")
        val db = write(dir.resolve("code-mode.db"), "db-bytes", 1_000L)
        val wal = write(dir.resolve("code-mode.db-wal"), "wal-bytes", 1_000L)
        val storeLock = dir.resolve("store.lock")
        write(legacy, "{}", 1_000L)

        val closed = CodeModeClosedStore(dir, legacy)
        val refusedOpen = closed.removeClosedStore(openInProcess = true)
        assertTrue(refusedOpen is CodeModeStoreRemoval.Refused, "open store must refuse removal: $refusedOpen")
        assertTrue(Files.exists(db) && Files.exists(wal) && Files.exists(legacy))

        // This process and another one refuse a second lock in different ways: an exception here, no lock there.
        FileChannel.open(storeLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            checkNotNull(channel.tryLock()).use { assertKeptWhileLocked(closed, listOf(db, wal, legacy)) }
        }
        lockedElsewhere(storeLock) { assertKeptWhileLocked(closed, listOf(db, wal, legacy)) }

        val removed = closed.removeClosedStore(openInProcess = false)
        assertEquals(CodeModeStoreRemoval.Removed(legacyRemoved = true, storeRemoved = true), removed)
        assertFalse(Files.exists(dir) || Files.exists(legacy))
    }

    private fun assertKeptWhileLocked(closed: CodeModeClosedStore, files: List<Path>) {
        val refused = closed.removeClosedStore(openInProcess = false)
        assertTrue(refused is CodeModeStoreRemoval.Refused, "locked store must refuse removal: $refused")
        assertTrue(files.all { Files.exists(it) }, "a refused removal took a locked store's files")
        closed.clear()
        assertTrue(files.all { Files.exists(it) }, "clear took a locked store's files")
    }

    /** Runs [check] while another process holds the lock on [file]. */
    private fun lockedElsewhere(file: Path, check: () -> Unit) {
        val holder = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/java",
            "-cp",
            checkNotNull(System.getProperty("codex.testClasspath")),
            StoreLockHolder::class.java.name,
            file.toString(),
        ).redirectErrorStream(true).start()
        try {
            assertEquals("locked", holder.inputReader().readLine())
            check()
        } finally {
            holder.outputStream.close()
            holder.waitFor()
        }
    }

    @Test
    fun `closed store treats SQLite DB and sidecars as one unit and removes backups and downgrade copies`(
        @TempDir tmp: Path,
    ) {
        val dir = tmp.resolve("code-mode")
        val legacy = tmp.resolve("head-code-mode.json")
        val db = write(dir.resolve("code-mode.db"), "db", 1_000L)
        val wal = write(dir.resolve("code-mode.db-wal"), "wal", 8_000L)
        val shm = write(dir.resolve("code-mode.db-shm"), "shm", 1_000L)
        val journal = write(dir.resolve("code-mode.db-journal"), "j", 1_000L)
        val backup = write(dir.resolve("backups/old.db"), "bak", 2_000L)
        val backupWal = write(dir.resolve("backups/old.db-wal"), "bak-wal", 2_000L)
        val downgrade = write(dir.resolve("downgrade/v1.json"), "old", 2_000L)

        val closed = CodeModeClosedStore(dir, legacy)
        closed.trimBefore(5_000L)

        assertTrue(
            Files.exists(db) && Files.exists(wal) && Files.exists(shm) && Files.exists(journal),
            "newer WAL protects the entire DB+sidecar unit from partial trim",
        )
        assertFalse(Files.exists(backup) || Files.exists(backupWal), "older backup DB unit trimmed together")
        assertFalse(Files.exists(downgrade), "older downgrade artifact trimmed")

        closed.clear()
        assertEquals(CodeModeKeptCensus(0L, 0L, null), closed.census())
        assertFalse(Files.exists(db) || Files.exists(wal) || Files.exists(shm) || Files.exists(journal))
    }
}
