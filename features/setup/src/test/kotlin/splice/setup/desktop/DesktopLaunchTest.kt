// desktop-full (df-managed-launcher): `splice desktop launch`, what a managed processWrapper starts the Code tab's Claude
// Code through once Desktop has stripped every credential from the launch. A launch on this splice's door gets the
// desktop key where Claude Code reads it, any other launch runs as it came, and the command keeps its own arguments and
// exit code, with no daemon running.
package splice.setup.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.record.DesktopKey
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DesktopLaunchTest(@param:TempDir private val tmp: Path) {
    private val door = "http://127.0.0.1:$PORT/door"
    private val out = tmp.resolve("out.txt")
    private val said = mutableListOf<String>()

    /** What Desktop hands a managed wrapper: every credential stripped, the base address [vars] name. */
    private fun launch(vars: Map<String, String>, vararg command: String): Int {
        val env = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "HOME" to tmp.resolve("home").toString(),
            "SPLICE_CONTROL_PORT" to PORT.toString(),
            "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
        ) + vars
        return runBlocking {
            DesktopLaunch(EnvReader { env[it] }, TerminalOutput { said += it }, input = nothing())
                .run(listOf(STATE_DIR_FLAG, tmp.resolve("state").toString()) + command)
        }
    }

    /** A command that writes the variable [name] as it ran with it to [out]. */
    private fun printing(name: String) = arrayOf("sh", "-c", "printf %s \"\${$name-}\" > \"\$1\"", "sh", out.toString())

    private fun key() = DesktopKey(tmp.resolve("state/desktop-key")) {}.get()

    private fun nothing() = ByteArrayInputStream(ByteArray(0))

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `Gemini Code starts the native seatd translator without the gateway key`() {
        val bin = Files.createDirectories(tmp.resolve("home/.local/bin"))
        val script = "#!/bin/sh\nprintf '%s\\n' \"\${ANTHROPIC_AUTH_TOKEN-UNSET}\" \"\$@\" > '$out'\n"
        for (name in listOf("seatd", "seatd-pipe")) {
            assertTrue(Files.writeString(bin.resolve(name), script).toFile().setExecutable(true))
        }
        val claude = "/opt/claude-code/2.1.300/claude"
        val args = listOf("--output-format", "stream-json", "--input-format", "stream-json")
        val model = "--model=claude-antigravity--neon"
        assertEquals(0, launch(mapOf(GATEWAY to door), claude, *args.toTypedArray(), model))
        assertEquals(
            listOf("UNSET", "--agy", "--stands-in-for=$claude") + args + model,
            Files.readAllLines(out),
        )
    }

    @Test
    fun `a stream-json session on any other model still runs Claude Code, keyed on the door`() {
        val script = "printf %s \"\${ANTHROPIC_AUTH_TOKEN-}\" > \"\$0\""
        val code = launch(mapOf(GATEWAY to door), "sh", "-c", script, out.toString(), "--input-format", "stream-json")
        assertEquals(0, code)
        assertEquals(key(), Files.readString(out))
    }

    @Test
    fun `a Mantle launch on this splice's door gets the desktop key as its bearer`() {
        assertEquals(0, launch(mapOf(MANTLE to door), *printing("AWS_BEARER_TOKEN_BEDROCK")))
        assertEquals(key(), Files.readString(out))
    }

    @Test
    fun `a gateway launch on the door gets the key in the variable Desktop names, the bearer by default`() {
        assertEquals(0, launch(mapOf(GATEWAY to "$door/"), *printing("ANTHROPIC_AUTH_TOKEN")))
        assertEquals(key(), Files.readString(out))
        val apiKey = mapOf(GATEWAY to door, "CLAUDE_CODE_HOST_AUTH_ENV_VAR" to "ANTHROPIC_API_KEY")
        assertEquals(0, launch(apiKey, *printing("ANTHROPIC_API_KEY")))
        assertEquals(key(), Files.readString(out))
    }

    // desktop-remote-door: Claude (Splice) on another machine's door is on this machine's relay, which the key opens;
    // the other machine's door itself never gets it. Mutant: key the relay path off DOOR_PATHS, or key any `/door`.
    @Test
    fun `a launch on the relay to another machine's door gets the key, and that door itself gets none`() {
        val relay = mapOf(GATEWAY to "http://127.0.0.1:$PORT/remote-door")
        assertEquals(0, launch(relay, *printing("ANTHROPIC_AUTH_TOKEN")))
        assertEquals(key(), Files.readString(out))
        for (elsewhere in listOf("http://devbox.lan:3097/door", "http://127.0.0.1:${PORT + 1}/remote-door")) {
            assertEquals(0, launch(mapOf(GATEWAY to elsewhere), *printing("ANTHROPIC_AUTH_TOKEN")), elsewhere)
            assertEquals(System.getenv("ANTHROPIC_AUTH_TOKEN").orEmpty(), Files.readString(out), elsewhere)
        }
    }

    @Test
    fun `a launch anywhere else runs as it came, with no key of splice's`() {
        for (vars in listOf(
            mapOf(MANTLE to "https://mantle.example.invalid/v1"),
            mapOf(MANTLE to "http://127.0.0.1:${PORT + 1}/door"),
            mapOf(MANTLE to "ftp://127.0.0.1:$PORT/door"),
            mapOf(MANTLE to "//127.0.0.1:$PORT/door"),
            mapOf(GATEWAY to "http://127.0.0.1:$PORT/v1"),
            emptyMap(),
        )) {
            assertEquals(0, launch(vars, *printing("AWS_BEARER_TOKEN_BEDROCK")), vars.toString())
            // as it came: whatever the environment it was started from held, and nothing of splice's
            assertEquals(System.getenv("AWS_BEARER_TOKEN_BEDROCK").orEmpty(), Files.readString(out), vars.toString())
            assertEquals(false, Files.readString(out) == key() && key().isNotEmpty(), vars.toString())
        }
    }

    @Test
    fun `the command keeps its own arguments and exit code, so it can sit in front of another wrapper`() {
        val script = "printf '%s|%s' \"\$1\" \"\$2\" > '$out'; exit 7"
        assertEquals(7, launch(mapOf(MANTLE to door), "sh", "-c", script, "wrapper", "two words", "--flag"))
        assertEquals("two words|--flag", Files.readString(out))
    }

    @Test
    fun `a launch interrupted while its command runs stops the command`() {
        val started = tmp.resolve("started")
        assertEquals(0, ProcessBuilder("mkfifo", started.toString()).start().waitFor())
        val launching = Executors.newSingleThreadExecutor()
        val script = "echo \$\$ > '$started'; exec sleep 600"
        val _ = launching.submit { launch(emptyMap(), "sh", "-c", script) }
        // the pipe opens once the command writes its pid, so the launch is waiting on it by then
        val child = ProcessHandle.of(Files.readString(started).trim().toLong())
        try {
            val _ = launching.shutdownNow()
            assertTrue(launching.awaitTermination(30, TimeUnit.SECONDS), "the launch ended")
            child.ifPresent { val _ = it.onExit().get(30, TimeUnit.SECONDS) }
        } finally {
            child.ifPresent { val _ = it.destroyForcibly() }
        }
    }

    @Test
    fun `a command that can't be started is said, with a shell's exit`() {
        assertEquals(127, launch(emptyMap(), tmp.resolve("no-such-program").toString()))
        assertEquals(true, said.single().contains("could not be started"), said.toString())
    }

    @Test
    fun `side-by-side launch reads real splice toml and strips side-by-side env vars from child`() {
        val customPort = PORT + 100
        val home = Files.createDirectories(tmp.resolve("home"))
        val spliceConfig = Files.createDirectories(home.resolve(".config/splice")).resolve("splice.toml")
        Files.writeString(spliceConfig, "[daemon]\ncontrol_port = $customPort\n")
        val sideBySideDir = Files.createDirectories(tmp.resolve("config/claude-splice")).toString()
        val vars = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to sideBySideDir,
            "CHROME_DESKTOP" to "ai.torad.claude-splice.desktop",
            "CLAUDE_SPLICE_DESKTOP" to "1",
            "CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS" to "1",
            GATEWAY to "http://127.0.0.1:$customPort/door",
            "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
        )
        val inherited = mapOf(
            "XDG_CONFIG_HOME" to sideBySideDir,
            "CHROME_DESKTOP" to "ai.torad.claude-splice.desktop",
            "CLAUDE_SPLICE_DESKTOP" to "1",
            "CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS" to "1",
            "KEEP_VAR" to "kept",
        )
        val script = "printf '%s|%s|%s|%s|%s|%s' " +
            "\"\${ANTHROPIC_AUTH_TOKEN-UNSET}\" \"\${XDG_CONFIG_HOME-UNSET}\" \"\${CHROME_DESKTOP-UNSET}\" " +
            "\"\${CLAUDE_SPLICE_DESKTOP-UNSET}\" \"\${CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS-UNSET}\" " +
            "\"\${KEEP_VAR-UNSET}\" > \"\$1\""
        val exit = runBlocking {
            DesktopLaunch(EnvReader { vars[it] }, TerminalOutput { said += it }, inherited)
                .run(listOf(STATE_DIR_FLAG, tmp.resolve("state").toString(), "sh", "-c", script, "sh", out.toString()))
        }
        assertEquals(0, exit)
        assertEquals("${key()}|UNSET|UNSET|UNSET|UNSET|kept", Files.readString(out))
    }

    @Test
    fun `normal launch keeps inherited XDG and desktop environment variables`() {
        val inherited = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "CHROME_DESKTOP" to "claude.desktop",
            "CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS" to "1",
        )
        val script = "printf '%s|%s|%s' " +
            "\"\${XDG_CONFIG_HOME-UNSET}\" \"\${CHROME_DESKTOP-UNSET}\" " +
            "\"\${CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS-UNSET}\" > \"\$1\""
        val env = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "HOME" to tmp.resolve("home").toString(),
            "SPLICE_CONTROL_PORT" to PORT.toString(),
            GATEWAY to door,
        )
        val exit = runBlocking {
            DesktopLaunch(EnvReader { env[it] }, TerminalOutput { said += it }, inherited)
                .run(listOf(STATE_DIR_FLAG, tmp.resolve("state").toString(), "sh", "-c", script, "sh", out.toString()))
        }
        assertEquals(0, exit)
        assertEquals("${tmp.resolve("config")}|claude.desktop|1", Files.readString(out))
    }

    @Test
    fun `door launch defaults prompt cache TTL to 1h, preserves caller override, and leaves non-door alone`() {
        val baseEnv = mapOf(
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
            "HOME" to tmp.resolve("home").toString(),
            "SPLICE_CONTROL_PORT" to PORT.toString(),
            GATEWAY to door,
        )
        val defaulted = runBlocking {
            DesktopLaunch(
                EnvReader { baseEnv[it] },
                TerminalOutput { said += it },
                mapOf("CLAUDE_CODE_PROMPT_CACHE_TTL" to ""),
            ).run(listOf(STATE_DIR_FLAG, tmp.resolve("state").toString(), *printing("CLAUDE_CODE_PROMPT_CACHE_TTL")))
        }
        assertEquals(0, defaulted)
        assertEquals("1h", Files.readString(out))

        val preserved = runBlocking {
            DesktopLaunch(
                EnvReader { baseEnv[it] },
                TerminalOutput { said += it },
                mapOf("CLAUDE_CODE_PROMPT_CACHE_TTL" to "5m"),
            ).run(listOf(STATE_DIR_FLAG, tmp.resolve("state").toString(), *printing("CLAUDE_CODE_PROMPT_CACHE_TTL")))
        }
        assertEquals(0, preserved)
        assertEquals("5m", Files.readString(out))

        val foreign = mapOf(GATEWAY to "https://provider.invalid/v1")
        assertEquals(0, launch(foreign, *printing("CLAUDE_CODE_PROMPT_CACHE_TTL")))
        assertEquals(System.getenv("CLAUDE_CODE_PROMPT_CACHE_TTL").orEmpty(), Files.readString(out))
    }
}

private const val PORT = 47_913
private const val MANTLE = "ANTHROPIC_BEDROCK_MANTLE_BASE_URL"
private const val GATEWAY = "ANTHROPIC_BASE_URL"
