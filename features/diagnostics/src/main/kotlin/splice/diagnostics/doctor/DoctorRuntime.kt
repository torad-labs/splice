// NEW: (JW-05, split from DoctorCommand.kt — the file sits at detekt's function budget): the
// doctor runtime section. Every other section reads configuration and presence; this one reads
// what actually HAPPENED — the G20 health counters (/api/heads) and the per-head perf JSONL
// outcome tail — so a fully-configured install with dying turns cannot print "Everything
// checks out." Nov 30, 2026: each row is a provider's, from the gateway's counters for it and
// those of any head still on it (ProviderRuntimeReads); no row names a head.
package splice.diagnostics.doctor

import splice.core.head.RateLimitHealth
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.HeadRuntime
import splice.daemonclient.HealthView
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayRead
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths

/** The doctor runtime section as a constructed collaborator (Kotlin style law, 2026-08-15: main
 *  sources carry no top-level functions). Stateless — DoctorCommand builds one and asks it; every
 *  member keeps the old function's name so the diff is a receiver insertion. */
internal class DoctorRuntime {

    /** JW-05: the runtime section. Honest-severity rule as in auth: everything here is WARN at
     *  worst — a runtime error count is a diagnosis, never a config failure the exit code should
     *  block on. Counters are since-last-restart (G20 resets them); the perf tail is recency-framed
     *  (last N turns), never lifetime totals. Fail-open at every hop: no daemon, no key, or an
     *  unreachable endpoint each degrade to one INFO row, never a crash and never a fabricated OK. */
    internal fun runtimeChecks(
        snapshot: DaemonSnapshot,
        envReader: EnvReader,
        reads: DaemonReads,
        topology: Topology? = null,
    ): List<DoctorCheck> {
        val statePaths = TopologyStatePaths(envReader).current()
        snapshot.unanswered?.let { return listOf(skipped(it)) }
        // The key is read ONCE, inside the loopback read (review #94, F154: a guard-and-use double read
        // raced key rotation), and a key never minted is not a key that could not be read (DR-174).
        val heads = reads.heads(snapshot.port, envReader)
        val lineup = (snapshot.gateway as? GatewayRead.Read)?.lineup
        val missed = heads.missed("/api/heads")
        if (lineup == null && missed != null) return listOf(skipped(missed))
        val headRuntimes = (heads as? DaemonRead.Answered)?.value.orEmpty()
        val clean = if (missed == null) "none since last restart" else "none on the gateway since last restart"
        return partial(missed) + ProviderRuntimeReads(lineup, topology).of(headRuntimes).flatMap { read ->
            val name = providerName(read.runtime.key, topology)
            providerRuntimeRows(read.runtime, statePaths, name, read.perfKeys, clean)
        }
    }

    /** That the heads' own counters are missing from the figures below, and why. */
    private fun partial(missed: String?): List<DoctorCheck> = listOfNotNull(missed).map {
        val said = "the errors below are the gateway's alone; a head's own are not read ($it)"
        DoctorCheck("runtime", CheckStatus.INFO, said)
    }

    private fun skipped(why: String) = DoctorCheck("runtime", CheckStatus.INFO, "skipped ($why)")

    /** A provider's rows: [h] is its counters, keyed by the provider, [perfKeys] every key its turns are filed under,
     *  and [clean] what a provider with no error reads. */
    internal fun providerRuntimeRows(
        h: HeadRuntime,
        statePaths: StatePaths,
        providerName: String = "the provider",
        perfKeys: List<String> = listOf(h.key),
        clean: String = "none since last restart",
    ): List<DoctorCheck> {
        val rates = h.rateLimit
        val limited = rates != null && (rates.providerTurns > 0 || rates.heldTurns > 0)
        val hasEvents = h.providerErrors > 0 || h.localOriginErrors > 0
        val counters = if (limited || hasEvents) {
            DoctorCheck(
                "provider ${h.key} errors",
                CheckStatus.WARN,
                if (limited) {
                    rateLimitSentence(h, providerName)
                } else {
                    errorSentence(h)
                },
                "splice logs --provider ${h.key} --tail 50",
                fixKind = FixKind.COMMAND,
                notes = DoctorCheckNotes(
                    details = if (limited) {
                        "Provider errors: ${h.providerErrors}. Errors inside splice: ${h.localOriginErrors}."
                    } else {
                        null
                    },
                ),
            )
        } else {
            DoctorCheck("provider ${h.key} errors", CheckStatus.OK, clean)
        }
        val perf = perfKeys.map(statePaths::perfStatsFile)
        return listOf(counters, DoctorProbeWrite().perfTailRow(h.key, perf.first(), perf.drop(1)))
    }

    private fun errorSentence(h: HeadRuntime): String {
        val count = if (h.providerErrors == 0L) h.localOriginErrors else h.providerErrors
        val errors = if (count == 1L) "error" else "errors"
        val where = when {
            h.providerErrors == 0L -> "${h.localOriginErrors} $errors inside splice"
            h.localOriginErrors == 0L -> "${h.providerErrors} $errors at the provider"
            else -> "${h.providerErrors} $errors at the provider and ${h.localOriginErrors} inside splice"
        }
        return "${h.key}: $where since the restart"
    }

