package splice.app.desktop.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.capability.CapabilityAftercare
import splice.app.desktop.record.DesktopRecords
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.lifecycle.upgrade.aftercare.AftercareStep
import java.nio.file.Files
import java.nio.file.Path

class MacApplicationsLauncherTest {
    @Test
    fun `macOS prefers writable system Applications dir, migrates managed user copy, and uninstalls both`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        UserHome.within(home) {
            val userOnly = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = null)
            assertTrue(userOnly.installDesktopApp() is AppLauncherInstall.Installed)
            val userApp = home.resolve("Applications/Claude (Splice).app")
            assertTrue(Files.isDirectory(userApp))

            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = systemApps)
            assertEquals("/Applications/Claude (Splice).app", launchers.platformHint())
            assertTrue(launchers.isInstalled(), "recognizes existing ~/Applications launcher before migration")
            val installed = launchers.installDesktopApp()
            val sysApp = systemApps.resolve("Claude (Splice).app")
            assertEquals(AppLauncherInstall.Installed(sysApp), installed)
            assertTrue(Files.isDirectory(sysApp))
            assertFalse(Files.exists(userApp), "duplicate managed ~/Applications copy must be removed")
            assertEquals(sysApp, launchers.desktopLauncherPath())

            assertTrue(userOnly.installDesktopApp() is AppLauncherInstall.Installed)
            assertTrue(Files.isDirectory(userApp))
            assertEquals(listOf(sysApp, userApp), launchers.removeManagedPaths())
            assertFalse(Files.exists(sysApp))
            assertFalse(Files.exists(userApp))

            // Unmanaged user app in system Applications is never overwritten or removed.
            Files.createDirectories(sysApp.resolve("Contents/MacOS"))
            assertTrue(launchers.installDesktopApp() is AppLauncherInstall.Skipped)
            assertEquals(null, launchers.refreshIfManaged())
            assertFalse(launchers.removeIfManaged())
            assertTrue(Files.isDirectory(sysApp))
        }
    }

    @Test
    fun `macOS refreshIfManaged migrates managed user bundle to system Applications and falls back when absent`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        UserHome.within(home) {
            val userOnly = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = null)
            assertTrue(userOnly.installDesktopApp() is AppLauncherInstall.Installed)
            val userApp = home.resolve("Applications/Claude (Splice).app")
            val sysApp = systemApps.resolve("Claude (Splice).app")

            val missingSys = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = tmp.resolve("missing"))
            assertEquals("~/Applications/Claude (Splice).app", missingSys.platformHint())
            assertEquals(userApp, missingSys.desktopLauncherPath())

            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = systemApps)
            assertEquals(sysApp, launchers.refreshIfManaged())
            assertTrue(Files.isDirectory(sysApp))
            assertFalse(Files.exists(userApp))
            assertEquals(null, launchers.refreshIfManaged(), "second refresh is a no-op once migrated and current")
        }
    }

    @Test
    fun `ensureMacDesktopLauncher installs on macOS and stays a no-op on Linux`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val env = EnvReader {
            mapOf(
                "HOME" to home.toString(),
                "SPLICE_MAC_APPLICATIONS_DIR" to systemApps.toString(),
            )[it]
        }
        UserHome.within(home) {
            val linuxOut = mutableListOf<String>()
            MacDesktopLauncher.ensure(env, TerminalOutput { linuxOut += it }, osName = "Linux")
            assertTrue(linuxOut.isEmpty())
            assertFalse(Files.exists(systemApps.resolve("Claude (Splice).app")))

            val macOut = mutableListOf<String>()
            MacDesktopLauncher.ensure(env, TerminalOutput { macOut += it }, osName = "Mac OS X")
            val sysApp = systemApps.resolve("Claude (Splice).app")
            assertTrue(Files.isDirectory(sysApp))
            assertTrue(macOut.any { "Installed Claude (Splice) launcher at $sysApp" in it }, macOut.toString())
        }
    }

    @Test
    fun `macOS aftercare installs Claude (Splice) when Desktop is active and leaves it absent when off`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val claudeBin = home.resolve("Applications/Claude.app/Contents/MacOS/Claude")
        Files.createDirectories(claudeBin.parent)
        Files.writeString(claudeBin, "#!/bin/sh\n")
        assertTrue(claudeBin.toFile().setExecutable(true))
        val env = EnvReader {
            mapOf(
                "HOME" to home.toString(),
                "SPLICE_STATE_DIR" to stateDir.toString(),
                "SPLICE_MAC_APPLICATIONS_DIR" to systemApps.toString(),
            )[it]
        }
        UserHome.within(home) {
            val sysApp = systemApps.resolve("Claude (Splice).app")
            val offLines = mutableListOf<String>()
            CapabilityAftercare(env, hub = AftercareStep { emptyList() }, osName = "Mac OS X")
                .aftercare(TerminalOutput { offLines += it })
                .run(auto = true)
            assertFalse(Files.exists(sysApp), "Desktop OFF must not install launcher during aftercare")

            val besideLib = Files.createDirectories(
                home.resolve("Library/Application Support/claude-splice/Claude-3p/configLibrary"),
            )
            Files.writeString(
                besideLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"http://127.0.0.1:3096/door"}""",
            )
            Files.writeString(
                besideLib.resolve("_meta.json"),
                """{"appliedId":"$SIDE_BY_SIDE_CONFIG_ID","entries":[{"id":"$SIDE_BY_SIDE_CONFIG_ID"}]}""",
            )
            DesktopRecords(stateDir.resolve("desktop.json"), LogSink {}).update { it.copy(on = true) }

            val activeLines = mutableListOf<String>()
            DesktopManagedPolicy.within(tmp.resolve("no-managed.plist")) {
                CapabilityAftercare(env, hub = AftercareStep { emptyList() }, osName = "Mac OS X")
                    .aftercare(TerminalOutput { activeLines += it })
                    .run(auto = true)
            }
            assertTrue(Files.isDirectory(sysApp), "Active Desktop on macOS must install launcher during aftercare")
            assertTrue(
                activeLines.any { "installed Claude (Splice) launcher at $sysApp" in it },
                activeLines.toString(),
            )
        }
    }

    @Test
    fun `macOS install never self-deletes when system Applications override aliases user Applications`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val userApps = Files.createDirectories(home.resolve("Applications"))
        val symlinkedApps = Files.createSymbolicLink(tmp.resolve("AppsLink"), userApps)
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        UserHome.within(home) {
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = symlinkedApps)
            val installed = launchers.installDesktopApp()
            assertTrue(installed is AppLauncherInstall.Installed, installed.toString())
            val userApp = userApps.resolve("Claude (Splice).app")
            assertTrue(Files.isDirectory(userApp), "symlinked Applications dir must not self-delete the bundle")
            assertTrue(Files.isRegularFile(userApp.resolve("Contents/.splice-managed")))
        }
    }
}
