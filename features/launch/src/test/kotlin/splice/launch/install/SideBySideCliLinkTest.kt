// Default side-by-side `claude-splice` CLI installation, non-clobbering foreign safety, and owned-only uninstall.
package splice.launch.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.storage.config.StatePaths
import splice.storage.retired.CommandRetirement
import splice.storage.retired.CommandRetirements
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink

class SideBySideCliLinkTest {
    private val noEnv: (String) -> String? = { null }

    private fun seedEmptyInstall(home: Path): Path {
        val cfg = Files.createDirectories(home.resolve(".config/splice"))
        Files.writeString(cfg.resolve("splice.toml"), "[daemon]\ncontrol_port = 3096\n")
        val share = Files.createDirectories(home.resolve(".local/share/splice"))
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env bash\n")
        return shim
    }

    @Test
    fun `install --all links claude-splice by default and leaves default claude untouched`(@TempDir home: Path) {
        UserHome.within(home) {
            val shim = seedEmptyInstall(home)
            val lines = mutableListOf<String>()
            val cmd = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })

            val result = cmd.install("--all", env = noEnv)

            assertTrue(result is InstallResult.Linked, "$result")
            val bin = home.resolve(".local/bin")
            assertEquals(shim, bin.resolve("splice").readSymbolicLink())
            assertEquals(shim, bin.resolve("claude-splice").readSymbolicLink())
            assertFalse(Files.exists(bin.resolve("claude"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(home.resolve(".claude"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `install --all leaves a foreign claude-splice regular file untouched and still links splice`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            val shim = seedEmptyInstall(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreign = bin.resolve("claude-splice")
            Files.writeString(foreign, "#!/bin/sh\necho user-owned\n")
            val lines = mutableListOf<String>()
            val cmd = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })

            val result = cmd.install("--all", env = noEnv)

            assertTrue(result is InstallResult.Linked, "$result")
            assertEquals(shim, bin.resolve("splice").readSymbolicLink())
            assertFalse(foreign.isSymbolicLink())
            assertEquals("#!/bin/sh\necho user-owned\n", Files.readString(foreign))
            assertTrue(lines.any { "left 'claude-splice' alone" in it }, "$lines")
        }
    }

    @Test
    fun `install --all and uninstall --all both leave a foreign claude-splice symlink untouched`(@TempDir home: Path) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreignTarget = Files.writeString(home.resolve("my-claude-wrapper"), "#!/bin/sh\n")
            val foreignLink = Files.createSymbolicLink(bin.resolve("claude-splice"), foreignTarget)
            val lines = mutableListOf<String>()
            val cmd = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })

            assertTrue(cmd.install("--all", env = noEnv) is InstallResult.Linked)
            assertEquals(foreignTarget, foreignLink.readSymbolicLink())
            assertTrue(lines.any { "left 'claude-splice' alone" in it }, "$lines")

