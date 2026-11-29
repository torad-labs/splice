package splice.server.keys

import kotlinx.serialization.Serializable
import splice.core.topology.PRESENTED_KEY_MAX_LENGTH
import splice.core.topology.PRESENTED_KEY_MIN_LENGTH
import splice.core.topology.ServerKeyFormat
import splice.server.IMPORT_SOURCE
import splice.server.ServerKey

@Serializable
internal data class KeyFile(val keys: List<ServerKey> = emptyList())

/** Immutable snapshot of the server's stored keys by hash, paired with a prefix-anchored leak scanner for imported
 *  keys of arbitrary shape.
 *
 *  Each imported key's public prefix is indexed in a compact trie so scanning [text] takes linear time independent of
 *  how many keys are imported. Whenever a stored prefix appears in [text], bounded printable slices anchored at that
 *  position are yielded for hash lookup, so real keys are withheld with zero false positives and no plaintext memory. */
internal class ImportedKeyScan(val byHash: Map<String, ServerKey>) {
    private val root: Node? = buildTrie(byHash.values)

    fun heldIn(text: String, mint: KeyMint): Boolean {
        if (byHash.isEmpty()) return false
        val hasImported = root != null
        return ServerKeyFormat.keysIn(text, scanVariableLengths = hasImported).any { mint.hash(it) in byHash } ||
            candidatesIn(text).any { mint.hash(it) in byHash }
    }

    private fun candidatesIn(text: String): Sequence<String> = sequence {
        val startNode = root ?: return@sequence
        val limit = text.length - PRESENTED_KEY_MIN_LENGTH
        for (pos in 0..limit) {
            val prefixEnd = shortestPrefixEnd(startNode, text, pos)
            if (prefixEnd >= 0) yieldAll(candidatesFrom(text, pos, prefixEnd))
        }
    }

    private fun buildTrie(keys: Collection<ServerKey>): Node? {
        val prefixes = keys.asSequence()
            .filter { it.source == IMPORT_SOURCE && it.prefix.isNotEmpty() }
            .map { it.prefix }
            .toList()
        if (prefixes.isEmpty()) return null
        val tree = Node()
        for (prefix in prefixes) {
            var node = tree
            for (ch in prefix) node = node.next.getOrPut(ch) { Node() }
            node.terminal = true
        }
        return tree
    }

    private fun shortestPrefixEnd(root: Node, text: String, start: Int): Int {
        var node = root
        var idx = start
        var found = -1
        while (idx < text.length && found < 0) {
            val child = node.next[text[idx]] ?: break
            idx += 1
            if (child.terminal) found = idx
            node = child
        }
        return found
    }

    private fun candidatesFrom(text: String, start: Int, prefixEnd: Int): Sequence<String> = sequence {
        val maxEnd = minOf(text.length, start + PRESENTED_KEY_MAX_LENGTH)
        val runEnd = keyCharRunEnd(text, prefixEnd, maxEnd)
        val minEnd = maxOf(prefixEnd, start + PRESENTED_KEY_MIN_LENGTH)
        for (end in runEnd downTo minEnd) yield(text.substring(start, end))
    }

    private fun keyCharRunEnd(text: String, from: Int, maxEnd: Int): Int {
        var end = from
        while (end < maxEnd && ServerKeyFormat.isPresentedKeyChar(text[end])) end += 1
        return end
    }

    private class Node {
        val next: MutableMap<Char, Node> = HashMap()
        var terminal: Boolean = false
    }
}
