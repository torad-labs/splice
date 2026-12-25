package splice.setup.beside

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.daemonclient.DaemonRestart
import splice.desktop.record.DesktopAppRecord
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.AppLauncherInstall
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.setup.SideBySideLaunchers
import splice.desktop.testing.DesktopFixtures
import splice.lifecycle.seatd.SeatdRehearsal
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.sessions.command.hook.StreamTerminal
import splice.setup.TestHost
import splice.setup.capability.CapabilityAftercare
import splice.setup.desktop.DefaultDesktopHooks
import splice.setup.wizard.SetupRecovery
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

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

            // Unmanaged user app in system Applications is left untouched while install falls back to ~/Applications.
            Files.createDirectories(sysApp.resolve("Contents/MacOS"))
            assertEquals(AppLauncherInstall.Installed(userApp), launchers.installDesktopApp())
            assertTrue(Files.isDirectory(sysApp), "foreign system app must stay untouched")
            assertTrue(
                Files.isDirectory(userApp),
                "must fall back to user ~/Applications when system bundle is foreign",
            )
            assertTrue(launchers.removeIfManaged())
            assertTrue(Files.isDirectory(sysApp), "uninstall must not delete foreign system app")
            assertFalse(Files.exists(userApp), "uninstall removes managed user fallback app")

            // When BOTH system and user slots hold unmanaged apps, install skips and leaves both untouched.
            Files.createDirectories(userApp.resolve("Contents/MacOS"))
            assertTrue(launchers.installDesktopApp() is AppLauncherInstall.Skipped)
            assertEquals(null, launchers.refreshIfManaged())
            assertFalse(launchers.removeIfManaged())
            assertTrue(Files.isDirectory(sysApp))
            assertTrue(Files.isDirectory(userApp))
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
    fun `splice desktop on post-enable hooks never install side-by-side Claude (Splice) app on macOS`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val env = EnvReader {
            mapOf(
                "HOME" to home.toString(),
                "SPLICE_STATE_DIR" to stateDir.toString(),
                "SPLICE_MAC_APPLICATIONS_DIR" to systemApps.toString(),
            )[it]
        }
        UserHome.within(home) {
            val lines = mutableListOf<String>()
            val hooks = DefaultDesktopHooks.create(
                env = env,
                out = TerminalOutput { lines += it },
                recovery = SetupRecovery(TerminalOutput { lines += it }, StreamTerminal { false }),
                seatd = SeatdRehearsal(env).installer(),
                restart = DaemonRestart { error("this test restarts no daemon") },
            )
            runBlocking { hooks.afterEnabled(allowSudo = false) }
            assertFalse(Files.exists(systemApps.resolve("Claude (Splice).app")))
            assertFalse(Files.exists(home.resolve("Applications/Claude (Splice).app")))
            assertFalse(lines.any { "Claude (Splice) launcher" in it }, lines.toString())
        }
    }

    @Test
    fun `macOS aftercare never installs Claude (Splice) in OFF or gateway APP mode`(@TempDir tmp: Path) {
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
            val records = DesktopRecords(stateDir.resolve("desktop.json"), LogSink {})
            CapabilityAftercare(env, hub = AftercareStep { emptyList() }, osName = "Mac OS X")
                .aftercare(TerminalOutput {})
                .run(auto = true)
            assertFalse(Files.exists(sysApp), "Desktop OFF must not install launcher during aftercare")

            val appId = "dddddddd-dddd-dddd-dddd-dddddddddddd"
            val mainLib = Files.createDirectories(home.resolve("Library/Application Support/Claude-3p/configLibrary"))
            Files.writeString(
                mainLib.resolve("$appId.json"),
                """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"http://127.0.0.1:3096/door"}""",
            )
            Files.writeString(mainLib.resolve("_meta.json"), """{"appliedId":"$appId","entries":[{"id":"$appId"}]}""")
            records.update { it.copy(on = true, appId = appId, appLibrary = DesktopAppRecord(null, null, false)) }
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                CapabilityAftercare(env, hub = AftercareStep { emptyList() }, osName = "Mac OS X")
                    .aftercare(TerminalOutput {})
                    .run(auto = true)
            }
            assertFalse(Files.exists(sysApp), "DesktopMode.APP must never force side-by-side Claude (Splice).app")
        }
    }

    @Test
    fun `macOS aftercare installs Claude (Splice) when SIDE_BY_SIDE mode is active`(@TempDir tmp: Path) {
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
            DesktopFixtures.within(tmp.resolve("no-managed.plist")) {
                CapabilityAftercare(env, hub = AftercareStep { emptyList() }, osName = "Mac OS X")
                    .aftercare(TerminalOutput { activeLines += it })
                    .run(auto = true)
            }
            assertTrue(Files.isDirectory(sysApp), "SIDE_BY_SIDE Desktop on macOS must install launcher in aftercare")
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

    @Test
    fun `shared macOS Applications bundle is account-neutral and tracks multi-user ownership`(@TempDir tmp: Path) {
        val homeA = Files.createDirectories(tmp.resolve("alice"))
        val homeB = Files.createDirectories(tmp.resolve("bob"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        val envA = EnvReader { mapOf("HOME" to homeA.toString())[it] }
        val envB = EnvReader { mapOf("HOME" to homeB.toString())[it] }
        val sysApp = sharedApps.resolve("Claude (Splice).app")
        val scriptPath = sysApp.resolve("Contents/MacOS/claude-splice")

        UserHome.within(homeA) {
            val launchersA = SideBySideLaunchers(
                envA,
                osName = "Mac OS X",
                javaBin = homeA.resolve("private-jdk/bin/java"),
                macSystemAppsDir = sharedApps,
            )
            assertEquals(AppLauncherInstall.Installed(sysApp), launchersA.installDesktopApp())
            val script = Files.readString(scriptPath)
            assertFalse(homeA.toString() in script, "system bundle script must never embed installer HOME: $script")
            assertFalse(
                "private-jdk" in script,
                "system bundle script must never embed installer private Java: $script",
            )
        }

        UserHome.within(homeB) {
            val launchersB = SideBySideLaunchers(envB, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertEquals(AppLauncherInstall.Installed(sysApp), launchersB.installDesktopApp())
        }

        // Alice uninstalling must keep the shared bundle intact while Bob still owns it.
        UserHome.within(homeA) {
            val launchersA = SideBySideLaunchers(envA, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertFalse(launchersA.removeIfManaged())
            assertTrue(Files.isDirectory(sysApp), "shared bundle must remain while another account owns it")
        }

        // Once Bob (the last owner) uninstalls, the shared bundle is removed cleanly.
        UserHome.within(homeB) {
            val launchersB = SideBySideLaunchers(envB, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertTrue(launchersB.removeIfManaged())
            assertFalse(Files.exists(sysApp))
        }
    }

    @Test
    fun `macOS bundle refuses symlinked marker and never writes or chmods through internal symlinks`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val systemApps = Files.createDirectories(tmp.resolve("SystemApplications"))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        val outsideSentinel = Files.writeString(tmp.resolve("outside-sentinel.txt"), "do-not-touch\n")
        val realMarker = Files.writeString(tmp.resolve("real-marker"), "managed by splice\n")

        UserHome.within(home) {
            // 1. Symlinked .splice-managed marker must NOT qualify an unmanaged bundle for overwrite or removal.
            val sysApp = systemApps.resolve("Claude (Splice).app")
            Files.createDirectories(sysApp.resolve("Contents/MacOS"))
            Files.createSymbolicLink(sysApp.resolve("Contents/.splice-managed"), realMarker)
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = systemApps)
            assertFalse(launchers.removeIfManaged(), "symlinked marker must never authorize recursive delete")
            assertTrue(Files.isDirectory(sysApp))

            // 2. Even in a validly marked user bundle, an internal symlinked launcher file is replaced cleanly
            //    without writing or chmodding the outside sentinel target.
            val userApp = home.resolve("Applications/Claude (Splice).app")
            val userOnly = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = null)
            assertEquals(AppLauncherInstall.Installed(userApp), userOnly.installDesktopApp())
            val launcherExe = userApp.resolve("Contents/MacOS/claude-splice")
            Files.delete(launcherExe)
            Files.createSymbolicLink(launcherExe, outsideSentinel)

            assertEquals(AppLauncherInstall.Installed(userApp), userOnly.installDesktopApp())
            assertEquals("do-not-touch\n", Files.readString(outsideSentinel), "outside sentinel must stay untouched")
            assertFalse(Files.isSymbolicLink(launcherExe), "staged move must replace the symlink itself")
        }
    }

    @Test
    fun `non-temp redirected macOS home under Users never defaults to system Applications`() {
        val redirected = EnvReader { mapOf("HOME" to "/Users/other-sandbox-user")[it] }
        val launchers = SideBySideLaunchers(
            redirected,
            osName = "Mac OS X",
        )
        assertEquals("~/Applications/Claude (Splice).app", launchers.platformHint())
    }

    @Test
    fun `aliased user Applications pointing to system root keeps system scope and multi-user ownership`(
        @TempDir tmp: Path,
    ) {
        val homeA = Files.createDirectories(tmp.resolve("alice"))
        val homeB = Files.createDirectories(tmp.resolve("bob"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        // Alice aliases ~/Applications -> sharedApps
        Files.createSymbolicLink(homeA.resolve("Applications"), sharedApps)
        val envA = EnvReader { mapOf("HOME" to homeA.toString())[it] }
        val envB = EnvReader { mapOf("HOME" to homeB.toString())[it] }
        val sysApp = sharedApps.resolve("Claude (Splice).app")
        val scriptPath = sysApp.resolve("Contents/MacOS/claude-splice")

        UserHome.within(homeA) {
            val launchersA = SideBySideLaunchers(
                envA,
                osName = "Mac OS X",
                javaBin = homeA.resolve("private-jdk/bin/java"),
                macSystemAppsDir = sharedApps,
            )
            assertEquals(AppLauncherInstall.Installed(sysApp), launchersA.installDesktopApp())
            val script = Files.readString(scriptPath)
            assertFalse(homeA.toString() in script, "aliased system bundle must stay account-neutral: $script")
            assertFalse("private-jdk" in script, "aliased system bundle must not embed private Java: $script")
            assertTrue(launchersA.refreshManaged() is AppLauncherRefresh.Current)
            assertFalse(homeA.toString() in Files.readString(scriptPath), "refresh must not downgrade scope")
        }

        UserHome.within(homeB) {
            val launchersB = SideBySideLaunchers(envB, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertEquals(AppLauncherInstall.Installed(sysApp), launchersB.installDesktopApp())
        }

        // Alice (with aliased ~/Applications) uninstalling must NOT delete Bob's shared bundle!
        UserHome.within(homeA) {
            val launchersA = SideBySideLaunchers(envA, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertFalse(launchersA.removeIfManaged(), "aliased uninstall must respect shared-owner accounting")
            assertTrue(Files.isDirectory(sysApp), "shared bundle must survive while Bob still owns it")
        }

        // With macSystemAppsDir disabled (sandbox), an aliased ~/Applications escaping home is refused!
        val sandboxHome = Files.createDirectories(tmp.resolve("sandbox"))
        val outside = Files.createDirectories(tmp.resolve("outside-apps"))
        Files.createSymbolicLink(sandboxHome.resolve("Applications"), outside)
        val sandboxEnv = EnvReader { mapOf("HOME" to sandboxHome.toString())[it] }
        UserHome.within(sandboxHome) {
            val sandboxLaunchers = SideBySideLaunchers(sandboxEnv, osName = "Mac OS X", macSystemAppsDir = null)
            assertTrue(sandboxLaunchers.installDesktopApp() is AppLauncherInstall.Skipped)
            assertFalse(Files.exists(outside.resolve("Claude (Splice).app")))
        }
    }

    @Test
    fun `shared macOS bundle sets exact 0644 metadata, 0755 executable and dirs, and reads injected icon`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        val iconSrc = sharedApps.resolve("Claude.app/Contents/Resources/electron.icns")
        Files.createDirectories(iconSrc.parent)
        Files.write(iconSrc, byteArrayOf(1, 2, 3, 4))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        val sysApp = sharedApps.resolve("Claude (Splice).app")

        UserHome.within(home) {
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertEquals(AppLauncherInstall.Installed(sysApp), launchers.installDesktopApp())

            val plist = sysApp.resolve("Contents/Info.plist")
            val marker = sysApp.resolve("Contents/.splice-managed")
            val icon = sysApp.resolve("Contents/Resources/electron.icns")
            val exe = sysApp.resolve("Contents/MacOS/claude-splice")
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(plist)))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(marker)))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(icon)))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(exe)))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(sysApp)))
            val contentsPerms = PosixFilePermissions.toString(
                Files.getPosixFilePermissions(sysApp.resolve("Contents")),
            )
            assertEquals("rwxr-xr-x", contentsPerms)
            assertTrue(Files.readString(plist).contains("electron.icns"))
        }
    }

    @Test
    fun `prefix-only marker is rejected and unwritable system refresh surfaces skipped refusal`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        val sysApp = sharedApps.resolve("Claude (Splice).app")
        val userApp = home.resolve("Applications/Claude (Splice).app")

        UserHome.within(home) {
            // 1. A marker whose first line merely starts with "managed by splice" is NOT accepted.
            Files.createDirectories(sysApp.resolve("Contents/MacOS"))
            Files.writeString(sysApp.resolve("Contents/.splice-managed"), "managed by splice-not-ours\n")
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertFalse(launchers.isInstalled(), "prefix-only marker must not match exact managed header")
            assertFalse(launchers.removeIfManaged(), "prefix-only marker must never authorize removal")

            // 2. Unwritable managed system bundle + foreign user bundle surfaces Skipped on refresh.
            Files.writeString(sysApp.resolve("Contents/.splice-managed"), "managed by splice\nscope=system\n")
            Files.createDirectories(userApp.resolve("Contents/MacOS"))
            val roDir = PosixFilePermissions.fromString("r-xr-xr-x")
            val rwDir = PosixFilePermissions.fromString("rwxr-xr-x")
            val contents = sysApp.resolve("Contents")
            Files.setPosixFilePermissions(contents, roDir)
            try {
                val outcome = launchers.refreshManaged()
                assertTrue(outcome is AppLauncherRefresh.Skipped, "expected Skipped refusal, got $outcome")
            } finally {
                Files.setPosixFilePermissions(contents, rwDir)
            }
        }
    }
}

