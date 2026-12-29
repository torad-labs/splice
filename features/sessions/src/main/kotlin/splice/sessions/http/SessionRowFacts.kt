// NEW: Oct 10, 2026 — the per-session facts a row carries that the registry does not hold: the daemon supplies each,
// and each writes its own keys onto the row.
package splice.sessions.http

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.sessions.registry.SessionRecord

/** The daemon-supplied per-session facts a row carries. Every member defaults to "nothing wired", so a
 *  control plane built without a daemon behind it (tests, tools) publishes no claim about any of them. */
public data class SessionRowFacts(
    /** The session's own proved login (SessionAccountOf): `account`, `account_pin`. */
    val accountOf: SessionAccountOf = SessionAccountOf { _, _ -> null },
    /** How many turns it has run (SessionTurnsOf): `turns`, `turns_partial`. */
    val turnsOf: SessionTurnsOf = NoSessionTurns,
    /** How its newest request ended, when that holds it back (SessionEndingOf): `ended_by`. */
    val endingOf: SessionEndingOf = NoSessionEnding,
    /** The model splice last served it, or a later move put it on (SessionServedOf): `served_model`. */
    val servedOf: SessionServedOf = NoSessionServed,
    /** The context window its client reported to its head (SessionWindowOf): `client_context_window`. */
    val windowOf: SessionWindowOf = NoSessionWindow,
    /** The launch's labels: `labels`, an empty object when none were supplied. */
    val labelsOf: SessionLabelsOf = NoSessionLabels,
) {
    /** One snapshot of every source, taken once per request before the first row is written. A source
     *  without a bounded lookup returns itself, so this is free for the ones that do not need it. */
    public fun forRecords(records: List<SessionRecord>): SessionRowFacts {
        val registered = records.filter { it.client.launchLabels == null }
        return copy(
            accountOf = accountOf.forRecords(registered),
            turnsOf = turnsOf.forRecords(registered),
            labelsOf = labelsOf.forRecords(registered),
        )
    }

    /** Each source writes its own keys. The order is the order they are declared in, and nothing here
     *  reads or overwrites another's key: two sources that wanted the same key would be a conflict to
     *  resolve at the source, not a precedence to encode here. */
    public fun write(record: SessionRecord, target: JsonObjectBuilder) {
        if (record.client.launchLabels != null) {
            target.put("id", record.sessionId)
            target.put("kind", record.client.kind)
            target.put("pid", record.process.pid)
        } else {
            accountOf.write(record, target)
            turnsOf.write(record, target)
            endingOf.write(record, target)
            servedOf.write(record, target)
            windowOf.write(record, target)
        }
        labelsOf.write(record, target)
    }
}

/** The row's launch labels, kept here with the snapshot that consumes and writes them. */
public fun interface SessionLabelsOf {
    public fun labelsOf(record: SessionRecord): Map<String, String>

    public fun forRecords(records: List<SessionRecord>): SessionLabelsOf = this

    public fun write(record: SessionRecord, target: JsonObjectBuilder) {
        target.putJsonObject("labels") {
            (record.client.launchLabels ?: labelsOf(record)).forEach { (key, value) -> put(key, value) }
        }
    }
}

internal object NoSessionLabels : SessionLabelsOf {
    override fun labelsOf(record: SessionRecord): Map<String, String> = emptyMap()
}
