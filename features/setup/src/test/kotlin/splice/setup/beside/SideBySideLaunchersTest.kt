package splice.setup.beside

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.record.DesktopAppRecord
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopLibraryFiles
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.setup.SideBySideLaunchers
import splice.desktop.testing.DesktopFixtures
import splice.lifecycle.seatd.RuntimeFixture
import splice.setup.DaemonUp
import splice.setup.TestHost
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths
import java.io.IOException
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

            Files.writeString(path, "[Desktop Entry]\n# Managed by splice\nExec=/old/splice launch claude-desktop %U\n")
            assertEquals(path, launchers.refreshIfManaged())
            assertTrue(Files.readString(path).contains("Name=Claude (Splice)"))
            assertEquals(null, launchers.refreshIfManaged(), "second Linux refresh is a no-op once current")

            assertTrue(launchers.removeIfManaged())
            assertFalse(Files.exists(path))

            // User-authored file without splice marker is never overwritten or removed
            Files.createDirectories(path.parent)
            val custom = "[Desktop Entry]\n# Managed by splice-tools, not Splice\nName=Custom\n"
            Files.writeString(path, custom)
            val skipped = launchers.installDesktopApp()
            assertTrue(skipped is AppLauncherInstall.Skipped, skipped.toString())
            assertEquals(null, launchers.refreshIfManaged())
            assertFalse(launchers.removeIfManaged())
            assertEquals(custom, Files.readString(path))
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
            val execText = Files.readString(exec)
            assertTrue(execText.contains("launch claude-desktop"), execText)
            assertTrue(execText.contains("/opt/homebrew/opt/openjdk@21/bin"), execText)
            assertTrue(execText.contains("SPLICE_JAVA="), execText)

            // Simulate an older macOS launcher written without LaunchServices PATH/SPLICE_JAVA; refresh heals it.
            Files.writeString(
                exec,
                "#!/bin/sh\n# Managed by splice\nexec '/old/splice' launch claude-desktop \"\$@\"\n",
            )
            assertEquals(app, launchers.refreshIfManaged())
            assertTrue(Files.readString(exec).contains("/opt/homebrew/opt/openjdk@21/bin"))
            assertEquals(null, launchers.refreshIfManaged(), "second refresh is a no-op once current")

            assertTrue(launchers.removeIfManaged())
            assertFalse(Files.exists(app))
            assertEquals(null, launchers.refreshIfManaged(), "never creates a launcher that was not installed")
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
                daemon = TestHost.daemon,
            )
            val door = "http://127.0.0.1:3096/door"
            // A helper that can't be written leaves Desktop off: nothing is recorded on before it is set up.
            val paths = TopologyStatePaths(env).current()
            val blocked = Files.createDirectories(paths.stateDir.resolve("desktop-credential/held"))
            assertThrows<IOException> { desktop.prepareProfile(door) }
            assertFalse(DesktopRecords(paths.desktopFile) {}.get().on)
            Files.delete(blocked)
            Files.delete(blocked.parent)

            val profile = desktop.prepareProfile(door)
            assertTrue(DesktopRecords(paths.desktopFile) {}.get().on)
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
            assertTrue(syncedCfg.contains("cli-stdio"), syncedCfg)
            assertFalse(syncedCfg.contains("uvx"), "by name alone, never its command: $syncedCfg")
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

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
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

            SideBySideDesktop(
                env = env,
                out = TerminalOutput {
                },
                err = TerminalOutput {},
                osName = "Linux",
                daemon = TestHost.daemon,
            )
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

    /** Desktop counts as reopened only once a request carries the recorded revision, which it reads off its profile. */
    @Test
    fun `a profile laid again carries the revision a pending reopen waits for`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val state = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to "$home", "SPLICE_STATE_DIR" to "$state")[it] }
        UserHome.within(home) {
            val revision = "a-pending-revision"
            DesktopRecords(state.resolve("desktop.json"), LogSink {}).update { it.copy(configRevision = revision) }
            val desktop = SideBySideDesktop(env, TerminalOutput {}, TerminalOutput {}, TestHost.daemon, "Linux")
            val profile = desktop.prepareProfile("http://127.0.0.1:3096/door")
            val laid = Files.readString(profile.resolve("Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json"))
            assertTrue(revision in laid, laid)
        }
    }

    @Test
    fun `launch still starts Desktop with empty stderr when publish returns non-200`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        RuntimeFixture.install(home)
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
                DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                    assertEquals(0, desktop.launch(emptyList()))
                }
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
        Files.createSymbolicLink(binDir.resolve("seatd"), claudeBin)
        Files.createSymbolicLink(binDir.resolve("seatd-pipe"), claudeBin)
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
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                assertEquals(0, desktop.launch(emptyList()))
            }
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

            SideBySideDesktop(
                env = env,
                out = TerminalOutput {
                },
                err = TerminalOutput {},
                osName = "Linux",
                daemon = TestHost.daemon,
            )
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

    @Test
    fun `DesktopAppMode refreshed heals legacy macOS splice-side-by-side and putIn switches cleanly to APP mode`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val besideLib = Files.createDirectories(
                home.resolve("Library/Application Support/claude-splice/Claude-3p/configLibrary"),
            )
            Files.writeString(
                besideLib.resolve("splice-side-by-side.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""",
            )
            Files.writeString(
                besideLib.resolve("_meta.json"),
                """{"appliedId":"splice-side-by-side","entries":[{"id":"splice-side-by-side","name":"splice"}]}""",
            )
            val mainLib = Files.createDirectories(home.resolve("Library/Application Support/Claude-3p/configLibrary"))
            Files.writeString(
                mainLib.resolve("_meta.json"),
                """{"hybridPointer":{"bootstrapUrl":"https://old.example"},"entries":[]}""",
            )
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update { it.copy(on = true) }
            }
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                val app = DesktopAppMode(
                    records,
                    DesktopAppLibrary(DesktopAppConfig(env = env, osName = "Mac OS X")),
                    DesktopPrograms(stateDir, env),
                )
                assertEquals(DesktopMode.SIDE_BY_SIDE, app.mode())
                app.refreshed(door)
                assertFalse(Files.exists(besideLib.resolve("splice-side-by-side.json")))
                assertTrue(Files.isRegularFile(besideLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")))

                app.putIn(door)
                assertEquals(DesktopMode.APP, app.mode())
                val appId = requireNotNull(records.get().appId)
                assertFalse(Files.readString(mainLib.resolve("_meta.json")).contains("hybridPointer"))

                Files.writeString(
                    mainLib.resolve("_meta.json"),
                    """{"appliedId":"$appId","hybridPointer":{"bootstrapUrl":"https://stale.example"},""" +
                        """"entries":[{"id":"$appId","name":"splice"}]}""",
                )
                assertTrue(app.refreshed(door), "refreshed must strip stale hybridPointer on already-active APP mode")
                assertFalse(Files.readString(mainLib.resolve("_meta.json")).contains("hybridPointer"))
            }
        }
    }

    @Test
    fun `DesktopAppMode heals legacy splice-side-by-side appId and leaves unknown invalid ids untouched`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val mainLib = Files.createDirectories(home.resolve("Library/Application Support/Claude-3p/configLibrary"))
            Files.writeString(
                mainLib.resolve("splice-side-by-side.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""",
            )
            Files.writeString(
                mainLib.resolve("_meta.json"),
                """{"appliedId":"splice-side-by-side","entries":[{"id":"splice-side-by-side","name":"splice"}]}""",
            )
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update {
                    it.copy(on = true, appId = "splice-side-by-side", appLibrary = DesktopAppRecord(null, null, false))
                }
            }
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                val app = DesktopAppMode(
                    records,
                    DesktopAppLibrary(DesktopAppConfig(env = env, osName = "Mac OS X")),
                    DesktopPrograms(stateDir, env),
                )
                assertEquals(DesktopMode.OFF, app.mode(), "non-UUID appId must not claim APP mode")
                assertTrue(app.refreshed(door), "refreshed must migrate legacy splice-side-by-side to a valid UUID")
                assertEquals(DesktopMode.APP, app.mode())
                assertFalse(Files.exists(mainLib.resolve("splice-side-by-side.json")))
                assertEquals(null, records.get().appLibrary?.replacedApplied)
            }
        }
    }

    @Test
    fun `DesktopAppMode refreshed retires legacy beside debris without re-laying helpers while Desktop is off`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val besideLib = Files.createDirectories(
                home.resolve("Library/Application Support/claude-splice/Claude-3p/configLibrary"),
            )
            Files.writeString(
                besideLib.resolve("splice-side-by-side.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""",
            )
            Files.writeString(
                besideLib.resolve("_meta.json"),
                """{"appliedId":"splice-side-by-side","entries":[{"id":"splice-side-by-side","name":"splice"}]}""",
            )
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update { it.copy(on = false) }
            }
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                val app = DesktopAppMode(
                    records,
                    DesktopAppLibrary(DesktopAppConfig(env = env, osName = "Mac OS X")),
                    DesktopPrograms(stateDir, env),
                )
                assertFalse(app.refreshed(door))
                assertFalse(Files.exists(stateDir.resolve("desktop-credential")))
                assertFalse(Files.exists(besideLib.resolve("splice-side-by-side.json")))
            }
        }
    }

    @Test
    fun `SideBySideDesktop refuses launch honestly when a managed Desktop configuration exists`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val managedPlist = Files.createDirectories(tmp.resolve("managed"))
            .resolve("com.anthropic.claudefordesktop.plist")
            .also { Files.writeString(it, "<plist/>") }
        val vars = mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())
        val env = EnvReader { vars[it] }
        UserHome.within(home) {
            val err = mutableListOf<String>()
            var started = false
            DesktopFixtures.within(managedPlist) {
                val desktop = SideBySideDesktop(
                    env = env,
                    out = TerminalOutput {},
                    err = TerminalOutput { err += it },
                    daemon = DaemonUp { error("must not start daemon when MDM blocks Desktop") },
                    osName = "Mac OS X",
                    starter = DesktopProcessStarter { _, _ -> 0.also { started = true } },
                )
                assertEquals(1, desktop.launch(emptyList()))
                assertFalse(started)
                assertFalse(Files.exists(home.resolve("Library/Application Support/claude-splice")))
                assertTrue(err.any { "side-by-side profiles too" in it }, err.toString())
                assertTrue(err.any { "splice launch claude" in it }, err.toString())
            }
        }
    }
}
