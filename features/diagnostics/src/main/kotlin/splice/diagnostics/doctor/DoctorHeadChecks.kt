// NEW: (JW-02, split from DoctorCommand.kt, which sits at detekt's 14-function file budget) the daemon section's
// verdicts beyond the daemon line: the turn path, what the gateway serves, whether the running config is the file on
// disk, and the management key. Nov 30, 2026: the per-head rows (the heads counters and each head's port probe) were
// removed with heads; set up is what the gateway serves.
package splice.diagnostics.doctor

import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.daemonclient.gateway.GatewayRead
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** The doctor per-head checks as a constructed collaborator (Kotlin style law, 2026-08-15: main
 *  sources carry no top-level functions). Receives the ONE [DoctorRuntime] the run holds, so the
 *  turn-path verdict here and the runtime section's own rows read the same instrument. Every member
 *  keeps the old function's name so the diff at each call site is a receiver insertion. */
internal class DoctorHeadChecks(private val doctorRuntime: DoctorRuntime) {

    private val mgmtKeyCheckName = "mgmt-key"
    private val gatewayCheckName = "gateway"

    /** JW-02: the turn path's verdict while the daemon answers: a daemon that accepts requests and never answers them
     *  is wedged, whatever else it reports. */
    internal fun turnPath(snapshot: DaemonSnapshot): List<DoctorCheck> =
        listOfNotNull(snapshot.health?.let(doctorRuntime::turnPathCheck))

    /** What the gateway serves (Nov 30, 2026): an install is set up when the gateway serves at least one provider,
     *  and has no heads. Each provider it leaves out is a row with the gateway's own reason, and each it could not
     *  start a warning with why. With the daemon not answering, what it serves is unknown, and the row says so rather
     *  than guessing from files. */
    internal fun gatewayChecks(
        snapshot: DaemonSnapshot,
        hasRemote: Boolean = false,
    ): List<DoctorCheck> = when (val read = snapshot.gateway) {
        null -> listOfNotNull(
            snapshot.unanswered?.let { DoctorCheck(gatewayCheckName, CheckStatus.INFO, "unknown: $it") },
        )
        is GatewayRead.Unknown -> listOf(
            DoctorCheck(
                gatewayCheckName,
                CheckStatus.WARN,
                "unknown: ${read.reason}",
                FIX_LOGS,
                fixKind = FixKind.COMMAND,
            ),
        )
        is GatewayRead.Read -> lineupChecks(read.lineup, hasRemote)
    }

    private fun lineupChecks(lineup: GatewayLineup, hasRemote: Boolean): List<DoctorCheck> {
        val served = lineup.served.filter { it.servedModels > 0 }
        val summary = when {
            served.isNotEmpty() -> {
                val models = served.sumOf { it.servedModels }
                val names = served.joinToString(", ") { it.key }
                DoctorCheck(gatewayCheckName, CheckStatus.OK, "serves $models model(s) from ${served.size}: $names")
            }
            lineup.providers.isNotEmpty() -> DoctorCheck(
                gatewayCheckName,
                CheckStatus.INFO,
                "no local models available; check provider details",
                "splice status",
                fixKind = FixKind.COMMAND,
            )
            hasRemote && lineup.unbuilt.isEmpty() -> DoctorCheck(
                gatewayCheckName,
                CheckStatus.INFO,
                "remote commands are separate from the local gateway",
                "splice remote",
                fixKind = FixKind.COMMAND,
            )
            lineup.unbuilt.isEmpty() -> DoctorCheck(
                gatewayCheckName,
                CheckStatus.INFO,
                "not set up yet: the gateway serves no provider",
                "splice setup",
                fixKind = FixKind.COMMAND,
            )
            else -> DoctorCheck(
                gatewayCheckName,
                CheckStatus.WARN,
                "serves no provider",
                FIX_LOGS,
                fixKind = FixKind.COMMAND,
            )
        }
        val leftOut = lineup.providers.mapNotNull { provider ->
            provider.leftOut?.let { DoctorCheck("provider ${provider.key}", CheckStatus.INFO, "left out: $it") }
        }
        val unbuilt = lineup.unbuilt.map { (key, why) ->
            DoctorCheck("provider $key", CheckStatus.WARN, "not running: $why", FIX_LOGS, fixKind = FixKind.COMMAND)
        }
        val empty = lineup.served.filter { it.servedModels == 0 }.map(::withoutModels)
        return listOf(summary) + leftOut + unbuilt + empty + lineup.providers.mapNotNull(::withoutFields)
    }

