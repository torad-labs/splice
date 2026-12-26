// A splice.toml value of the wrong type leaves out the part or the line it is on, named with its fix and never its
// value. One nothing can start without, such as the control port, stops the start with every finding listed, not an
// UNCAUGHT report with frames. The boot is the real one (a splice.toml on disk, DaemonProcess.prepare); unknown
// failures keep their frames.
package splice.app.daemon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.app.DaemonProcess
import splice.core.util.EnvReader
import splice.core.util.TopologyRefusal
import splice.storage.config.StatePaths
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

private const val PLANTED = "918273645"
private const val FRAME = "    at "
private const val TRACE_SENTENCE = "heads.ex.overrides.trace is left out (line 17): expects quoted string"
private const val TRACE_FIX = "put the value in double quotes, as in trace = \"...\""

// The status splice-launch reads as a refusal (SD_REFUSED). A literal, because launcher-rollback.test.ts pins the same
// number on the shell side: changing one side alone turns a test red.
private const val REFUSED_STATUS = 78
private const val HEADER_SENTENCE = "providers.ex is off (line 17): extra_headers.x-api-key expects quoted string"

private val HEAD = """
    [providers.ex]
    dialect = "openai-chat"
    base_url = "https://api.example.com/v1"
    auth = { kind = "api-key", env = "EX_KEY" }

    [[providers.ex.models]]
    id = "m1"
    context_window = 128000

    [heads.ex]
    provider = "ex"
    port = 8801
    discovery_prefix = "ex/"
    pinned_model = "m1"
""".trimIndent() + "\n"

class TypedConfigBootFailureTest {

    @TempDir
    lateinit var tmp: Path

    private val config by lazy { tmp.resolve("splice.toml") }
    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }

    /** What the start on [extra] left out, as it is said. */
    private fun leftOut(extra: String): String {
        Files.writeString(config, HEAD + extra)
        val start = DaemonProcess().prepare(EnvReader { if (it == "SPLICE_CONFIG") config.toString() else env[it] })
        val said = mutableListOf<String>()
        BootWarnings { said += it }.say(start.loaded, start.statePaths)
        return said.joinToString("")
    }

    private val env by lazy { mapOf("SPLICE_STATE_DIR" to statePaths.stateDir.toString()) }

    private fun boot(extra: String): Throwable {
        Files.writeString(config, HEAD + extra)
        return refusedStart()
    }

    private fun refusedStart(): Throwable = assertThrows<Throwable> {
        DaemonProcess().prepare(EnvReader { if (it == "SPLICE_CONFIG") config.toString() else null })
    }

    /** What the handler main installs writes to stderr and daemon.log for [failure]. */
    private fun report(failure: Throwable): Pair<String, String> {
        val err = ByteArrayOutputStream()
        val real = System.err
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            DaemonProcess().bootFailureHandler(statePaths).uncaughtException(Thread.currentThread(), failure)
        } finally {
            System.setErr(real)
        }
        return err.toString(Charsets.UTF_8) to Files.readString(statePaths.logsDir.resolve("daemon.log"))
    }

    private fun assertOneSentence(shown: String, where: String) {
        assertTrue(shown.contains("problem(s); splice will not start until all are fixed"), "$where: the list: $shown")
        assertFalse(shown.contains("UNCAUGHT"), "$where: a refusal is not an uncaught crash: $shown")
        assertFalse(shown.contains(FRAME), "$where: no stack frame: $shown")
        assertFalse(shown.contains(PLANTED), "$where: the operator's value never appears: $shown")
    }

    @Test
    fun `an unquoted trace override is left out with the sentence and how to fix it`() {
        val said = leftOut("\n[heads.ex.overrides]\ntrace = true\n")
        assertTrue(said.startsWith("[config] OFF: $TRACE_SENTENCE"), said)
        assertTrue(said.contains(TRACE_FIX), said)
        assertTrue("everything else runs" in said, said)
    }

    @Test
    fun `a wrong-typed header value is named by key and line and its value stays out`() {
        val said = leftOut("\n[providers.ex.extra_headers]\nx-api-key = $PLANTED\n")
        assertTrue(HEADER_SENTENCE in said, said)
        assertFalse(PLANTED in said, said)
    }

    @Test
    fun `a boolean where a number belongs says what to write instead`() {
        val failure = boot("\n[daemon]\ncontrol_port = true\n")
        assertTrue(failure is TopologyRefusal, "the loader's refusal reaches the handler: $failure")
        val (stderr, log) = report(failure)
        assertOneSentence(stderr, "stderr")
        assertTrue(stderr.contains("daemon.control_port (line 17): expects integer"), stderr)
        assertTrue(stderr.contains("write a whole number, with no quotes"), stderr)
        assertEquals(stderr, log, "stderr and daemon.log say the same thing")
    }

    /** The launcher counts a crash against the release and rolls it back at the third. A file to fix is no crash, so it
     *  has an exit status of its own. */
    @Test
    fun `a refused splice toml ends the start with its own status, and a crash does not`() {
        val statuses = mutableListOf<Int>()
        val handler = DaemonProcess().bootFailureHandler(statePaths, config) { statuses += it }

        handler.uncaughtException(Thread.currentThread(), boot("\n[daemon]\ncontrol_port = true\n"))
        assertEquals(listOf(REFUSED_STATUS), statuses)

        handler.uncaughtException(Thread.currentThread(), RuntimeException("a crash"))
        assertEquals(listOf(REFUSED_STATUS), statuses, "a crash must keep the JVM's own status")
    }

    @Test
    fun `a splice toml that is there but cannot be read is a refusal, not a crash of the release`() {
        Files.createSymbolicLink(config, tmp.resolve("gone.toml"))
        val failure = refusedStart()
        val statuses = mutableListOf<Int>()
        DaemonProcess().bootFailureHandler(statePaths, config) { statuses += it }
            .uncaughtException(Thread.currentThread(), failure)
        assertEquals(listOf(REFUSED_STATUS), statuses, failure.toString())
    }

    /** The whole path the launcher sees: a daemon process started on a refused splice.toml ends with the status. */
    @Test
    fun `a daemon started on a refused splice toml exits with the refusal status`() {
        Files.writeString(config, HEAD + "\n[daemon]\ncontrol_port = true\n")
        val child = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "daemon",
        ).redirectErrorStream(true)
        child.environment().apply {
            put("HOME", tmp.toString())
            put("SPLICE_CONFIG", config.toString())
            put("SPLICE_STATE_DIR", statePaths.stateDir.toString())
        }
        val process = child.start()
        val said = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(REFUSED_STATUS, process.waitFor(), said)
        assertOneSentence(said, "output")
    }

    @Test
    fun `an unknown boot failure still prints UNCAUGHT with its frames`() {
        val (stderr, log) = report(RuntimeException("planted $PLANTED"))
        for ((where, shown) in listOf("stderr" to stderr, "daemon.log" to log)) {
            assertTrue(shown.contains("UNCAUGHT on ${Thread.currentThread().name}"), "$where: $shown")
            assertTrue(shown.contains(FRAME), "$where: an unknown failure keeps its frames: $shown")
            assertFalse(shown.contains(PLANTED), "$where: the message stays out: $shown")
        }
    }
}
