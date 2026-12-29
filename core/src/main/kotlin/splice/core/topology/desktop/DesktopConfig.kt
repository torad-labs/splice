// NEW: configurable Desktop Code-tab window (issue #791). The `[desktop]` table of splice.toml: the window
// Claude Desktop gives its Code tab's Claude Code, and the one it gives a model picked as its 1M variant, as
// this install's Desktop sets them (its shipped 200,000 and 1,000,000, unless the table says otherwise). The
// door scales each app-mode turn's counts to these windows (DesktopAppWindow), so an install whose Desktop is
// given another window — a managed policy, a newer Desktop — states it here and compaction agrees with the
// terminal setup. Read when the daemon starts; an edit is a restart, like adding a provider.
//
// The table is read apart from the schema decode the way the capability and mode tables are (CapabilityToml),
// so each wrong value is a finding of its own at its key path, all listed at once, and it rides the topology
// through TopologyExtensions rather than widening Topology. The values are read as whole numbers here and
// checked here, so a bad one never hides the rest behind a decode error.
//
// The table also names the Claude Code folder of Desktop Code sessions on the door (issue #1001). A managed machine
// can give every app one CLAUDE_CONFIG_DIR, the organization's, whose hooks, plugins and limits were written for
// sessions on its own provider. A gateway states its own folder here, and the launcher splice lays exports it for
// door launches alone, so the setting outlives every rewrite of that launcher.
//
// It also names the seatd group those sessions' seats start in, so a machine that caps its seats' CPU and memory by
// group can place Desktop's with the rest. Unset, the launcher passes no group and seatd places the seat as it would.
//
// And it names the MCP servers to keep out of Desktop, whose chats and projects are otherwise given every server the
// person has (DesktopMcpSource).
package splice.core.topology.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import splice.core.capability.TomlValueRead
import splice.core.config.UserHome
import splice.core.model.CLAUDE_CODE_ONE_MILLION
import splice.core.topology.TopologyFinding
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKind
import splice.core.topology.toml.TomlScan

/** How Desktop starts Claude Code. This choice never grants a tool permission. */
public enum class CodeLauncher { AUTO, NATIVE, MANAGED }

/** `[desktop]`: optional explicit Code-tab windows in splice.toml. When unset, splice makes no hardcoded
 *  client-window assumption and reports real upstream token counts unless the request/session proves otherwise. */
public data class DesktopConfig(
    /** Explicit `[desktop] code_window` for a model picked as itself, or null when unconfigured. */
    val codeWindow: Long? = null,
    /** Explicit `[desktop] code_window_1m` for a model picked as its 1M variant, or null when unconfigured. */
    val codeWindow1m: Long? = null,
    /** `[desktop] code_config_dir` as written: the Claude Code folder of Code sessions on the door, absolute or
     *  under `~/`, or null when a door session keeps the folder Desktop started it with. */
    val codeConfigDir: String? = null,
    /** `[desktop] seat_group` as written: the seatd group Desktop Code sessions start their seats in, or null
     *  when they take seatd's default placement. */
    val seatGroup: String? = null,
    /** `[desktop] mcp_exclude`: the MCP servers kept out of Desktop, by name. */
    val mcpExclude: List<String> = emptyList(),
    /** `[desktop] code_launcher`: native Claude Code or the managed launcher for alternate harnesses. */
    val codeLauncher: CodeLauncher = CodeLauncher.MANAGED,
) {
    /** Bar a provider's real window must reach before splice advertises a 1M variant for it in Desktop's picker. */
    public val millionVariantBar: Long
        get() = codeWindow1m ?: maxOf(CLAUDE_CODE_ONE_MILLION, codeWindow ?: 0L)
}

/** The `[desktop]` table read out of splice.toml: the windows it states (Desktop's shipped ones where it is
 *  silent or wrong) and a finding for each fault, at its key path and line, never quoting a value. */
public data class DesktopRead(val config: DesktopConfig, val findings: List<TopologyFinding>)

/** splice.toml with its `[desktop]` table taken out ([rest], same line count), and that table read. */
public data class DesktopText(val rest: String, val read: DesktopRead)

