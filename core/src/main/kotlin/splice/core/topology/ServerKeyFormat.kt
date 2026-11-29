package splice.core.topology

public const val DEFAULT_SERVER_KEY_PREFIX: String = "spk_"

// why: the public key ID is 8 lowercase alphanumerics, which names 36^8 keys, far past any team's count.
public const val SERVER_KEY_ID_LENGTH: Int = 8

// why: decision 4 admits any secret of 32 to 128 alphanumerics (190 to 762 bits), so an imported key verifies by the
// same rule that admitted its hash while keeping leak scanning strictly constant-bounded without runtime memory.
internal const val SERVER_KEY_SECRET_MIN_LENGTH: Int = 32

// why: 128 base62 characters carry ~762 bits of entropy and cap admitted secret length so leak detection covers every
// possible admitted imported key across restarts in constant bounded work per anchor.
internal const val SERVER_KEY_SECRET_MAX_LENGTH: Int = 128

// why: 40 characters of 62 carry 238 bits, beyond guessing at any request rate, and above the 32 verification asks.
public const val SERVER_KEY_MINTED_LENGTH: Int = 40

// why: a mark is at most 24 characters ending with `_`, leaving at most 23 characters before that underscore.
private const val MARK_BODY_MAX_LENGTH: Int = 23

// why: imported prefixes from another gateway need at least 4 characters to stay distinct in listings and leak scans.
internal const val IMPORTED_PREFIX_MIN_LENGTH: Int = 4

// why: 64 characters hold any external gateway's public key prefix while bounding listings, audit rows and URL paths.
internal const val IMPORTED_PREFIX_MAX_LENGTH: Int = 64

// why: 16 printable ASCII characters is the lower bound for an admitted key from an external gateway.
public const val PRESENTED_KEY_MIN_LENGTH: Int = 16

// why: 256 printable ASCII characters bounds presented keys before hashing and keeps prefix-anchored leak scans O(1)
// work per anchor.
public const val PRESENTED_KEY_MAX_LENGTH: Int = 256

/** The public shape of a Splice key, plus the bounded shapes accepted for imported keys from another gateway. */
public object ServerKeyFormat {
    private val markPattern = "[A-Za-z][A-Za-z0-9_-]{0,${MARK_BODY_MAX_LENGTH - 1}}_"
    private val prefixPattern = "$markPattern[a-z0-9]{$SERVER_KEY_ID_LENGTH}"
    private val bodyPattern = "_[A-Za-z0-9]{$SERVER_KEY_SECRET_MIN_LENGTH,$SERVER_KEY_SECRET_MAX_LENGTH}"
    private val mark = Regex(markPattern)
    private val prefix = Regex(prefixPattern)
    private val importedPrefix = Regex("[A-Za-z0-9_-]{$IMPORTED_PREFIX_MIN_LENGTH,$IMPORTED_PREFIX_MAX_LENGTH}")
    private val key = Regex("$prefixPattern$bodyPattern")

    public fun validMark(text: String): Boolean = mark.matches(text)

    public fun validPrefix(text: String): Boolean = prefix.matches(text)

    public fun validImportedPrefix(text: String): Boolean = importedPrefix.matches(text)

    public fun validKey(text: String): Boolean = key.matches(text)

    public fun validPresentedKey(text: String): Boolean =
        text.length in PRESENTED_KEY_MIN_LENGTH..PRESENTED_KEY_MAX_LENGTH && text.all(::isPresentedKeyChar)

    public fun isPresentedKeyChar(ch: Char): Boolean = ch in '!'..'~'

    /** Candidate keys embedded in [text], in scan order. Scanning from each `_<id>_` anchor handles any admitted
     *  secret length (32 to 128) in strict linear time, finds keys preceded by token-shaped text, and when
     *  [scanVariableLengths] is set checks every admitted secret length within an anchor when alphanumeric text
     *  immediately follows a key. */
    public fun keysIn(text: String, scanVariableLengths: Boolean = true): Sequence<String> = sequence {
        var cursor = 0
        val minTail = SERVER_KEY_ID_LENGTH + 1 + SERVER_KEY_SECRET_MIN_LENGTH
        while (cursor + minTail < text.length) {
            val markEnd = text.indexOf('_', cursor)
            cursor = if (markEnd < 0 || markEnd + minTail >= text.length) {
                text.length
            } else {
                val tailEnd = validTailEnd(text, markEnd)
                if (tailEnd >= 0) {
                    val tailStart = markEnd + SERVER_KEY_ID_LENGTH + 2
                    val lengths = candidateLengths(tailEnd - tailStart, scanVariableLengths)
                    yieldAll(anchorCandidates(text, markEnd, tailStart, lengths))
                    tailEnd
                } else {
                    markEnd + 1
                }
            }
        }
    }

    private fun validTailEnd(text: String, markEnd: Int): Int {
        val sep = markEnd + SERVER_KEY_ID_LENGTH + 1
        val tailStart = sep + 1
        val validId = text[sep] == '_' && (markEnd + 1 until sep).all { text[it] in 'a'..'z' || text[it] in '0'..'9' }
        if (!validId) return -1
        var end = tailStart
        while (end < text.length && isAsciiAlnum(text[end])) end += 1
        return if (end - tailStart >= SERVER_KEY_SECRET_MIN_LENGTH) end else -1
    }

    private fun candidateLengths(tailLen: Int, scanVariableLengths: Boolean): List<Int> {
        val lengths = LinkedHashSet<Int>()
        if (tailLen <= SERVER_KEY_SECRET_MAX_LENGTH) lengths += tailLen
        if (tailLen >= SERVER_KEY_MINTED_LENGTH) lengths += SERVER_KEY_MINTED_LENGTH
        if (scanVariableLengths) {
            val scanLimit = minOf(tailLen, SERVER_KEY_SECRET_MAX_LENGTH)
            for (len in SERVER_KEY_SECRET_MIN_LENGTH..scanLimit) lengths += len
        }
        return lengths.toList()
    }

    private fun anchorCandidates(text: String, markEnd: Int, tailStart: Int, lengths: List<Int>): Sequence<String> =
        sequence {
            val starts = markStartWindow(text, markEnd).filter { text[it] in 'A'..'Z' || text[it] in 'a'..'z' }
            for (len in lengths) {
                val end = tailStart + len
                for (start in starts) yield(text.substring(start, end))
            }
        }

    private fun markStartWindow(text: String, markEnd: Int): IntRange {
        val floor = maxOf(0, markEnd - MARK_BODY_MAX_LENGTH)
        var start = markEnd
        while (start > floor && isMarkBody(text[start - 1])) start -= 1
        return start until markEnd
    }

    private fun isAsciiAlnum(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9'

    private fun isMarkBody(ch: Char): Boolean = isAsciiAlnum(ch) || ch == '_' || ch == '-'
}
