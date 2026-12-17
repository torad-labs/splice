package splice.app.cli.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.mcp.McpServiceCompatibility
import splice.client.mcp.McpServiceNames
import splice.core.util.HandledFailures
import splice.core.util.PathProbe
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

private const val INVALID_LAUNCH_DESCRIPTOR =
    "MCP launch descriptor is invalid; verify command, args, cwd, and env."
private const val ENDPOINT_FLAG = "--endpoint"
private const val CODEX_HOME_FLAG = "--codex-home"

/** The string constraints ProcessBuilder applies after a descriptor would otherwise be durable. */
internal class McpProcessStrings {
    fun valid(command: String, args: List<String>, environment: Map<String, String>): Boolean =
        command.isNotBlank() && validValue(command) && args.all(::validValue) && environment.all { (name, value) ->
            name.isNotEmpty() && '=' !in name && validValue(name) && validValue(value)
        }

    fun validValue(value: String): Boolean = '\u0000' !in value
}

internal class McpServiceRequestParser {
    private val process = McpProcessStrings()

    /** What an install registers: a process Splice launches, or an existing HTTP server. */
    internal sealed class Request {
        abstract val name: String
        abstract val codexHome: Path?

        data class Process(
            val command: String,
            val args: List<String>,
            val cwd: String?,
            val env: Map<String, String>,
            override val name: String,
            override val codexHome: Path?,
        ) : Request()

        data class Endpoint(override val name: String, val url: String, override val codexHome: Path?) : Request()
    }

    internal data class ParseResult(val request: Request?, val error: String?)

    fun parse(args: List<String>): ParseResult {
        val name = args.getOrNull(1)?.takeIf(McpServiceNames::valid)
        if (args.firstOrNull() != "install" || name == null) return ParseResult(null, null)
        val pairs = args.drop(2).chunked(2)
        val flags = pairs.filter { it.size == 2 }.associate { it[0] to it[1] }
        val allowed = setOf("--script", "--launch-file", ENDPOINT_FLAG, "--url", "--command", CODEX_HOME_FLAG)
        val malformed = pairs.any { it.size != 2 } || flags.size != pairs.size
        return when {
            malformed || !allowed.containsAll(flags.keys) -> ParseResult(null, null)
            ENDPOINT_FLAG in flags -> ParseResult(endpointRequest(name, flags), null)
            else -> requested(name, flags)
        }
    }

    /** An endpoint stands alone: a launch, its command or the app's address beside it is refused, never mixed in. */
    private fun endpointRequest(name: String, flags: Map<String, String>): Request? {
        val endpoint = flags[ENDPOINT_FLAG]?.takeIf { validUrl(it) && process.validValue(it) }
        val codexHome = flags[CODEX_HOME_FLAG]?.let(::path)
        val alone = (flags.keys - setOf(ENDPOINT_FLAG, CODEX_HOME_FLAG)).isEmpty()
        val homeNamed = CODEX_HOME_FLAG !in flags || codexHome != null
        return endpoint?.takeIf { alone && homeNamed }?.let { Request.Endpoint(name, it, codexHome) }
    }

    private fun requested(name: String, flags: Map<String, String>): ParseResult {
        val scriptMode = "--script" in flags
        val launchMode = "--launch-file" in flags
        val appEnv = appEnvironment(name, flags["--url"]) ?: return ParseResult(null, null)
        val codexHome = flags[CODEX_HOME_FLAG]?.let(::path)
        val validShape = scriptMode != launchMode &&
            !(launchMode && "--command" in flags) &&
            !(CODEX_HOME_FLAG in flags && codexHome == null)
        if (!validShape) return ParseResult(null, null)
        return if (scriptMode) {
            scriptRequest(name, flags, appEnv, codexHome)
        } else {
            launchRequest(name, flags, appEnv, codexHome)
        }
    }

