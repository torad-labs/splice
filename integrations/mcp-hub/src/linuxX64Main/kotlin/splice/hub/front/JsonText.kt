// Reading JSON text the front did not write (a request body, a holder's line, the daemon's answer, a kept file):
// one object, or null when the text is not one, so a bad message is dropped or refused in words, never a crash.
@file:OptIn(ExperimentalForeignApi::class)

package splice.hub.front

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import platform.posix.write

object JsonText {
    fun objectOrNull(text: String): JsonObject? =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: SerializationException) {
            val line = "splice-mcp-front: ignored invalid JSON (${failure::class.simpleName})\n".encodeToByteArray()
            line.usePinned { write(2, it.addressOf(0), line.size.convert()) }
            null
        }
}
