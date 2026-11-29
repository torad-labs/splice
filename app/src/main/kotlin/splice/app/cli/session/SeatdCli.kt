// NEW: typed client for seatd 0.1.0 CLI subcommands used by `splice launch` and `splice session`.
package splice.app.cli.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.util.JsonScalars
import java.nio.file.Path

internal const val SEATD_JSON_FLAG: String = "--json"

internal enum class SeatStartMode {
    ATTACH,
    DETACHED_JSON,
    DETACHED_TEXT,
}

internal data class SeatStartRequest(
    val name: String,
    val provider: String,
    val workDir: Path,
    val model: String? = null,
    val env: Map<String, String> = emptyMap(),
    val mode: SeatStartMode = SeatStartMode.DETACHED_JSON,
    val extraArgs: List<String> = emptyList(),
)

internal sealed class SeatdReply {
    data object MissingBinary : SeatdReply()

    data class Ok(val result: JsonObject?, val raw: SeatdCommandResult) : SeatdReply()

    data class Failed(
        val exitCode: Int,
        val reason: String,
        val errorCode: String? = null,
        val body: JsonObject? = null,
    ) : SeatdReply()
}

/** Typed client for the `seatd` 0.1.0 CLI commands used by `splice launch` and `splice session`. */
internal class SeatdCli(
    private val locator: SeatdLocator = DefaultSeatdLocator(),
    private val runner: SeatdRunner = ProcessSeatdRunner(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun binary(): Path? = locator.find()

    fun start(request: SeatStartRequest): SeatdReply {
        val args = buildList {
            add("start")
            add(request.name)
            add("--provider")
            add(request.provider)
            add("--work-dir")
            add(request.workDir.toAbsolutePath().normalize().toString())
            request.model?.let {
                add("--model")
                add(it)
            }
            for ((key, value) in request.env.entries.sortedBy { it.key }) {
                add("--env")
                add("$key=$value")
            }
            when (request.mode) {
                SeatStartMode.ATTACH -> add("--attach")
                SeatStartMode.DETACHED_JSON -> add(SEATD_JSON_FLAG)
                SeatStartMode.DETACHED_TEXT -> Unit
            }
            if (request.extraArgs.isNotEmpty()) {
                add("--")
                addAll(request.extraArgs)
            }
        }
        return invoke(
            args,
            inheritIo = request.mode == SeatStartMode.ATTACH,
            expectJson = request.mode == SeatStartMode.DETACHED_JSON,
        )
    }

    fun attach(name: String): SeatdReply =
        invoke(listOf("attach", name), inheritIo = true, expectJson = false)

    fun list(): SeatdReply =
        invoke(listOf("list", "--by", "none", SEATD_JSON_FLAG), inheritIo = false, expectJson = true)

    fun status(name: String): SeatdReply =
        invoke(listOf("status", name, SEATD_JSON_FLAG), inheritIo = false, expectJson = true)

    fun readScreen(name: String, since: String? = null): SeatdReply {
        val args = buildList {
            add("read-screen")
            add(name)
            since?.let {
                add("--since")
                add(it)
            }
            add(SEATD_JSON_FLAG)
        }
        return invoke(args, inheritIo = false, expectJson = true)
    }

    fun capture(name: String): SeatdReply =
        invoke(listOf("capture", name, SEATD_JSON_FLAG), inheritIo = false, expectJson = true)

    fun stop(name: String): SeatdReply =
        invoke(listOf("stop", name, SEATD_JSON_FLAG), inheritIo = false, expectJson = true)

    fun resume(name: String, sessionId: String? = null): SeatdReply {
        val args = buildList {
            add("resume")
            add(name)
            sessionId?.let {
                add("--session")
                add(it)
            }
            add(SEATD_JSON_FLAG)
        }
        return invoke(args, inheritIo = false, expectJson = true)
    }

    private fun invoke(args: List<String>, inheritIo: Boolean, expectJson: Boolean): SeatdReply {
        val binary = locator.find() ?: return SeatdReply.MissingBinary
        val raw = runner.run(SeatdInvocation(binary = binary, args = args, inheritIo = inheritIo))
        return parseReply(raw, expectJson)
    }

    private fun parseReply(raw: SeatdCommandResult, expectJson: Boolean): SeatdReply {
        val parsed = if (expectJson) parseJsonLine(raw.stdout) else null
        val okFlag = (parsed?.get("ok") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        return if (raw.exitCode == 0 && okFlag != false) {
            val result = parsed?.get("result") as? JsonObject
            SeatdReply.Ok(result, raw)
        } else {
            val reason = JsonScalars.str(parsed, "reason")
                ?: JsonScalars.str(parsed, "error")
                ?: raw.stderr.trim().ifEmpty { raw.stdout.trim() }
                    .ifEmpty { "seatd exited with code ${raw.exitCode}" }
            val errorCode = JsonScalars.str(parsed, "error")
            val code = if (raw.exitCode == 0) 1 else raw.exitCode
            SeatdReply.Failed(code, reason, errorCode, parsed)
        }
    }

    private fun parseJsonLine(stdout: String): JsonObject? {
        val trimmed = stdout.trim()
        if (trimmed.isEmpty()) return null
        JsonScalars.objectOrNull(json, trimmed)?.let { return it }
        return trimmed.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .lastOrNull()
            ?.let { JsonScalars.objectOrNull(json, it) }
    }
}
