// Deterministic, operator-free seven-day usage history at the reported request and token scale.
package splice.usage.sources

import splice.core.perf.PerfKeys
import java.nio.file.Files
import java.nio.file.Path

const val SCALE_REQUESTS = 87_559
const val SCALE_TOKENS = 25_440_000_000L
const val SCALE_SINCE = 1_800_000_000_000L
private const val METRIC_COUNT = 35
private const val DETAIL_LENGTH = 192
private const val OUTPUT_TOKENS = 64
private const val SESSION_COUNT = 128
private const val FIRST_BYTE_RANGE = 10_000
private const val WEEK_MS = 7L * 24 * 60 * 60 * 1_000

class SyntheticPerfHistory(private val directory: Path) {
    val file: Path = directory.resolve("synthetic-perf.jsonl")

    fun create(requests: Int = SCALE_REQUESTS) {
        write(file.resolveSibling("${file.fileName}.1"), SCALE_SINCE - WEEK_MS, requests)
        write(file, SCALE_SINCE, requests)
    }

    private fun write(path: Path, start: Long, requests: Int) {
        val metrics = (0 until METRIC_COUNT).joinToString(",") { "\"metric_$it\":12" }
        val detail = "x".repeat(DETAIL_LENGTH)
        Files.newBufferedWriter(path).use { writer ->
            repeat(requests) { index ->
                val tokens = SCALE_TOKENS / SCALE_REQUESTS + if (index < SCALE_TOKENS % SCALE_REQUESTS) 1 else 0
                val timestamp = start + index * WEEK_MS / SCALE_REQUESTS
                val input = tokens - OUTPUT_TOKENS
                writer.write(
                    """{"ts":$timestamp,"outcome":"ok","model":"synthetic-model","session":"synthetic",""" +
                        """"session_id":"synthetic-session-${index % SESSION_COUNT}",""" +
                        """"response_message_id":"synthetic-response-$index",""" +
                        """"account":"synthetic-account","turn":"synthetic-turn-$index","compact":false,""" +
                        """"cache_cold":false,""" +
                        """"${PerfKeys.IN_TOKENS}":$input,"${PerfKeys.OUT_TOKENS}":$OUTPUT_TOKENS,""" +
                        """"${PerfKeys.CACHED_TOKENS}":0,""" +
                        """"${PerfKeys.FIRST_BYTE}":${index % FIRST_BYTE_RANGE + 1},""" +
                        """$metrics,"ignored_detail":"$detail"}""",
                )
                writer.newLine()
            }
        }
    }
}
