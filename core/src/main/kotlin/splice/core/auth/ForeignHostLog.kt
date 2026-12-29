// NEW: v0.4.0 review — the DNS-rebinding guard ([LoopbackHost]) refused in silence on both listeners,
// so a page probing the daemon from the operator's browser left no trace while ClientAuth's own
// refusals were logged. One line per DISTINCT name, bounded: the refused caller controls the Host
// and can loop requests, and a log it can flood is a log nobody reads.
package splice.core.auth

import splice.core.util.LogSafe
import splice.core.util.LogSink

// why: a real rebinding attack names one host, a few at most; sixteen names every plausible probe.
// Past them the requests are COUNTED and the count said at each doubling (v0.4.0 review round 2): the
// log went quiet for the daemon's lifetime, so 17 refusals and 17 million read the same. A doubling
// bounds it at one line per power of two — 63 more for a count that fills a Long.
private const val MAX_NAMED_HOSTS = 16

/** Says in [log] that [listener] refused a request for its Host, once per name, then by count. */
public class ForeignHostLog(private val listener: String, private val log: LogSink) {
    private val named = mutableSetOf<String>()
    private var unnamed = 0L

    public fun refused(host: String) {
        lineFor(LogSafe.str(host))?.let { log(it) }
    }

    /** The line that refusing [name] earns, or null for none. Whether it is known and whether it still has a place are
     *  decided together, so requests that arrive at once cannot each take the last place. */
    private fun lineFor(name: String): String? = synchronized(named) {
        when {
            name in named -> null
            named.size < MAX_NAMED_HOSTS -> {
                named += name
                "[security] $listener refused a request naming Host '$name', which is not a loopback name: a web " +
                    "page that rebound its name to this machine (DNS rebinding), or a client reaching " +
                    "splice by another name; nothing ran\n"
            }
            else -> pastTheCap(++unnamed)
        }
    }

    private fun pastTheCap(count: Long): String? = when {
        count == 1L ->
            "[security] $listener has refused $MAX_NAMED_HOSTS foreign Hosts; more are refused " +
                "without a line each\n"
        count and (count - 1) == 0L ->
            "[security] $listener has refused $count requests past its $MAX_NAMED_HOSTS named " +
                "foreign Hosts (said again at ${count * 2})\n"
        else -> null
    }
}