            assertTrue(cmd.uninstall("--all", env = noEnv))
            assertFalse(Files.exists(bin.resolve("splice"), NOFOLLOW_LINKS))
            assertTrue(foreignLink.isSymbolicLink(), "foreign claude-splice symlink must survive uninstall")
            assertEquals(foreignTarget, foreignLink.readSymbolicLink())
        }
    }

    @Test
    fun `uninstall --all removes splice-managed claude-splice cleanly`(@TempDir home: Path) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val cmd = InstallCommand(TerminalOutput { }, TerminalOutput { })
            assertTrue(cmd.install("--all", env = noEnv) is InstallResult.Linked)
            val link = home.resolve(".local/bin/claude-splice")
            assertTrue(link.isSymbolicLink())

            assertTrue(cmd.uninstall("--all", env = noEnv))
            assertFalse(Files.exists(link, NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `a foreign file racing into claude-splice during exclusive claim survives untouched`(@TempDir home: Path) {
        UserHome.within(home) {
            val shim = seedEmptyInstall(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreign = "#!/bin/sh\necho raced\n"
            val racingClaim = WrapperClaim { link, target ->
                Files.writeString(link, foreign)
                ExclusiveSymlinkClaim(link, target)
            }
            val lines = mutableListOf<String>()
            val outcome = CommandLinks(TerminalOutput { lines += it }, racingClaim)
                .link(bin.resolve("claude-splice"), shim)

            assertTrue(outcome is CommandLink.Failed, "$outcome")
            val path = bin.resolve("claude-splice")
            assertFalse(path.isSymbolicLink())
            assertEquals(foreign, Files.readString(path))
        }
    }

    @Test
    fun `retired legacy claude-splice head is not immediately re-linked by install --all`(@TempDir home: Path) {
        UserHome.within(home) {
            val cfg = Files.createDirectories(home.resolve(".config/splice"))
            Files.writeString(
                cfg.resolve("splice.toml"),
                """
                [daemon]
                control_port = 3096

                [providers.claude]
                dialect = "anthropic-passthrough"
                base_url = "https://x"
                auth = { kind = "client" }

                [heads.claude-splice]
                provider = "claude"
                port = 3099
                discovery_prefix = "claude-splice--"
                pinned_model = "m"
                """.trimIndent(),
            )
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            Files.writeString(share.resolve("splice-launch"), "#!/usr/bin/env bash\n")
            val stateDir = StatePaths(envReader = noEnv).stateDir
            CommandRetirements(stateDir).retire(
                CommandRetirement("claude-splice", "claude-splice", "claude-splice--m", backup = "backup-1"),
            )
            val lines = mutableListOf<String>()
            val result = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })
                .install("--all", env = noEnv)

            assertTrue(result is InstallResult.Linked, "$result")
            assertFalse(
                Files.exists(home.resolve(".local/bin/claude-splice"), NOFOLLOW_LINKS),
                "retired legacy claude-splice head must stay unlinked: $lines",
            )
        }
    }

    @Test
    fun `same-basename foreign splice-launch symlink is never claimed or deleted`(@TempDir home: Path) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val otherCheckout = Files.createDirectories(home.resolve("other-checkout/share"))
            val otherShim = Files.writeString(otherCheckout.resolve("splice-launch"), "#!/bin/sh\n")
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreignLink = Files.createSymbolicLink(bin.resolve("claude-splice"), otherShim)
            val lines = mutableListOf<String>()
            val cmd = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })

            assertTrue(cmd.install("--all", env = noEnv) is InstallResult.Linked)
            assertEquals(otherShim, foreignLink.readSymbolicLink(), "must not claim another checkout's splice-launch")
            assertTrue(lines.any { "left 'claude-splice' alone" in it }, "$lines")

            assertTrue(cmd.uninstall("--all", env = noEnv))
            assertTrue(foreignLink.isSymbolicLink(), "must not delete another checkout's splice-launch on uninstall")
            assertEquals(otherShim, foreignLink.readSymbolicLink())
        }
    }

    @Test
    fun `legacy topology mapping claude-splice never overwrites a foreign symlink`(@TempDir home: Path) {
        UserHome.within(home) {
            val cfg = Files.createDirectories(home.resolve(".config/splice"))
            Files.writeString(
                cfg.resolve("splice.toml"),
                """
                [daemon]
                control_port = 3096

                [providers.claude]
                dialect = "anthropic-passthrough"
                base_url = "https://x"
                auth = { kind = "client" }

                [heads.legacy-side]
                provider = "claude"
                port = 3099
                discovery_prefix = "claude-splice--"
                pinned_model = "m"
                [heads.legacy-side.claude]
                command = "claude-splice"
                """.trimIndent(),
            )
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreignTarget = Files.writeString(home.resolve("custom-claude-splice"), "#!/bin/sh\n")
            val foreignLink = Files.createSymbolicLink(bin.resolve("claude-splice"), foreignTarget)

            val lines = mutableListOf<String>()
            val result = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })
                .install("--all", env = noEnv)

            assertTrue(result is InstallResult.Linked, "$result")
            assertEquals(foreignTarget, foreignLink.readSymbolicLink(), "legacy topology must not clobber foreign link")
            assertTrue(lines.any { "left 'claude-splice' alone" in it }, "$lines")
        }
    }

    @Test
    fun `uninstall --all leaves a replaced splice admin symlink alone`(@TempDir home: Path) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val cmd = InstallCommand(TerminalOutput { }, TerminalOutput { })
            assertTrue(cmd.install("--all", env = noEnv) is InstallResult.Linked)

            val bin = home.resolve(".local/bin")
            val foreignAdmin = Files.writeString(home.resolve("other-splice"), "#!/bin/sh\n")
            val adminLink = bin.resolve("splice")
            Files.delete(adminLink)
            Files.createSymbolicLink(adminLink, foreignAdmin)

            val lines = mutableListOf<String>()
            val uninstaller = InstallCommand(TerminalOutput { lines += it }, TerminalOutput { })
            assertTrue(uninstaller.uninstall("--all", env = noEnv))
            assertTrue(adminLink.isSymbolicLink(), "replaced splice admin symlink must survive uninstall")
            assertEquals(foreignAdmin, adminLink.readSymbolicLink())
            assertFalse(Files.exists(bin.resolve("claude-splice"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `install --all links the other commands beside a foreign splice`(@TempDir home: Path) {
        UserHome.within(home) {
            val cfg = Files.createDirectories(home.resolve(".config/splice"))
            Files.writeString(
                cfg.resolve("splice.toml"),
                """
                [daemon]
                control_port = 3096

                [providers.codex]
                dialect = "openai-responses"
                base_url = "https://x"
                auth = { kind = "chatgpt-oauth" }

                [heads.claudex]
                provider = "codex"
                port = 3099
                discovery_prefix = "claude-codex--"
                pinned_model = "gpt-5.6-sol"
                """.trimIndent(),
            )
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
            val otherCheckout = Files.createDirectories(home.resolve("other-checkout/share"))
            val otherShim = Files.writeString(otherCheckout.resolve("splice-launch"), "#!/bin/sh\n")
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreignAdmin = Files.createSymbolicLink(bin.resolve("splice"), otherShim)

            val result = InstallCommand(TerminalOutput { }, TerminalOutput { }).install("--all", env = noEnv)

            assertEquals("splice", (result as InstallResult.Linked).left.single().command)
            assertEquals(otherShim, foreignAdmin.readSymbolicLink())
            assertTrue(bin.resolve("claudex").isSymbolicLink())
            assertTrue(bin.resolve("claude-splice").isSymbolicLink())
            val cmd = InstallCommand(TerminalOutput { }, TerminalOutput { })
            assertTrue(cmd.settle(result, noEnv) { _, _ -> true })
            assertTrue(cmd.runsShim("splice", noEnv))
            val backup = Files.newDirectoryStream(bin, "splice.before-splice-*").use { it.single() }
            assertEquals(otherShim, Files.readSymbolicLink(backup))
        }
    }

    @Test
    fun `uninstall isolates the entry atomically so a concurrent foreign replacement survives`(@TempDir home: Path) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val installed = InstallCommand(TerminalOutput { }, TerminalOutput { }).install("--all", env = noEnv)
            assertTrue(installed is InstallResult.Linked)
            val bin = home.resolve(".local/bin")
            val adminLink = bin.resolve("splice")
            val foreignTarget = Files.writeString(home.resolve("raced-foreign-splice"), "#!/bin/sh\n")
            val lines = mutableListOf<String>()
            val uninstaller = UninstallCommand(
                output = TerminalOutput { lines += it },
                errors = TerminalOutput { },
                preIsolate = UninstallPreIsolate { command, link ->
                    if (command == "splice" && link == adminLink) {
                        Files.delete(link)
                        Files.createSymbolicLink(link, foreignTarget)
                    }
                },
            )

            assertTrue(uninstaller.uninstall("--all", env = noEnv))
            assertTrue(adminLink.isSymbolicLink(), "concurrently replaced foreign symlink must survive uninstall")
            assertEquals(foreignTarget, adminLink.readSymbolicLink())
            assertFalse(Files.exists(bin.resolve("claude-splice"), NOFOLLOW_LINKS))
            assertTrue(lines.any { "left foreign 'splice' alone" in it }, "$lines")
        }
    }

    @Test
    fun `uninstall restores raced regular file via hardlink and preserves un-restorable directory with path notice`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            seedEmptyInstall(home)
            val installed = InstallCommand(TerminalOutput { }, TerminalOutput { }).install("--all", env = noEnv)
            assertTrue(installed is InstallResult.Linked)
            val bin = home.resolve(".local/bin")
            val adminLink = bin.resolve("splice")
            val sideLink = bin.resolve("claude-splice")
            val lines = mutableListOf<String>()
            val uninstaller = UninstallCommand(
                output = TerminalOutput { lines += it },
                errors = TerminalOutput { },
                preIsolate = UninstallPreIsolate { command, link ->
                    if (command == "splice" && link == adminLink) {
                        Files.delete(link)
                        Files.writeString(link, "#!/bin/sh\necho raced-regular-file\n")
                    } else if (command == "claude-splice" && link == sideLink) {
                        Files.delete(link)
                        Files.createDirectory(link)
                        Files.writeString(link.resolve("inside.txt"), "keep")
                    }
                },
            )

            assertTrue(uninstaller.uninstall("--all", env = noEnv))
            assertTrue(
                Files.isRegularFile(adminLink, NOFOLLOW_LINKS),
                "raced regular file must be restored via link(2)",
            )
            assertEquals("#!/bin/sh\necho raced-regular-file\n", Files.readString(adminLink))
            val preserved = Files.list(bin).use { stream ->
                stream.filter { it.fileName.toString().startsWith(".splice-uninstall-claude-splice-") }.toList()
            }
            assertEquals(1, preserved.size, "raced directory must be preserved intact: $lines")
            assertEquals("keep", Files.readString(preserved.single().resolve("inside.txt")))
            assertTrue(lines.any { "preserved at ${preserved.single()}" in it }, "$lines")
        }
    }

    @Test
    fun `relative symlink matching uses real file identity consistently across runsShim and SideBySideCliLink`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            val shim = seedEmptyInstall(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val relTarget = Path.of("../share/splice/splice-launch")
            val relLink = Files.createSymbolicLink(bin.resolve("splice"), relTarget)

            assertTrue(splice.storage.config.LauncherLinks().owns(relLink, shim))
            assertTrue(InstallLinker(TerminalOutput { }).runsShim("splice", noEnv))

            // A dot-dot path traversing a symlinked directory resolves to a DIFFERENT file on disk even though
            // lexical normalize() would falsely equal launchShim.
            val decoyRoot = Files.createDirectories(home.resolve("decoy-root/sub"))
            val decoyShare = Files.createDirectories(home.resolve("decoy-root/share/splice"))
            Files.writeString(decoyShare.resolve("splice-launch"), "#!/bin/sh\n")
            Files.createSymbolicLink(home.resolve(".local/symlink-dir"), decoyRoot.resolve("sub"))
            val trickyLink = Files.createSymbolicLink(
                bin.resolve("claude-splice"),
                Path.of("../symlink-dir/../../share/splice/splice-launch"),
            )

            assertFalse(
                splice.storage.config.LauncherLinks().owns(trickyLink, shim),
                "symlinked-directory dot-dot pointing to a different file must not be classified as owned",
            )
            assertFalse(InstallLinker(TerminalOutput { }).runsShim("claude-splice", noEnv))
        }
    }
}
