@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package splice.hub.lifecycle

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.serialization.json.JsonObject
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.fstat
import platform.posix.geteuid
import platform.posix.open
import platform.posix.read
import platform.posix.stat
import splice.hub.http.JsonText
import splice.hub.io.Bytes

// why: fixed-size chunks bound each syscall buffer without truncating the retained outstanding ledger.
private const val STATE_READ_CHUNK = 64 * 1024
internal const val MAX_HUB_FILE_BYTES = 64 * 1024 * 1024
private const val HUB_FILE_KIND_MASK = 0xF000u
private const val HUB_REGULAR_KIND = 0x8000u
private const val HUB_FOREIGN_MODE_BITS = 0x3Fu

internal sealed class HubFileReadResult {
    data class Content(val text: String) : HubFileReadResult()
    data object Missing : HubFileReadResult()
    data class Failed(val reason: String) : HubFileReadResult()
}

/** Safe POSIX file reader for hub keys, state, and listings: non-blocking, no-follow, owner/regular/size checked. */
internal class HubSafeFileReader(
    private val maxBytes: Int = MAX_HUB_FILE_BYTES,
    private val requirePrivate: Boolean = false,
) {
    fun read(path: String): HubFileReadResult {
        val fd = open(path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK)
        if (fd < 0) {
            return if (errno == ENOENT) HubFileReadResult.Missing else HubFileReadResult.Failed("open failed")
        }
        return try {
            val failure = validate(fd)
            if (failure != null) HubFileReadResult.Failed(failure) else readBounded(fd)
        } finally {
            close(fd)
        }
    }

    private fun validate(fd: Int): String? = memScoped {
        val held = alloc<stat>()
        when {
            fstat(fd, held.ptr) != 0 -> "fstat failed"
            held.st_uid != geteuid() -> "not owned by current user"
            held.st_mode and HUB_FILE_KIND_MASK != HUB_REGULAR_KIND -> "not a regular file"
            requirePrivate && held.st_mode and HUB_FOREIGN_MODE_BITS != 0u -> "not private to owner"
            held.st_size < 0 || held.st_size > maxBytes.toLong() -> "exceeds size limit"
            else -> null
        }
    }

    private fun readBounded(fd: Int): HubFileReadResult {
        val out = Bytes()
        val buffer = ByteArray(STATE_READ_CHUNK)
        while (true) {
            val remaining = (maxBytes - out.size) + 1
            val ask = minOf(buffer.size, remaining)
            val count = buffer.usePinned { read(fd, it.addressOf(0), ask.convert()) }.toInt()
            when {
                count > 0 -> {
                    if (out.size.toLong() + count > maxBytes.toLong()) {
                        return HubFileReadResult.Failed("exceeds size limit")
                    }
                    out.append(buffer, count)
                }
                count == 0 -> return HubFileReadResult.Content(out.text(0, out.size))
                errno == EINTR -> continue
                else -> return HubFileReadResult.Failed("read failed")
            }
        }
    }
}

/** Only a genuinely absent first-run snapshot is empty. An unreadable retained ledger must refuse restart. */
internal class HubStateReader(private val maxBytes: Int = MAX_HUB_FILE_BYTES) {
    private val reader = HubSafeFileReader(maxBytes = maxBytes, requirePrivate = false)

    fun load(path: String): JsonObject? = when (val result = reader.read(path)) {
        HubFileReadResult.Missing -> null
        is HubFileReadResult.Failed -> error("the retained MCP front state could not be opened: ${result.reason}")
        is HubFileReadResult.Content -> checkNotNull(JsonText.objectOrNull(result.text)) {
            "the retained MCP front state is not a complete JSON object"
        }
    }
}
