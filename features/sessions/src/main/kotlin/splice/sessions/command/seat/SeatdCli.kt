// NEW: typed client for the pinned seatd CLI subcommands used by `splice launch` and `splice session`.
package splice.sessions.command.seat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.util.JsonScalars
import splice.sessions.peerhost.SEATD_JSON_FLAG
import java.nio.file.Path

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

/** Typed client for the pinned `seatd` CLI commands used by `splice launch` and `splice session`. */
internal class SeatdCli(
    private val locator: SeatdLocator,
    private val runner: SeatdRunner = ProcessSeatdRunner(),
) {
    private val json = SpliceJson.ignoreUnknown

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

    /** A `--json` command was done when seatd exits 0 and says so. Anything else, an answer that cannot be read
     *  included, is a failure. */
    private fun parseReply(raw: SeatdCommandResult, expectJson: Boolean): SeatdReply {
        val parsed = if (expectJson) parseJsonLine(raw.stdout) else null
        val done = raw.exitCode == 0 && (!expectJson || saysDone(parsed))
        return if (done) SeatdReply.Ok(parsed?.get("result") as? JsonObject, raw) else failed(raw, parsed)
    }

    /** `{"ok": true}`, with an object under any `result`. */
    private fun saysDone(parsed: JsonObject?): Boolean {
        val result = parsed?.get("result")
        return parsed?.get(OutcomeTag.OK.wire) == JsonPrimitive(true) && (result == null || result is JsonObject)
    }

    private fun failed(raw: SeatdCommandResult, parsed: JsonObject?): SeatdReply.Failed {
        val errorCode = JsonScalars.str(parsed, "error")
        val reason = JsonScalars.str(parsed, "reason") ?: errorCode ?: unexplained(raw)
        return SeatdReply.Failed(if (raw.exitCode == 0) 1 else raw.exitCode, reason, errorCode, parsed)
    }

    /** Why a command failed, when its answer names no reason. */
    private fun unexplained(raw: SeatdCommandResult): String = if (raw.exitCode == 0) {
        "seatd ran the command, but its answer could not be read; `seatd list` shows what runs"
    } else {
        raw.stderr.trim().ifEmpty { raw.stdout.trim() }.ifEmpty { "seatd exited with code ${raw.exitCode}" }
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