public object DesktopToml {
    /** Splits [text] into what the schema decodes and the `[desktop]` table; a file without one comes back as
     *  it is, read as Desktop's shipped windows. */
    public fun split(text: String): DesktopText {
        val entries = TomlScan(text).entries().filter { it.path.firstOrNull() == DESKTOP_TABLE }
        if (entries.isEmpty()) return DesktopText(text, DesktopRead(DesktopConfig(), emptyList()))
        val blanked = text.toCharArray()
        val check = DesktopTableCheck()
        for (entry in entries) {
            for (i in entry.start until entry.end) {
                if (blanked[i] != '\n' && blanked[i] != '\r') blanked[i] = ' '
            }
            val line = 1 + (0 until entry.start).count { text[it] == '\n' }
            val rest = entry.path.drop(1)
            when (entry.kind) {
                TomlKind.ARRAY_TABLE -> check.listed(rest, line)
                TomlKind.TABLE -> check.table(rest, line)
                TomlKind.KEY -> check.key(rest, value(text, entry), line)
            }
        }
        return DesktopText(String(blanked), check.read())
    }

    /** The value as written; null, which every key refuses, for one this reader cannot read or with more than a comment
     *  after it. */
    private fun value(text: String, entry: TomlEntry): JsonElement {
        val trailing = text.substring(entry.valueEnd, entry.end).trim()
        val clean = trailing.isEmpty() || trailing.startsWith('#')
        val read = if (clean) TomlValueRead(text.substring(entry.valueStart, entry.valueEnd)).read() else null
        return read ?: JsonNull
    }
}

/** One `[desktop]` table's reading: its keys as written, then the windows they state with a finding for each
 *  fault. A dotted `desktop.code_window` at the file's root and an inline `desktop = { ... }` land as the
 *  same keys a `[desktop]` table's lines do. */
private class DesktopTableCheck {
    private val keys = LinkedHashMap<String, JsonElement>()
    private val lines = LinkedHashMap<String, Int>()
    private val findings = mutableListOf<TopologyFinding>()
    private var tableLine: Int? = null

    fun listed(rest: List<String>, line: Int): Unit = fault(rest, LIST_OF_TABLES, line)

    fun table(rest: List<String>, line: Int) {
        if (rest.isEmpty()) defined(line) else fault(rest, NOT_A_SETTING, line)
    }

    // TOML forbids defining a table twice, by a header or an inline table, and the split has already blanked this one
    // out of the text the structural preflight reads, so the refusal the schema's tables get there is this reader's.
    private fun defined(line: Int) {
        if (tableLine != null) findings += TopologyFinding(DESKTOP_TABLE, TABLE_TWICE, line) else tableLine = line
    }

    fun key(rest: List<String>, value: JsonElement, line: Int) {
        when {
            rest.isEmpty() && value is JsonObject -> {
                defined(line)
                value.forEach { (name, held) -> put(name, held, line) }
            }
            rest.isEmpty() -> findings += TopologyFinding(DESKTOP_TABLE, NOT_A_TABLE, line)
            rest.size == 1 -> put(rest.single(), value, line)
            else -> fault(rest, NOT_A_SETTING, line)
        }
    }

    private fun put(name: String, value: JsonElement, line: Int) {
        // A key written twice is TOML's to forbid; the preflight never sees this blanked table, so it is
        // refused here and the first writing stands, the way the mods reader holds a repeated key.
        if (name in keys) {
            fault(listOf(name), ALREADY_DECLARED, line)
            return
        }
        lines[name] = line
        keys[name] = value
    }

    private fun fault(rest: List<String>, message: String, line: Int?) {
        val path = (listOf(DESKTOP_TABLE) + rest).joinToString(".")
        findings += TopologyFinding(path, message, line)
    }

    fun read(): DesktopRead {
        keys.keys.filter { it !in SETTING_KEYS }.forEach { name ->
            fault(listOf(name), NOT_A_SETTING, lines[name] ?: tableLine)
        }
        val standard = window(CODE_WINDOW_KEY)
        val million = window(CODE_WINDOW_1M_KEY)
        // Only reject when both explicit windows are present and code_window_1m < code_window.
        if (isSmallerMillion(standard, million)) {
            findings += TopologyFinding(
                "$DESKTOP_TABLE.$CODE_WINDOW_1M_KEY",
                AT_LEAST_STANDARD,
                lines[CODE_WINDOW_1M_KEY] ?: lines[CODE_WINDOW_KEY] ?: tableLine,
            )
        }
        val dir = folder()
        val group = group()
        val launcher = launcher()
        val needsManaged = dir != null || group != null
        if (launcher == CodeLauncher.NATIVE && needsManaged) {
            fault(listOf(LAUNCHER_KEY), "use managed for code_config_dir or seat_group", lines[LAUNCHER_KEY])
        }
        return DesktopRead(DesktopConfig(standard, million, dir, group, excluded(), launcher), findings)
    }

