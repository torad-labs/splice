package splice.app.desktop.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Drive the CLI as Desktop does: the executable, its stdin and the child process are the contract. */
class GeminiCodeLaunchTest(@param:TempDir private val home: Path) {
    private val model = "claude-antigravity--neon"
    private val claude = home.resolve("claude")
    private val output = home.resolve("stdout")
    private val diagnostic = home.resolve("stderr")
    private val state = Files.createDirectories(home.resolve("state"))

    private fun desktop(vararg args: String, entry: String = "claude-desktop-3p", input: String = ""): Int {
        val child = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin/java").toString(),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "desktop",
            *args,
        ).directory(home.toFile()).redirectOutput(output.toFile()).redirectError(diagnostic.toFile()).apply {
            environment().clear()
            environment().putAll(
                mapOf(
                    "PATH" to "/usr/bin:/bin",
                    "HOME" to home.toString(),
                    "SPLICE_STATE_DIR" to state.toString(),
                    "SPLICE_SEATD" to "no",
                    "SPLICE_CONTROL_PORT" to "47913",
                    "CLAUDE_CODE_ENTRYPOINT" to entry,
                    "ANTHROPIC_BASE_URL" to "http://127.0.0.1:47913/door",
                    "ANTHROPIC_MODEL" to model,
                ),
            )
        }.start()
        child.outputStream.bufferedWriter().use { it.write(input) }
        return child.waitFor()
    }

    private fun executable(path: Path, body: String) {
        assertTrue(Files.writeString(path, "#!/bin/sh\n$body\n").toFile().setExecutable(true))
    }

    @Test
    fun `a Project host keeps the keyed gateway client while an environment-only Code launch gets agy`() {
        Files.writeString(state.resolve("desktop-key"), "fixture\n")
        executable(claude, "printf '%s\\n' \"\$ANTHROPIC_AUTH_TOKEN\" \"\$@\"")
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        executable(bin.resolve("seatd"), "exit 1")
        executable(bin.resolve("seatd-pipe"), "printf '%s\\n' \"\${ANTHROPIC_AUTH_TOKEN-UNSET}\" \"\$@\"")
        val stream = "--input-format=stream-json"
        assertEquals(0, desktop("launch", claude.toString(), stream, "--model", model, entry = "local-agent"))
        assertEquals(listOf("fixture", stream, "--model", model), Files.readAllLines(output))
        assertEquals(0, desktop("launch", claude.toString(), stream))
        assertEquals(
            listOf("UNSET", "--agy", "--stands-in-for=$claude", "--model", model, stream),
            Files.readAllLines(output),
        )
    }

    @Test
    fun `a missing companion rejects only the live switch and preserves the running program and prompt`() {
        executable(claude, "printf '%s\\n' \"\$@\" > args; cat > received")
        val request = """{"subtype":"set_model","model":"$model"}"""
        val switch = """{"type":"control_request","request_id":"r1","request":$request}"""
        val user = """{"type":"user","message":{"role":"user","content":"hello"}}"""
        val flags = listOf("--input-format", "stream-json", "--model=opus", "--", "--model", model, "claude")
        val code = desktop("launch", claude.toString(), *flags.toTypedArray(), input = "$switch\n$user\n")
        assertEquals(0, code, Files.readString(diagnostic))
        val frame = Json.parseToJsonElement(Files.readString(output)).jsonObject
        assertEquals("control_response", frame.getValue("type").jsonPrimitive.content)
        val response = frame.getValue("response").jsonObject
        assertEquals("r1", response.getValue("request_id").jsonPrimitive.content)
        assertEquals("error", response.getValue("subtype").jsonPrimitive.content)
        assertTrue("splice doctor" in response.getValue("error").jsonPrimitive.content)
        assertEquals(flags, Files.readAllLines(home.resolve("args")))
        assertEquals(listOf(user), Files.readAllLines(home.resolve("received")))
    }

    @Test
    fun `neither an implicit ACP command nor a missing Gemini companion starts a different program`() {
        executable(claude, "touch unexpected")
        assertEquals(2, desktop("acp", "--model", model))
        assertTrue("--harness" in Files.readString(diagnostic))
        assertEquals(127, desktop("launch", claude.toString(), "--model=$model"))
        assertTrue("seatd-pipe --agy" in Files.readString(diagnostic))
        assertFalse(Files.exists(home.resolve("unexpected")))
    }
}
