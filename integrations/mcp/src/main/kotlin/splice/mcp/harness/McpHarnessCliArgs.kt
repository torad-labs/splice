// Argument parser for `splice mcp import` and `splice mcp sync`.
package splice.mcp.harness

import splice.core.mcp.McpHarness
import splice.core.mcp.McpImportSource
import splice.core.mcp.McpRegistryNames

private const val FLAG_FROM = "--from"
private const val FLAG_TO = "--to"
private const val FLAG_SERVER = "--server"
private const val FLAG_IMPORT = "--import"
private const val FLAG_ADOPT = "--adopt"
private const val ALL_TOKEN = "all"

public data class McpImportArgs(public val sources: List<McpImportSource>, public val servers: Set<String>)

public data class McpSyncArgs(
    public val harnesses: Set<McpHarness>,
    public val importFirst: Boolean,
    public val adoptUnmanaged: Boolean = false,
)

/** Parses CLI flags for `splice mcp import` and `splice mcp sync`. */
public class McpHarnessCliArgs {
    private val names = McpRegistryNames()

    public fun parseImport(args: List<String>): McpImportArgs? {
        val sources = mutableListOf<McpImportSource>()
        val servers = mutableSetOf<String>()
        var i = 0
        while (i < args.size) {
            val step = stepImportArg(args, i, sources, servers) ?: return null
            i += step
        }
        val effective = if (sources.isEmpty()) importSources else sources.distinct()
        return McpImportArgs(effective, servers)
    }

    private fun stepImportArg(
        args: List<String>,
        index: Int,
        sources: MutableList<McpImportSource>,
        servers: MutableSet<String>,
    ): Int? = when (args[index]) {
        FLAG_FROM -> args.getOrNull(index + 1)?.let(::parseSourceList)?.let {
            sources.addAll(it)
            2
        }
        FLAG_SERVER -> args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let {
            servers.add(it)
            2
        }
        else -> null
    }

    public fun parseSync(args: List<String>): McpSyncArgs? {
        val harnesses = mutableSetOf<McpHarness>()
        var importFirst = false
        var adoptUnmanaged = false
        var valid = true
        var i = 0
        while (i < args.size && valid) {
            when (args[i]) {
                FLAG_TO -> {
                    val parsed = args.getOrNull(i + 1)?.let(::parseHarnessList)
                    if (parsed == null) valid = false else harnesses.addAll(parsed)
                    i += 2
                }
                FLAG_IMPORT -> {
                    importFirst = true
                    i += 1
                }
                FLAG_ADOPT -> {
                    adoptUnmanaged = true
                    i += 1
                }
                else -> valid = false
            }
        }
        return if (!valid) null else McpSyncArgs(harnesses, importFirst, adoptUnmanaged)
    }

    private fun parseSourceList(raw: String): List<McpImportSource>? = whole(
        tokens(raw).map { token ->
            if (isAll(token)) {
                importSources
            } else {
                names.source(token)?.takeIf { it in importSources }?.let { listOf(it) }
            }
        },
    )

    private fun parseHarnessList(raw: String): List<McpHarness>? = whole(
        tokens(raw).map { token -> if (isAll(token)) McpHarness.entries else names.harness(token)?.let { listOf(it) } },
    )

    private fun tokens(raw: String): List<String> = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isAll(token: String): Boolean = token.equals(ALL_TOKEN, ignoreCase = true)

    /** What every token named, in order, or null when one named nothing or there was none. */
    private fun <T> whole(named: List<List<T>?>): List<T>? =
        named.filterNotNull().takeIf { it.isNotEmpty() && it.size == named.size }?.flatten()
}
