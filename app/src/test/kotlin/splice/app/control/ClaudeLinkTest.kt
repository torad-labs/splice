// NEW: claude-door-link (Nov 29, 2026). What `splice claude door` is answered about linking `claude`, which the command
// prints as `splice: <said>.` with exit 0, or `splice claude: <why>` with exit 1: where the link is and the Claude Code
// it starts, or why there is none, with nothing changed. A home with no `claude` in its bin folder was told
// "claude is on the door now" with exit 0 while nothing was linked.
package splice.app.control

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.core.wire.HttpStatus
import splice.desktop.setup.DesktopAct
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class ClaudeLinkTest(@param:TempDir private val temp: Path) {
    // why: a Mac's temp folder is under /var, a link to /private/var; the wrap compares real paths
    private val home = temp.toRealPath()
    private val bin = home.resolve(".local/bin")
    private val share = home.resolve(".local/share/splice").createDirectories()
    private val npmBin = home.resolve("npm/bin").createDirectories()
    private val wrap = WrappedHead(
        home,
        InstallPaths(binOverride = bin, shareOverride = share, envReader = { null }),
        WrapStateStore(home.resolve("state/claude-head-wrap.json")),
    )
    private val link = ClaudeLink { wrap }

    init {
        share.resolve("splice-launch").writeText("#!/bin/sh\n")
    }

    @Test
    fun `a Claude Code installed elsewhere on PATH is linked in the bin folder, and the answer says where`() {
        val npm = npmBin.resolve("claude").also {
            it.writeText("#!/usr/bin/env node\n")
            it.toFile().setExecutable(true)
        }

        val done = link.link("$bin:$npmBin:/usr/bin")

        assertTrue(done is DesktopAct.Done, "$done")
        assertEquals(
            "`claude` at ${bin.resolve("claude")} is linked to splice now, and starts Claude Code at $npm",
            (done as DesktopAct.Done).said,
        )
        val again = link.link("$bin:$npmBin") as DesktopAct.Done
        assertEquals("`claude` at ${bin.resolve("claude")} is splice's, and starts Claude Code at $npm", again.said)
    }

    @Test
    fun `another claude first on PATH does not stop the link, and the answer says what this shell still runs`() {
        val npm = npmBin.resolve("claude").also {
            it.writeText("#!/usr/bin/env node\n")
            it.toFile().setExecutable(true)
        }

        val done = link.link("$npmBin:$bin") as DesktopAct.Done

        assertTrue(Files.isSymbolicLink(bin.resolve("claude")))
        assertEquals(
            "`claude` at ${bin.resolve("claude")} is linked to splice now, and starts Claude Code at $npm; " +
                "but `claude` in this shell is still $npm, as PATH reads $npmBin before $bin: run " +
                "`export PATH=\"$bin:\$PATH\"`, and put that line in your shell's profile to keep it",
            done.said,
        )
        val again = link.link("$npmBin:$bin") as DesktopAct.Done
        assertTrue(again.said.startsWith("`claude` at ${bin.resolve("claude")} is splice's"), again.said)
        assertTrue("still $npm" in again.said, again.said)
    }

    @Test
    fun `with no Claude Code anywhere the move is refused with what to install, and nothing is linked`() {
        val refused = link.link("$bin:$npmBin")

        assertTrue(refused is DesktopAct.Refused, "$refused")
        refused as DesktopAct.Refused
        assertEquals(HttpStatus.CONFLICT, refused.status)
        assertTrue(refused.why.startsWith("`claude` is not linked to splice: no `claude` is on your PATH"), refused.why)
        assertTrue("install Claude Code" in refused.why && refused.why.endsWith("nothing was changed"), refused.why)
        assertFalse(Files.exists(bin.resolve("claude"), NOFOLLOW_LINKS))
    }
}
