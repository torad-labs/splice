// NEW: desktop-3p-parity (Nov 23, 2026). Where the stdio MCP bridge (`splice mcp stdio <name>`) finds the server it
// speaks to, read when it starts from the same servers and the same plan every other harness is given: Splice's own
// `/mcp/<name>` with the MCP access key for a server Splice hosts, or the URL and headers the person gave a server of
// theirs, or the command of a stdio server of theirs that Splice does not host, which the bridge starts in its own
// place. Desktop's configuration names only the server, so no address, key or header is ever written there, and a
// change to the server reaches Desktop at its next start. A server the daemon answers itself (an mcp mode it gives
// Desktop, DesktopOwnMcp) is reached at the daemon's own `/mcp/<name>`, with the MCP access key and Desktop as the
// caller; a server of the person's by the same name is theirs, and is reached as it always was.
package splice.setup.mcp.stdio

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.desktop.setup.DesktopOwnMcp
import splice.mcp.harness.McpHarnessSharing
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.stdio.McpStdioTarget
import splice.modes.api.ModeCaller
import splice.storage.config.StatePaths
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path

/** Where the bridge's server is, or why there is none to bridge. */
internal sealed class McpStdioResolution {
    data class Found(val target: McpStdioTarget) : McpStdioResolution()

    /** A stdio server Splice does not host: [command] with [environment] over the bridge's own, in [folder] when it
     *  names one. */
    data class Started(val command: List<String>, val environment: Map<String, String>, val folder: Path?) :
        McpStdioResolution()

    data class Missing(val why: String) : McpStdioResolution()
}

internal class McpStdioTargets(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader,
    private val log: LogSink,
    private val seams: McpHarnessSyncSeams = McpHarnessSyncSeams(),
) {
    /** Where the active server [name] is reached. */
    public fun resolve(name: String): McpStdioResolution = try {
        val sharing = McpHarnessSharing(paths, env, log, seams)
        val inputs = sharing.inputs(home)
        if (inputs.none { it.name == name }) {
            own(name, sharing) ?: McpStdioResolution.Missing("no MCP server named '$name' is active in Splice")
        } else {
            val plan = sharing.planner(sharing.endpointPrefix()).plan(inputs, McpHarness.CLAUDE.wire)
            val entry = plan.rewritten[name] as? JsonObject
            target(name, entry) ?: started(entry)
                ?: McpStdioResolution.Missing("'$name' has neither a command nor an http address to reach it at")
        }
    } catch (failure: IOException) {
        McpStdioResolution.Missing("Splice's MCP servers could not be read (${SafeFailureText.render(failure)})")
    }

    /** The server [name] the daemon answers itself for Claude Desktop (a mode the daemon recorded for it,
     *  DesktopOwnMcp), at the daemon's control port with the MCP access key as it stands now and Desktop named as the
     *  caller, as a launch's entry names its own; null when the daemon recorded no such server. */
    private fun own(name: String, sharing: McpHarnessSharing): McpStdioResolution? {
        if (name !in DesktopOwnMcp(paths.stateDir).recorded()) return null
        val endpoint = sharing.planner(sharing.controlPrefix()).endpoint
        return target(name, endpoint.entry(name, null, caller = ModeCaller.DESKTOP.wire))
    }

    /** [entry]'s address, when it is a web one; refused, without saying any header's value, when one of its headers
     *  could not be sent (a name that is no HTTP token, or a value holding a line break or a control character). */
    private fun target(name: String, entry: JsonObject?): McpStdioResolution? {
        val uri = JsonScalars.str(entry, "url")?.let(::expanded)?.let(::web) ?: return null
        val headers = strings(entry, "headers")
        val sendable = headers.all { (key, value) -> HEADER_NAME.matches(key) && value.none(::unsendable) }
        return if (sendable) {
            McpStdioResolution.Found(McpStdioTarget(uri, headers, JsonScalars.str(entry, "type") == "sse"))
        } else {
            McpStdioResolution.Missing("a header '$name' is given holds a line break or is no HTTP header name")
        }
    }

    /** [entry]'s own command, with its arguments, environment and folder; null when it has none. */
    private fun started(entry: JsonObject?): McpStdioResolution? {
        val command = JsonScalars.str(entry, "command")?.takeIf(String::isNotBlank) ?: return null
        val args = (entry?.get("args") as? JsonArray).orEmpty().mapNotNull(JsonScalars::str)
        val folder = JsonScalars.str(entry, "cwd")?.takeIf(String::isNotBlank)?.let(::expanded)?.let(Path::of)
        return McpStdioResolution.Started((listOf(command) + args).map(::expanded), strings(entry, "env"), folder)
    }

    /** The strings [entry] holds under [key], by name, each expanded. */
    private fun strings(entry: JsonObject?, key: String): Map<String, String> =
        (entry?.get(key) as? JsonObject).orEmpty().mapNotNull { (name, value) ->
            JsonScalars.str(value)?.let { name to expanded(it) }
        }.toMap()

    /** Whether [char] can't go in a header value: a control character other than tab. */
    private fun unsendable(char: Char): Boolean = char != '\t' && (char < ' ' || char == '\u007f')

    /** [url] as an http or https address with a host, or null. */
    private fun web(url: String): URI? = try {
        URI(url).takeIf { it.scheme?.lowercase() in WEB_SCHEMES && !it.host.isNullOrBlank() }
    } catch (failure: URISyntaxException) {
        HandledFailures.record("mcp_stdio_targets.parse_uri", failure)
        null
    }

    /** [value] with each `${VAR}` and `${VAR:-default}` replaced from the environment, as Claude Code reads it. */
    private fun expanded(value: String): String = VARIABLE.replace(value) { match ->
        env(match.groupValues[1])?.takeIf { it.isNotEmpty() } ?: match.groupValues[DEFAULT_GROUP]
    }
}

private val WEB_SCHEMES = setOf("http", "https")
private val VARIABLE = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}""")

// An HTTP header name: one RFC 9110 token.
private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

// The regex group holding a variable's `:-default`, empty when there is none.
private const val DEFAULT_GROUP = 2