class MacApplicationsRefreshGuardTest {
    @Test
    fun `atomic no-replace never adopts empty foreign dir and refresh repairs restrictive or group-writable modes`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        val env = EnvReader { mapOf("HOME" to home.toString())[it] }
        val sysApp = sharedApps.resolve("Claude (Splice).app")
        val userApp = home.resolve("Applications/Claude (Splice).app")

        UserHome.within(home) {
            Files.createDirectory(sysApp)
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertEquals(AppLauncherInstall.Installed(userApp), launchers.installDesktopApp())
            assertFalse(
                Files.exists(sysApp.resolve("Contents")),
                "atomic no-replace publication must never adopt or replace a foreign empty directory",
            )
            Files.delete(sysApp)

            assertEquals(AppLauncherRefresh.Refreshed(sysApp), launchers.refreshManaged())
            assertFalse(Files.exists(userApp))

            val plist = sysApp.resolve("Contents/Info.plist")
            val marker = sysApp.resolve("Contents/.splice-managed")
            val exe = sysApp.resolve("Contents/MacOS/claude-splice")
            val macOsDir = sysApp.resolve("Contents/MacOS")
            val privateFile = PosixFilePermissions.fromString("rw-------")
            Files.setPosixFilePermissions(plist, privateFile)
            Files.setPosixFilePermissions(marker, privateFile)
            Files.setPosixFilePermissions(exe, privateFile)
            Files.setPosixFilePermissions(macOsDir, PosixFilePermissions.fromString("rwxrwxr-x"))

            assertEquals(AppLauncherRefresh.Refreshed(sysApp), launchers.refreshManaged())
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(plist)))
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(marker)))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(exe)))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(macOsDir)))
            assertEquals(AppLauncherRefresh.Current(sysApp), launchers.refreshManaged())
        }
    }

    @Test
    fun `failed system refresh retains managed user fallback and reports its path`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val sharedApps = Files.createDirectories(tmp.resolve("Applications"))
        val env = EnvReader {
            mapOf(
                "HOME" to home.toString(),
                "SPLICE_MAC_APPLICATIONS_DIR" to sharedApps.toString(),
            )[it]
        }
        val sysApp = sharedApps.resolve("Claude (Splice).app")
        val userApp = home.resolve("Applications/Claude (Splice).app")

        UserHome.within(home) {
            val launchers = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = sharedApps)
            assertEquals(AppLauncherInstall.Installed(sysApp), launchers.installDesktopApp())
            val userOnly = SideBySideLaunchers(env, osName = "Mac OS X", macSystemAppsDir = null)
            assertEquals(AppLauncherInstall.Installed(userApp), userOnly.installDesktopApp())
            val lockFile = sharedApps.resolve(".splice-claude-app.lock")
            Files.deleteIfExists(lockFile)
            Files.createSymbolicLink(lockFile, tmp.resolve("dangling-lock"))

            val fallbackOutcome = launchers.refreshManaged()
            assertTrue(Files.isDirectory(userApp), "failed system refresh must never delete working user fallback")
            assertTrue(
                fallbackOutcome is AppLauncherRefresh.Fallback && fallbackOutcome.path == userApp,
                "expected Fallback reporting $userApp, got $fallbackOutcome",
            )
            val lines = mutableListOf<String>()
            SideBySideDesktop(
                env = env,
                out = TerminalOutput { lines += it },
                err = TerminalOutput {},
                osName = "Mac OS X",
                daemon = TestHost.daemon,
            ).prepareProfile("http://127.0.0.1:3096/door")
            assertTrue(lines.any { userApp.toString() in it }, "caller must report retained user path: $lines")
        }
    }
}
