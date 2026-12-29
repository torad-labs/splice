package splice.setup.beside

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.desktop.setup.DesktopPrograms
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList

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
            assertEquals(prefix + if (url in doorUrls) f.doorWords else f.words, f.args())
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

    // desktop-remote-door: the launcher restores the key for this machine's relay to another machine's door, and for
    // nothing that names that door itself; the door's own windows and peers are that machine's, so none are added.
    @Test
    fun `the relay to another machine's door alone receives the key, without this door's settings`() =
        UserHome.within(home) {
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
            val managed = mapOf("CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1")
            f.run(managed + ("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/remote-door"))
            assertEquals("fixture", f.env("ANTHROPIC_AUTH_TOKEN"))
            assertEquals("1h", f.env("CLAUDE_CODE_PROMPT_CACHE_TTL"))
            assertEquals(prefix + f.words, f.args())
            for (elsewhere in listOf("http://devbox.lan:3097/door", "http://127.0.0.1:4568/remote-door")) {
                f.run(managed + ("ANTHROPIC_BASE_URL" to elsewhere))
                assertEquals("", f.env("ANTHROPIC_AUTH_TOKEN"), elsewhere)
                assertEquals(prefix + f.words, f.args(), elsewhere)
            }
        }

    @Test
    fun `native child receives switch targets and keeps smaller caps through the required companion`() =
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
            Files.writeString(
                home.resolve(".claude/settings.local.json"),
                """{"modelSettings":{"ink":{"autoCompactWindow":180000}}}""",
            )
            checkLaunch(180000)
        }

    @Test
    fun `door launch falls back cleanly when perl or JSON PP is unavailable`() = UserHome.within(home) {
        val f = DesktopFileRig(home, "ink")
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
            ) + f.doorWords,
            f.args(),
        )
        Files.delete(f.pipe)
        f.run(door)
        assertEquals(f.doorWords.drop(1), f.args())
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
    fun `without seatd the gateway still passes its key and arguments directly to Claude`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home, "claude-opus-5-5")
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
            assertEquals("fixture", f.env("ANTHROPIC_AUTH_TOKEN"))
            assertEquals(f.doorWords.drop(1), f.args())
            assertEquals("", f.env("SPLICE_FOREGROUND_OWNER"))
        }

    @Test
    fun `a laid launcher never falls through to Claude for Gemini Code but keeps the project host`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(5678)
            val base = mapOf("ANTHROPIC_BASE_URL" to "http://localhost:5678/door")
            val host = base + ("CLAUDE_CODE_ENTRYPOINT" to "local-agent")
            f.run(host)
            assertEquals(f.doorWords.drop(1), f.args())
            Files.delete(home.resolve("argv"))
            Files.delete(f.pipe)
            for (selection in listOf(f.words.drop(1), listOf("--model=claude-antigravity--test"), emptyList())) {
                val process = ProcessBuilder(listOf(f.launch.toString(), f.words.first()) + selection)
                    .directory(home.toFile()).redirectErrorStream(true).apply {
                        environment().clear()
                        environment().putAll(base + ("CLAUDE_CODE_ENTRYPOINT" to "claude-desktop-3p"))
                        if (selection.isEmpty()) environment()["ANTHROPIC_MODEL"] = "claude-antigravity--test"
                    }.start()
                val diagnostic = process.inputStream.bufferedReader().readText()
                assertEquals(1, process.waitFor(), diagnostic)
                assertTrue("seatd-pipe" in diagnostic && "splice doctor" in diagnostic, diagnostic)
                assertFalse(Files.exists(home.resolve("argv")), "must not launch Claude on the ACP door")
            }
            f.run(host)
            assertEquals(f.doorWords.drop(1), f.args())
        }

    @Test
    fun `seatd receives an environment-only Gemini selection on argv but never over an explicit choice`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(5678)
            val inherited = "claude-antigravity--neon"
            val env = mapOf("ANTHROPIC_MODEL" to inherited)
            f.run(env)
            assertEquals(f.words, f.args().takeLast(f.words.size))
            assertFalse("--model=$inherited" in f.args())

            val command = listOf(f.launch.toString(), f.words.first(), "--", "a prompt")
            val child = ProcessBuilder(command).directory(home.toFile()).apply {
                environment().clear()
                environment().putAll(env)
            }.start()
            assertEquals(0, child.waitFor())
            assertEquals(listOf(f.words.first(), "--model=$inherited", "--", "a prompt"), f.args().takeLast(4))
        }

    @Test
    fun `a moved companion is rediscovered before reading the key and still receives the Desktop map`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.putIn(5678)
            val moved = Files.move(f.pipe, home.resolve("moved pipe"))
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val resolver = Files.writeString(
                bin.resolve("splice"),
                "#!/bin/sh\n[ \"\$*\" = 'desktop code-pipe' ] && [ -z \"\$ANTHROPIC_AUTH_TOKEN\" ] || exit 12\n" +
                    "printf '%s\\n' '$moved'\n",
            )
            assertTrue(resolver.toFile().setExecutable(true))
            f.run(
                mapOf(
                    "ANTHROPIC_BASE_URL" to "http://localhost:5678/door",
                    "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
                ),
            )
            assertEquals(
                listOf("--program", "desktop", "--harness-map", "${f.state}/desktop-harnesses.json"),
                f.args().take(4),
            )
            assertEquals(f.doorWords, f.args().takeLast(f.doorWords.size))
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

    // Dec 21, 2026: every Code session of Desktop's started its own copy of each MCP server, because its launcher never
    // asked for the hub's addresses.
    @Test
    fun `a door session is given the hub's servers, and one off the door or with its own servers alone is not`() =
        UserHome.within(home) {
            val asked = CopyOnWriteArrayList<Map<String, String>>()
            val hub = "--mcp-config=${home.resolve("the hub's launch.json")}"
            val door = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            door.createContext("/hooks/desktop-mcp") { ex ->
                val form = ex.requestBody.readBytes().decodeToString().split('&').associate { field ->
                    val (name, value) = field.split('=', limit = 2)
                    name to URLDecoder.decode(value, Charsets.UTF_8)
                }
                asked += form + ("key" to ex.requestHeaders.getFirst("Authorization").orEmpty())
                val said = "$hub\n--plugin-dir-no-mcp=/plugins/one two\n".toByteArray()
                ex.sendResponseHeaders(200, said.size.toLong())
                ex.responseBody.use { it.write(said) }
            }
            door.start()
            try {
                val port = door.address.port
                val f = DesktopFileRig(home)
                f.putIn(port)
                val onDoor = mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:$port/door", "CLAUDE_CONFIG_DIR" to "/own")
                f.run(onDoor)
                val words = f.args().dropWhile { it != f.words.first() }
                assertEquals(setOf(hub, "--plugin-dir-no-mcp=/plugins/one two"), words.subList(2, 4).toSet())
                assertEquals(f.scriptFlags + f.words.drop(1), words.drop(4), "Desktop's own words follow as they were")
                val form = asked.single()
                assertEquals(f.words.first(), form["claude"])
                assertEquals(home.toRealPath().toString(), form["cwd"])
                assertEquals("/own", form["config"])
                assertTrue(form.getValue("launch").toLong() > 0)
                assertTrue(form.getValue("key").startsWith("Bearer "))

                f.run(onDoor, extraWords = listOf("--strict-mcp-config"))
                assertFalse(hub in f.args(), "the session asked for its own servers alone")
                f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
                assertFalse(hub in f.args(), "off the door")
                assertEquals(1, asked.size)
            } finally {
                door.stop(0)
            }
            // The daemon gone: the session starts on its own servers, and at once.
            val f = DesktopFileRig(home)
            f.run(mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:${door.address.port}/door"))
            assertEquals(f.doorWords, f.args().dropWhile { it != f.words.first() })
        }

    @Test
    fun `only a session's own options keep the hub's servers from it, and a prompt after them does not`() =
        UserHome.within(home) {
            val hub = "--mcp-config=${home.resolve("hub.json")}"
            val door = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            door.createContext("/hooks/desktop-mcp") { ex ->
                val said = "$hub\n".toByteArray()
                ex.sendResponseHeaders(200, said.size.toLong())
                ex.responseBody.use { it.write(said) }
            }
            door.start()
            try {
                val f = DesktopFileRig(home)
                f.putIn(door.address.port)
                val onDoor = mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:${door.address.port}/door")
                val hosted = listOf(
                    listOf("--", "--bare"),
                    listOf("--", "--setting-sources=project"),
                    listOf("--setting-sources", "user,project"),
                    listOf("--setting-sources=project, user"),
                )
                val alone = listOf(
                    listOf("--bare", "--", "a prompt"),
                    listOf("--setting-sources", "project"),
                    listOf("--setting-sources=project,local"),
                    listOf("--setting-sources", ""),
                )
                for (words in hosted + alone) {
                    f.run(onDoor, extraWords = words)
                    assertEquals(words in hosted, hub in f.args(), "$words")
                }
            } finally {
                door.stop(0)
            }
        }

    @Test
    fun `a prompt that names splice-peers does not cost the session its peer server`() = UserHome.within(home) {
        val f = DesktopFileRig(home)
        f.putIn(4567)
        val door = mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door")
        val own = f.doorWords[1]
        val prompt = """explain "splice-peers""""
        val config = """{"mcpServers":{"splice-peers":{"command":"existing"}}}"""
        val unrelated = listOf(
            listOf("-p", prompt),
            listOf("--", "--mcp-config=$config"),
            listOf("--mcp-config=/one.json", prompt),
            listOf("--mcp-config", "/one.json", "-p", prompt),
        )
        val configured = listOf(
            listOf("--mcp-config", config),
            listOf("--mcp-config", "/one.json", config),
            listOf("--mcp-config=$config", "-p", prompt),
        )
        for (words in unrelated + configured) {
            f.run(door, extraWords = words)
            assertEquals(words in unrelated, own in f.args(), "$words")
        }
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
    fun `a seat group in splice toml reaches every seatd-pipe exec, with and without the companion`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            f.configure("[desktop]\nseat_group = \"crew-7\"\n")
            f.putIn(4567)
            val prefix = listOf(
                "--program",
                "desktop",
                "--group",
                "crew-7",
                "--harness-map",
                "${f.state}/desktop-harnesses.json",
                "--extra-settings",
                "${f.state}/desktop-hooks.json",
            )
            // Not on the door: the launcher execs seatd-pipe itself.
            f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
            assertEquals(prefix + f.words, f.args())
            // On the door with Code-tab windows: the companion execs seatd-pipe with the launcher's prefix.
            val caps = """{"modelSettings":{"ink":{"autoCompactWindow":409600}}}"""
            Files.writeString(f.state.resolve("desktop-code-windows.json"), caps)
            f.run(mapOf("ANTHROPIC_BASE_URL" to "http://localhost:4567/door"))
            assertEquals(prefix + f.doorWords.first() + "--settings", f.args().take(prefix.size + 2))

            // Taken out of splice.toml, the next lay passes no group.
            f.configure("[desktop]\n")
            f.putIn(4567)
            f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
            assertEquals(prefix - setOf("--group", "crew-7") + f.words, f.args())
        }

    @Test
    fun `every door session loads the script mod unless splice toml switches client scripts off`() =
        UserHome.within(home) {
            val f = DesktopFileRig(home)
            val door = mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/door")
            val mod = f.state.resolve("splice-scripts")
            f.configure("[daemon]\nclient_scripts = false\n")
            f.putIn(4567)
            f.run(door)
            assertEquals(f.doorWords - f.scriptFlags.toSet(), f.args().takeLast(f.doorWords.size - f.scriptFlags.size))
            assertFalse(Files.exists(mod))

            f.configure("[desktop]\n")
            f.putIn(4567)
            f.run(door)
            assertEquals(f.doorWords, f.args().takeLast(f.doorWords.size))
            val module = mod.resolve("hooks/register.ts")
            val written = Files.readString(module)
            assertTrue("'http://127.0.0.1:4567/hooks/scripts'" in written, written.take(900))
            assertFalse('@' + "steps@" in written || '@' + "auth_file@" in written)
            assertFalse("Bearer" in written, "the key itself stays in its own file")

            // A session that runs has this file open: laying it again the same must not reload the mod under it.
            val stamp = FileTime.fromMillis(1_000)
            Files.setLastModifiedTime(module, stamp)
            f.putIn(4567)
            assertEquals(stamp, Files.getLastModifiedTime(module))

            f.run(mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:4567/remote-door"))
            assertFalse(f.args().any { it in f.scriptFlags }, "another machine's door runs its own scripts")
            f.run(mapOf("ANTHROPIC_BASE_URL" to "https://provider.invalid"))
            assertFalse(f.args().any { it in f.scriptFlags })

            assertTrue(DesktopPrograms(f.state).remove())
            assertTrue(Files.exists(module), "terminal sessions load the mod too, so Desktop going off leaves it")
        }
}
