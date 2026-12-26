// NEW: V4-129 (FEATURES.md 4.12: "Doctor reports the mode") — DoctorProbes' claude-head check,
// pinned directly (not through the full prerequisiteChecks(), which also runs the real java/claude/
// gh probes — slow and environment-dependent, and not what this row's contract is about). Nov 30,
// 2026: rewritten with the row, which was named `claude-head` and said a head mode ("separate",
// "wrapped"); it now says what the `claude` on PATH is.
package splice.diagnostics.doctor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class DoctorClaudeHeadCheckTest {

    private fun probes(home: Path, bin: Path, share: Path) = DoctorProbes(
        runningJar = DoctorTestPorts.noJar,
        wrappedHead = WrappedHead(
            home = home,
            installPaths = InstallPaths(binOverride = bin, shareOverride = share),
            stateStore = WrapStateStore(file = home.resolve("state/claude-head-wrap.json")),
        ),
    )

    @Test
    fun `a claude on PATH splice has not wrapped is said as Claude Code's own`(@TempDir home: Path) {
        val bin = home.resolve("bin").also { Files.createDirectories(it) }
        val share = home.resolve("share").also { Files.createDirectories(it) }
        val real = bin.resolve("claude").also { it.writeText("#!/bin/sh\n") }
        val check = probes(home, bin, share).claudeHeadModeCheck()
        assertEquals("claude on PATH", check.name)
        assertEquals(CheckStatus.INFO, check.status)
        assertTrue(check.detail.startsWith("Claude Code's own, not wrapped"), check.detail)
        assertTrue(check.detail.contains(real.toRealPath().toString()), check.detail)
    }

    @Test
    fun `a lost wrapped claude gives the command to choose its program`(@TempDir home: Path) {
        val bin = home.resolve("bin").also { Files.createDirectories(it) }
        val share = home.resolve("share").also { Files.createDirectories(it) }
        bin.resolve("claude").also { Files.createSymbolicLink(it, home.resolve("real").also { r -> r.writeText("x") }) }
        val shim = share.resolve("splice-launch").also { it.writeText("shim") }
        Files.delete(bin.resolve("claude"))
        Files.createSymbolicLink(bin.resolve("claude"), shim)
        val check = probes(home, bin, share).claudeHeadModeCheck()
        assertEquals(CheckStatus.WARN, check.status)
        assertEquals("splice claude use", check.fix)
    }
}
