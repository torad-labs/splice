// NEW: V4-230 — where doctor reads the running daemon from. The CLI asks it over loopback with this
// shell's management key, as it always has. The daemon's own doctor (GET /api/doctor) reads the
// answers the daemon already has, in process: asking itself over HTTP from inside a request it was
// serving, it timed out on its own /health in 3 page loads of 6 and read "stopped" (2026-09-25).
package splice.diagnostics.doctor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.head.TraceSetting
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HeadAuthSeen
import splice.daemonclient.HeadRuntime
import splice.daemonclient.HealthProbe
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.Reading
import splice.daemonclient.TraceConfigProbe
import splice.daemonclient.gateway.GatewayLineupJson
import splice.daemonclient.gateway.GatewayRead
import splice.daemonclient.gateway.LoopbackGateway
import splice.diagnostics.doctor.accounts.AccountPoolRead
import splice.diagnostics.doctor.accounts.AccountRosterProjection
import java.nio.file.Path

private const val MODELS_ROUTE = "/api/models"
internal const val CLAUDE_ROUTE = "/api/claude"

/** One read of the daemon past /health: what it answered, or why it was not asked. Each section
 *  words the misses its own way, so the cause stays a case rather than a sentence. */
internal sealed class DaemonRead<out T> {
    data class Answered<T>(val value: T) : DaemonRead<T>()

    /** This shell's state dir holds no management key, so the daemon was not asked. */
    data object KeyAbsent : DaemonRead<Nothing>()

    /** This shell's management key could not be read, for [reason]. */
    data class KeyUnreadable(val reason: String) : DaemonRead<Nothing>()

    /** The daemon was asked and gave no answer. */
    data object Unreachable : DaemonRead<Nothing>()

    /** The daemon answered, but with a body doctor cannot read: it is up, so this is not [Unreachable]. */
    data object Unreadable : DaemonRead<Nothing>()

    /** Why [route] gave nothing to read; null when it answered. */
    fun missed(route: String): String? = when (this) {
        is Answered -> null
        is KeyUnreadable -> "mgmt-key unreadable: $reason"
        KeyAbsent -> "mgmt-key not minted yet"
        Unreadable -> "$route answered with a body doctor cannot read"
        Unreachable -> "$route unreachable"
    }
}

/** Reads the body of a route's answer, which may be one this build cannot read. */
private fun interface AnswerRead<T> {
    operator fun invoke(body: String): DaemonRead<T>
}

/** Everything doctor asks the running daemon. */
internal interface DaemonReads {
    fun health(port: Int): HealthProbe

    fun heads(port: Int, env: EnvReader): DaemonRead<List<HeadRuntime>>

    fun auth(port: Int, env: EnvReader): DaemonRead<Map<String, HeadAuthSeen>>

    fun trace(port: Int, env: EnvReader, heads: Set<String>): DaemonRead<Map<String, TraceSetting>>

    fun accountPools(port: Int, env: EnvReader): AccountPoolsRead

    fun unmappedTiers(port: Int, env: EnvReader): DaemonRead<Map<String, Map<String, String>>>

    /** What the gateway serves: its lineup, every provider served or left out with the gateway's reason. */
    fun gateway(port: Int, env: EnvReader): GatewayRead

    /** What `splice claude --json` says of each provider. */
    fun claudeProviders(port: Int, env: EnvReader): DaemonRead<List<JsonObject>>

    /** The catalog of every extension (GET /api/mods). */
    fun mods(port: Int, env: EnvReader): DaemonRead<List<JsonObject>>
}

/** The CLI's reads: over loopback, with the management key this shell's state dir holds. */
internal class LoopbackDaemon(private val pools: AccountPoolRead) : DaemonReads {
    private val traceConfig = TraceConfigProbe()
    private val lineup = LoopbackGateway()
    private val claude = ClaudeStateRead()

    override fun health(port: Int): HealthProbe = DaemonProbe.healthProbe(port)

