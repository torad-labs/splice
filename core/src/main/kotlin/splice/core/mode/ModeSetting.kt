// NEW: splice.toml's `[modes.<name>]` tables (modes/README.md, "Turning a mode on and off"), read apart from the
// schema decode the way capability tables are (CapabilityToml), so each wrong one is a finding of its own, all listed
// at once, and none quotes a value. The modes themselves are :modes-api's: core is handed their names, never them.
package splice.core.mode

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.capability.CapabilityTable
import splice.core.capability.CapabilityToml
import splice.core.capability.MAX_RESULT_BYTES_KEY
import splice.core.capability.MAX_ROUNDS_KEY
import splice.core.capability.TIMEOUT_S_KEY
import splice.core.capability.ToolLimitRanges
import splice.core.capability.ToolLimits
import splice.core.server.serverRoots
import splice.core.topology.TopologyFinding

/** One mode's switches in splice.toml: [on] for every provider (null when unset), and [heads], provider key -> on.
 *  On a team server, [serverRoutes] lets key holders reach the mode under `/server/mod/<name>/...` and
 *  [serverAdminOnly] keeps those routes to the server's admins; each is null when unset, which is false. [limits] is
 *  `timeout_s`, `max_result_bytes` and `max_rounds`, which bound the mode's tools (docs/specs/harness.md, decision
 *  14); each unset one is every tool's default. */
public data class ModeSetting(
    val on: Boolean? = null,
    val heads: Map<String, Boolean> = emptyMap(),
    val serverRoutes: Boolean? = null,
    val serverAdminOnly: Boolean? = null,
    val limits: ToolLimits = ToolLimits(),
)

/** The modes splice carries, as boot is handed them: their names, and the catalog's findings for broken ones. */
public data class FoundModes(val names: Set<String>, val findings: List<TopologyFinding> = emptyList())

/** What each table sets by mode name, and a finding for each fault. A table with a fault turns its mode off: a switch
 *  nobody can read is never on. A table naming no mode, or an entry for no provider, sets nothing and is left out. */
public data class ModeSettingsRead(val settings: Map<String, ModeSetting>, val findings: List<TopologyFinding>)

/** Reads `[modes.<name>]` tables against the providers splice.toml declares, which `heads.<key>` names since 0.7.0
 *  ([heads] null leaves that check out), the modes splice found ([modes] null leaves that check out), and the
 *  commands `[server] commands` serves ([served] null leaves out the check that a mode serving the listener takes
 *  none of their names, nor one of [serverRoots]). */
public class ModeSettingsReader(
    private val heads: Set<String>?,
    private val modes: Set<String>?,
    private val served: Set<String>? = null,
) {
    public fun read(tables: List<CapabilityTable>): ModeSettingsRead {
        val findings = mutableListOf<TopologyFinding>()
        val settings = LinkedHashMap<String, ModeSetting>()
        val taken = served?.let { it + serverRoots }
        for (table in tables) {
            val before = findings.size
            val setting = ModeTableCheck(table, heads, modes, taken, findings).setting()
            val faulty = findings.drop(before).any { !it.inert }
            settings[table.name] = if (faulty) ModeSetting(on = false, serverRoutes = false) else setting
        }
        return ModeSettingsRead(settings, findings)
    }
}

