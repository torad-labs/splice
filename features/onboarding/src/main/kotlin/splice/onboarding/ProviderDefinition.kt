// NEW: custom-provider (issue #680, cp-install). A team's provider definition, as text: a TOML file in splice.toml's
// own grammar holding one [providers.<key>] table with its [[providers.<key>.models]], the [heads.*] on that provider,
// and any [door.commands.*] on that provider; nothing else. A head may leave out `port` and `discovery_prefix`: splice
// fills them in here, before the text is decoded, so the definition decodes as splice.toml does.
package splice.onboarding

import splice.core.topology.Topology
import splice.core.topology.TopologyFinding

/** One table header of a definition: its dotted path (quotes removed) and the line it sits on. */
internal data class DefinitionTable(val path: List<String>, val line: Int)

/** [text] as a provider definition. */
internal class ProviderDefinition(private val text: String) {
    private val lines = text.lines()
    private val tables: List<DefinitionTable> = lines.mapIndexedNotNull { i, raw ->
        HEADER.matchEntire(raw.substringBefore('#').trim())?.let { m ->
            DefinitionTable(SEGMENT.findAll(m.groupValues[1]).map { it.value.trim('"', '\'') }.toList(), i + 1)
        }
    }

    /** The provider it defines: the key of its first [providers.<key>] table, or null when it holds none. */
    val providerKey: String? =
        tables.firstOrNull { it.path.firstOrNull() == DEFINITION_PROVIDERS && it.path.size >= 2 }?.path?.get(1)

    /** The heads it holds, in its order. */
    val heads: List<String> =
        tables.filter { it.path.size == 2 && it.path[0] == DEFINITION_HEADS }.map { it.path[1] }.distinct()

    /** What the definition holds that a definition may not, each named by its table, before anything is decoded. */
    fun findings(): List<TopologyFinding> {
        val key = providerKey ?: return listOf(TopologyFinding(DEFINITION, "holds no [providers.<key>] table"))
        val loose = lines.takeWhile { HEADER.matchEntire(it.substringBefore('#').trim()) == null }
            .mapIndexedNotNull { i, raw ->
                keyOf(raw)?.let { TopologyFinding(it, only(key), i + 1) }
            }
        val unnamed = tables.filter { it.path.isEmpty() }.map { table ->
            TopologyFinding(lines[table.line - 1].trim(), "names no table; remove it", table.line)
        }
        val foreign = tables.filterNot { it.path.isEmpty() || allowed(it.path, key) }.map { table ->
            val other = table.path.getOrNull(1)?.takeIf { table.path.first() == DEFINITION_PROVIDERS }
            val path = if (other != null) "$DEFINITION_PROVIDERS.$other" else table.path.first()
            val why = if (other != null) "a provider definition holds one provider, $key" else only(key)
            TopologyFinding(path, why, table.line)
        }
        return (loose + unnamed + foreign).distinctBy { it.path }
    }

    /** The definition's own findings once decoded: a head on another provider, a door command that does not run on
     *  this one. */
    fun decodedFindings(decoded: Topology): List<TopologyFinding> {
        val key = providerKey ?: return emptyList()
        val heads = decoded.heads.filterValues { it.provider != key }.map { (head, _) ->
            TopologyFinding("heads.$head.provider", "a head in this definition must be on its provider, $key")
        }
        val commands = decoded.door.commands.filterValues { it.providerKey(decoded.heads) != key }
            .map { (name, _) ->
                TopologyFinding("door.commands.$name", "does not run on $key, this definition's provider")
            }
        return heads + commands
    }

    /** The text with each head's missing `port` and `discovery_prefix` written in: its port from [ports], its prefix
     *  from [prefixes] (the one a head already installed keeps), else `claude-<head>--`. */
    fun filled(ports: Map<String, Int>, prefixes: Map<String, String>): String {
        val out = lines.toMutableList()
        heads.reversed().forEach { head ->
            val (header, end) = span(head)
            val keys = out.subList(header + 1, end).mapNotNull(::keyOf)
            val added = buildList {
                if (PORT !in keys) ports[head]?.let { add("port = $it") }
                if (DISCOVERY !in keys) {
                    add("discovery_prefix = \"${prefixes[head] ?: "claude-$head--"}\"")
                }
            }
            out.addAll(header + 1, added)
        }
        return out.joinToString("\n")
    }

    /** The heads that name no port of their own, which splice chooses one for. */
    fun portless(): List<String> = heads.filter { portLine(it) == null }

    /** The ports its heads name themselves. */
    fun ports(): List<Int> = heads.mapNotNull { head ->
        portLine(head)?.substringBefore('#')?.substringAfter('=')?.trim()?.toIntOrNull()
    }

    private fun portLine(head: String): String? {
        val (header, end) = span(head)
        return lines.subList(header + 1, end).firstOrNull { keyOf(it) == PORT }
    }

    /** The key [line] sets, quotes removed; null when it sets none. */
    private fun keyOf(line: String): String? =
        KEY.find(line.substringBefore('#'))?.let { it.groupValues[1].trim('"', '\'') }

    /** Head [head]'s table in [lines]: the index of its header line and the index of the next table's header, or the
     *  end of the text. Filling only adds lines after a header, and heads are filled last to first, so the span read
     *  from the definition as written is the span in the text being filled. */
    private fun span(head: String): Pair<Int, Int> {
        val header = tables.first { it.path == listOf(DEFINITION_HEADS, head) }.line - 1
        val end = tables.firstOrNull { it.line - 1 > header }?.let { it.line - 1 } ?: lines.size
        return header to end
    }

    private fun allowed(path: List<String>, key: String): Boolean = when (path.firstOrNull()) {
        DEFINITION_PROVIDERS -> path.getOrNull(1) == key
        DEFINITION_HEADS -> path.size >= 2
        DOOR -> path.getOrNull(1) == DEFINITION_COMMANDS && path.size >= DOOR_COMMAND_DEPTH
        else -> false
    }

    private fun only(key: String): String =
        "a provider definition holds only [providers.$key], its [[providers.$key.models]], the [heads.*] on it and " +
            "its [door.commands.*]; remove it"
}

private const val DEFINITION_PROVIDERS = "providers"
private const val DEFINITION_HEADS = "heads"
private const val DOOR = "door"
private const val DEFINITION_COMMANDS = "commands"
private const val DEFINITION = "definition"

private val HEADER = Regex("""^\[\[?\s*(.+?)\s*]]?$""")
private val SEGMENT = Regex(""""[^"]*"|'[^']*'|[^.\s]+""")
private val KEY = Regex("""^\s*("[^"]*"|'[^']*'|[A-Za-z0-9_-]+)\s*=""")
private const val PORT = "port"
private const val DISCOVERY = "discovery_prefix"

// A door command's table is three names deep: door, commands, and the command's own.
private const val DOOR_COMMAND_DEPTH = 3
