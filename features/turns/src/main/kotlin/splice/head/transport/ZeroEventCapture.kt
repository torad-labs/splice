// PORT-OF: splice/gateway/head/TearAwareEvents.kt (ZeroEventCapture) @ 86f1411 — invariants
// unchanged: raw-body capture for the G2 zero-event classifier. Own file (concentration,
// 2026-08-19) so TearAwareEvents is not billed for a second column-0 type.
package splice.head.transport

import splice.upstream.failure.SentKey

private const val ZERO_EVENT_SNIPPET_CHARS = 1024

/** Raw-body capture for the G2 zero-event classifier, threaded through [TearAwareEvents.run]. [sent] is the credential
 *  the attempt carried, which a provider can repeat in what it answers. */
internal class ZeroEventCapture(val sent: SentKey) {
    var sawEvent = false
    var malformedLogged = false
    private val snippet = StringBuilder(ZERO_EVENT_SNIPPET_CHARS)

    /** Keep the first [ZERO_EVENT_SNIPPET_CHARS] of raw text until an event arrives. */
    fun appendRaw(text: CharSequence): Boolean {
        val room = ZERO_EVENT_SNIPPET_CHARS - snippet.length
        if (!sawEvent && room > 0) {
            snippet.append(text, 0, minOf(text.length, room))
        }
        return !sawEvent && snippet.length < ZERO_EVENT_SNIPPET_CHARS
    }

    /** What was kept, without the credential; a full buffer may have been cut inside it. */
    fun masked(): String {
        val text = snippet.toString()
        return if (text.length < ZERO_EVENT_SNIPPET_CHARS) sent.mask(text) else sent.maskCut(text)
    }
}
