// Compare the same release's checks on both sides of activation. Red rows are advice; /health decides service.
package splice.lifecycle.upgrade

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.nio.file.Path

internal data class RedRow(val id: String, val command: String?, val detail: String, val fix: String?) {
    val key: Pair<String, String?> get() = id to command

    fun text(): String = listOfNotNull(id, command, detail, fix?.let { "fix: $it" }).joinToString("  ")
}

internal fun interface ConfigRecheck {
    operator fun invoke(jar: Path): Upgraded<ConfigChange?>
}

internal data class TargetChecks(
    val ready: Boolean,
    val red: List<RedRow>?,
    val change: ConfigChange?,
    val hasDoctor: Boolean = true,
    val recheck: ConfigRecheck? = null,
) {
    /** A proposed edit already compares the original under lock. Otherwise ask the jar at its final location. */
    fun afterWait(jar: Path): Upgraded<TargetChecks> {
        if (change != null || recheck == null) return Upgraded.Ok(this)
        return recheck(jar).then { Upgraded.Ok(copy(change = it)) }
    }
}

internal class UpgradeHealth(
    private val process: UpgradeProcess,
    private val java: String,
    private val output: TerminalOutput,
) {
    fun red(jar: Path): List<RedRow>? {
        val report = process(listOf(java, "-jar", jar.toString(), "doctor", "--json"), false)
        if (report.code !in 0..1) return null
        val root = try {
            Json.parseToJsonElement(report.stdout) as? JsonObject
        } catch (failure: SerializationException) {
            HandledFailures.record("upgrade.doctor_report", failure)
            null
        }
        val checks = root?.get("checks") as? JsonArray ?: return null
        val rows = checks.mapNotNull { it as? JsonObject }.filter { JsonScalars.str(it, "status") != null }
        if (rows.size != checks.size) return null
        return rows.filter { JsonScalars.str(it, "status") == "fail" }.map { row ->
            RedRow(
                JsonScalars.str(row, "id") ?: return null,
                JsonScalars.str(row, "command"),
                JsonScalars.str(row, "detail").orEmpty(),
                JsonScalars.str(row, "fix"),
            )
        }
    }

    /** A missing report is not a verdict about the release. Never ask the operator to compare unknowns. */
    fun compare(before: List<RedRow>?, after: List<RedRow>?): String? {
        if (before == null || after == null) {
            val rows = after.orEmpty().joinToString("") { "\n  ${it.text()}" }
            return "Health checks could not be compared. Run splice doctor to check this installation.$rows"
        }
        val known = before.mapTo(mutableSetOf()) { it.key }
        val (old, fresh) = after.partition { it.key in known }
        if (old.isNotEmpty()) output.line("  Already red before the change: ${old.joinToString { it.id }}")
        return fresh.takeIf { it.isNotEmpty() }?.joinToString("\n  ", "Red since the change:\n  ") { it.text() }
    }
}
