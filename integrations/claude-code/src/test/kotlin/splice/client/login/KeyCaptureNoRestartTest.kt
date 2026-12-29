// NEW: V4-227 — the paste-a-key hook stores the key and stops. It ran `nohup splice restart &` after
// `splice key set --stdin`, which dropped every head's turns in flight to deliver a key the head reads
// on its next request anyway. Run for real: the generated script under bash, with a `splice` on PATH
// that records each call, so a restart the hook starts in the background is seen, not inferred. The
// script is sourced by a shell whose EXIT trap waits for every job it started, so a backgrounded call
// is on the record when the process ends, with no wall-clock settle (wall kt-tests-no-wall-clock).
package splice.client.login

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val TOKEN = "sk-or-AAAAAAAAAAAAAAAAAAAAAAAA"

class KeyCaptureNoRestartTest {

    private fun bashAvailable(): Boolean = runCatching {
        ProcessBuilder("bash", "-c", "exit 0").start().waitFor(10, TimeUnit.SECONDS)
    }.getOrElse { failure ->
        HandledFailures.record("key_capture_no_restart_test.bash_available", failure)
        false
    }

    /** A `splice` that keeps what `--stdin` hands it beside [calls], and appends its arguments, one call per line. */
    private fun fakeSplice(bin: Path, calls: Path) {
        val body = "#!/usr/bin/env bash\n" +
            "if [[ \" \$* \" == *' --stdin '* ]]; then cat >> '$calls.stdin'; fi\n" +
            "printf '%s\\n' \"\$*\" >> '$calls'\n"
        Files.createDirectories(bin)
        Files.writeString(bin.resolve("splice"), body).toFile().setExecutable(true)
    }

    private fun recorded(calls: Path): List<String> =
        if (Files.exists(calls)) Files.readAllLines(calls) else emptyList()

    /** What the capture hook prints for [input]. `wait` in the EXIT trap outlives the script's own `exit 0`: every job
     *  it put in the background has finished, and so has recorded its call, before this process ends. */
    private fun hooked(tmp: Path, calls: Path, input: String): String {
        assumeTrue(bashAvailable(), "bash is required to execute the generated hook")
        fakeSplice(tmp.resolve("bin"), calls)
        val hook = tmp.resolve("capture.sh")
        val capture = TokenCaptureSpec("OPENROUTER_API_KEY", "sk-or-[A-Za-z0-9_-]{20,}", "OpenRouter")
        Files.writeString(hook, LoginHookScripts.captureHookScript(capture))
        val out = tmp.resolve("out.txt")
        val process = ProcessBuilder("bash", "-c", "trap wait EXIT; . \"\$1\"", "bash", hook.toString())
            .directory(tmp.toFile())
            .redirectOutput(out.toFile())
            .redirectError(tmp.resolve("err.txt").toFile())
            .apply {
                environment()["PATH"] = "${tmp.resolve("bin")}:${System.getenv("PATH")}"
                environment()["HOME"] = tmp.toString()
            }.start()
        try {
            process.outputStream.use { it.write(input.toByteArray()) }
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the hook did not exit")
        } finally {
            process.destroyForcibly()
        }
        return Files.readString(out)
    }

    @Test
    fun `a pasted key is stored whole, its turn is blocked and nothing restarts`(@TempDir tmp: Path) {
        val calls = tmp.resolve("calls.log")
        val out = hooked(tmp, calls, """{"prompt":"$TOKEN"}""")

        assertEquals(listOf("key set OPENROUTER_API_KEY --stdin"), recorded(calls))
        assertTrue(Files.readString(tmp.resolve("calls.log.stdin")) == TOKEN, "the key stored is the key pasted")
        val answer = Json.parseToJsonElement(out).jsonObject
        assertEquals("block", answer["decision"]!!.jsonPrimitive.content)
        val reason = answer["reason"]!!.jsonPrimitive.content
        assertTrue(reason.contains("the next request uses it, no restart"), reason)
        assertTrue(!reason.contains("restarting"), reason)
    }

    @Test
    fun `a key another field of the hook's input holds is not the prompt, so nothing is stored`(@TempDir tmp: Path) {
        val calls = tmp.resolve("calls.log")
        for (input in listOf(
            """{"metadata":{"prompt":"$TOKEN"},"prompt":"hello"}""",
            """{"prompt":"what is $TOKEN for?"}""",
        )) {
            assertEquals("", hooked(tmp, calls, input), input)
        }
        assertEquals(emptyList<String>(), recorded(calls))
    }
}
