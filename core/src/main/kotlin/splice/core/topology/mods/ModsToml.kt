package splice.core.topology.mods

import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.TomlValueRead
import splice.core.topology.TopologyFinding
import splice.core.topology.toml.TomlEntry
import splice.core.topology.toml.TomlKind
import splice.core.topology.toml.TomlScan
import splice.core.topology.validPortRange
import splice.core.util.HandledFailures
import java.net.URI
import java.net.URISyntaxException

/** Reads and blanks the mod tables in place, leaving line numbers of all other settings alone. */
public class ModsToml(private val text: String) {
    private val findings = mutableListOf<TopologyFinding>()
    private val rows = mutableListOf<Row>()
    private var dir: String? = null
    private var dirLine: Int? = null
    private var rootSeen = false
    private var current: Row? = null
    private val withheld = mutableListOf<String?>()

    public fun split(): Read {
        val entries = TomlScan(text).entries().filter { it.path.firstOrNull() == MODS_ROOT }
        if (entries.isEmpty()) return Read(text, ModsConfig(), emptyList())
        val rest = text.toCharArray()
        entries.forEach { entry ->
            blank(rest, entry)
            val line = 1 + (0 until entry.start).count { text[it] == '\n' }
            when (entry.kind) {
                TomlKind.ARRAY_TABLE -> jarHeader(entry, line)
                TomlKind.TABLE -> rootHeader(entry, line)
                TomlKind.KEY -> key(entry, line)
            }
        }
        val names = HashSet<String>()
        val lost = dirLine != null && dir == null
        val jars = rows.mapNotNull { it.read(names, lost) }
        withheld += rows.filter { it.withholds }.map { row -> row.path.takeUnless { lost } }
        val config = ModsConfig(dir, jars, dirLine, withheld.filterNotNull(), unlocated = null in withheld)
        val named = rows.associate { it.index to it.name }
        return Read(String(rest), config, findings + rows.flatMap { it.findings }, named)
    }

    private fun blank(rest: CharArray, entry: TomlEntry) {
        for (offset in entry.start until entry.end) {
            if (rest[offset] != '\n' && rest[offset] != '\r') rest[offset] = ' '
        }
    }

    private fun jarHeader(entry: TomlEntry, line: Int) {
        current = if (entry.path == JAR_TABLE && JAR_HEADER.matches(header(entry))) {
            Row(rows.size + 1, line).also(rows::add)
        } else {
            findings += TopologyFinding(MODS_ROOT, "expected [[mods.jar]] for an archive", line)
            null
        }
    }

    private fun rootHeader(entry: TomlEntry, line: Int) {
        current = null
        if (entry.path != listOf(MODS_ROOT) || !MODS_ROOT_HEADER.matches(header(entry))) {
            findings += TopologyFinding(MODS_ROOT, "expected [mods] or [[mods.jar]]", line)
        } else if (rootSeen) {
            findings += TopologyFinding(MODS_ROOT, "[mods] is already declared", line)
        } else {
            rootSeen = true
        }
    }

    private fun header(entry: TomlEntry): String = text.substring(entry.start, entry.end).substringBefore('#').trim()

    private fun key(entry: TomlEntry, line: Int) {
        val row = current?.takeIf { entry.tableDepth == JAR_TABLE.size }
        when {
            entry.path == DIR_KEY -> directory(value(entry), line)
            row != null && entry.path.dropLast(1) == JAR_TABLE ->
                row.put(entry.path.last(), value(entry), line)
            else -> {
                findings += TopologyFinding(MODS_ROOT, "unknown mod setting; use dir or a [[mods.jar]] entry", line)
                // A pin written under a header that is no [[mods.jar]] still names an archive that may not run
                // unchecked.
                if (entry.path == JAR_TABLE) withheld += null
                if (entry.path == JAR_TABLE + PATH_KEY) withheld += value(entry)
            }
        }
    }

    private fun value(entry: TomlEntry): String? {
        val assignment = text.substring(entry.start, entry.valueStart).trimEnd()
        val trailing = text.substring(entry.valueEnd, entry.end).trimStart()
        val raw = text.substring(entry.valueStart, entry.valueEnd)
        val isString = assignment.endsWith('=') && raw.firstOrNull() in STRING_QUOTES
        val cleanEnd = trailing.isEmpty() || trailing.startsWith('#')
        if (!isString || !cleanEnd) return null
        val primitive = TomlValueRead(raw).read() as? JsonPrimitive
        return primitive?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }

    private fun directory(value: String?, line: Int) {
        if (dirLine != null) {
            findings += TopologyFinding("mods.dir", "already declared", line)
        } else {
            dirLine = line
            dir = value
            if (value == null) findings += TopologyFinding("mods.dir", "expected a non-empty TOML string", line)
        }
    }