    override fun heads(port: Int, env: EnvReader): DaemonRead<List<HeadRuntime>> =
        when (val key = MgmtKeyFile().read(env)) {
            is MgmtKeyRead.Present -> answered(DaemonProbe.headsRuntime(port, key.key))
            MgmtKeyRead.Absent -> DaemonRead.KeyAbsent
            is MgmtKeyRead.Unreadable -> DaemonRead.KeyUnreadable(key.reason)
        }

    override fun auth(port: Int, env: EnvReader): DaemonRead<Map<String, HeadAuthSeen>> =
        when (val key = MgmtKeyFile().read(env)) {
            is MgmtKeyRead.Present -> answered(DaemonProbe.authSeen(port, key.key))
            MgmtKeyRead.Absent -> DaemonRead.KeyAbsent
            is MgmtKeyRead.Unreadable -> DaemonRead.KeyUnreadable(key.reason)
        }

    override fun trace(port: Int, env: EnvReader, heads: Set<String>): DaemonRead<Map<String, TraceSetting>> =
        when (val key = MgmtKeyFile().read(env)) {
            is MgmtKeyRead.Present -> {
                val values = heads.associateWith { head -> traceConfig.read(port, key.key, head) }
                if (values.values.any { it == null }) {
                    DaemonRead.Unreachable
                } else {
                    DaemonRead.Answered(values.mapValues { (_, value) -> checkNotNull(value) })
                }
            }
            MgmtKeyRead.Absent -> DaemonRead.KeyAbsent
            is MgmtKeyRead.Unreadable -> DaemonRead.KeyUnreadable(key.reason)
        }

    override fun accountPools(port: Int, env: EnvReader): AccountPoolsRead = pools(port, env)

    override fun unmappedTiers(port: Int, env: EnvReader): DaemonRead<Map<String, Map<String, String>>> =
        asked(port, env, MODELS_ROUTE, DoctorTierChecks::read)

    override fun claudeProviders(port: Int, env: EnvReader): DaemonRead<List<JsonObject>> =
        asked(port, env, CLAUDE_ROUTE, claude::providers)

    override fun mods(port: Int, env: EnvReader): DaemonRead<List<JsonObject>> =
        asked(port, env, MODS_ROUTE, DoctorModChecks()::read)

    private fun <T> asked(port: Int, env: EnvReader, route: String, read: AnswerRead<T>): DaemonRead<T> =
        when (val key = MgmtKeyFile().read(env)) {
            is MgmtKeyRead.Present -> ControlPlaneClient.send("http://127.0.0.1:$port$route", "GET", key.key)
                ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
                ?.let { read(it.body) } ?: DaemonRead.Unreachable
            MgmtKeyRead.Absent -> DaemonRead.KeyAbsent
            is MgmtKeyRead.Unreadable -> DaemonRead.KeyUnreadable(key.reason)
        }

    override fun gateway(port: Int, env: EnvReader): GatewayRead = lineup.read(port, env)

    /** A refused connection gave no answer; a malformed one is an answer doctor cannot read, worded apart. */
    private fun <T> answered(reading: Reading<T>): DaemonRead<T> = when (reading) {
        is Reading.Answered -> DaemonRead.Answered(reading.value)
        Reading.Refused -> DaemonRead.Unreachable
        Reading.Malformed -> DaemonRead.Unreadable
    }
}

/** The daemon's own reads: the answers it gave itself in process, so its doctor never waits on the
 *  port it is serving from and needs no key. [port] only names where the daemon listens. A body that
 *  does not parse is a bug in the daemon that wrote it, so heads and auth let it reach the section's
 *  crash row rather than read it as a miss. */
internal class AnsweredDaemon(private val answers: DaemonAnswers) : DaemonReads {
    override fun health(port: Int): HealthProbe =
        Cancellables.runCatchingCancellable { HealthProbe.Up(DaemonProbe.parseHealth(answers.health)) }
            .getOrElse { failure ->
                HandledFailures.record("daemon_reads.parse_health", failure)
                HealthProbe.Odd("its own /health answer did not parse")
            }

