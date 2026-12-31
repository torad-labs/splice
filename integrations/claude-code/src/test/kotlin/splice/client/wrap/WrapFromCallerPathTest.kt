// NEW: claude-door-link (Nov 29, 2026). `splice claude door` sends its shell's PATH, and the wrap goes by it: a Claude
// Code installed outside the install's bin folder (npm, Homebrew, a version manager) is linked there and unwrapped
// back to nothing, and a wrap with no Claude Code to start, or one the shell would never reach, is refused with
// nothing written. Each case reads the files a person would find afterwards.
package splice.client.wrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.writeText

class WrapFromCallerPathTest {

    /** A Claude Code a package manager put at `<home>/brew/bin/claude`, as a link into its own folder. */
    private fun brewClaude(rig: WrapRig): Path {
        val cellar = rig.home.resolve("brew/Caskroom/claude-code/2.1.330").createDirectories().resolve("claude")
        cellar.writeText("#!/bin/sh\n")
        cellar.toFile().setExecutable(true)
        val bin = rig.home.resolve("brew/bin").createDirectories()
        return Files.createSymbolicLink(bin.resolve("claude"), cellar)
    }

    private fun path(vararg dirs: Path) = CallerPath(dirs.joinToString(":"))

    @Test
    fun `a claude elsewhere on PATH is linked in the bin folder, and unwrap leaves the bin folder as it was`(
        @TempDir temp: Path,
    ) {
        val rig = WrapRig(temp)
        val brew = brewClaude(rig)
        Files.delete(rig.bin)

        val result = rig.head.wrap(path(rig.bin, brew.parent))

        assertTrue(result is WrapResult.Ok, "$result")
        assertEquals(rig.shim, rig.cmd.readSymbolicLink(), "the bin folder's claude is splice's launcher")
        val state = (rig.stateStore.read() as StoredWrap.Present).state
        assertEquals(brew.toString(), state.realBinaryPath, "a launch starts the claude PATH ran, as PATH spells it")
        assertEquals(ClaudeToRun.Wrapped(brew.toString()), rig.head.claude())

        assertFalse(rig.head.unwrap().status.isWrapped)
        assertFalse(Files.exists(rig.cmd, NOFOLLOW_LINKS), "nothing was there before")
        assertTrue(brew.exists(), "the package manager's claude is untouched")
        assertTrue(rig.stateStore.read() is StoredWrap.Absent)
    }

    @Test
    fun `choosing another program after a PATH wrap still restores PATH lookup on unwrap`(@TempDir temp: Path) {
        val rig = WrapRig(temp)
        val brew = brewClaude(rig)
        assertTrue(rig.head.wrap(path(rig.bin, brew.parent)) is WrapResult.Ok)
        assertTrue(rig.head.use(rig.realBinary) is WrapResult.Ok)
        assertEquals(ClaudeToRun.Wrapped(rig.realBinary.toString()), rig.head.claude())

        rig.head.unwrap()

        assertFalse(Files.exists(rig.cmd, NOFOLLOW_LINKS))
        assertEquals(ClaudeToRun.ThroughPath, rig.head.claude())
        assertTrue(brew.exists())
    }

    @Test
    fun `a bin folder PATH reads after another claude is still linked, with the line that puts it first`(
        @TempDir temp: Path,
    ) {
        val rig = WrapRig(temp)
        val brew = brewClaude(rig)
        rig.linkCmdToReal()
        val shell = path(brew.parent, rig.bin)

        val result = rig.head.wrap(shell)

        assertTrue(result is WrapResult.Ok, "$result")
        assertEquals(rig.share.resolve("splice-launch"), rig.cmd.readSymbolicLink())
        val said = shell.passesOver(rig.cmd).orEmpty()
        assertTrue("still $brew" in said && "export PATH=\"${rig.bin}:\$PATH\"" in said, said)
    }

    @Test
    fun `a bin folder not on PATH is still linked, with the line that adds it`(@TempDir temp: Path) {
        val rig = WrapRig(temp)
        rig.linkCmdToReal()
        val shell = path(rig.home.resolve("usr/bin"))

        val result = rig.head.wrap(shell)

        assertTrue(result is WrapResult.Ok, "$result")
        val said = shell.passesOver(rig.cmd).orEmpty()
        assertTrue("${rig.bin} is not on this shell's PATH" in said, said)
        assertTrue("export PATH=\"${rig.bin}:\$PATH\"" in said, said)
    }
}
