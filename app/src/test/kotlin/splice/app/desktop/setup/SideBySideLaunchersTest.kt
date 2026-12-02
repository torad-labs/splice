package splice.app.desktop.setup

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.cli.desktop.DaemonUp
import splice.app.desktop.DesktopCaller
import splice.app.desktop.record.DesktopKey
import splice.app.desktop.record.DesktopRecords
import splice.client.desktop.DesktopAppConfig
import splice.core.config.MgmtKey
import splice.core.config.StatePaths
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SideBySideLaunchersTest {
    @Test
    fun `Linux installs desktop entry in XDG applications dir and keeps custom files`(
        @TempDir home: Path,
    ) {
        val env = EnvReader { null }
        UserHome.within(home) {
            val launchers = SideBySideLaunchers(env, osName = "Linux")
            val installed = launchers.installDesktopApp()
            assertTrue(installed is AppLauncherInstall.Installed, installed.toString())
            val path = launchers.desktopLauncherPath()
            assertTrue(path.toString().endsWith("/.local/share/applications/ai.torad.claude-splice.desktop"))
            val text = Files.readString(path)
            assertTrue(text.contains("Name=Claude (Splice)"), text)
            assertTrue(text.contains("launch claude-desktop %U"), text)

            assertTrue(launchers.removeIfManaged())
            assertFalse(Files.exists(path))

            // User-authored file without splice marker is never overwritten or removed
            Files.createDirectories(path.parent)
            Files.writeString(path, "[Desktop Entry]\nName=Custom\n")
            val skipped = launchers.installDesktopApp()
            assertTrue(skipped is AppLauncherInstall.Skipped, skipped.toString())
            assertFalse(launchers.removeIfManaged())
            assertTrue(Files.exists(path))
        }
    }

    @Test
    fun `macOS installs Claude (Splice) app bundle in user Applications folder and cleans it up`(@TempDir home: Path) {
        val env = EnvReader { null }
        UserHome.within(home) {
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X")
            val installed = launchers.installDesktopApp()
            assertTrue(installed is AppLauncherInstall.Installed, installed.toString())
            val app = launchers.desktopLauncherPath()
            assertTrue(app.toString().endsWith("/Applications/Claude (Splice).app"))
            assertTrue(Files.isRegularFile(app.resolve("Contents/Info.plist")))
            val exec = app.resolve("Contents/MacOS/claude-splice")
            assertTrue(Files.isRegularFile(exec))
            assertTrue(Files.readString(exec).contains("launch claude-desktop"))

            assertTrue(launchers.removeIfManaged())
            assertFalse(Files.exists(app))
        }
    }

    @Test
    fun `prepareProfile configures isolated claude-splice folder, syncs 1P setup, and refreshes existing profiles`(
        @TempDir home: Path,
    ) {
        val env = EnvReader { null }
        UserHome.within(home) {
            val defaultClaudeDir = home.resolve(".config/Claude-3p/configLibrary")
            val onePDir = Files.createDirectories(home.resolve(".config/Claude"))
            Files.writeString(
                onePDir.resolve("claude_desktop_config.json"),
                """{"mcpServers":{"desktop-mcp":{"command":"npx","args":["-y","demo"]}}}""",
            )
            Files.writeString(
                home.resolve(".claude.json"),
                """{"mcpServers":{"cli-stdio":{"type":"stdio","command":"uvx","args":["tool"]}}}""",
            )
            val extDir = Files.createDirectories(onePDir.resolve("Claude Extensions/demo.ext"))
            Files.writeString(extDir.resolve("manifest.json"), """{"name":"demo"}""")

            val desktop = SideBySideDesktop(
                env = env,
                out = TerminalOutput {},
                err = TerminalOutput {},
                osName = "Linux",
            )
            val door = "http://127.0.0.1:3096/door"
            val profile = desktop.prepareProfile(door)
            assertEquals(home.resolve(".config/claude-splice"), profile)
            assertFalse(Files.exists(defaultClaudeDir), "default Claude Desktop config must stay untouched")
            val isolatedLib = profile.resolve("Claude-3p/configLibrary")
            assertTrue(Files.isRegularFile(isolatedLib.resolve("_meta.json")))
            val configFile = isolatedLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")
            val configText = Files.readString(configFile)
            assertTrue(configText.contains(door), configText)
            assertTrue(configText.contains("\"projectsEnabled\": true"), configText)
            val syncedCfg = Files.readString(profile.resolve("Claude-3p/claude_desktop_config.json"))
            assertTrue(syncedCfg.contains("desktop-mcp"), syncedCfg)
            assertFalse(syncedCfg.contains("cli-stdio"), syncedCfg)
            assertTrue(Files.isRegularFile(profile.resolve("Claude-3p/Claude Extensions/demo.ext/manifest.json")))

            // Simulate an older side-by-side config missing projectsEnabled while keeping user's custom effort.
            Files.writeString(
                configFile,
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door","defaultModelEffort":"low"}""",
            )
            desktop.prepareProfile(door)
            val refreshed = Files.readString(configFile)
            assertTrue(refreshed.contains("\"projectsEnabled\": true"), refreshed)
            assertTrue(refreshed.contains("\"defaultModelEffort\": \"low\""), refreshed)
        }
    }

    @Test
    fun `prepareProfile applies a configuration Desktop reads, also over the one 0_7_0 left that it never read`(
        @TempDir home: Path,
    ) {
        val env = EnvReader { null }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val library = Files.createDirectories(home.resolve(".config/claude-splice/Claude-3p/configLibrary"))
            // What `splice launch claude-desktop` 0.7.0 left: Desktop opened this profile on the claude.ai sign-in.
            Files.writeString(
                library.resolve("splice-side-by-side.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""",
            )
            Files.writeString(
                library.resolve("_meta.json"),
                """{"appliedId":"splice-side-by-side","entries":[{"id":"splice-side-by-side","name":"splice"}]}""",
            )

            SideBySideDesktop(env = env, out = TerminalOutput {}, err = TerminalOutput {}, osName = "Linux")
                .prepareProfile(door)

            val config = DesktopAppConfig(env = env, osName = "Linux", baseDir = library.parent.parent)
            val meta = DesktopLibraryFiles().read(config.meta)!!
            val applied = config.applied(meta)!!
            // Desktop opens an applied configuration only when its id is 36 characters of lowercase hex and dashes.
            assertTrue(Regex("[a-f0-9-]{36}").matches(applied), "Desktop must read the applied configuration: $meta")
            assertTrue(Files.readString(config.file(applied)).contains(door))
            assertFalse(Files.exists(library.resolve("splice-side-by-side.json")), "the unread one is taken out")
            assertFalse(meta.toString().contains("splice-side-by-side"), meta.toString())
        }
    }

    @Test
    fun `launch still starts Desktop with empty stderr when publish returns non-200`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val binDir = Files.createDirectories(tmp.resolve("bin"))
        val claudeBin = binDir.resolve("claude-desktop").also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(claudeBin.toFile().setExecutable(true))
        val publishHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/desktop/publish") { ex ->
            publishHits.incrementAndGet()
            val _ = ex.requestBody.readBytes()
            val body = """{"error":"busy"}""".toByteArray()
            ex.sendResponseHeaders(500, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val stateDir = tmp.resolve("state")
            val vars = mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
                "SPLICE_STATE_DIR" to stateDir.toString(),
                "SPLICE_CONTROL_PORT" to server.address.port.toString(),
                "PATH" to binDir.toString(),
            )
            val env = EnvReader { vars[it] }
            UserHome.within(home) {
                val _ = MgmtKey(StatePaths(baseOverride = stateDir, envReader = env)).get()
                val errLines = mutableListOf<String>()
                val launched = mutableListOf<List<String>>()
                val desktop = SideBySideDesktop(
                    env = env,
                    out = TerminalOutput {},
                    err = TerminalOutput { errLines += it },
                    daemon = DaemonUp { true },
                    osName = "Linux",
                    starter = DesktopProcessStarter { cmd, _ -> 0.also { launched += cmd } },
                )
                assertEquals(0, desktop.launch(emptyList()))
                assertEquals(1, publishHits.get())
                assertTrue(errLines.isEmpty(), errLines.toString())
                assertEquals(1, launched.size)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `launch enables desktop json before starting a cold daemon`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val binDir = Files.createDirectories(tmp.resolve("bin"))
        val claudeBin = binDir.resolve("claude-desktop").also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(claudeBin.toFile().setExecutable(true))
        val stateDir = tmp.resolve("state")
        val vars = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to stateDir.toString(),
            "PATH" to binDir.toString(),
        )
        val env = EnvReader { vars[it] }
        UserHome.within(home) {
            val onWhenDaemonStarted = AtomicBoolean(false)
            val keyExistsWhenDaemonStarted = AtomicBoolean(false)
            val desktop = SideBySideDesktop(
                env = env,
                out = TerminalOutput {},
                err = TerminalOutput {},
                daemon = DaemonUp {
                    val paths = StatePaths(baseOverride = stateDir, envReader = env)
                    onWhenDaemonStarted.set(DesktopRecords(paths.desktopFile, LogSink {}).get().on)
                    keyExistsWhenDaemonStarted.set(Files.isRegularFile(paths.desktopKeyFile))
                    true
                },
                osName = "Linux",
                starter = DesktopProcessStarter { _, _ -> 0 },
            )
            assertEquals(0, desktop.launch(emptyList()))
            assertTrue(onWhenDaemonStarted.get(), "desktop.json must have on=true before daemon starts")
            assertTrue(keyExistsWhenDaemonStarted.get(), "desktop-key must exist before daemon starts")
        }
    }

    @Test
    fun `DesktopCaller reloads external desktop json changes without restarting the daemon`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = tmp.resolve("state")
        val vars = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to stateDir.toString(),
        )
        val env = EnvReader { vars[it] }
        UserHome.within(home) {
            val paths = StatePaths(baseOverride = stateDir, envReader = env)
            val daemonRecords = DesktopRecords(paths.desktopFile, LogSink {})
            val caller = DesktopCaller(DesktopKey(paths.desktopKeyFile, LogSink {}), daemonRecords, LogSink {})
            assertTrue(caller.closed() != null, "door starts off before desktop.json exists")

            SideBySideDesktop(env = env, out = TerminalOutput {}, err = TerminalOutput {}, osName = "Linux")
                .prepareProfile("http://127.0.0.1:3096/door")
            assertEquals(null, caller.closed(), "external prepareProfile must open the door on a running daemon")

            // A subsequent in-daemon update must build on the reloaded record rather than clobbering on=true.
            val updated = daemonRecords.update { it.copy(defaultModel = "claude-codex--gpt-5.6-sol") }
            assertTrue(updated.on)
            assertEquals("claude-codex--gpt-5.6-sol", updated.defaultModel)

            // An external turn-off is also observed immediately.
            DesktopRecords(paths.desktopFile, LogSink {}).update { it.copy(on = false) }
            assertTrue(caller.closed() != null, "external on=false must close the door immediately")
        }
    }
}
