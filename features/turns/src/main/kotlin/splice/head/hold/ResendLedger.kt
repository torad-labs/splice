package splice.head.hold

import splice.core.failure.EndingHeard
import splice.core.failure.HeadVoice
import splice.core.failure.RequestFacts
import splice.core.failure.TurnVoice
import splice.core.failure.WireAnswer
import splice.core.util.ElapsedClock
import splice.upstream.retry.RESEND_TTL_MS

/** One head remembers requests whose failure Claude Code automatically resends. An identical failure
 *  on a resend stops the cycle. A clean answer retires the mark for the next intentional send. */
internal class ResendLedger(private val clock: ElapsedClock, private val capacity: Int = RESEND_CAPACITY) {
    private data class Key(val session: String, val prompt: String)

    // Reference identity distinguishes failures even when they share a clock tick.
    private data class Mark(val at: Long)

    private val ended = LinkedHashMap<Key, Mark>()

    fun voiceOf(
        voice: HeadVoice,
        session: String?,
        resendHash: String?,
        request: RequestFacts,
    ): TurnVoice {
        if (session == null || resendHash == null) return voice.turn(request)
        val key = Key(session, resendHash)
        val previous = lookup(key)
        val heard = object : EndingHeard {
            override fun heard(answer: WireAnswer) {
                // A hold handed to the client starts a new hold on resend.
                if (answer.clientResends && !answer.handedOver) remember(key)
            }

            override fun completed() {
                if (previous != null) retire(key, previous)
            }
        }
        return voice.turn(request.copy(repeated = previous != null), heard)
    }

    @Synchronized
    private fun lookup(key: Key): Mark? {
        forgetExpired()
        return ended[key]
    }

    @Synchronized
    private fun remember(key: Key) {
        forgetExpired()
        ended.remove(key)
        ended[key] = Mark(clock())
        while (ended.size > capacity) ended.remove(ended.keys.first())
    }

    @Synchronized
    private fun retire(key: Key, previous: Mark) {
        // A late success cannot retire a different failure recorded after admission.
        if (ended[key] === previous) ended.remove(key)
    }

    private fun forgetExpired() {
        val now = clock()
        val expired = ended.entries.takeWhile { now - it.value.at >= RESEND_TTL_MS }.map { it.key }
        expired.forEach(ended::remove)
    }
}

private const val RESEND_CAPACITY = 4_096
