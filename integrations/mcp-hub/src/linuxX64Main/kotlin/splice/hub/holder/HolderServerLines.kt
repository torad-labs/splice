package splice.hub.holder

import splice.hub.io.Bytes

/** Passes the server's output on in whole lines. A line longer than the front takes can never be delivered, so it is
 *  read past, and the call it answered gets an error in its place. */
internal class HolderServerLines(private val toClient: Bytes) {
    private val partial = Bytes()

    /** The first bytes of the line being read past, or null while the line in hand may still be delivered. */
    private var skipped: String? = null

    /** The bytes held of a line that has not ended yet. */
    val size: Int get() = partial.size

    /** Takes the first [n] bytes of [chunk]. Only they are searched for a line's end: what was held before has none. */
    fun received(chunk: ByteArray, n: Int) {
        partial.append(chunk, n)
        var end = n
        while (end > 0 && chunk[end - 1] != LINE_FEED) end--
        if (end > 0) deliver(partial.size - n + end)
        if (skipped == null && partial.size > MAX_LINE_BYTES) skipped = partial.text(0, EDGE_BYTES)
        if (skipped != null && partial.size > EDGE_BYTES) partial.drop(partial.size - EDGE_BYTES)
    }

    private fun deliver(whole: Int) {
        val rest = whole - (skipped?.let(::endSkipped) ?: 0)
        if (rest > 0) {
            toClient.append(partial.data, rest)
            partial.drop(rest)
        }
    }

    /** Drops the last of the line that began with [head], and returns how many bytes that was. */
    private fun endSkipped(head: String): Int {
        val end = partial.indexOf(LINE_END)
        val key = HolderOversizedAnswer(head, partial.text(maxOf(0, end - EDGE_BYTES), end)).key()
        partial.drop(end + 1)
        skipped = null
        Say("dropped a line of server output longer than $MAX_LINE_BYTES bytes (answers ${key ?: "no call"})")
        if (key != null) {
            val error = """{"code":$INTERNAL,"message":"$TOO_LONG"}"""
            toClient.append("""{"jsonrpc":"2.0","id":"$key","error":$error}""" + "\n")
        }
        return end + 1
    }
}

/** The two ends of a line too long to keep, where a JSON-RPC answer names its id. */
private class HolderOversizedAnswer(private val head: String, private val tail: String) {
    private val idFirst =
        Regex("""^\s*\{\s*(?:$VERSION_MEMBER\s*,\s*)?$ID_MEMBER\s*,\s*(?:$VERSION_MEMBER\s*,\s*)?$ANSWER_KEY""")
    private val answerFirst = Regex("""^\s*\{\s*(?:$VERSION_MEMBER\s*,\s*)?$ANSWER_KEY""")
    private val idLast = Regex(""",\s*$ID_MEMBER\s*(?:,\s*$VERSION_MEMBER\s*)?\}\s*$""")

    /** The wire id of the call this line answered, or null when it was no answer to a call. */
    fun key(): String? {
        val id = idFirst.find(head) ?: answerFirst.find(head)?.let { idLast.find(tail) }
        return id?.groupValues?.get(1)
    }
}

// why: a line is measured before the read that ends it, and the front may hold one more read behind a whole line, so
// two 64 KiB reads below the front's own limit is the longest line it always takes.
private const val MAX_LINE_BYTES = HOLDER_BUFFER_CAP - 2 * 64 * 1024

// why: a JSON-RPC answer has three members, so its id is beside its result, well inside this many bytes of either end.
private const val EDGE_BYTES = 256
private const val VERSION_MEMBER = """"jsonrpc"\s*:\s*"2\.0""""
private const val ID_MEMBER = """"id"\s*:\s*"(f:\d+)""""
private const val ANSWER_KEY = """"(?:result|error)"\s*:"""
private const val INTERNAL = -32603
private const val TOO_LONG = "the server's answer was longer than the MCP hub carries, so it was dropped"
private const val LINE_FEED: Byte = 10
private val LINE_END = byteArrayOf(LINE_FEED)
