package splice.core.turn

/** Match UTF-16 code units without allocating match state. Check the fixed suffix once;
 * only the run after the latest star can be retried. With the policy's 256-unit pattern
 * limit, each advance of the candidate start costs at most 256 comparisons. */
internal object ToolGlob {
    fun matches(pattern: String, name: String, raw: String): Boolean {
        if (matches(pattern, name)) return true
        return raw != name && matches(pattern, raw)
    }

    private fun matches(pattern: String, value: String): Boolean {
        val star = pattern.lastIndexOf('*')
        val suffix = pattern.lastIndex - star
        val end = value.length - suffix
        val fits = if (star < 0) end == 0 else end >= 0
        if (!fits) return false
        for (offset in 0 until suffix) {
            if (!accepts(pattern[star + 1 + offset], value[end + offset])) return false
        }
        return star < 0 || matchesPrefix(pattern, star, value, end)
    }

    private fun matchesPrefix(pattern: String, lastStar: Int, value: String, end: Int): Boolean {
        var p = 0
        var i = 0
        var resume = -1
        var candidate = 0
        while (p < lastStar) {
            when {
                pattern[p] == '*' -> {
                    p++
                    resume = p
                    candidate = i
                }
                i == end -> return false
                accepts(pattern[p], value[i]) -> {
                    p++
                    i++
                }
                resume < 0 -> return false
                else -> {
                    p = resume
                    candidate++
                    i = candidate
                }
            }
        }
        return true
    }

    private fun accepts(token: Char, char: Char): Boolean = token == '?' || token == char
}
