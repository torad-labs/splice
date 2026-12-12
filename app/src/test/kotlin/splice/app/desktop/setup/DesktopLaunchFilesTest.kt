package splice.app.desktop.setup

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.cli.peer.PeerMcpLaunch
import splice.app.desktop.record.DesktopRecords
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DesktopLaunchFilesTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `managed local doors alone receive the rotated key in the selected variable`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putIn(4567)
        val prefix = listOf(
            "--program",
            "desktop",
            "--harness-map",
            "${f.state}/desktop-harnesses.json",
            "--extra-settings",
            "${f.state}/desktop-hooks.json",
        )
        val doorUrls = setOf(
            "http://localhost:4567/door",
            "http://[::1]:4567/desktop/",
            "http://127.0.0.1:4567/door/",
            "http://127.0.0.1:4567/door",
        )
        fun checkDoor(url: String, managed: String = "1", selector: String = "", token: String = "", api: String = "") {
            val vars = mapOf(
                "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to managed,
                "ANTHROPIC_BASE_URL" to url,
                "CLAUDE_CODE_HOST_AUTH_ENV_VAR" to selector,
            )
            f.run(vars)
            assertEquals(prefix + if (url in doorUrls) f.wordsWithPeer else f.words, f.args())
            assertEquals(token, f.env("ANTHROPIC_AUTH_TOKEN"))
            assertEquals(api, f.env("ANTHROPIC_API_KEY"))
        }
        checkDoor("http://localhost:4567/door", token = "fixture")
        checkDoor("http://[::1]:4567/desktop/", selector = "ANTHROPIC_API_KEY", api = "fixture")
        checkDoor("http://127.0.0.1:4567/door/", selector = "OTHER", token = "fixture")
        checkDoor("http://127.0.0.1:4567/door", managed = "0")
        checkDoor("http://127.0.0.1:4568/door")
        checkDoor("http://localhost:4567/door/more")
        checkDoor("http://localhost:4567@foreign.invalid/door")
        f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid", "ANTHROPIC_API_KEY" to "provider-owned"))
        assertEquals("provider-owned", f.env("ANTHROPIC_API_KEY"))
        val mantle = mapOf(
            "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
            "ANTHROPIC_BEDROCK_MANTLE_BASE_URL" to "http://localhost:4567/desktop",
        )
        f.run(mantle + ("AWS_BEARER_TOKEN_BEDROCK" to "original"))
        assertEquals("original", f.env("AWS_BEARER_TOKEN_BEDROCK"))
        Files.writeString(f.state.resolve("desktop-key"), "rotated\n")
        f.run(mantle)
        assertEquals("rotated", f.env("AWS_BEARER_TOKEN_BEDROCK"))
        assertFalse(Files.readString(f.launch).contains("rotated"))
    }

    @Test
    fun `native child receives switch targets and keeps smaller caps with or without the companion`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(4567)
            val caps = """{"modelSettings":{"ink":{"autoCompactWindow":409600},"wide":{"autoCompactWindow":900000}}}"""
            Files.writeString(f.state.resolve("desktop-code-windows.json"), caps)
            Files.createDirectories(home.resolve(".claude"))
            Files.writeString(home.resolve(".claude/settings.json"), """{"autoCompactWindow":500000}""")
            val door = mapOf("ANTHROPIC_BASE_URL" to "http://localhost:4567/door")
            val inline = """{"theme":"dark","modelSettings":{"ink":{"maxEffortLevel":"max"},"other":{"x":1}}}"""
            fun checkLaunch(cap: Int) {
                f.run(door, extraWords = listOf("--settings=$inline"))
                val value = f.args().single { it.startsWith("--settings=") }.substringAfter('=')
                val want = """{"theme":"dark","modelSettings":{"ink":{"maxEffortLevel":"max","autoCompactWindow":$cap},
                    "wide":{"autoCompactWindow":500000},"other":{"x":1}}}"""
                assertEquals(Json.parseToJsonElement(want), Json.parseToJsonElement(value))
            }
            checkLaunch(409600)
            Files.delete(f.pipe)
            Files.writeString(
                home.resolve(".claude/settings.local.json"),
                """{"modelSettings":{"ink":{"autoCompactWindow":180000}}}""",
            )
            checkLaunch(180000)
        }

    @Test
    fun `door launch falls back cleanly when perl or JSON PP is unavailable`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putIn(4567)
        val caps = """{"modelSettings":{"ink":{"autoCompactWindow":409600}}}"""
        Files.writeString(f.state.resolve("desktop-code-windows.json"), caps)
        val noJsonBin = Files.createDirectories(home.resolve("no-json-bin"))
        val fakePerl = noJsonBin.resolve("perl")
        Files.writeString(fakePerl, "#!/bin/sh\nexit 2\n")
        check(fakePerl.toFile().setExecutable(true))
        val door = mapOf("ANTHROPIC_BASE_URL" to "http://localhost:4567/door", "PATH" to "$noJsonBin:/usr/bin:/bin")
        f.run(door)
        assertEquals(
            listOf(
                "--program",
                "desktop",
                "--harness-map",
                "${f.state}/desktop-harnesses.json",
                "--extra-settings",
                "${f.state}/desktop-hooks.json",
            ) + f.wordsWithPeer,
            f.args(),
        )
        Files.delete(f.pipe)
        f.run(door)
        assertEquals(f.wordsWithPeer.drop(1), f.args())
    }

    @Test
    fun `companion launches receive distinct foreground owners`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putIn(4567)
        val owners = List(2) {
            f.run(emptyMap())
            java.util.UUID.fromString(f.env("SPLICE_FOREGROUND_OWNER"))
        }
        assertEquals(2, owners.toSet().size)
    }

    @Test
    fun `daemon restart upgrades the shared launcher for a side-by-side-only installation`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putInBeside(4567)
        f.run(emptyMap())
        assertEquals("--program", f.args().first())
    }

    @Test
    fun `removing the companion runs Desktop's original program model and credential without its profile overrides`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(5678)
            Files.delete(f.pipe)
            val profile = mapOf(
                "CLAUDE_SPLICE_DESKTOP" to "1",
                "CHROME_DESKTOP" to "desktop",
                "XDG_CONFIG_HOME" to "profile",
                "CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS" to "1",
            )
            val door = mapOf(
                "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
                "ANTHROPIC_BASE_URL" to "http://localhost:5678/door",
                "CLAUDE_CONFIG_DIR" to "sessions",
            )
            f.run(profile + door)
            assertEquals(f.wordsWithPeer.drop(1), f.args())
            assertEquals("fixture", f.env("ANTHROPIC_AUTH_TOKEN"))
            assertEquals("sessions", f.env("CLAUDE_CONFIG_DIR"))
            for (name in profile.keys) assertEquals("", f.env(name))
            assertEquals("1h", f.env("CLAUDE_CODE_PROMPT_CACHE_TTL"))
        }

    @Test
    fun `door launches inject splice-peers mcp-config once and omit it off the door`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putIn(4567)
        val door = mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door")
        f.run(door)
        assertEquals(1, f.args().count { it.startsWith("--mcp-config=") && "\"splice-peers\"" in it })

        val existing = """--mcp-config={"mcpServers":{"splice-peers":{"command":"existing"}}}"""
        f.run(door, extraWords = listOf(existing))
        assertEquals(1, f.args().count { "\"splice-peers\"" in it })
        assertTrue(existing in f.args())

        f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
        assertEquals(0, f.args().count { "\"splice-peers\"" in it })
    }

    @Test
    fun `desktop launcher defaults prompt cache TTL to 1h on the door only and preserves caller overrides`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(4567)
            f.run(mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door"))
            assertEquals("1h", f.env("CLAUDE_CODE_PROMPT_CACHE_TTL"))

            f.run(
                mapOf(
                    "ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door",
                    "CLAUDE_CODE_PROMPT_CACHE_TTL" to "5m",
                ),
            )
            assertEquals("5m", f.env("CLAUDE_CODE_PROMPT_CACHE_TTL"))

            f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
            assertEquals("", f.env("CLAUDE_CODE_PROMPT_CACHE_TTL"))
        }

    @Test
    fun `door launches run in the Claude Code folder splice toml names, through every rewrite of the launcher`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            val organization = home.resolve("organization claude").toString()
            val door = mapOf(
                "ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door",
                "CLAUDE_CONFIG_DIR" to organization,
            )
            f.putIn(4567)
            f.run(door)
            assertEquals(organization, f.env("CLAUDE_CONFIG_DIR"), "no setting: the launch keeps its folder")

            f.configure("[desktop]\ncode_config_dir = \"~/door's claude\"\n")
            val own = home.resolve("door's claude").toString()
            f.putIn(4567)
            f.run(door)
            assertEquals(own, f.env("CLAUDE_CONFIG_DIR"))

            // The launcher is rewritten whole each time it is laid: the folder is in the next one too.
            f.putIn(4567)
            f.run(door)
            assertEquals(own, f.env("CLAUDE_CONFIG_DIR"))

            // A launch that is not on the door keeps the folder it was started with.
            f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid", "CLAUDE_CONFIG_DIR" to organization))
            assertEquals(organization, f.env("CLAUDE_CONFIG_DIR"))
        }

    @Test
    fun `desktop launch upgrades pinned Claude Code 2 1 345 to newest installed patch in 346 through 375`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(4567)
            val dataHome = home.resolve("xdg-data")
            val versions = dataHome.resolve("claude/versions")
            Files.createDirectories(versions)
            val v346 = makeExecutable(versions.resolve("2.1.346"))
            val v348 = makeExecutable(versions.resolve("2.1.348"))
            Files.writeString(versions.resolve("2.1.349"), "#!/bin/sh\n") // non-executable, must be skipped
            makeExecutable(versions.resolve("2.1.376")) // beyond Desktop's +30 patch window
            makeExecutable(versions.resolve("2.1.350-rc.1")) // pre-release, must be skipped
            val pinnedLinux = home.resolve("Claude-3p/claude-code/2.1.345/6a14abf06806/claude")
            val pinnedMac = home.resolve(
                "Claude-3p/claude-code/2.1.345/6a14abf06806/claude.app/Contents/MacOS/claude",
            )
            val pinnedNewer = home.resolve("Claude-3p/claude-code/2.1.346/abc123/claude")
            val door = mapOf(
                "ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door",
                "XDG_DATA_HOME" to dataHome.toString(),
            )

            // Linux 2.1.345 pin picks 2.1.348 (highest valid executable in 346..375) and preserves remaining args.
            f.runProgram(pinnedLinux, door, listOf("--model", "claude-oai--6.3-astra"))
            assertEquals(v348.toString(), f.launchedProgram())
            assertTrue(f.args().containsAll(listOf("--model", "claude-oai--6.3-astra")))

            // macOS .app bundle 2.1.345 pin also upgrades to 2.1.348.
            f.runProgram(pinnedMac, door, listOf("--permission-mode", "bypassPermissions"))
            assertEquals(v348.toString(), f.launchedProgram())

            // Removing 2.1.348 falls back to 2.1.346; removing 2.1.346 fails open to the original 2.1.345 path.
            Files.delete(v348)
            f.runProgram(pinnedLinux, door, emptyList())
            assertEquals(v346.toString(), f.launchedProgram())
            Files.delete(v346)
            f.runProgram(pinnedLinux, door, emptyList())
            assertEquals(pinnedLinux.toString(), f.launchedProgram())

            // Once Desktop itself pins 2.1.346+, the launcher does not rewrite the binary path.
            makeExecutable(versions.resolve("2.1.350"))
            f.runProgram(pinnedNewer, door, emptyList())
            assertEquals(pinnedNewer.toString(), f.launchedProgram())
        }

    private fun makeExecutable(path: Path): Path {
        Files.writeString(path, "#!/bin/sh\nexit 0\n")
        check(path.toFile().setExecutable(true))
        return path
    }
}

