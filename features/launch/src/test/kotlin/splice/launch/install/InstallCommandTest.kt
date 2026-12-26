// NEW: splice install/uninstall (P5-CLI) — argv[0] symlink creation from the topology, against a
// fake HOME. Proves: install links ~/.local/bin/<command> -> the shared launch shim, uses the
// per-head command name, is idempotent (re-link over an existing symlink), never clobbers a real
// file, and uninstall removes the links.
package splice.launch.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.SHIM_VERSION
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink

class InstallCommandTest {

    // Hermetic env: the first real CI run failed on the runner's ambient XDG_CONFIG_HOME steering
    // configPath away from the redirected home. Every command call pins env to nothing.
    private val noEnv: (String) -> String? = { null }

    private fun withHome(home: Path, block: () -> Unit) {
        UserHome.within(home) {
            block()
        }
    }

    private fun seedTopology(home: Path) {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
        cfg.resolve("splice.toml").writeString(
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

            [heads.claudex.claude]
            command = "claudex"

            [heads.grok]
            provider = "codex"
            port = 3100
            discovery_prefix = "claude-grok--"
            pinned_model = "gpt-5.6-sol"
            """.trimIndent(),
        )
        // the shared launch shim the symlinks point at
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        share.resolve("splice-launch").writeString("#!/usr/bin/env bash\n")
    }

    @Test
    fun `a dangling name is kept in a backup and replaced automatically`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val gone = home.resolve("old-launcher")
            Files.createSymbolicLink(bin.resolve("grok"), gone)
            val command = installCommand()
            val linked = command.install("--all", noEnv) as InstallResult.Linked
            assertTrue(linked.left.isEmpty())
            assertTrue(command.runsShim("grok", noEnv))
            val backup = Files.newDirectoryStream(bin, "grok.before-splice-*").use { it.single() }
            assertEquals(gone, Files.readSymbolicLink(backup))
        }
    }

    @Test
    fun `uninstall restores the native program unless told to keep the wrap`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val binary = Files.writeString(home.resolve("real-claude"), "#!/bin/sh\n")
            binary.toFile().setExecutable(true)
            val cmd = Files.createSymbolicLink(bin.resolve("claude"), binary)
            val wrap = ClaudeOffSplice(noEnv, stdout)
            val command = installCommand()
            command.install("--all", noEnv)
            val shim = home.resolve(".local/share/splice/splice-launch")
            Files.delete(cmd)
            Files.createSymbolicLink(cmd, shim)
            assertEquals(0, wrap.run("use", listOf(binary.toString())))
            assertTrue(command.uninstall(null, noEnv, keepClaude = true))
            assertEquals(shim, Files.readSymbolicLink(cmd))
            assertTrue(command.uninstall(null, noEnv))
            assertEquals(binary, Files.readSymbolicLink(cmd))
        }
    }

    @Test
    fun `install links each head command to the shared shim`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            installCommand().install("--all", env = noEnv)
            val bin = home.resolve(".local").resolve("bin")
            val claudex = bin.resolve("claudex")
            val grok = bin.resolve("grok")
            assertTrue(claudex.isSymbolicLink())
            assertTrue(grok.isSymbolicLink()) // head key when no command override
            assertTrue(claudex.readSymbolicLink().toString().endsWith("splice-launch"))
        }
    }

    @Test
    fun `install a single head only`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            installCommand().install("claudex", env = noEnv)
            val bin = home.resolve(".local").resolve("bin")
            assertTrue(bin.resolve("claudex").isSymbolicLink())
            assertFalse(Files.exists(bin.resolve("grok"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `install keeps a real file unless its name is given to replace`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            installCommand().install("claudex", env = noEnv)
            installCommand().install("claudex", env = noEnv) // re-run: replaces the symlink, no error
            assertTrue(home.resolve(".local/bin/claudex").isSymbolicLink())
            val bin = home.resolve(".local").resolve("bin")
            bin.resolve("grok").writeString("real file")
            val linked = installCommand().install("grok", env = noEnv) as InstallResult.Linked
            assertEquals("grok", linked.left.single().command)
            assertFalse(bin.resolve("grok").isSymbolicLink())
            assertEquals("real file", Files.readString(bin.resolve("grok")))
            installCommand().install("grok", noEnv, setOf("grok"))
            assertTrue(bin.resolve("grok").isSymbolicLink())
            val saved = Files.newDirectoryStream(bin, "grok.before-splice-*").use { it.single() }
            assertEquals("real file", Files.readString(saved))
        }
    }

    @Test
    fun `install links free names before asking about a real file`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            val bin = home.resolve(".local").resolve("bin")
            Files.createDirectories(bin)
            bin.resolve("grok").writeString("real file")

            val command = installCommand()
            val linked = command.install("--all", noEnv) as InstallResult.Linked
            assertFalse(command.settle(linked, noEnv) { _, default -> default })
            assertTrue(Files.exists(bin.resolve("claudex"), NOFOLLOW_LINKS))
            assertTrue(Files.exists(bin.resolve("splice"), NOFOLLOW_LINKS))
            assertEquals("real file", Files.readString(bin.resolve("grok")))
        }
    }

    @Test
    fun `install refuses to create dangling wrappers when the shared shim is missing`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            Files.delete(shimPath(home))

            assertTrue(installCommand().install("--all", env = noEnv) is InstallResult.Refused)

            assertFalse(Files.exists(home.resolve(".local/bin/claudex"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `uninstall removes the links`(@TempDir home: Path) {
        withHome(home) {
            seedTopology(home)
            installCommand().install("--all", env = noEnv)
            installCommand().uninstall("--all", env = noEnv)
            val bin = home.resolve(".local").resolve("bin")
            assertFalse(Files.exists(bin.resolve("claudex"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(bin.resolve("grok"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(bin.resolve("splice"), NOFOLLOW_LINKS))
        }
    }

    /** The Claude head keyed `claude`, beside Claude Code's own `claude` link in bin, pointing at its own binary. */
    private fun seedClaudeHead(home: Path): Path {
        seedTopology(home)
        val toml = home.resolve(".config").resolve("splice").resolve("splice.toml")
        toml.writeString(
            Files.readString(toml) + "\n\n" +
                """
                [heads.claude]
                provider = "codex"
                port = 3101
                discovery_prefix = "claude-own--"
                pinned_model = "gpt-5.6-sol"
                """.trimIndent(),
        )
        val versions = home.resolve(".local").resolve("share").resolve("claude").resolve("versions")
        Files.createDirectories(versions)
        val real = versions.resolve("2.1.322")
        real.writeString("#!/bin/sh\n")
        val bin = home.resolve(".local").resolve("bin")
        Files.createDirectories(bin)
        return Files.createSymbolicLink(bin.resolve("claude"), real)
    }

    @Test
    fun `uninstall never removes Claude Code's own claude`(@TempDir home: Path) {
        withHome(home) {
            val claude = seedClaudeHead(home)
            val real = claude.readSymbolicLink()
            installCommand().uninstall("--all", env = noEnv)
            installCommand().uninstall("claude", env = noEnv)
            assertTrue(claude.isSymbolicLink())
            assertEquals(real, claude.readSymbolicLink())
        }
    }

    @Test
    fun `installing the claude head refuses while claude is not wrapped`(@TempDir home: Path) {
        withHome(home) {
            val claude = seedClaudeHead(home)
            val real = claude.readSymbolicLink()
            val result = installCommand().install("claude", env = noEnv)
            assertTrue(result is InstallResult.Refused)
            assertEquals(real, claude.readSymbolicLink())
        }
    }

    private fun shimPath(home: Path): Path =
        home.resolve(".local").resolve("share").resolve("splice").resolve("splice-launch")

    private fun writeShim(home: Path, contents: String) {
        val shim = shimPath(home)
        Files.createDirectories(shim.parent)
        shim.writeString(contents)
    }

    @Test
    fun `installedShimVersion returns null when no shim is installed`(@TempDir home: Path) {
        withHome(home) {
            assertNull(InstallShim().installedShimVersion(env = noEnv))
        }
    }

    @Test
    fun `installedShimVersion extracts the SPLICE_SHIM_VERSION marker`(@TempDir home: Path) {
        withHome(home) {
            writeShim(
                home,
                """
                #!/usr/bin/env node
                "use strict";
                const SPLICE_SHIM_VERSION = "shim-1";
                console.log("hi")
                """.trimIndent(),
            )
            assertEquals("shim-1", InstallShim().installedShimVersion(env = noEnv))
        }
    }

    @Test
    fun `installedShimVersion extracts the marker of the POSIX sh shim`(@TempDir home: Path) {
        withHome(home) {
            writeShim(home, "#!/bin/sh\nSPLICE_GATEWAY_VERSION=\"0.4.0\"\nSPLICE_SHIM_VERSION=\"shim-19\"\n")
            assertEquals("shim-19", InstallShim().installedShimVersion(env = noEnv))
        }
    }

    @Test
    fun `shimStalenessWarning is null when the marker matches SHIM_VERSION`(@TempDir home: Path) {
        withHome(home) {
            writeShim(home, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
            assertNull(InstallShim().shimStalenessWarning(env = noEnv))
        }
    }

    // V4-220 item 4: the remedy named is one that WRITES the shim. `splice install` only links wrappers
    // onto the shim already there (InstallLinker), so a warning naming it left the shim as stale as it was.
    private fun refreshedByReinstall(warning: String): Boolean =
        warning.contains("./install.sh") && !warning.contains("splice install")

    @Test
    fun `shimStalenessWarning warns when the marker is stale or missing`(@TempDir home: Path) {
        withHome(home) {
            writeShim(home, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"shim-0\";\n")
            val stale = InstallShim().shimStalenessWarning(env = noEnv)
            assertTrue(stale != null && stale.contains("STALE") && refreshedByReinstall(stale), stale)
        }
        withHome(home) {
            writeShim(home, "#!/usr/bin/env bash\necho no marker here\n")
            val missing = InstallShim().shimStalenessWarning(env = noEnv)
            assertTrue(missing != null && missing.contains("STALE") && refreshedByReinstall(missing), missing)
        }
    }

    @Test
    fun `shimStalenessWarning is null when no shim file exists at all`(@TempDir home: Path) {
        withHome(home) {
            assertNull(InstallShim().shimStalenessWarning(env = noEnv))
        }
    }
}

/** The verbs as app wires them — stdout for progress, stderr for refusals — so capture() reads both. */

/** The sentence of a refused install; fails the test when the install was anything else. */
private fun refusal(result: InstallResult): String = (result as InstallResult.Refused).sentence

private fun installCommand() = InstallCommand(stdout, TerminalOutput(System.err::println))

private val stdout = TerminalOutput(::println)

private fun Path.writeString(s: String) {
    Files.writeString(this, s)
}

// DR-67 in its own class: the precheck cannot see a file that appears between it and the claim.
// The WrapperClaim seam interleaves that creator deterministically on the production path
// (SymlinkOp precedent): the exclusive claim must LOSE loud and never eat the foreign file —
// the old staged ATOMIC_MOVE + REPLACE_EXISTING replaced whatever sat at the name by move time.
class InstallLinkerClaimTest {

    private val noEnv: (String) -> String? = { null }

    private fun withHome(home: java.nio.file.Path, block: () -> Unit) {
        UserHome.within(home) {
            block()
        }
    }

    @Test
    fun `a foreign file appearing between check and claim wins`(@TempDir home: Path) = withHome(home) {
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        share.resolve("splice-launch").writeString("#!/usr/bin/env bash\n")
        val link = home.resolve(".local").resolve("bin").resolve("splice")
        val foreign = "#!/bin/sh # operator wrapper - must survive\n"
        val interleaving = WrapperClaim { l, target ->
            Files.createDirectories(l.parent)
            l.writeString(foreign)
            ExclusiveSymlinkClaim(l, target)
        }
        val linker = InstallLinker(stdout, claim = interleaving)
        assertTrue(linker.link("splice", noEnv) is CommandLink.Failed)
        assertEquals(foreign, Files.readString(link), "the foreign wrapper must survive the lost claim")
        assertFalse(link.isSymbolicLink(), "the name must not have been retargeted")
    }

    @Test
    fun `an existing foreign wrapper symlink is refused without replacing it`(@TempDir home: Path) = withHome(home) {
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        share.resolve("splice-launch").writeString("#!/usr/bin/env bash\n")
        val bin = home.resolve(".local").resolve("bin")
        Files.createDirectories(bin)
        val foreign = home.resolve("other-checkout/splice-launch")
        Files.createDirectories(foreign.parent)
        foreign.writeString("#!/bin/sh\n")
        Files.createSymbolicLink(bin.resolve("splice"), foreign)
        val refused = (InstallLinker(stdout).link("splice", noEnv) as CommandLink.Taken).reason
        assertTrue(refused.contains("not splice"), refused)
        assertFalse('—' in refused, refused)
        assertEquals(foreign, bin.resolve("splice").readSymbolicLink())
    }

    @Test
    fun `a failed claim on an absent wrapper refuses cleanly without em-dash`(@TempDir home: Path) = withHome(home) {
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        share.resolve("splice-launch").writeString("#!/usr/bin/env bash\n")
        val bin = home.resolve(".local").resolve("bin")
        Files.createDirectories(bin)
        val failing = WrapperClaim { _, _ -> throw java.io.IOException("disk full") }
        val failed = InstallLinker(stdout, claim = failing).link("splice", noEnv)
        val refused = (failed as CommandLink.Failed).reason
        // V4-220: the console's add shows an install refusal verbatim (saved.wrapper.error): no em-dash.
        assertFalse('—' in refused, refused)
        assertFalse(Files.exists(bin.resolve("splice"), NOFOLLOW_LINKS))
    }
}

// DR-74 (invariant audit): the shim pre-flight used bare Files.exists(), which reads a dangling
// link, an untraversable parent, and an inaccessible shim all as "not installed" — telling the
// operator to reinstall through what is actually a permissions problem.
class InstallShimPresenceTest {

    private fun layoutEnv(tmp: java.nio.file.Path) = splice.core.util.EnvReader { name ->
        mapOf(
            "SPLICE_SHARE_DIR" to tmp.resolve("share").toString(),
            "SPLICE_BIN_DIR" to tmp.resolve("bin").toString(),
        )[name]
    }

    @Test
    fun `an unreadable shim aborts naming access, not reinstall`(@TempDir tmp: java.nio.file.Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        val denied = java.nio.file.attribute.PosixFilePermissions.fromString("---------")
        val restored = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        Files.setPosixFilePermissions(share, denied)
        val failure = try {
            refusal(InstallLinker(stdout).install(null, layoutEnv(tmp)))
        } finally {
            Files.setPosixFilePermissions(share, restored)
        }
        assertTrue(failure.contains("fix access"), failure)
        assertFalse('—' in failure, failure)
    }

    @Test
    fun `a genuinely missing shim keeps the install-sh remedy`(@TempDir tmp: java.nio.file.Path) {
        val failure = refusal(InstallLinker(stdout).install(null, layoutEnv(tmp)))
        assertTrue(failure.contains("run install.sh"), failure)
    }

    // DR-85 (batches 6+7 review): a DANGLING splice-launch stats as NoSuch while its NOFOLLOW
    // entry exists — the two-way classification called that "unreadable — fix access, not
    // reinstall", forbidding exactly the reinstall a dangling link needs. Third state.
    @Test
    fun `a dangling shim names the dangling state and the reinstall remedy`(@TempDir tmp: java.nio.file.Path) {
        val share = Files.createDirectories(tmp.resolve("share"))
        Files.createSymbolicLink(share.resolve("splice-launch"), share.resolve("gone-target"))
        val failure = refusal(InstallLinker(stdout).install(null, layoutEnv(tmp)))
        assertTrue(failure.contains("dangling"), failure)
        assertTrue(failure.contains("install.sh"), failure)
        assertFalse('—' in failure, failure)
    }
}

// DR-101: `uninstall --all` with a topology it cannot read must never silently shrink to the
// self-link — pre-fix the fallback was listOfNotNull("--all"), so head wrappers stayed installed
// while the command exited 0 saying nothing. Corrupt config: refuse loudly, nonzero. Genuinely
// ABSENT config (NoSuchFileException — the positive absence evidence): self-link only, but SAID.
class UninstallUnreadableTopologyTest {

    private val noEnv: (String) -> String? = { null }

    private fun withHome(home: Path, block: () -> Unit) {
        UserHome.within(home) {
            block()
        }
    }

    private fun capture(block: () -> Boolean): Triple<Boolean, String, String> {
        val outBuf = java.io.ByteArrayOutputStream()
        val errBuf = java.io.ByteArrayOutputStream()
        val out = System.out
        val err = System.err
        System.setOut(java.io.PrintStream(outBuf, true))
        System.setErr(java.io.PrintStream(errBuf, true))
        return try {
            Triple(block(), outBuf.toString(), errBuf.toString())
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
    }

    private fun seedInstalled(home: Path) {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
        cfg.resolve("splice.toml").writeString(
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

            [heads.claudex.claude]
            command = "claudex"
            """.trimIndent(),
        )
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        share.resolve("splice-launch").writeString("#!/usr/bin/env bash\n")
        installCommand().install("--all", env = noEnv)
    }

