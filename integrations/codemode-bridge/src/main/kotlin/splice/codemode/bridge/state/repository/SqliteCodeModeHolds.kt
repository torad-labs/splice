// NEW: W3-SQLite trial — per-conversation `.held` locks beside the head database, preserving handover semantics.
package splice.codemode.bridge.state.repository

import splice.codemode.bridge.state.handover.CodeModeHoldFiles
import splice.core.perf.InputDigest
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path

/** Tracks the holds this writer owns and reads the active holds other daemons left in [dir]. */
internal class SqliteCodeModeHolds(private val dir: Path, private val log: LogSink) {
    private val owned = mutableMapOf<String, FileLock>()

    fun holdPath(key: String): Path = dir.resolve(InputDigest.hex(key) + CodeModeHoldFiles.HELD_SUFFIX)

    /** Active `.held` digests in the store, dropping stale files nobody locks. */
    fun activeDigests(): Set<String> {
        if (Files.notExists(dir)) return emptySet()
        val listed = try {
            Files.list(dir).use { entries -> entries.toList() }
        } catch (failure: IOException) {
            log("[code-mode] sqlite holds not listed (${SafeFailureText.render(failure)})")
            return owned.keys.mapTo(mutableSetOf()) { InputDigest.hex(it) }
        }
        val digests = mutableSetOf<String>()
        for (file in listed) {
            val name = file.fileName.toString()
            if (!HELD_NAME.matches(name)) continue
            val digest = name.substringBefore('.')
            if (CodeModeHoldFiles.heldElsewhere(file)) digests += digest else drop(file)
        }
        owned.keys.mapTo(digests) { InputDigest.hex(it) }
        return digests
    }

    fun take(key: String): Boolean {
        if (key in owned) return true
        val hold = holdPath(key)
        val lock = try {
            CodeModeHoldFiles.take(hold)
        } catch (failure: IOException) {
            log("[code-mode] sqlite hold ${hold.fileName} not taken (${SafeFailureText.render(failure)})")
            return false
        }
        if (lock == null) {
            log("[code-mode] sqlite hold ${hold.fileName} is already held")
            return false
        }
        owned[key] = lock
        return true
    }

    fun isHeldElsewhere(key: String): Boolean = CodeModeHoldFiles.heldElsewhere(holdPath(key))

    fun dropStale(key: String) {
        val hold = holdPath(key)
        if (key in owned || Files.notExists(hold)) return
        drop(hold)
    }

    fun release(key: String): Boolean {
        val lock = owned.remove(key) ?: return false
        val hold = holdPath(key)
        try {
            CodeModeHoldFiles.release(lock, hold)
        } catch (failure: IOException) {
            log("[code-mode] sqlite hold ${hold.fileName} not removed (${SafeFailureText.render(failure)})")
        }
        return true
    }

    fun isEmpty(): Boolean = owned.isEmpty()

    fun releaseAll() {
        owned.keys.toList().forEach { key -> release(key) }
    }

    private fun drop(hold: Path) {
        try {
            Files.deleteIfExists(hold)
        } catch (failure: IOException) {
            log("[code-mode] stale sqlite hold ${hold.fileName} not removed (${SafeFailureText.render(failure)})")
        }
    }
}

private val HELD_NAME = Regex("[0-9a-f]{64}\\.held")
