// NEW: `splice harness`: the coding harnesses other than Claude Code that run on the gateway (Jan 2, 2027).
//
//   splice harness [--json]   every harness splice knows: whether it is installed here, the API it speaks and the
//                             file its own config lives in
//   splice harness <name>     one harness: how its config points it at a gateway, and what is known not to work
//
// It reads only. What it prints comes from the catalog (ClientHarness), this shell's PATH and whether the config file
// is there; it asks the daemon nothing, so it answers with the daemon down.
package splice.setup.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.LocalDaemon
import splice.desktop.GATEWAY_MOUNT
import splice.storage.process.ExecutablePath
import java.nio.file.Files

public const val HARNESS_USAGE: String = "[--json] | <name>"

internal class HarnessCommand(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
) {
    private val programs = ExecutablePath("harness.path_entry")
    private val gateway = LocalDaemon(env, err).url("$GATEWAY_MOUNT/v1")

    fun run(args: List<String>): Int = when {
        args.isEmpty() -> listed()
        args == listOf(HARNESS_JSON_FLAG) -> json()
        args.size == 1 -> one(args.single())
        else -> refused("usage: splice harness $HARNESS_USAGE")
    }

    private fun listed(): Int {
        out.line("Coding harnesses that run on the Splice gateway at $gateway")
        out.line("")
        val rows = ClientHarness.entries.map { harness ->
            val file = harness.config.path(env).toString()
            listOf(harness.id, harness.title, installed(harness), harness.api.title, file)
        }
        val widths = rows.first().indices.map { column -> rows.maxOf { it[column].length } }
        rows.forEach { row ->
            out.line("  " + row.mapIndexed { column, cell -> cell.padEnd(widths[column]) }.joinToString("  ").trimEnd())
        }
        out.line("")
        out.line("`splice harness <name>` says how one is pointed at the gateway and what is known not to work.")
        return 0
    }

    private fun one(name: String): Int {
        val harness = ClientHarness.entries.find { it.id == name }
            ?: return refused("splice: no harness is named `${name.take(HARNESS_NAME_CHARS)}`; $LISTS_THEM")
        val file = harness.config.path(env)
        val there = if (Files.exists(file)) "" else " (not there yet)"
        out.line("${harness.title} (${harness.id})")
        out.line("  installed     ${programs.find(harness.id, env) ?: "no `${harness.id}` on PATH"}")
        out.line("  speaks        ${harness.api.title}, which the gateway answers at $gateway${harness.api.route}")
        out.line("  config        $file$there")
        out.line("  moved by      ${harness.config.variable}")
        out.line("  read at       version ${harness.tested}")
        out.line("")
        out.line("Its config points it at a gateway with ${harness.pointed}.")
        out.line("")
        out.line("Known not to work:")
        harness.limits.forEach { out.line("  - $it") }
        return 0
    }

    private fun json(): Int {
        val harnesses = ClientHarness.entries.map { harness ->
            val file = harness.config.path(env)
            buildJsonObject {
                put("id", harness.id)
                put("title", harness.title)
                programs.find(harness.id, env)?.let { put("installed", it.toString()) }
                put("api", harness.api.wire)
                put("endpoint", gateway + harness.api.route)
                put("config", file.toString())
                put("config_exists", Files.exists(file))
                put("config_variable", harness.config.variable)
                put("tested", harness.tested)
                put("pointed", harness.pointed)
                put("limits", JsonArray(harness.limits.map(::JsonPrimitive)))
            }
        }
        out.line(JsonObject(mapOf("gateway" to JsonPrimitive(gateway), "harnesses" to JsonArray(harnesses))).toString())
        return 0
    }

    private fun installed(harness: ClientHarness): String =
        if (programs.find(harness.id, env) == null) "not installed" else "installed"

    private fun refused(line: String): Int {
        err.line(line)
        return HARNESS_USAGE_EXIT
    }
}

private const val LISTS_THEM = "`splice harness` lists the ones it knows"
private const val HARNESS_JSON_FLAG = "--json"
private const val HARNESS_USAGE_EXIT = 2

// why: a name a person typed goes back to them in the refusal; a name is a few characters, never a paragraph.
private const val HARNESS_NAME_CHARS = 40