    /** [names]: what each [[mods.jar]] row calls its mod, by its place in the file from 1; null where it does not
     *  say. */
    public data class Read(
        val rest: String,
        val config: ModsConfig,
        val findings: List<TopologyFinding>,
        val names: Map<Int, String?> = emptyMap(),
    )

    /** One [[mods.jar]] entry. One with any finding is no pin at all: its archive never runs. */
    private class Row(val index: Int, line: Int) {
        private val values = mutableMapOf<String, String?>()
        private val lines = mutableMapOf("" to line)
        val findings = mutableListOf<TopologyFinding>()
        val name: String? get() = values["name"]
        val path: String? get() = values[PATH_KEY]

        /** Whether this row pins an archive on disk and has a fault. */
        val withholds: Boolean get() = findings.isNotEmpty() && PATH_KEY in values

        fun put(key: String, value: String?, line: Int) {
            when {
                key !in KEYS -> findings += TopologyFinding("mods.jar[$index]", "unknown mod entry key", line)
                key in lines -> findings += TopologyFinding("mods.jar[$index].$key", "already declared", line)
                else -> {
                    lines[key] = line
                    values[key] = value
                    if (value == null) findings += issue(key, "expected a non-empty TOML string")
                }
            }
        }

        /** The pin this row declares, or null with its findings. [lost]: `mods.dir` cannot be read, so no path
         *  resolves. */
        fun read(names: MutableSet<String>, lost: Boolean): ModJar? {
            val name = name(names)
            val hash = values["sha256"]?.takeIf(PIN::matches)?.lowercase()
            if (hash == null) findings += issue("sha256", "required: 64 hexadecimal SHA-256 digits")
            val url = source()
            if (lost && path != null) findings += issue(PATH_KEY, "was not looked for, since mods.dir cannot be read")
            val named = name != null && hash != null
            return if (named && findings.isEmpty()) ModJar(name, path, url, hash, index, lines) else null
        }

        private fun name(names: MutableSet<String>): String? {
            val name = values["name"]
            if ("name" !in values) findings += issue("name", "required")
            if (name != null && !names.add(name)) findings += issue("name", "duplicate mod name")
            return name
        }

        private fun source(): URI? {
            val address = values["url"]?.let(::ModUrl)
            address?.problem?.let { findings += issue("url", it) }
            if ((PATH_KEY in values) == ("url" in values)) findings += issue("", "declare exactly one of path or url")
            return address?.uri
        }

        private fun issue(key: String, message: String): TopologyFinding {
            val field = if (key.isEmpty()) "" else ".$key"
            return TopologyFinding("mods.jar[$index]$field", message, lines[key] ?: lines[""])
        }
    }
}

/** A mod's fetch address is validated as a declaration, without asking the network. */
private class ModUrl(raw: String) {
    private val parsed = try {
        URI(raw).parseServerAuthority()
    } catch (failure: URISyntaxException) {
        HandledFailures.record("mods_toml.parse_mod_url", failure)
        null
    }

    val problem = when {
        parsed == null -> "expected a valid HTTP or HTTPS URL"
        parsed.scheme?.lowercase() !in WEB_SCHEMES || parsed.host == null -> "expected an HTTP or HTTPS URL with a host"
        parsed.rawUserInfo != null -> "URL must not contain embedded credentials"
        invalidPort(parsed) -> "URL port must be in $validPortRange"
        else -> null
    }
    val uri: URI? = parsed.takeIf { problem == null }

    private fun invalidPort(uri: URI): Boolean =
        if (uri.port == -1) uri.rawAuthority.endsWith(':') else uri.port !in validPortRange
}

private val WEB_SCHEMES = setOf("http", "https")
private const val MODS_ROOT = "mods"
private val JAR_TABLE = listOf(MODS_ROOT, "jar")
private val DIR_KEY = listOf(MODS_ROOT, "dir")
private const val PATH_KEY = "path"
private val KEYS = setOf("name", PATH_KEY, "url", "sha256")
private const val MODS_KEY = """(?:mods|"mods"|'mods')"""
private const val JAR_KEY = """(?:jar|"jar"|'jar')"""
private val MODS_ROOT_HEADER = Regex("""\[\s*$MODS_KEY\s*]""")
private val JAR_HEADER = Regex("""\[\[\s*$MODS_KEY\s*\.\s*$JAR_KEY\s*]]""")
private val PIN = Regex("[0-9a-fA-F]{64}")
private val STRING_QUOTES = setOf('"', '\'')
