// NEW: V4-174 — show trace policy and boot-vs-declaration mismatches in doctor.
// V4-387 defaults tracing ON: doctor names opted-out heads and pending restart mismatches, not
// every head that is writing by default. A stopped daemon only supplies the next-start declaration.
// What a provider's own overrides say reaches every head on it that says nothing itself, and the gateway's turns, so
// a provider no head runs has a row too.
package splice.diagnostics.doctor

import splice.core.config.BoolKnobWords
import splice.core.config.Knob
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.config.SpliceConfig
import splice.core.head.TraceSetting
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.util.EnvReader
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths

/** [env] is the environment the daemon reads, so the retention named is the one the daemon resolves: a head's own
 *  traceRetentionDays when someone set it, else the history window (SpliceConfig.traceKeptDays). */
internal class DoctorTraceChecks(
    private val statePaths: StatePaths,
    private val env: EnvReader = EnvReader(System::getenv),
) {

    /** [running] is absent when the daemon was stopped or its effective config could not be read.
     *  Its missing head is equally unknown, never silently interpreted as trace off. */
    internal fun traceChecks(
        topology: Topology,
        running: Map<String, TraceSetting>? = null,
    ): List<DoctorCheck> {
        val config = TopologyStatePaths(env).settings(topology, statePaths)
        val ofHeads = topology.heads.mapNotNull { (key, head) ->
            val own = head.overrides[Knob.TRACE.key]
            val shared = topology.providers[head.provider]?.overrides?.get(Knob.TRACE.key)
            val table = if (own != null) "heads.$key" else "providers.${head.provider}"
            traceCheck(WrittenTrace(key, table, own ?: shared), config.getConfig(key), running?.get(key))
        }
        return ofHeads + headlessChecks(topology, config)
    }

    /** The providers no head runs, by the key `splice trace` takes. The daemon's trace read answers for heads alone, so
     *  these say what the next start does. */
    private fun headlessChecks(topology: Topology, config: ConfigService): List<DoctorCheck> {
        val books = BooksKeys(topology)
        val headless = topology.providers.filterKeys { key -> topology.heads.values.none { it.provider == key } }
        return headless.mapNotNull { (key, provider) ->
            val written = WrittenTrace(books.forProvider(key), "providers.$key", provider.overrides[Knob.TRACE.key])
            traceCheck(written, config.getConfig("$PROVIDER_LAYER_PREFIX$key"), booted = null)
        }
    }

    /** [next] is the configuration the next start resolves. A word it cannot read keeps the default there, so that word
     *  is judged as written. */
    private fun traceCheck(written: WrittenTrace, next: SpliceConfig, booted: TraceSetting?): DoctorCheck? = when {
        written.value != null && BoolKnobWords.of(written.value) == null -> invalidRow(written)
        next.trace && booted?.enabled != false -> null
        else -> traceRow(written, next, booted)
    }

    private fun invalidRow(written: WrittenTrace): DoctorCheck = DoctorCheck(
        "trace:${written.key}",
        CheckStatus.FAIL,
        "[${written.table}] sets overrides.trace to a value that is neither true nor false; no value is echoed",
        "set trace = \"true\" or remove the override; trace defaults on at the next start",
    )

    /** Forever is no number of days: the history window kept with no limit reads as such. */
    private fun kept(days: Int): String = if (days == Int.MAX_VALUE) "kept with no time limit" else "kept $days day(s)"

    private fun traceRow(written: WrittenTrace, next: SpliceConfig, booted: TraceSetting?): DoctorCheck {
        val key = written.key
        val pending = booted != null && booted.enabled != next.trace
        val lead = when {
            booted == null -> "$key will not write its FULL request/response trace on the next start"
            booted.enabled -> "$key still writes until the next restart: its FULL request/response trace"
            next.trace ->
                "$key will write after the next restart; nothing is written now. " +
                    "Its FULL request/response trace"
            else -> "$key does not write its request and reply trace"
        }
        val setting = if (next.trace) "" else " [${written.table}] sets overrides.trace = \"false\"."
        val tense = if (booted?.enabled == true) "It records" else "When enabled, it records"
        val detail = "$lead.$setting $tense every request it receives, every upstream attempt with the exact body " +
            "it sent (credentials redacted) and the raw response, and every frame it streamed back, " +
            "as one file per UTC day; the declared directory for the next start is " +
            "${statePaths.traceDir} (owner-only); declared files are ${kept(next.traceKeptDays)} " +
            "on the next start; read with `splice trace $key`"
        val fix = if (next.trace) {
            "restart to begin tracing $key; `splice trace $key --purge` deletes what was written"
        } else {
            "remove overrides.trace = \"false\" from [${written.table}] and restart to resume tracing; " +
                "`splice trace $key --purge` deletes what was written"
        }
        return DoctorCheck(
            "trace:$key",
            CheckStatus.WARN,
            detail,
            fix,
            notes = DoctorCheckNotes(pendingRestart = pending),
        )
    }

    /** What splice.toml says of the trace kept under [key]: [value] as written, and the [table] that writes it. */
    private data class WrittenTrace(val key: String, val table: String, val value: String?)
}