    /** A provider the gateway serves no model of: no turn can reach it, and the summary's count passes over it. */
    private fun withoutModels(provider: GatewayProvider): DoctorCheck {
        val (said, fix) = if (provider.listedModels == 0) {
            "serves no model: it lists none" to
                "add a [[providers.${provider.key}.models]] row to splice.toml, or let its endpoint list one, then " +
                "run `splice restart`"
        } else {
            "serves none of its ${provider.listedModels} listed models" to
                "turn one on on the console's Gateway page (`splice console`)"
        }
        return DoctorCheck("provider ${provider.key}", CheckStatus.WARN, said, fix)
    }

    /** A provider whose turns ran without part of what the client asked. A warning, never a failure: they ran. */
    private fun withoutFields(provider: GatewayProvider): DoctorCheck? {
        val fields = provider.leftOutFields.takeIf { it.isNotEmpty() } ?: return null
        val named = fields.entries.joinToString(", ") { (field, turns) ->
            "`$field` ($turns ${if (turns == 1L) "turn" else "turns"})"
        }
        return DoctorCheck(
            "provider ${provider.key}",
            CheckStatus.WARN,
            "since splice started, turns ran without $named: this splice does not know these request fields or their " +
                "values. A newer splice may. To refuse such turns instead, set leaveOutUnknownFields = \"false\" " +
                "under [providers.${provider.key}.overrides] and run `splice restart`",
            "splice upgrade",
            fixKind = FixKind.COMMAND,
        )
    }

    /** JW-04: is the file on disk still the one the daemon runs? Compared digest-to-digest (the
     *  doctor hashes the local file; the daemon publishes the version it runs — the booted bytes, or
     *  a later edit that moved only context windows, which it re-reads live since V4-162), with the
     *  daemon's own topologyStale recompute as the belt. Fail-open: no health, no published digest,
     *  or an unreadable local file all mean no row — never a fabricated verdict. */
    internal fun topologyFreshness(snapshot: DaemonSnapshot, configPath: Path?): DoctorCheck? {
        val h = snapshot.health
        val booted = h?.topology?.digest?.takeIf { it.isNotEmpty() }
        val local = booted?.let { configPath?.let(TopologyLoader::currentDigest) } ?: return null
        return if (local == booted && h.topology.stale != true) {
            DoctorCheck("topology", CheckStatus.OK, "running config matches the file on disk")
        } else {
            DoctorCheck(
                "topology",
                CheckStatus.WARN,
                "splice.toml changed since the daemon booted, so the running topology is stale",
                "splice restart",
                fixKind = FixKind.COMMAND,
            )
        }
    }

    // LOST-COVERAGE fix: a missing mgmt-key file 401s every bearer endpoint. Present → OK; absent while
    // the daemon RUNS is a hard FAIL (the daemon holds its boot-minted key in memory and re-reads no
    // file, and `splice restart` can't authenticate the shutdown without the file — so the honest fix
    // is a manual kill, after which the next launch re-mints via MgmtKey.ensure()); absent while stopped
    // is benign (minted on first launch).
    internal fun mgmtKeyCheck(statePaths: StatePaths, daemonRunning: Boolean): DoctorCheck {
        val keyFile = statePaths.mgmtKeyFile
        val read = Cancellables.runCatchingCancellable { Files.readString(keyFile).trim().isNotEmpty() }
        val failure = read.exceptionOrNull()
        return when {
            read.getOrDefault(false) -> DoctorCheck(mgmtKeyCheckName, CheckStatus.OK, keyFile.toString())
            // DR-41a: Files.exists() returns false when access is indeterminate. Among read failures,
            // only a definitive NoSuchFileException means missing; any other expected failure means the
            // key may exist but is unreadable, so never tell the operator to re-mint on that evidence.
            failure != null && failure !is NoSuchFileException -> DoctorCheck(
                mgmtKeyCheckName,
                CheckStatus.FAIL,
                "unreadable at $keyFile (${SafeFailureText.render(failure)}), so admin endpoints will 401",
                "fix the file's permissions; it may exist, so nothing needs re-minting",
            )
            daemonRunning -> DoctorCheck(
                mgmtKeyCheckName,
                CheckStatus.FAIL,
                "missing at $keyFile, so admin endpoints will 401",
                "terminate the daemon process manually; the next launch re-mints the key",
            )
            else -> DoctorCheck(mgmtKeyCheckName, CheckStatus.INFO, "minted on first launch")
        }
    }
}
