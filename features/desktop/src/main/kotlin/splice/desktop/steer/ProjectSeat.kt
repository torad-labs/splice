package splice.desktop.steer

import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.core.util.JsonScalars
import splice.storage.config.StatePaths
import splice.storage.install.SeatdOnMachine
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val LAUNCH_KEY = "launchKey"
private const val EPISODE = "episode"

/** One managed endpoint per CLI conversation. Only Seatd owns the subprocess and its action journal. */
internal class ProjectSeat(
    private val paths: StatePaths,
    private val door: String,
    private val group: String?,
) {
    private val machine = SeatdOnMachine(paths.envReader)
    private val io = ProcessDispatchers().io()

    fun available(): Boolean = machine.find() != null

    suspend fun launch(chat: ProjectChat, program: Path, key: String): JsonObject {
        val request = buildJsonObject {
            put("op", "launch")
            put(LAUNCH_KEY, key)
            put("session", "project:${chat.cli}")
            put("seat", "project-${chat.cli}")
            group?.let { put("group", it) }
            putJsonObject("template") {
                put("id", "project")
                put("workspace", "shared")
                put("cwd", chat.cwd.toString())
                put("adapter", "claude-stream")
                putJsonArray("argv") {
                    add("/bin/sh")
                    add(paths.stateDir.resolve("project-owner/project-cli.sh").toString())
                    add(paths.stateDir.toString())
                    add(chat.config.toString())
                    add(door)
                    add(program.toString())
                    add(chat.model)
                    add(chat.cli)
                }
            }
        }
        return call(request, "--wait-ready")
    }

    suspend fun inspect(key: String): JsonObject? {
        val receipt = call(
            buildJsonObject {
                put("op", "inspect")
                put(LAUNCH_KEY, key)
            },
            "--wait-ready",
        )
        return receipt.takeIf { JsonScalars.str(it, "status") == "ready" }
    }

    suspend fun retire(seat: JsonObject) {
        call(
            buildJsonObject {
                put("op", "retire")
                put(LAUNCH_KEY, seat.getValue(LAUNCH_KEY))
                put(EPISODE, seat.getValue(EPISODE))
            },
            "--wait-settled",
        )
    }

    suspend fun initialize(seat: JsonObject) {
        action(seat, "initialize", actionId(seat, "initialize"), JsonObject(emptyMap()))
    }

    suspend fun input(seat: JsonObject, id: String, text: String) {
        action(seat, "input", id, buildJsonObject { put("text", text) })
    }

    suspend fun interrupt(seat: JsonObject) {
        val directory = Path.of(requireNotNull(JsonScalars.str(seat, "directory")))
        val turn = openTurn(directory) ?: return
        action(seat, "interrupt", actionId(seat, "stop:$turn"), buildJsonObject { put("turn", turn) })
    }

    /** Claude reports idle when a background shell is the only work left. Its completion
     * is another input, so keep the owner that can receive it. */
    fun hasTasks(seat: JsonObject): Boolean {
        val directory = Path.of(requireNotNull(JsonScalars.str(seat, "directory")))
        val tasks = mutableSetOf<String>()
        Files.newBufferedReader(directory.resolve("journal.ndjson")).useLines { lines ->
            lines.filter { "taskStarted" in it || "taskEnded" in it }.forEach { line ->
                val row = JsonScalars.strictObjectOrNull(Json, line) ?: return@forEach
                val task = JsonScalars.str(row["payload"] as? JsonObject, "task") ?: return@forEach
                when (JsonScalars.str(row, "fact")) {
                    "taskStarted" -> tasks.add(task)
                    "taskEnded" -> tasks.remove(task)
                }
            }
        }
        return tasks.isNotEmpty()
    }

    private fun openTurn(directory: Path): String? {
        var current: String? = null
        Files.newBufferedReader(directory.resolve("journal.ndjson")).useLines { lines ->
            lines.filter { "turnOpened" in it || "turnEnded" in it }.forEach { line ->
                val row = JsonScalars.strictObjectOrNull(Json, line) ?: return@forEach
                val payload = row["payload"] as? JsonObject ?: return@forEach
                val turn = JsonScalars.str(payload, "turn")
                when (JsonScalars.str(row, "fact")) {
                    "turnOpened" -> current = turn
                    "turnEnded" -> if (current == turn) current = null
                }
            }
        }
        return current
    }

    fun actionId(seat: JsonObject, id: String): String {
        val session = requireNotNull(JsonScalars.str(seat, "session"))
        return UUID.nameUUIDFromBytes("$session\u0000$id".toByteArray()).toString()
    }

    private suspend fun action(seat: JsonObject, kind: String, id: String, payload: JsonObject) {
        val reply = call(
            buildJsonObject {
                put("op", "action")
                put(LAUNCH_KEY, seat.getValue(LAUNCH_KEY))
                put(EPISODE, seat.getValue(EPISODE))
                putJsonObject("action") {
                    put("id", id)
                    put("source", seat.getValue("source"))
                    put("sender", seat.getValue("seat"))
                    put("expectedChild", seat.getValue("child"))
                    put("expectedGeneration", seat.getValue("generation"))
                    put("class", if (kind == "interrupt") "control" else "ordinary")
                    put("kind", kind)
                    put("payload", payload)
                }
            },
        )
        val receipt = reply["receipt"] as? JsonObject
        if (JsonScalars.str(receipt, "outcome") !in setOf("accepted", "entered", "applied")) {
            throw IOException("Seatd did not accept the Project $kind action")
        }
    }

    private suspend fun call(request: JsonObject, wait: String? = null): JsonObject = runInterruptible(io) {
        val seatd = machine.find()?.seatd ?: throw IOException("Project delivery needs seatd and seatd-pipe")
        val args = buildList {
            add(seatd.toString())
            add("managed")
            add("--json")
            if (wait != null) add(wait)
        }
        val process = ProcessRunner().spawn(SpawnRequest(args, output = ProcessBuilder.Redirect.PIPE))
        process.outputStream.bufferedWriter().use { it.write(request.toString()) }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val code = process.waitFor()
        val reply = JsonScalars.strictObjectOrNull(Json, output)
        reply(request, reply, code)
    }

    private fun reply(request: JsonObject, reply: JsonObject?, code: Int): JsonObject {
        if (code != 0) {
            val error = JsonScalars.str(reply, "error")
            val missing = error == "BACKEND_DENIED" && JsonScalars.str(reply, "reason") == "unknown managed launch"
            val ended = missing || error == "LAUNCH_ENDED"
            if (JsonScalars.str(request, "op") == "inspect" && ended) return JsonObject(emptyMap())
            throw IOException("Seatd managed request failed (exit $code)")
        }
        return reply?.get("result") as? JsonObject ?: throw IOException("Invalid managed Project receipt")
    }
}
