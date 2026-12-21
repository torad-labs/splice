// NEW: validated streaming perf facts; unsupported shapes use the existing tree parser.
package splice.usage.sources

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonFactoryBuilder
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.util.JsonRecyclerPools
import splice.core.perf.PerfRowWire
import splice.core.util.Cancellables
import splice.usage.perf.PerfRow

// why: 128 fields cover the live rows (25 to 79 fields, a median of 66 to 69) with headroom and bound retained duplicate-name
// scratch. At 64 every live row took the tree reader, an exception and a full parse per row, 10 to 26 s a query on 100 MB.
private const val PERF_STREAM_FIELD_LIMIT = 128

// why: 4 Ki characters cover the measured 1 KiB row with headroom and cap the source-owned recycler buffer.
private const val PERF_STREAM_LINE_CHARS = 4_096

/** Every canonicalized name belongs to the source's charged pool; a refused name discards the factory table. */
internal class PerfRowDecode(private val pool: PerfFieldNames) {
    private val recycler = JsonRecyclerPools.newBoundedPool(1)
    private var factory = JsonFactoryBuilder().disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
        .recyclerPool(recycler).build()

    // why: a set, not a list: the duplicate check ran over every earlier name of a 66-field row, a fifth of each
    // decode in the startup scan (measured with JFR)
    private val seen = HashSet<String>()
    private val numbers = PerfNumericBuilder(pool)
    private var unsharedNames = false

    fun decode(line: String): Result<PerfDecodedRow> = Cancellables.runCatchingCancellable {
        var completed = false
        try {
            require(line.length <= PERF_STREAM_LINE_CHARS) { "large perf row requires the tree reader" }
            val decoded = factory.createParser(line).use { parser ->
                require(parser.nextToken() == JsonToken.START_OBJECT) { "perf row is not an object" }
                val header = PerfRowWire.Header()
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    val key = requireNotNull(parser.currentName())
                    val shared = pool.share(key)
                    if (shared !== key || !pool.contains(key)) unsharedNames = true
                    require(seen.size < PERF_STREAM_FIELD_LIMIT) { "wide perf row requires the tree reader" }
                    require(seen.add(key)) { "duplicate perf field requires the tree reader" }
                    val token = requireNotNull(parser.nextToken())
                    require(token.isScalarValue) { "nested perf input requires the tree reader" }
                    require(token != JsonToken.VALUE_NUMBER_FLOAT) { "noninteger lexeme requires the tree reader" }
                    if (token == JsonToken.VALUE_NUMBER_INT) {
                        val value = parser.longValue
                        numbers.put(key, value)
                        header.acceptNumber(key, value)
                    } else if (header.consumesText(key)) {
                        header.accept(key, parser.valueAsString)
                    }
                }
                require(parser.currentToken() == JsonToken.END_OBJECT) { "unterminated perf row" }
                require(parser.nextToken() == null) { "trailing perf input" }
                val fields = numbers.fields()
                // The single legacy probe fingerprint stays in LivenessProbe, via the tree reader.
                require(header[PerfRowWire.Text.MODEL] != "") { "empty model requires legacy probe classification" }
                val ts = requireNotNull(fields[PerfRowWire.TS]) { "missing numeric perf timestamp" }
                PerfDecodedRow(PerfRowShape.row(ts, header, fields), fields.retainedBytes, header.drops)
            }
            completed = true
            decoded
        } finally {
            // nextToken can canonicalize a name and fail on its value before the name reaches our charged pool.
            if (unsharedNames || !completed) {
                factory = JsonFactoryBuilder().disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
                    .recyclerPool(recycler).build()
            }
            unsharedNames = false
            seen.clear()
            numbers.clear()
        }
    }
}

internal data class PerfDecodedRow(val row: PerfRow, val numericBytes: Long, val drops: Long?)
