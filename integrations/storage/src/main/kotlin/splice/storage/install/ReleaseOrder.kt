// The one order of versions: splice's own releases and the seatd copies in its store.
package splice.storage.install

import java.math.BigInteger

/** SemVer 2.0.0 precedence over a version of three numbers and optional suffixes: build metadata ignored (§10), then
 *  the numbers, then a release above any of its prereleases, then the prerelease identifiers, numeric ones below
 *  alphanumeric ones and compared as numbers. */
public class ReleaseOrder(version: String) : Comparable<ReleaseOrder> {
    // why: a version may be `0.4.1+build.7`, and build metadata never takes part in precedence, so it goes first.
    private val precedence = version.substringBefore('+')
    private val core = precedence.substringBefore('-').split('.').map(::BigInteger)
    private val pre = precedence.substringAfter('-', "").split('.').filter { it.isNotEmpty() }

    override fun compareTo(other: ReleaseOrder): Int {
        val numbers = core.zip(other.core).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a.compareTo(b) }
        return numbers ?: when {
            pre.isEmpty() || other.pre.isEmpty() -> other.pre.size.coerceAtMost(1) - pre.size.coerceAtMost(1)
            else -> pre.zip(other.pre).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> identifier(a, b) }
                ?: pre.size.compareTo(other.pre.size)
        }
    }

    private fun identifier(a: String, b: String): Int {
        val x = numeric(a)
        val y = numeric(b)
        return when {
            x != null && y != null -> x.compareTo(y)
            x != null -> -1
            y != null -> 1
            else -> a.compareTo(b)
        }
    }

    /** Digits alone are a number (§9); `-1` is an alphanumeric identifier, which a BigInteger would read as one. */
    private fun numeric(identifier: String): BigInteger? =
        identifier.takeIf { all -> all.all { it in '0'..'9' } }?.toBigInteger()
}