    private fun launcher(): CodeLauncher {
        val value = keys[LAUNCHER_KEY] ?: return CodeLauncher.MANAGED
        val word = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        val choice = CodeLauncher.entries.firstOrNull { it.name.lowercase() == word }
        if (choice == null) fault(listOf(LAUNCHER_KEY), "expected auto, native or managed", lines[LAUNCHER_KEY])
        return choice ?: CodeLauncher.MANAGED
    }

    /** The folder `code_config_dir` states: null when the table is silent or the value cannot be one, with its
     *  finding. A relative path is refused, since the launcher runs wherever Desktop starts it. */
    private fun folder(): String? {
        val value = keys[CODE_CONFIG_DIR_KEY] ?: return null
        val written = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        val fault = when {
            written.isNullOrEmpty() -> FOLDER_PATH
            !UserHome.rooted(written) -> ANCHORED_PATH
            else -> return written
        }
        fault(listOf(CODE_CONFIG_DIR_KEY), fault, lines[CODE_CONFIG_DIR_KEY])
        return null
    }

    /** The group `seat_group` names: null when the table is silent or the name is not one seatd accepts, with its
     *  finding. seatd starts a seat whose group it refuses without a seat at all, so a bad name refuses boot here. */
    private fun group(): String? {
        val value = keys[SEAT_GROUP_KEY] ?: return null
        val written = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= SEAT_GROUP_MAX }
        if (written != null && SEAT_GROUP_NAME.matches(written)) return written
        fault(listOf(SEAT_GROUP_KEY), GROUP_NAME, lines[SEAT_GROUP_KEY])
        return null
    }

    /** The servers `mcp_exclude` names: none when the table is silent or the value is no list of names, with its
     *  finding. */
    private fun excluded(): List<String> {
        val value = keys[MCP_EXCLUDE_KEY] ?: return emptyList()
        val names = (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
        if (names != null && null !in names) return names.filterNotNull()
        fault(listOf(MCP_EXCLUDE_KEY), SERVER_NAMES, lines[MCP_EXCLUDE_KEY])
        return emptyList()
    }

    private fun isSmallerMillion(standard: Long?, million: Long?): Boolean {
        if (standard == null || million == null) return false
        return standard > 0 && million in 1 until standard
    }

    /** The window [name] states: null when the table is silent or the value is no whole number, else the
     *  value as written, with its finding when it cannot run. */
    private fun window(name: String): Long? {
        val value = keys[name] ?: return null
        val number = (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (number == null) {
            fault(listOf(name), WHOLE_NUMBER, lines[name])
            return null
        }
        if (number <= 0) fault(listOf(name), POSITIVE, lines[name])
        return number
    }
}

/** The table splice.toml states Claude Desktop's Code-tab windows in: `[desktop]`. */
private const val DESKTOP_TABLE = "desktop"

/** A `[desktop]` table's keys, as written in splice.toml. */
private const val CODE_WINDOW_KEY = "code_window"
private const val CODE_WINDOW_1M_KEY = "code_window_1m"
private const val CODE_CONFIG_DIR_KEY = "code_config_dir"
private const val SEAT_GROUP_KEY = "seat_group"
private const val MCP_EXCLUDE_KEY = "mcp_exclude"

private val SETTING_KEYS =
    setOf(CODE_WINDOW_KEY, CODE_WINDOW_1M_KEY, CODE_CONFIG_DIR_KEY, SEAT_GROUP_KEY, MCP_EXCLUDE_KEY, LAUNCHER_KEY)

private const val LAUNCHER_KEY = "code_launcher"

/** What a finding says of a key splice does not know, whichever table it is in. */
public const val NOT_A_SETTING: String = "is not a splice.toml setting; remove the line"

private const val NOT_A_TABLE = "is not a table; write it as a [desktop] table"
private const val TABLE_TWICE = "[desktop] is already declared"
private const val ALREADY_DECLARED = "already declared"
private const val LIST_OF_TABLES = "is a list of tables; write it as one [desktop] table"
private const val WHOLE_NUMBER = "must be a whole number of tokens"
private const val POSITIVE = "must be positive"
private const val FOLDER_PATH = "must be a folder's path, in quotes"
private const val ANCHORED_PATH = "must be an absolute path or start with ~/"
private const val SERVER_NAMES = "must be a list of MCP server names, each in quotes"
private const val GROUP_NAME =
    "must be a seatd group name in quotes: lower-case letters, digits and '_' in runs joined by single dashes, " +
        "at most 64 characters"

// seatd's own rule for a group's name.
private val SEAT_GROUP_NAME = Regex("[a-z0-9_]+(-[a-z0-9_]+)*")
private const val SEAT_GROUP_MAX = 64
private const val AT_LEAST_STANDARD = "must be at least code_window, the window for a model picked as itself"
