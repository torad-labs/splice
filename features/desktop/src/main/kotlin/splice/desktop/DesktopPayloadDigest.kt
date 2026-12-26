package splice.desktop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

// why: keep the two Desktop profiles and a few overlapping releases, not a history of every upgrade.
private const val KEPT_EXECUTABLES = 8

/** Re-read the receipt on each call. Only the digest of the running inode is reusable, never an admission. */
internal object DesktopPayloadDigest {
    private data class Stamp(val device: Long, val inode: Long, val changed: FileTime, val size: Long)

    private val digests = LinkedHashMap<Stamp, FutureTask<String>>()

    public fun matches(running: Path, payload: JsonObject): Boolean {
        val before = stamp(running)
        if (payload["size"] != JsonPrimitive(before.size)) return false
        val expected = JsonScalars.strIfString(payload["sha256"])
        if (expected.isBlank()) return false
        val task = digestFor(before, running)
        task.run()
        val actual = try {
            task.get()
        } catch (failure: ExecutionException) {
            synchronized(digests) { digests.remove(before, task) }
            throw failure.cause ?: failure
        }
        return expected.equals(actual, ignoreCase = true) && before == stamp(running)
    }

    /** Coalesce simultaneous first offers. No file I/O under the cache lock. */
    private fun digestFor(stamp: Stamp, running: Path): FutureTask<String> = synchronized(digests) {
        digests.getOrPut(stamp) {
            if (digests.size >= KEPT_EXECUTABLES) digests.remove(digests.keys.first())
            FutureTask<String> { digest(running, stamp) }
        }
    }

    private fun stamp(running: Path): Stamp {
        val attributes = Files.readAttributes(running, "unix:dev,ino,ctime,size")
        return Stamp(
            requireNotNull(attributes["dev"] as? Long),
            requireNotNull(attributes["ino"] as? Long),
            requireNotNull(attributes["ctime"] as? FileTime),
            requireNotNull(attributes["size"] as? Long),
        )
    }

    private fun digest(running: Path, expected: Stamp): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(running), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        check(stamp(running) == expected) { "Desktop executable changed during verification" }
        return HexFormat.of().formatHex(digest.digest())
    }
}
