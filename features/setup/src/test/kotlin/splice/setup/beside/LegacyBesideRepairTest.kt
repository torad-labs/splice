package splice.setup.beside

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.HYBRID_POINTER_KEY
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.record.DesktopAppRecord
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopLibraryFiles
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.LegacyBesideRepair
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

// Pin the identifier written by pre-migration versions independently of the repair implementation.
private const val LEGACY_SIDE_BY_SIDE_ID = "splice-side-by-side"

class LegacyBesideRepairTest {
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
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
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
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

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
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
            val legacyCfgText = """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$door"}"""
            Files.writeString(config.file(LEGACY_SIDE_BY_SIDE_ID), legacyCfgText)
            val originalMeta = """{"appliedId":"$LEGACY_SIDE_BY_SIDE_ID","hybridPointer":{"mode":"legacy"},""" +
                """"entries":[{"id":"$LEGACY_SIDE_BY_SIDE_ID","name":"splice"}]}"""
            Files.writeString(config.meta, originalMeta)
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                app.putIn(door)
                // Both raw pre-repair snapshots stay preserved across repeated enable calls.
                app.putIn(door)
                assertEquals(originalMeta, records.get().appLibrary?.rawMetaBeforeLegacyRepair)
                assertEquals(legacyCfgText, records.get().appLibrary?.rawLegacyConfigBeforeRepair)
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

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `repeated desktop enable after user clears applied config restores no applied config on off`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        val idA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            Files.writeString(config.file(idA), """{"inferenceProvider":"custom","name":"A"}""")
            Files.writeString(config.meta, """{"appliedId":"$idA","entries":[{"id":"$idA","name":"A"}]}""")
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                app.putIn(door)
                val spliceId = requireNotNull(records.get().appId)

                // User clears appliedId (returns to default claude.ai), then re-enables Splice, then turns off.
                Files.writeString(
                    config.meta,
                    """{"appliedId":null,"entries":[{"id":"$idA","name":"A"},{"id":"$spliceId","name":"splice"}]}""",
                )
                app.putIn(door)
                assertNull(records.get().appLibrary?.replacedApplied)

