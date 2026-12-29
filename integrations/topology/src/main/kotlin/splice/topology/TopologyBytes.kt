// splice.toml's bytes as text, read strictly: a byte that is not UTF-8 stops the read and names its line, where a
// lenient decode would serve a setting nobody wrote.
package splice.topology

import splice.core.topology.TopologyFinding
import splice.core.util.TopologyRefusal
import java.nio.ByteBuffer
import java.nio.CharBuffer

internal class TopologyBytes(private val bytes: ByteArray) {
    /** The text, or a [TopologyRefusal] at the line of the first byte that is not UTF-8. */
    fun text(): String {
        val input = ByteBuffer.wrap(bytes)
        val out = CharBuffer.allocate(bytes.size)
        if (Charsets.UTF_8.newDecoder().decode(input, out, true).isError) {
            val line = bytes.take(input.position()).count { it == '\n'.code.toByte() } + 1
            throw TopologyRefusal(listOf(TopologyFinding(FINDING_FILE, NOT_UTF8, line)))
        }
        return out.flip().toString()
    }
}

private const val NOT_UTF8 = "this line holds a byte that is not UTF-8 text; save the file as UTF-8"
