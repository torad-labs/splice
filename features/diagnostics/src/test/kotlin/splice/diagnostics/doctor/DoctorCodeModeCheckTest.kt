// A build that cannot run code mode on this machine, as `splice doctor` reports it and as `splice check-code-mode`
// answers an installer. On Dec 15, 2026 a jar built on a Mac was installed on a Linux server: it held no code-mode host
// for that machine, every doctor row passed, and every tool call on the ChatGPT provider failed from the next turn.
// What the build says of its host is handed in here; DoctorCodeModeBuildTest in :app reads it from a real build.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.diagnostics.doctor.codemode.CODE_MODE_REFUSED_EXIT
import splice.diagnostics.doctor.codemode.CodeModeHostReading
import splice.diagnostics.doctor.codemode.CodeModePreflight
import splice.upstream.codemode.availability.CodeModeAvailability
import java.nio.file.Files
import java.nio.file.Path

private const val NO_HOST = "This splice artifact has no pinned native code-mode host for linux-amd64"
private const val FIX =
    "install this machine's release build (the release installer takes it), " +
        "or build the jar with -Psplice.allPlatforms=true"

// A ChatGPT sign-in: code mode is on for it unless splice.toml turns it off.
private const val CHATGPT = """
[providers.codex]
dialect = "openai-responses"
base_url = "https://chatgpt.com/backend-api/codex"
auth = { kind = "chatgpt-oauth" }
"""

private const val CHATGPT_CODE_MODE_OFF = """$CHATGPT
[providers.codex.quirks]
code_mode = false
"""

class DoctorCodeModeCheckTest {
    private val builtForAnotherMachine =
        CodeModeHostReading(CodeModeAvailability.Unavailable(NO_HOST), anotherBuildHolds = true)
    private val noHostExists =
        CodeModeHostReading(CodeModeAvailability.Unavailable(NO_HOST), anotherBuildHolds = false)
    private val held = CodeModeHostReading(CodeModeAvailability.Available, anotherBuildHolds = true)

    @Test
    fun `a build made for another machine fails the report, naming the platform and the fix`(@TempDir tmp: Path) {
        val printed = mutableListOf<String>()
        val passed = doctor(builtForAnotherMachine, printed).doctor(env(tmp, CHATGPT))

        assertFalse(passed, "the report fails")
        val at = printed.indexOf("  ✗ code mode")
        assertTrue(at >= 0, printed.joinToString("\n"))
        assertEquals(
            listOf(
                "      this build cannot run code mode on this machine: $NO_HOST. " +
                    "Models that run tools only through code mode fail every tool call on codex.",
                "      fix   $FIX",
            ),
            printed.subList(at + 1, at + 3),
        )
    }

    @Test
    fun `a machine no build holds a host for is warned, with no fix to offer and no failure`(@TempDir tmp: Path) {
        val row = row(tmp, CHATGPT, noHostExists)

        assertEquals(CheckStatus.WARN, row?.status)
        assertEquals(
            "code mode cannot run on this machine, in this or any build: $NO_HOST. " +
                "Models that run tools only through code mode fail every tool call on codex.",
            row?.detail,
        )
        assertNull(row?.fix)
    }

    @Test
    fun `a build that holds this machine's host passes, naming the provider code mode is on for`(@TempDir tmp: Path) {
        val row = row(tmp, CHATGPT, held)

        assertEquals(CheckStatus.OK, row?.status)
        assertEquals("this build holds this machine's host (codex)", row?.detail)
    }

    @Test
    fun `with code mode on for no provider the report has no code mode row`(@TempDir tmp: Path) {
        assertNull(row(tmp, CHATGPT_CODE_MODE_OFF, builtForAnotherMachine))
        assertNull(row(tmp.resolve("bare"), "", builtForAnotherMachine))
    }

    @Test
    fun `an installer asking the jar is refused where code mode is on and the host is another build's`(
        @TempDir tmp: Path,
    ) {
        val said = mutableListOf<String>()
        val exit = CodeModePreflight({ builtForAnotherMachine }, TerminalOutput { said += it }).check(env(tmp, CHATGPT))

        assertEquals(CODE_MODE_REFUSED_EXIT, exit)
        assertEquals(
            listOf(
                "splice: this build cannot run code mode on this machine: $NO_HOST. " +
                    "Models that run tools only through code mode fail every tool call on codex.",
                "splice:   fix: $FIX",
                "splice:   to install this build as it is, turn code mode off first: " +
                    "code_mode = false under [providers.<name>.quirks] in splice.toml",
            ),
            said,
        )
    }

    @Test
    fun `an installer is not refused on a machine no build holds a host for, and is told`(@TempDir tmp: Path) {
        val said = mutableListOf<String>()
        val exit = CodeModePreflight({ noHostExists }, TerminalOutput { said += it }).check(env(tmp, CHATGPT))

        assertEquals(0, exit)
        assertEquals(1, said.size, said.toString())
        assertTrue(said.single().startsWith("splice: warning: code mode cannot run on this machine"), said.single())
    }

    @Test
    fun `an installer is told of a missing host before any provider turns code mode on`(@TempDir tmp: Path) {
        val said = mutableListOf<String>()
        val exit = CodeModePreflight({ builtForAnotherMachine }, TerminalOutput { said += it }).check(env(tmp, ""))

        assertEquals(0, exit)
        assertEquals(
            listOf(
                "splice: note: $NO_HOST. On this build, a provider with code mode on fails every tool call " +
                    "of the models that run tools only through it.",
                "splice:   fix: $FIX",
            ),
            said,
        )
    }

    @Test
    fun `an installer hears nothing from a build that holds this machine's host`(@TempDir tmp: Path) {
        val said = mutableListOf<String>()
        val preflight = CodeModePreflight({ held }, TerminalOutput { said += it })

        assertEquals(0, preflight.check(env(tmp.resolve("on"), CHATGPT)))
        assertEquals(0, preflight.check(env(tmp.resolve("none"), "")))
        assertEquals(emptyList<String>(), said)
    }

    private fun row(tmp: Path, providers: String, reading: CodeModeHostReading): DoctorCheck? =
        doctor(reading, mutableListOf()).collect(env(tmp, providers)).sections.toMap()
            .getValue("installation").singleOrNull { it.name == "code mode" }

    private fun doctor(reading: CodeModeHostReading, printed: MutableList<String>) = DoctorCommand(
        TerminalOutput { printed += it },
        TerminalOutput { },
        DoctorTestPorts.noJar,
        DoctorTestPorts.silentLocal,
        reads = ExecutableReads(codeModeHost = { reading }),
    )

    /** A machine of its own under [tmp]: splice.toml holding [providers], and a control port nothing listens on. */
    private fun env(tmp: Path, providers: String): EnvReader {
        val config = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        val port = TestPorts.reserve()
        Files.writeString(config.resolve("splice.toml"), "[daemon]\ncontrol_port = $port\n$providers")
        val env = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "SPLICE_BIN_DIR" to Files.createDirectories(tmp.resolve("bin")).toString(),
            "SPLICE_SHARE_DIR" to Files.createDirectories(tmp.resolve("share")).toString(),
            "PATH" to tmp.resolve("bin").toString(),
            "SPLICE_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
            "NO_COLOR" to "1",
        )
        return EnvReader { env[it] }
    }
}
