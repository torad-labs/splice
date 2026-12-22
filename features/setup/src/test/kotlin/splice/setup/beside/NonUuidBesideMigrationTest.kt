// Regression tests for migrating arbitrary non-UUID `appliedId` entries (such as `realinfer` / `realinfer.json`
// rejected by `Claude.app` 18.35363.2's `/^[a-f0-9-]{36}$/` gate) to a valid UUID while preserving the original `.json`.
package splice.setup.beside

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopLibraryFiles
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.LegacyBesideRepair
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.setup.TestHost
import java.nio.file.Files
import java.nio.file.Path

class NonUuidBesideMigrationTest {
    @Test
    fun `prepareProfile migrates arbitrary non-UUID appliedId pointing at door while preserving its json file`(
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
            val realinferJson = """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}"""
            Files.writeString(besideLib.resolve("realinfer.json"), realinferJson)
            Files.writeString(
                besideLib.resolve("_meta.json"),
                """{"appliedId":"realinfer","entries":[{"id":"realinfer","name":"realinfer"}]}""",
            )

            SideBySideDesktop(
                env = env,
                out = TerminalOutput {},
                err = TerminalOutput {},
                osName = "Mac OS X",
                daemon = TestHost.daemon,
            ).prepareProfile(door)

            val besideConfig = DesktopAppConfig(env = env, osName = "Mac OS X", baseDir = besideLib.parent.parent)
            val meta = requireNotNull(DesktopLibraryFiles().read(besideConfig.meta))
            assertEquals(SIDE_BY_SIDE_CONFIG_ID, besideConfig.applied(meta))
            assertTrue(Files.isRegularFile(besideConfig.file(SIDE_BY_SIDE_CONFIG_ID)))
            assertEquals(realinferJson, Files.readString(besideLib.resolve("realinfer.json")))
        }
    }

    @Test
    fun `repairAll migrates non-UUID appliedId on door and leaves unrelated non-UUID profiles untouched`(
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
            val realinferJson = """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}"""
            Files.writeString(besideLib.resolve("realinfer.json"), realinferJson)
            Files.writeString(
                besideLib.resolve("_meta.json"),
                """{"appliedId":"realinfer","entries":[{"id":"realinfer","name":"realinfer"}]}""",
            )
            val besideConfig = DesktopAppConfig(env = env, osName = "Mac OS X", baseDir = besideLib.parent.parent)

            val otherLib = Files.createDirectories(
                home.resolve("Library/Application Support/other-3p/Claude-3p/configLibrary"),
            )
            val otherJson = """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"https://other.example/door"}"""
            Files.writeString(otherLib.resolve("custom.json"), otherJson)
            val otherMeta = """{"appliedId":"custom","entries":[{"id":"custom","name":"custom"}]}"""
            Files.writeString(otherLib.resolve("_meta.json"), otherMeta)
            val otherConfig = DesktopAppConfig(env = env, osName = "Mac OS X", baseDir = otherLib.parent.parent)

            val changed = LegacyBesideRepair().repairAll(
                listOf(DesktopAppLibrary(besideConfig), DesktopAppLibrary(otherConfig)),
                door,
                DesktopPrograms(stateDir, env),
            )
            assertTrue(changed)
            val meta = requireNotNull(DesktopLibraryFiles().read(besideConfig.meta))
            assertEquals(SIDE_BY_SIDE_CONFIG_ID, besideConfig.applied(meta))
            assertTrue(Files.isRegularFile(besideConfig.file(SIDE_BY_SIDE_CONFIG_ID)))
            assertEquals(realinferJson, Files.readString(besideLib.resolve("realinfer.json")))

            assertEquals(otherMeta, Files.readString(otherConfig.meta))
            assertFalse(Files.exists(otherConfig.file(SIDE_BY_SIDE_CONFIG_ID)))
        }
    }

    @Test
    fun `putInIsolated configures macOS claude-splice gateway and app launcher without creating primary Claude-3p`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val macApps = Files.createDirectories(tmp.resolve("Applications"))
        val env = EnvReader {
            mapOf(
                "HOME" to home.toString(),
                "SPLICE_STATE_DIR" to stateDir.toString(),
                "SPLICE_MAC_APPLICATIONS_DIR" to macApps.toString(),
            )[it]
        }
        UserHome.within(home) {
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
                val library = DesktopAppLibrary(DesktopAppConfig(env = env, osName = "Mac OS X"))
                val app = DesktopAppMode(records, library, DesktopPrograms(stateDir, env))
                val door = "http://127.0.0.1:3096/door"

                app.putInIsolated(door)
                records.update { it.copy(on = true) }

                assertFalse(Files.exists(home.resolve("Library/Application Support/Claude-3p")))
                assertEquals(DesktopMode.SIDE_BY_SIDE, app.mode())
                val besideLib = home.resolve("Library/Application Support/claude-splice/Claude-3p/configLibrary")
                assertTrue(Files.isRegularFile(besideLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")))
                assertTrue(Files.isDirectory(macApps.resolve("Claude (Splice).app")))
            }
        }
    }
}