    private fun appEnvironment(name: String, url: String?): Map<String, String>? {
        val key = McpServiceCompatibility.appUrlKey(name)
        return when {
            key == null -> if (url == null) emptyMap() else null
            url == null || !validUrl(url) || !process.validValue(url) -> null
            else -> mapOf(key to url)
        }
    }

    private fun scriptRequest(
        name: String,
        flags: Map<String, String>,
        appEnv: Map<String, String>,
        codexHome: Path?,
    ): ParseResult {
        val script = flags["--script"]?.let(::path)?.takeIf { Files.isRegularFile(it) }
        val command = flags["--command"] ?: "bun"
        val request = if (script != null && process.valid(command, listOf(script.toString()), emptyMap())) {
            Request.Process(command, listOf(script.toString()), null, appEnv, name, codexHome)
        } else {
            null
        }
        return ParseResult(request, null)
    }

    private fun launchRequest(
        name: String,
        flags: Map<String, String>,
        appEnv: Map<String, String>,
        codexHome: Path?,
    ): ParseResult {
        val file = flags["--launch-file"]?.let(::path)
        val launch = file?.let(::descriptor)?.let(::launch)
        val request = launch?.let { Request.Process(it.command, it.args, it.cwd, it.env + appEnv, name, codexHome) }
        val error = "${McpServiceCompatibility.displayName(name)} $INVALID_LAUNCH_DESCRIPTOR"
        return if (request == null) ParseResult(null, error) else ParseResult(request, null)
    }

    private data class Launch(
        val command: String,
        val args: List<String>,
        val cwd: String?,
        val env: Map<String, String>,
    )

    private data class ParsedDirectory(val value: String?, val valid: Boolean)

    private fun descriptor(file: Path): JsonObject? = if (Files.isRegularFile(file)) {
        try {
            Json.parseToJsonElement(Files.readString(file)) as? JsonObject
        } catch (failure: java.io.IOException) {
            HandledFailures.record("cli.mcp_service.read_descriptor", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("cli.mcp_service.parse_descriptor", failure)
            null
        }
    } else {
        null
    }

    private fun launch(root: JsonObject): Launch? {
        val command = root["command"]?.let(::text)?.takeIf(String::isNotBlank)
        val argArray = root["args"] as? JsonArray
        val args = argArray?.mapNotNull(::text)
        val directory = directory(root)
        val environment = environment(root)
        val valid = command != null &&
            argArray != null &&
            args?.size == argArray.size &&
            directory.valid &&
            environment != null &&
            process.valid(
                command,
                checkNotNull(args),
                checkNotNull(environment),
            )
        return if (valid) {
            Launch(checkNotNull(command), checkNotNull(args), directory.value, checkNotNull(environment))
        } else {
            null
        }
    }

    private fun directory(root: JsonObject): ParsedDirectory {
        val raw = text(root["cwd"])
        val path = raw?.takeIf(String::isNotBlank)?.let(::path)
        val exists = path?.let { Files.isDirectory(it) } == true
        return if ("cwd" !in root) {
            ParsedDirectory(null, true)
        } else {
            ParsedDirectory(
                path?.takeIf { exists }?.toString(),
                exists,
            )
        }
    }

    private fun environment(root: JsonObject): Map<String, String>? =
        if ("env" in root) stringMap(root["env"]) else emptyMap()

    private fun path(raw: String): Path? = PathProbe.spelled(raw)?.toAbsolutePath()?.normalize()

    private fun text(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun stringMap(element: JsonElement?): Map<String, String>? {
        val obj = element as? JsonObject ?: return null
        val entries = obj.mapNotNull { (key, value) -> text(value)?.let { key to it } }
        return entries.takeIf { it.size == obj.size }?.toMap()
    }

    private fun validUrl(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()
    } catch (failure: java.net.URISyntaxException) {
        HandledFailures.record("cli.mcp_service.parse_url", failure)
        false
    }
}
