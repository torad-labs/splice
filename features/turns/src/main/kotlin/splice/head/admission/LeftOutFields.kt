// NEW: what one provider's turns ran without because splice does not know it (Provider.leftOut): the count behind the
// doctor's row and the console's, and the one line a session reads about each field.
package splice.head.admission

import splice.core.failure.TurnVoice
import splice.core.perf.TurnPerf
import splice.core.util.LogSink
import splice.core.util.LruSizing
import splice.head.turn.Preparation
import splice.head.turn.review.AUTO_MODE_REVIEW
import splice.head.turn.review.SIDE_REQUEST
import splice.head.wire.OpeningNotice

/** One provider's record of the request fields its turns ran without, since the daemon started. Every route on the
 *  provider writes this one record, the gateway's and each head's, so a session sent to `splice doctor` finds its field
 *  there whichever route it came in on. */
public class LeftOutFields {
    private val turns = mutableMapOf<String, Long>()
    private val told = object : LinkedHashMap<String, MutableSet<String>>(
        LruSizing.INITIAL_CAPACITY,
        LruSizing.LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableSet<String>>?): Boolean =
            size > MAX_TOLD_SESSIONS
    }

    /** A turn of [route] goes upstream without [fields]: each is counted, and logged the first time. */
    @Synchronized
    internal fun sent(route: String, fields: List<String>, log: LogSink) {
        for (field in fields) {
            val before = turns[field] ?: 0L
            if (before == 0L && turns.size >= MAX_LEFT_OUT_FIELDS) continue
            turns[field] = before + 1L
            if (before == 0L) {
                log(
                    "[$route] sends turns without `$field`: splice does not know the field or its value " +
                        "(said once per field until the daemon restarts)\n",
                )
            }
        }
    }

    /** Each field to the turns sent without it. */
    @Synchronized
    internal fun reading(): Map<String, Long> = turns.toMap()

    /** The line [prepared]'s stream opens its answer with, or null where nobody would read it: the caller reads no
     *  stream, names no session, or is not the person's own turn. What the session has already read is asked only as
     *  the line is written, so a turn that fails before the model answers does not use it up. */
    internal fun notice(prepared: Preparation.Ready, perf: TurnPerf, voice: TurnVoice): OpeningNotice? {
        val session = prepared.built.meta.scope.sessionId ?: return null
        if (prepared.leftOut.isEmpty() || !isRead(prepared, perf)) return null
        return OpeningNotice { untold(session, prepared.leftOut).takeIf { it.isNotEmpty() }?.let(voice::leftOut) }
    }

    /** Whether the person reads this turn's stream in their session: no compaction's, side query's, auto-mode review's
     *  or subagent's is read. */
    private fun isRead(prepared: Preparation.Ready, perf: TurnPerf): Boolean = when {
        !prepared.stream || prepared.built.meta.compact -> false
        perf.count(SIDE_REQUEST) > 0L || perf.count(AUTO_MODE_REVIEW) > 0L -> false
        else -> prepared.own
    }

    /** Those of [fields] that [session] has not read a line about, marked as read. */
    @Synchronized
    private fun untold(session: String, fields: List<String>): List<String> {
        val read = told.getOrPut(session) { mutableSetOf() }
        return fields.filter { read.size < MAX_LEFT_OUT_FIELDS && read.add(it) }
    }
}

// why: a client sends a handful of fields splice does not know; past this many names no one reads them all.
private const val MAX_LEFT_OUT_FIELDS = 64

// why: more sessions than a daemon serves between restarts; the one longest idle reads a line again at worst.
private const val MAX_TOLD_SESSIONS = 1_024