    private fun rateLimitSentence(h: HeadRuntime, provider: String): String {
        val rates = checkNotNull(h.rateLimit)
        val total = rates.providerTurns + rates.heldTurns
        val turns = if (total == 1L) "turn" else "turns"
        val held = if (rates.heldTurns > 0) {
            "; splice held back ${rates.heldTurns} of them while it cooled down."
        } else {
            "."
        }
        return "${h.key}: $total $turns hit $provider's rate limit after the restart$held"
    }

    private fun providerName(key: String, topology: Topology?): String {
        val provider = topology?.providers?.get(key) ?: return "the provider"
        val family = ProviderFamilyRule().of(key, provider)
        return when (family) {
            null -> key
            "anthropic" -> "Anthropic"
            "local" -> "the local runtime"
            else -> splice.core.topology.ApiKeyProviderRegistry.row(family)?.label
                ?: family.replaceFirstChar { it.uppercaseChar() }
        }
    }

    /** The TURN-PATH verdict — ranked ABOVE the head counters by its caller, because it outranks them:
     *  during the 91h wedge every counter was perfect (4 ready, 0 failed) while not one turn could
     *  complete, so a doctor reading only counters certifies a total outage as healthy. This file's
     *  reason for existing, applied to liveness: a configured install with dying turns must not print
     *  "Everything checks out."
     *
     *  Null on a pre-probe daemon that omits `ok` — absent evidence is not evidence of health, so
     *  nothing is claimed. FAIL (not WARN) when a head is named: unlike the rest of this file's
     *  counters, a wedged turn path is not a diagnosis of degraded quality, it is the outage.
     *  Lives here rather than in DoctorCommand.kt only because that file sits at detekt's function
     *  budget — same reason JW-05 split this file off in the first place. */
    internal fun turnPathCheck(h: HealthView): DoctorCheck? = when {
        h.ok == null -> null
        h.turnPathStalled.isNotEmpty() -> DoctorCheck(
            "turn path",
            CheckStatus.FAIL,
            "WEDGED on ${h.turnPathStalled.joinToString(", ")}: requests are accepted but never " +
                "answered (loopback probes timed out). This is the 91h-outage signature. After a restart, " +
                "`splice logs --provider <key> --tail 100` says why.",
            "splice restart",
            fixKind = FixKind.COMMAND,
        )
        // ok:false naming no head is still a refusal to certify health; reporting it beats falling
        // through to the counters, which is the exact false green being fenced off.
        h.ok == false -> DoctorCheck("turn path", CheckStatus.WARN, "the daemon reports ok:false without naming a head")
        else -> DoctorCheck("turn path", CheckStatus.OK, "loopback probes are completing")
    }
}

// The runtime section reads per provider: a provider's turns run on the gateway's own runtime for it, whose counters
// /api/gateway carries, and on any head splice.toml still runs on it, whose counters /api/heads carries (Nov 30, 2026).

/** One provider's counters, keyed by the provider, and every key its turns are filed under. */
internal data class ProviderRuntimeRead(val runtime: HeadRuntime, val perfKeys: List<String>)

/** Each provider's runtime: the gateway's counters for it and those of every head splice.toml runs on it, summed. */
internal class ProviderRuntimeReads(private val lineup: GatewayLineup?, private val topology: Topology?) {

    /** The providers in the gateway's order, then any provider only a head of [heads] names. */
    fun of(heads: List<HeadRuntime>): List<ProviderRuntimeRead> {
        val served = lineup ?: GatewayLineup(emptyList())
        val gateway = served.providers.mapNotNull { provider ->
            val runtime = served.health[provider.key] ?: return@mapNotNull null
            ProviderRuntimeRead(runtime.copy(key = provider.key), listOf(provider.booksKey ?: provider.key))
        }
        val fromHeads = heads.map { ProviderRuntimeRead(it.copy(key = providerOf(it.key)), listOf(it.key)) }
        return (gateway + fromHeads).groupBy { it.runtime.key }.values.map { reads -> reads.reduce(this::merged) }
    }

    /** The provider a head serves: splice.toml says it; with no splice.toml read, the provider whose books it shares. */
    private fun providerOf(head: String): String =
        topology?.heads?.get(head)?.provider ?: lineup?.owning(head)?.key ?: head

    private fun merged(a: ProviderRuntimeRead, b: ProviderRuntimeRead): ProviderRuntimeRead {
        val rates = listOfNotNull(a.runtime.rateLimit, b.runtime.rateLimit).takeIf { it.isNotEmpty() }
            ?.let { all -> RateLimitHealth(all.sumOf { it.providerTurns }, all.sumOf { it.heldTurns }) }
        val runtime = a.runtime.copy(
            localOriginErrors = a.runtime.localOriginErrors + b.runtime.localOriginErrors,
            providerErrors = a.runtime.providerErrors + b.runtime.providerErrors,
            rateLimit = rates,
        )
        return ProviderRuntimeRead(runtime, (a.perfKeys + b.perfKeys).distinct())
    }
}
