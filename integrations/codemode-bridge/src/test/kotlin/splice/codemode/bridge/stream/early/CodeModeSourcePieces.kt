package splice.codemode.bridge.stream.early

import kotlin.random.Random

/** This source cut into deltas the way a stream cuts it: anywhere, each piece shorter than [bound] characters. */
internal fun String.pieces(bound: Int, random: Random): List<String> {
    val parts = mutableListOf<String>()
    var at = 0
    while (at < length) {
        val end = minOf(length, at + random.nextInt(1, bound))
        parts += substring(at, end)
        at = end
    }
    return parts
}
