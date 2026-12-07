package splice.app.desktop.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.record.DesktopRecords
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path

class LegacyBesideRepairTest {
    @Test
    fun `repeated desktop enable after user switches from A to B restores B on off`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        val idA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val idB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            Files.writeString(config.file(idA), """{"inferenceProvider":"custom","name":"A"}""")
            Files.writeString(config.file(idB), """{"inferenceProvider":"custom","name":"B"}""")
            Files.writeString(
                config.meta,
                """{"appliedId":"$idA","entries":[{"id":"$idA","name":"A"},{"id":"$idB","name":"B"}]}""",
            )
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                app.putIn(door)
                val spliceId = requireNotNull(records.get().appId)

                Files.writeString(
                    config.meta,
                    """{"appliedId":"$idB","entries":[{"id":"$idA","name":"A"},{"id":"$idB","name":"B"},""" +
                        """{"id":"$spliceId","name":"splice"}]}""",
                )
                app.putIn(door)
                assertEquals(idB, records.get().appLibrary?.replacedApplied)

                assertTrue(app.takeOut())
                val restored = requireNotNull(DesktopLibraryFiles().read(config.meta))
                assertEquals(idB, config.applied(restored), "off must restore newer selection B: $restored")
                assertFalse(restored.toString().contains(spliceId), "splice entry must be removed: $restored")
            }
        }
    }

    @Test
    fun `primary legacy retirement preserves hybridPointer on off without restoring deleted legacy id`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            Files.writeString(
                config.file(LEGACY_SIDE_BY_SIDE_ID),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""",
            )
            Files.writeString(
                config.meta,
                """{"appliedId":"$LEGACY_SIDE_BY_SIDE_ID","hybridPointer":{"mode":"legacy"},""" +
                    """"entries":[{"id":"$LEGACY_SIDE_BY_SIDE_ID","name":"splice"}]}""",
            )
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            DesktopManagedPolicy.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                app.putIn(door)
                assertFalse(Files.exists(config.file(LEGACY_SIDE_BY_SIDE_ID)))
                assertTrue(app.takeOut())
                val restoredText = Files.readString(config.meta)
                assertTrue(restoredText.contains("hybridPointer"), "off must preserve hybridPointer: $restoredText")
                assertFalse(
                    restoredText.contains(LEGACY_SIDE_BY_SIDE_ID),
                    "off must not restore deleted legacy entry: $restoredText",
                )
            }
        }
    }

    @Test
    fun `sibling migration failure preserves legacy config and metadata intact for retry`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val besideConfig = DesktopAppConfig(
                env = env,
                osName = "Linux",
                baseDir = Files.createDirectories(home.resolve(".config/claude-splice")),
            )
            Files.createDirectories(besideConfig.library)
            val legacyFile = besideConfig.file(LEGACY_SIDE_BY_SIDE_ID)
            val legacyMeta = """{"appliedId":"$LEGACY_SIDE_BY_SIDE_ID",""" +
                """"entries":[{"id":"$LEGACY_SIDE_BY_SIDE_ID","name":"splice"}]}"""
            Files.writeString(legacyFile, """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}""")
            Files.writeString(besideConfig.meta, legacyMeta)
            // Point DesktopPrograms at a regular file as stateDir so helper.lay(door) throws IOException.
            val blockedState = Files.writeString(tmp.resolve("not-a-dir"), "x")
            val changed = LegacyBesideRepair().repairAll(
                listOf(DesktopAppLibrary(besideConfig)),
                door,
                DesktopPrograms(blockedState, env),
            )
            assertFalse(changed, "failed sibling migration must report unchanged")
            assertTrue(Files.isRegularFile(legacyFile), "failed sibling migration must keep legacy config file")
            assertEquals(legacyMeta, Files.readString(besideConfig.meta), "failed sibling migration must keep meta")
        }
    }
}