    override fun heads(port: Int, env: EnvReader): DaemonRead<List<HeadRuntime>> =
        DaemonRead.Answered(DaemonProbe.parseHeadsRuntime(answers.heads))

    override fun auth(port: Int, env: EnvReader): DaemonRead<Map<String, HeadAuthSeen>> =
        DaemonRead.Answered(DaemonProbe.parseAuthSeen(answers.auth))

    override fun trace(port: Int, env: EnvReader, heads: Set<String>): DaemonRead<Map<String, TraceSetting>> =
        DaemonRead.Answered(answers.trace)

    override fun accountPools(port: Int, env: EnvReader): AccountPoolsRead =
        AccountRosterProjection().read(answers.accounts)

    override fun unmappedTiers(port: Int, env: EnvReader): DaemonRead<Map<String, Map<String, String>>> =
        DaemonRead.Answered(answers.unmappedTiers)

    override fun gateway(port: Int, env: EnvReader): GatewayRead =
        answers.gateway?.let(GatewayLineupJson()::parse)?.let(GatewayRead::Read)
            ?: GatewayRead.Unknown("the gateway is not open yet")

    override fun claudeProviders(port: Int, env: EnvReader): DaemonRead<List<JsonObject>> =
        answers.claude?.let(ClaudeStateRead()::providers) ?: DaemonRead.Unreachable

    override fun mods(port: Int, env: EnvReader): DaemonRead<List<JsonObject>> =
        answers.mods?.let(DoctorModChecks()::read) ?: DaemonRead.Unreachable
}

/** The running model answer and its doctor checks, kept beside both daemon read implementations. */
internal object DoctorTierChecks {
    private val json = Json

    fun read(body: String): DaemonRead<Map<String, Map<String, String>>> =
        Cancellables.runCatchingCancellable { DaemonRead.Answered(parse(body)) }.getOrElse { failure ->
            HandledFailures.record("daemon_reads.parse_models", failure)
            DaemonRead.Unreadable
        }

    /** Every missing or mistyped field throws IllegalArgumentException, which [read] answers as unreadable. */
    private fun parse(body: String): Map<String, Map<String, String>> =
        requireNotNull(json.parseToJsonElement(body).jsonObject["heads"]).jsonArray.associate { entry ->
            val head = entry.jsonObject
            val models = requireNotNull(head["models"]).jsonArray
            requireNotNull(JsonScalars.str(head, "head")) to models.mapNotNull { value ->
                val row = value.jsonObject
                val slot = JsonScalars.str(row, "slot")
                if (requireNotNull(row["resolved"]?.jsonPrimitive?.booleanOrNull) || slot == null) {
                    null
                } else {
                    slot to requireNotNull(JsonScalars.str(row, "id"))
                }
            }.toMap()
        }

    /** That the declared tiers went unchecked, when the daemon answered with a body this build cannot read. */
    fun unread(read: DaemonRead<*>?): List<DoctorCheck> =
        listOfNotNull(read?.takeIf { it == DaemonRead.Unreadable }?.missed(MODELS_ROUTE)).map {
            DoctorCheck(
                "model-slots",
                CheckStatus.WARN,
                "$it, so the declared model slots went unchecked",
                FIX_RESTART,
                fixKind = FixKind.COMMAND,
            )
        }

    fun checks(unmapped: Map<String, Map<String, String>>?, configPath: Path): List<DoctorCheck> =
        unmapped.orEmpty().flatMap { (head, tiers) ->
            tiers.map { (slot, id) ->
                DoctorCheck(
                    "model-slot:$head:$slot",
                    CheckStatus.WARN,
                    "$head: $slot maps to $id, which is not offered by the running catalog; $slot stays unmapped",
                    "check the provider's models, discovery filters and the tier declaration in $configPath",
                )
            }
        }
}