    @Test
    fun `uninstall finds owned links with corrupt topology`(@TempDir home: Path) {
        withHome(home) {
            seedInstalled(home)
            home.resolve(".config/splice/splice.toml").writeString("[heads.claudex\nnot toml at all")
            assertTrue(installCommand().uninstall("--all", env = noEnv))
            assertFalse(home.resolve(".local/bin/claudex").isSymbolicLink())
        }
    }

    @Test
    fun `absent topology removes every owned link`(@TempDir home: Path) {
        withHome(home) {
            seedInstalled(home)
            Files.delete(home.resolve(".config/splice/splice.toml"))
            val (ok, _, _) = capture { installCommand().uninstall("--all", env = noEnv) }
            assertTrue(ok, "a fresh box with no config is not a failure")
            assertFalse(Files.exists(home.resolve(".local/bin/splice"), NOFOLLOW_LINKS))
            assertFalse(home.resolve(".local/bin/claudex").isSymbolicLink())
        }
    }
}

// DR-169 (grok-splice source sweep, confirmed by reading InstallLinker): a wrapper command is
// head.claude.command or the head key — an unsanitized TOML string — and bin.resolve honoured
// whatever it held. A leading ../ normalized OUT of bin and an absolute value discarded bin
// entirely, so install CREATED and uninstall DELETED symlinks anywhere the user could write.
// requireReplaceableLink only ever asked whether the entry was a symlink, never where it was.
//
// Its own class: InstallCommandTest is the happy-path suite and this is a containment law, which
// is also why every arm asserts on the FILESYSTEM OUTSIDE bin rather than on the verb's return.
class InstallContainmentTest {

