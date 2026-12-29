// NEW: path-pattern matching for mode raw routes; `{name}` segments capture one non-empty segment.
package splice.modeshost

public class ModeRoutePaths {
    /** The captured parameters when [pattern] matches [path], else null. */
    public fun params(pattern: String, path: String): Map<String, String>? {
        val expected = pattern.split('/').filter(String::isNotEmpty)
        val actual = path.split('/').filter(String::isNotEmpty)
        return if (expected.size == actual.size) matched(expected, actual) else null
    }

    private fun matched(expected: List<String>, actual: List<String>): Map<String, String>? {
        val captured = LinkedHashMap<String, String>()
        for ((part, value) in expected.zip(actual)) {
            if (parameter(part)) {
                captured[part.substring(1, part.length - 1)] = value
            } else if (part != value) {
                return null
            }
        }
        return captured
    }

    /** Whether a route's segment is a `{name}`, which captures. */
    internal fun parameter(part: String): Boolean {
        if (part.length <= 2) return false
        return part.startsWith('{') && part.endsWith('}')
    }
}
