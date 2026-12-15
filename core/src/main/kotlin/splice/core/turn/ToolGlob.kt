package splice.core.turn

import java.math.BigInteger

/** Shift one set of possible pattern positions per input character, never rewind.
 * At the policy limit the entire set occupies at most 257 bits including acceptance.
 * Coalescing adjacent stars makes one epsilon step sufficient. */
internal object ToolGlob {
    fun matches(pattern: String, name: String, raw: String): Boolean {
        if ('*' !in pattern && '?' !in pattern) return name == pattern || raw == pattern
        val glob = Positions(pattern)
        return glob.matches(name) || (raw != name && glob.matches(raw))
    }

    private class Positions(pattern: String) {
        private val literals = mutableMapOf<Char, BigInteger>()
        private var stars = BigInteger.ZERO
        private var single = BigInteger.ZERO
        private var end = 0

        init {
            for (char in pattern) {
                val afterStar = end > 0 && stars.testBit(end - 1)
                if (char == '*' && afterStar) continue
                when (char) {
                    '*' -> stars = stars.setBit(end)
                    '?' -> single = single.setBit(end)
                    else -> literals[char] = (literals[char] ?: BigInteger.ZERO).setBit(end)
                }
                end++
            }
        }

        fun matches(value: String): Boolean {
            var active = skipStars(BigInteger.ONE)
            for (char in value) {
                val step = active.and(single.or(literals[char] ?: BigInteger.ZERO)).shiftLeft(1)
                active = skipStars(step.or(active.and(stars)))
                if (active.signum() == 0) return false
            }
            return active.testBit(end)
        }

        private fun skipStars(active: BigInteger): BigInteger = active.or(active.and(stars).shiftLeft(1))
    }
}