    private val noEnv: (String) -> String? = { null }

    private fun withHome(home: Path, block: () -> Unit) {
        UserHome.within(home) {
            block()
        }
    }

    /** A topology whose single head carries [command] as its wrapper name. */
    private fun seedWithCommand(home: Path, command: String) {
        val cfg = home.resolve(".config").resolve("splice")
        Files.createDirectories(cfg)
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

            [heads.claudex.claude]
            command = "$command"
            """.trimIndent(),
        )
        val share = home.resolve(".local").resolve("share").resolve("splice")
        Files.createDirectories(share)
        Files.writeString(share.resolve("splice-launch"), "#!/usr/bin/env bash\n")
    }

    @Test
    fun `a relative escape in a wrapper command is refused, creating nothing`(@TempDir home: Path) {
        withHome(home) {
            seedWithCommand(home, "../escaped")
            installCommand().install("--all", env = noEnv)
            assertTrue(home.resolve(".local/bin/splice").isSymbolicLink())
            // The assertion is the filesystem, not the exception: bin's PARENT is where ../escaped
            // lands, and before DR-169 a symlink appeared there.
            val outside = home.resolve(".local").resolve("escaped")
            assertFalse(Files.exists(outside, NOFOLLOW_LINKS), "nothing may be created outside bin")
        }
    }

    @Test
    fun `an absolute wrapper command is refused, creating nothing`(@TempDir home: Path) {
        withHome(home) {
            val target = home.resolve("absolute-escape")
            seedWithCommand(home, target.toString())
            installCommand().install("--all", env = noEnv)
            assertTrue(home.resolve(".local/bin/splice").isSymbolicLink())
            // bin.resolve(absolute) discards bin altogether, so this one never went near it.
            assertFalse(Files.exists(target, NOFOLLOW_LINKS), "an absolute command must not be claimed")
        }
    }

    @Test
    fun `uninstall refuses an escaping arg and leaves the outside link alone`(@TempDir home: Path) {
        withHome(home) {
            // No topology at all, which is the path that hands the operator's string through
            // verbatim (DR-101: the operator named the link, the topology only disambiguates).
            val bin = home.resolve(".local").resolve("bin")
            Files.createDirectories(bin)
            val victimTarget = home.resolve("victim-target")
            Files.writeString(victimTarget, "sentinel")
            val outsideLink = home.resolve(".local").resolve("escaped")
            Files.createSymbolicLink(outsideLink, victimTarget)

            assertFalse(installCommand().uninstall("../escaped", env = noEnv), "the verb must report failure")

            assertTrue(Files.exists(outsideLink, NOFOLLOW_LINKS), "a link outside bin must survive uninstall")
        }
    }
}