internal class DesktopFileRig(private val home: Path) {
    val state = home.resolve("state's files")
    val pipe = home.resolve("scratch share/seatd/fixture/seatd-pipe")
    val launch = state.resolve("desktop-launch")
    private val claude = home.resolve("Claude Code")
    val words = listOf(claude.toString(), "--model", "claude-antigravity--test", "a b", "")
    private val vars = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to home.resolve("config").toString(),
        "SPLICE_STATE_DIR" to state.toString(),
    )
    private val env = EnvReader { vars[it] }
    val wordsWithPeer: List<String> =
        listOf(claude.toString(), "--mcp-config=${PeerMcpLaunch(env).inlineConfig()}") + words.drop(1)

    /** splice.toml as this home's splice reads it. */
    fun configure(toml: String) {
        val file = home.resolve("config/splice/splice.toml")
        Files.createDirectories(file.parent)
        Files.writeString(file, toml)
    }

    private fun standIns() {
        for (program in listOf(pipe, claude)) {
            Files.createDirectories(program.parent)
            Files.writeString(program, "#!/bin/sh\nprintf '%s\\n' \"\$@\" > argv\nenv > environment\n")
            check(program.toFile().setExecutable(true))
        }
    }

    fun putInBeside(port: Int) {
        standIns()
        val door = "http://127.0.0.1:$port/door"
        SideBySideDesktop(env = env, out = {}, err = {}).prepareProfile(door)
        Files.writeString(launch, "#!/bin/sh\nexec \"\$@\"\n")
        val records = DesktopRecords(state.resolve("desktop.json")) {}
        val app = DesktopAppMode(records, DesktopAppLibrary(DesktopAppConfig(env)), DesktopPrograms(state, env, pipe))
        app.refreshed(door)
    }

    fun putIn(port: Int) {
        standIns()
        val records = DesktopRecords(state.resolve("desktop.json")) {}
        DesktopManagedPolicy.within(home.resolve("managed-settings.json")) {
            DesktopAppMode(records, DesktopAppLibrary(DesktopAppConfig(env)), DesktopPrograms(state, env, pipe))
                .putIn("http://127.0.0.1:$port/door")
        }
        Files.writeString(state.resolve("desktop-key"), "fixture\n")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(launch)))
        assertFalse(Files.readString(launch).contains("desktop launch"))
    }

    fun run(extra: Map<String, String>, extraWords: List<String> = emptyList()) {
        runCommand(words + extraWords, extra)
    }

    fun runProgram(program: Path, extra: Map<String, String>, programArgs: List<String>) {
        runCommand(listOf(program.toString()) + programArgs, extra)
    }

    private fun runCommand(command: List<String>, extra: Map<String, String>) {
        val process = ProcessBuilder(listOf(launch.toString()) + command).directory(home.toFile())
            .redirectErrorStream(true).apply {
                environment().clear()
                environment().putAll(vars + ("PATH" to "/usr/bin:/bin") + extra)
            }.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(output.isEmpty(), "launcher emitted output")
        assertEquals(0, process.waitFor())
    }

    fun args(): List<String> = Files.readAllLines(home.resolve("argv"))

    /** The program path passed to seatd-pipe after `--extra-settings <file>`. */
    fun launchedProgram(): String {
        val all = args()
        val idx = all.indexOf("--extra-settings")
        check(idx >= 0 && idx + 2 < all.size) { "unexpected pipe argv: $all" }
        return all[idx + 2]
    }
    fun env(name: String): String = Files.readAllLines(home.resolve("environment"))
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=').orEmpty()
}