                assertTrue(app.takeOut())
                val restored = requireNotNull(DesktopLibraryFiles().read(config.meta))
                assertNull(
                    config.applied(restored),
                    "off must keep no applied config instead of restoring A: $restored",
                )
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "true,false", "true,true")
    fun `repeated desktop enable restores the latest hybrid with or without a lingering Splice appliedId`(
        keepSpliceId: Boolean,
        refresh: Boolean,
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            Files.writeString(config.meta, """{"appliedId":null,"hybridPointer":{"mode":"v1"},"entries":[]}""")
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                app.putIn(door)
                val spliceId = requireNotNull(records.get().appId)

                val applied = if (keepSpliceId) "\"$spliceId\"" else "null"
                Files.writeString(
                    config.meta,
                    """{"appliedId":$applied,"hybridPointer":{"mode":"v2"},""" +
                        """"entries":[{"id":"$spliceId","name":"splice"}]}""",
                )
                if (refresh) app.refreshed(door) else app.putIn(door)
                assertTrue(app.takeOut())
                val restored = requireNotNull(DesktopLibraryFiles().read(config.meta))
                assertTrue(
                    restored[HYBRID_POINTER_KEY].toString().contains("v2"),
                    "off must restore the newer hybridPointer v2: $restored",
                )
            }
        }
    }

    @Test
    fun `snapshot refuses a linked legacy configuration without taking ownership`(@TempDir home: Path) {
        val config = DesktopAppConfig(env = EnvReader { null }, osName = "Linux", baseDir = home)
        Files.createDirectories(config.library)
        val link = config.file(LEGACY_SIDE_BY_SIDE_ID)
        val outside = Files.writeString(home.resolve("outside"), "foreign")
        Files.createSymbolicLink(link, outside)
        assertThrows(IOException::class.java) {
            LegacyBesideRepair().preparePutIn(config, SIDE_BY_SIDE_CONFIG_ID, held = null)
        }
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("foreign", Files.readString(outside))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `recovery record write failure on enable leaves live Desktop _meta json untouched`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            val originalMeta = """{"appliedId":null,"hybridPointer":{"mode":"keep-me"},"entries":[]}"""
            Files.writeString(config.meta, originalMeta)
            // Point DesktopRecords inside a regular file so persisting the recovery record fails with IOException.
            val notADir = Files.writeString(tmp.resolve("blocked-state"), "x")
            val failingRecords = DesktopRecords(notADir.resolve("desktop.json"), LogSink {})
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(failingRecords, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                assertThrows(IOException::class.java) { app.putIn(door) }
                assertEquals(originalMeta, Files.readString(config.meta), "live _meta.json must stay untouched")
            }
        }
    }

    @Test
    fun `interrupted enable after saving recovery record leaves untouched live _meta json intact on off`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Linux")
            Files.createDirectories(config.library)
            val originalMeta = """{"appliedId":null,"hybridPointer":{"mode":"pre-crash"}}"""
            Files.writeString(config.meta, originalMeta)
            val spliceId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
            val plan = LegacyBesideRepair().preparePutIn(config, spliceId, held = null)
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update { it.copy(on = true, appId = spliceId, appLibrary = plan.record) }
            }
            Files.writeString(config.file(spliceId), """{"inferenceProvider":"gateway"}""")
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                assertTrue(app.takeOut())
                assertFalse(Files.exists(config.file(spliceId)), "partial config file must be cleaned up")
                assertEquals(originalMeta, Files.readString(config.meta), "unmodified _meta.json must stay byte-exact")
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `refreshed migrating legacy splice-side-by-side appId preserves recorded prior selection`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        val priorId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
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
                """{"appliedId":"$LEGACY_SIDE_BY_SIDE_ID","entries":[{"id":"$priorId","name":"A"},""" +
                    """{"id":"$LEGACY_SIDE_BY_SIDE_ID","name":"splice"}]}""",
            )
            val held = DesktopAppRecord(replacedApplied = priorId, metaBefore = null, madeLibrary = false)
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update { it.copy(on = true, appId = LEGACY_SIDE_BY_SIDE_ID, appLibrary = held) }
            }
            DesktopFixtures.within(tmp.resolve("no-managed.json")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                assertTrue(app.refreshed(door))
                assertEquals(priorId, records.get().appLibrary?.replacedApplied)
            }
        }
    }

    @Test
    fun `refreshed is a strict no-op on primary Desktop when Claude-3p _meta json is absent or deselected`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = EnvReader { mapOf("HOME" to home.toString(), "SPLICE_STATE_DIR" to stateDir.toString())[it] }
        UserHome.within(home) {
            val door = "http://127.0.0.1:3096/door"
            val config = DesktopAppConfig(env = env, osName = "Mac OS X")
            val held = DesktopAppRecord(replacedApplied = null, metaBefore = null, madeLibrary = false)
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).apply {
                update { it.copy(on = true, appId = LEGACY_SIDE_BY_SIDE_ID, appLibrary = held) }
            }
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                val app = DesktopAppMode(records, DesktopAppLibrary(config), DesktopPrograms(stateDir, env))
                assertFalse(app.refreshed(door), "absent Claude-3p must never be created by refreshed()")
                assertFalse(
                    Files.exists(home.resolve("Library/Application Support/Claude-3p")),
                    "refreshed() must never create Claude-3p on main Desktop without asking",
                )

                // Even with a valid UUID appId, absent _meta.json stays untouched.
                val validId = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"
                records.update { it.copy(appId = validId) }
                assertFalse(app.refreshed(door))
                assertFalse(Files.exists(home.resolve("Library/Application Support/Claude-3p")))

                // Existing _meta.json that does not currently apply Splice's id also stays byte-exact.
                Files.createDirectories(config.library)
                val deselectedMeta = """{"appliedId":null,"entries":[]}"""
                Files.writeString(config.meta, deselectedMeta)
                assertFalse(app.refreshed(door))
                assertEquals(deselectedMeta, Files.readString(config.meta))
                assertFalse(Files.exists(config.file(validId)))
            }
        }
    }
}