/** One table's reading; each fault goes to [findings] by its key path. */
private class ModeTableCheck(
    private val table: CapabilityTable,
    private val heads: Set<String>?,
    private val modes: Set<String>?,
    /** The names a mode serving the listener may not take; null leaves the check out. */
    private val taken: Set<String>?,
    private val findings: MutableList<TopologyFinding>,
) {
    private val path = "$MODE_TABLES.${table.name}"
    private val ranges = ToolLimitRanges()

    private fun fault(key: String?, message: String) {
        val at = key?.let { table.lines[it] } ?: table.line
        findings += TopologyFinding(if (key == null) path else "$path.$key", message, at)
    }

    fun setting(): ModeSetting {
        if (modes != null && table.name !in modes) {
            findings += TopologyFinding(path, "names no mode splice carries", table.line, inert = true)
        }
        if (table.listed) fault(null, "is a list of tables; write it as one [$path] table")
        table.keys.keys.filter { it !in KEYS }.forEach { key ->
            if (key == CapabilityToml.WHOLE) fault(null, "is not a table") else fault(key, NOT_A_KEY)
        }
        val routes = switch(MODE_SERVER_ROUTES)
        if (routes == true && table.name in taken.orEmpty()) {
            fault(
                MODE_SERVER_ROUTES,
                "cannot be true for a mode named '${table.name}': the server's listener already answers that name " +
                    "as its own path or a served command",
            )
        }
        return ModeSetting(switch(MODE_ON), heads(), routes, switch(MODE_SERVER_ADMIN_ONLY), limits())
    }

    /** The limits the table sets on the mode's tools; one it does not set, or sets wrongly, is the default. */
    private fun limits(): ToolLimits {
        val unset = ToolLimits()
        return ToolLimits(
            whole(TIMEOUT_S_KEY, "seconds", ranges.timeouts) ?: unset.timeoutS,
            whole(MAX_RESULT_BYTES_KEY, "bytes", ranges.resultBytes) ?: unset.maxResultBytes,
            whole(MAX_ROUNDS_KEY, "rounds", ranges.rounds),
        )
    }

    /** The whole number at [key] within [range], counted in [unit]; unset is null, and anything else a finding. */
    private fun whole(key: String, unit: String, range: LongRange): Int? {
        val value = table.keys[key] ?: return null
        return ranges.whole(value, range) ?: null.also { fault(key, ranges.mustBe(unit, range)) }
    }

    /** The boolean at [key], or null when it is unset or (with its finding) not true or false. */
    private fun switch(key: String): Boolean? {
        val value = table.keys[key] ?: return null
        return flag(value) ?: null.also { fault(key, "is not true or false") }
    }

    private fun heads(): Map<String, Boolean> {
        val value = table.keys[MODE_HEADS] ?: return emptyMap()
        val entries = value as? JsonObject
        if (entries == null) fault(MODE_HEADS, "is not a table of provider = true or false")
        return entries.orEmpty().mapNotNull { (head, on) -> head(head, on)?.let { head to it } }.toMap()
    }

    /** One `heads` entry: its value when it is a boolean for a declared provider, else null with its findings. */
    private fun head(head: String, value: JsonElement): Boolean? {
        val at = table.lines[MODE_HEADS] ?: table.line
        val known = heads == null || head in heads
        val key = "$path.$MODE_HEADS.$head"
        if (!known) findings += TopologyFinding(key, "names no provider splice.toml declares", at, inert = true)
        val flag = flag(value)
        if (flag == null) findings += TopologyFinding(key, "is not true or false", at)
        return flag?.takeIf { known }
    }

    private fun flag(value: JsonElement): Boolean? =
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}

/** The tables splice.toml turns modes on and off with: `[modes.<name>]`. */
public const val MODE_TABLES: String = "modes"

/** A `[modes.<name>]` table's every-head switch, and its per-head table. */
public const val MODE_ON: String = "on"

public const val MODE_HEADS: String = "heads"

/** A `[modes.<name>]` table's team-server switches: whether key holders reach the mode on the server's listener, and
 *  whether only the server's admins do. */
internal const val MODE_SERVER_ROUTES: String = "server_routes"

internal const val MODE_SERVER_ADMIN_ONLY: String = "server_admin_only"

private val KEYS = setOf(
    MODE_ON,
    MODE_HEADS,
    MODE_SERVER_ROUTES,
    MODE_SERVER_ADMIN_ONLY,
    TIMEOUT_S_KEY,
    MAX_RESULT_BYTES_KEY,
    MAX_ROUNDS_KEY,
)
private const val NOT_A_KEY = "is not a key a mode's table takes"
