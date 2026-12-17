package splice.app.modes

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.mods.run.ModLine
import splice.core.util.JsonScalars
import splice.modes.api.FoundMode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeRule
import splice.modes.api.ModeSession
import java.nio.file.Files
import java.nio.file.Path

internal const val PROJECT_WORKER_COMMAND = "--isolated-project-jar"

/** Separate JVM inside the project sandbox. Its protocol is the tool-only subset of the Bun host's.
 *  Not even service loading, manifest processing or constructors run in the daemon. */
internal object ProjectJar {
    fun run() {
        val incoming = System.`in`.bufferedReader()
        val start = checkNotNull(ModLine.decode(incoming.readLine()))
        val session = ModeSession(
            checkNotNull(JsonScalars.str(start, "session")),
            null,
            checkNotNull(JsonScalars.str(start, "head")),
            checkNotNull(JsonScalars.str(start, "model")),
            ModeSessions.caller(JsonScalars.str(start, "caller")),
        )
        val bytes = Files.readAllBytes(Path.of("/source", PROJECT_JAR))
        val loader = ModJarClassLoader(ClassLoader.getSystemClassLoader(), bytes)
        val read = loader.catalog()
        require(read.findings.isEmpty() && read.modes.isNotEmpty())
        val modes = read.modes.filter { ModeRule.forHead(it.manifest, null, session.head, session.caller).on }
        val tools = modes.flatMap(::definitions)
        check(
            ModLine.write(
                System.out,
                buildJsonObject {
                    put("type", "ready")
                    put("tools", JsonArray(tools))
                },
            ),
        )
        check(ModLine.write(System.out, buildJsonObject { put("type", "handled") }))
        val message = incoming.readLine()?.let(ModLine::decode) ?: return
        val payload = message["payload"] as? JsonObject ?: return
        val mode = modes.single { it.manifest.server == JsonScalars.str(payload, "server") }
        val tool = mode.tools.single { it.name == JsonScalars.str(payload, "tool") }
        val store = FileModeStore(Path.of("/tmp"), mode.name)
        val answer = mode.handler.answer(ModeCall(tool.name, payload["arguments"] as JsonObject, session, store))
        ModLine.write(
            System.out,
            buildJsonObject {
                put("type", "result")
                put("text", answer.text)
                put("isError", answer is ModeAnswer.Error)
            },
        )
    }

    private fun definitions(mode: FoundMode): List<JsonObject> = mode.tools.map { tool ->
        buildJsonObject {
            put("server", mode.manifest.server)
            put("name", tool.name)
            put("description", tool.description)
            put("inputSchema", tool.schema)
            tool.meta?.let { put("_meta", it) }
        }
    }
}
