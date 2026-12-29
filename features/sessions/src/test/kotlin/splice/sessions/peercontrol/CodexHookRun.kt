// NEW: Dec 29, 2026 — a hooks.json after Splice migrated it, run the way Codex runs it: every `command` handler of an
// event through the shell, with a `splice` first on PATH that writes down what it was called with.
package splice.sessions.peercontrol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class CodexHookRun(private val dir: Path) {
    val file: Path = dir.resolve("hooks.json")
    private val calls = dir.resolve("splice-calls")
    private val bin = Files.createDirectories(dir.resolve("bin"))

    init {
        val splice = Files.writeString(bin.resolve("splice"), "#!/bin/sh\necho \"\$*\" >> '$calls'\n")
        Files.setPosixFilePermissions(splice, PosixFilePermissions.fromString("rwx------"))
    }

    fun handlers(event: String): List<JsonObject> {
        val events = Json.parseToJsonElement(Files.readString(file)).jsonObject.getValue("hooks").jsonObject
        return events[event]?.jsonArray.orEmpty()
            .flatMap { it.jsonObject.getValue("hooks").jsonArray }
            .map { it.jsonObject }
    }

    /** Runs [event]'s handlers in [dir] and returns the calls `splice` got. */
    fun run(event: String): List<String> {
        Files.deleteIfExists(calls)
        for (handler in handlers(event).filter { it.getValue("type").jsonPrimitive.content == "command" }) {
            val shell = ProcessBuilder("/bin/sh", "-c", handler.getValue("command").jsonPrimitive.content)
                .directory(dir.toFile())
                .redirectErrorStream(true)
            shell.environment()["PATH"] = "$bin:${System.getenv("PATH")}"
            val process = shell.start()
            process.outputStream.close()
            process.inputStream.readAllBytes()
            process.waitFor()
        }
        return if (Files.exists(calls)) Files.readAllLines(calls) else emptyList()
    }
}
