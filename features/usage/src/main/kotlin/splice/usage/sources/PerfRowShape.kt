// What one perf line says about its turn, decoded or parsed whole; split out of PerfRowsFileSource's scan.
package splice.usage.sources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.perf.LivenessProbe
import splice.core.perf.OutcomeTags
import splice.core.perf.PerfRowWire
import splice.core.perf.PerfRowWire.Flag
import splice.core.perf.PerfRowWire.Text
import splice.core.perf.PerfTurnIds
import splice.core.turn.TurnAgent
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.usage.perf.PerfHeldLink
import splice.usage.perf.PerfRow
import splice.usage.perf.PerfTranscriptLink
import splice.usage.perf.PerfTurnFacts

/** Both parsers project exactly the same facts. Do not infer a request id from a legacy trace id. */
internal object PerfRowShape {
    fun row(ts: Long, header: PerfRowWire.Header, fields: Map<String, Long>): PerfRow = PerfRow(
        ts = ts,
        outcome = header[Text.OUTCOME] ?: OutcomeTags.UNATTRIBUTED,
        cause = header[Text.CAUSE],
        fields = fields,
        facts = PerfTurnFacts(
            model = header[Text.MODEL],
            session = header[Text.SESSION],
            account = header[Text.ACCOUNT],
            cacheCold = header[Flag.CACHE_COLD],
            compact = header[Flag.COMPACT],
            captured = header[Flag.CAPTURE],
            providerMessage = header[Text.PROVIDER_MESSAGE],
        ),
        transcript = PerfTranscriptLink(
            sessionId = header[Text.SESSION_ID],
            responseMessageId = header[Text.RESPONSE_ID],
            messagesHash = header[Text.MESSAGES_HASH],
            door = header[Text.DOOR],
            held = PerfHeldLink(header[Text.HELD_ON], header[Text.SKIPPED], header[Text.FAILED]),
            workedFor = header[Text.WORKED_FOR],
            agent = TurnAgent(header[Text.AGENT_ID], header[Text.PARENT_AGENT_ID]),
        ),
        turns = PerfTurnIds(trace = header[Text.TRACE], request = header[Text.REQUEST]),
    )
}

/** Where a decoder counts each JSON decode it performs, rejected rows and baseline candidates included. */
internal fun interface ParseTally {
    fun parsed()
}

/** One perf line read into the facts a scan keeps: the cache's streaming decoder first, and the whole parsed object
 *  when that decoder refuses the line, so a row the fast path cannot read still keeps its time, model and probe facts.
 *  Split out of PerfRowsFileSource's Scan. */
internal class PerfLineDecoder(
    private val rowsCache: PerfRowsCache,
    private val json: Json,
    private val tally: ParseTally,
) {
    fun decode(line: String): PerfCachedLine = rowsCache.decoder.decode(line).fold(
        onSuccess = { decoded ->
            tally.parsed()
            PerfCachedLine(
                row = decoded.row,
                numericBytes = decoded.numericBytes,
                leadingTs = PerfLineHints.ownRow.find(line)?.groupValues?.get(1)?.toLongOrNull(),
                model = PerfLineHints.decodedModelOf(line),
                drops = PerfLineHints.dropsOf(line, decoded.drops),
                probe = false,
            )
        },
        onFailure = { failure ->
            val read = decodeTree(line)
            // A row the tree reader takes was read, by the reader its shape asks for: only a line neither takes failed.
            if (read.row == null) HandledFailures.record("perf_line_decoder.unread_line", failure)
            read
        },
    )

    private fun decodeTree(line: String): PerfCachedLine {
        val obj = parse(line)
        val ts = obj?.let(PerfLineHints::tsIn)
        val facts = PerfCachedLine(
            row = null,
            numericBytes = 0L,
            leadingTs = PerfLineHints.ownRow.find(line)?.groupValues?.get(1)?.toLongOrNull(),
            model = PerfLineHints.modelOf(line),
            drops = PerfLineHints.dropsOf(line, obj?.let(PerfLineHints::dropsIn)),
            probe = false,
        )
        if (obj == null || ts == null) return facts
        val fields = rowsCache.fields(obj)
        return facts.copy(
            row = PerfRowShape.row(ts, PerfRowWire.header(obj), fields),
            numericBytes = fields.retainedBytes,
            probe = LivenessProbe.legacyRow(obj),
        )
    }

    /** The line as one JSON object, or null. One malformed row in a live-appended JSONL is normal; whole-file read
     *  failures are routed into the scan's errors and so to the window's readError. */
    fun parse(line: String): JsonObject? {
        tally.parsed()
        return JsonScalars.objectOrNull(json, line)
    }
}
