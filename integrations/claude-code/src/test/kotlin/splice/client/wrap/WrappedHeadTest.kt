// NEW: V4-129 — WrappedHead's wrap/unwrap orchestration: the shim swap and the shadowed-symlink
// preservation. V4-445: wrap and unwrap never touch the vanilla ~/.claude.json and ~/.claude, which the
// tests below pin byte for byte. Every fixture is a
// real filesystem under @TempDir (no fakes for Files.* — the safety property under test IS the
// filesystem sequencing), with InstallPaths and WrapStateStore pointed at temp subdirectories so no
// test touches the real ~/.local/bin or ~/.claude-codey/state.
package splice.client.wrap

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.InstallPaths
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.writeText

class WrappedHeadTest {

    @Test
    fun `unwrapped status reports separate and the real path claude resolves to`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        val status = rig.head.status()
        assertEquals("separate", status.mode)
        assertEquals(rig.realBinary.toRealPath().toString(), status.resolvesTo)
        assertEquals(rig.shim.toString(), status.shimPath)
    }

    @Test
    fun `status with no claude on PATH at all reports separate with a null resolution`(@TempDir home: Path) {
        val rig = WrapRig(home)
        val status = rig.head.status()
        assertEquals("separate", status.mode)
        assertEquals(null, status.resolvesTo)
    }

    @Test
    fun `wrap preserves the shadowed symlink target, plants the real binary in state, and swaps the shim in`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        val vanilla = VanillaState(home)

        val result = rig.head.wrap()
        assertTrue(result is WrapResult.Ok, "$result")
        result as WrapResult.Ok
        assertEquals("wrapped", result.status.mode)
        assertEquals(rig.realBinary.toString(), result.status.realBinaryPath)

        // The command now resolves to the shim, not the real binary.
        assertTrue(rig.cmd.isSymbolicLink())
        assertEquals(rig.shim.toRealPath(), rig.cmd.toRealPath())

        // The shadowed target survived byte-for-byte in state, for unwrap to restore exactly.
        val state = rig.stateStore.read().state!!
        assertEquals(rig.realBinary.toString(), state.shadowedSymlinkTarget)
        assertEquals(rig.realBinary.toString(), state.realBinaryPath)
        assertEquals(
            """{"home":"${rig.home}","state_dir":"${rig.home.resolve("state")}"}""",
            rig.share.resolve("splice-launch-owner.json").readText().trim(),
        )
        assertEquals(
            setOf(OWNER_READ, OWNER_WRITE),
            Files.getPosixFilePermissions(rig.share.resolve("splice-launch-owner.json")),
        )

        // V4-445: the operator's own state is where it was, byte for byte, and wrap added nothing to it.
        vanilla.assertUntouched()
        assertEquals("", state.settingsBackupPath, "there is nothing to back up when nothing is written")
    }

    @Test
    fun `reconcile backfills an older wrap owner without changing its binary or command`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val owner = rig.share.resolve("splice-launch-owner.json")
        Files.delete(owner)
        val state = rig.stateStore.read()
        assertEquals(ReconcileResult.Intact, rig.head.reconcile())
        assertEquals(state, rig.stateStore.read())
        assertEquals(rig.shim.toRealPath(), rig.cmd.toRealPath())
        assertEquals(
            """{"home":"${rig.home}","state_dir":"${rig.home.resolve("state")}"}""",
            owner.readText().trim(),
        )
        Files.setPosixFilePermissions(owner, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"))
        assertEquals(ReconcileResult.Intact, rig.head.reconcile())
        assertEquals(setOf(OWNER_READ, OWNER_WRITE), Files.getPosixFilePermissions(owner))
    }

    @Test
    fun `wrap publishes all owner selectors before swapping the command`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        val profile = mapOf(
            "SPLICE_CONFIG" to home.resolve("custom.toml").toString(),
            "XDG_CONFIG_HOME" to home.resolve("xdg").toString(),
            "SPLICE_CONTROL_PORT" to "4500",
            "CONTROL_PROXY_PORT" to "4501",
        )
        val paths = InstallPaths(binOverride = rig.bin, shareOverride = rig.share, envReader = profile::get)
        val wrap = WrappedHead(
            home = home,
            installPaths = paths,
            stateStore = rig.stateStore,
            symlink = { link, target ->
                val owner = Json.parseToJsonElement(rig.share.resolve("splice-launch-owner.json").readText()).jsonObject
                assertEquals(JsonObject(profile.mapValues { JsonPrimitive(it.value) }), owner["selectors"])
                Files.createSymbolicLink(link, target)
            },
        )
        assertTrue(wrap.wrap() is WrapResult.Ok)
    }

    @Test
    fun `wrap refuses when the shim is not installed`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        Files.delete(rig.shim)
        val result = rig.head.wrap()
        assertTrue(result is WrapResult.Refused, "$result")
    }

    @Test
    fun `wrap again succeeds when already wrapped`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val second = rig.head.wrap()
        assertTrue(second is WrapResult.Ok)
    }

    @Test
    fun `wrap refuses a real file at the command path rather than overwriting it`(@TempDir home: Path) {
        val rig = WrapRig(home)
        val own = "#!/bin/sh\necho not a symlink\n"
        rig.cmd.writeText(own)
        val result = rig.head.wrap()
        assertTrue(result is WrapResult.Refused, "$result")
        assertTrue((result as WrapResult.Refused).reason.contains("not a symlink"), result.reason)
        assertFalse(rig.cmd.isSymbolicLink(), "the real file must survive a refused wrap untouched")
        assertEquals(own, rig.cmd.readText(), "byte for byte")
    }

    @Test
    fun `wrap refuses a dangling shadowed link rather than wrapping over a broken install`(@TempDir home: Path) {
        val rig = WrapRig(home)
        Files.createSymbolicLink(rig.cmd, home.resolve("nowhere"))
        val result = rig.head.wrap()
        assertTrue(result is WrapResult.Refused, "$result")
        assertTrue((result as WrapResult.Refused).reason.contains("dangling"), result.reason)
    }

    @Test
    fun `unwrap restores the exact prior symlink target and clears state, the vanilla state untouched`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        val vanilla = VanillaState(home)

        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val result = rig.head.unwrap()
        assertFalse(result.status.isWrapped)
        assertEquals("separate", result.status.mode)

        assertTrue(rig.cmd.isSymbolicLink())
        assertEquals(rig.realBinary, rig.cmd.readSymbolicLink())
        vanilla.assertUntouched()
        assertTrue(rig.stateStore.read() is StoredWrap.Absent, "the state is cleared")
    }

    @Test
    fun `legacy unwrap restores settings without consuming its backup, and tries again when it could not`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val vanilla = home.resolve(".claude").createDirectories()
        val backup = vanilla.resolve("settings.json.splice-wrap-backup-1")
        backup.writeText("""{"before":"wrap"}""")
        vanilla.resolve("settings.json").writeText("""{"rewritten":"by the old wrap"}""")
        rig.stateStore.write(rig.stateStore.read().state!!.copy(settingsBackupPath = backup.toString()))

        // a folder that cannot be searched does not say the backup is gone, so the settings in use stay
        val hidden = home.resolve("hidden").createDirectories()
        val state = rig.stateStore.read().state!!
        rig.stateStore.write(state.copy(settingsBackupPath = Files.copy(backup, hidden.resolve("old")).toString()))
        Files.setPosixFilePermissions(hidden, emptySet())
        try {
            assertThrows(AccessDeniedException::class.java) { rig.head.unwrap() }
        } finally {
            Files.setPosixFilePermissions(hidden, setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE))
        }
        assertEquals("""{"rewritten":"by the old wrap"}""", vanilla.resolve("settings.json").readText())
        assertEquals(rig.realBinary, rig.cmd.readSymbolicLink(), "claude already runs directly")

        assertFalse(rig.head.unwrap().status.isWrapped)
        assertTrue(rig.stateStore.read() is StoredWrap.Absent, "the state goes once the backup is back")
        assertEquals("""{"before":"wrap"}""", vanilla.resolve("settings.json").readText())
        assertTrue(backup.exists(), "the legacy backup survives an interrupted unwrap and its retry")
        assertEquals("""{"before":"wrap"}""", backup.readText(), "the retained backup keeps its original contents")
    }

    @Test
    fun `unwrap recovers through the second record when the first is missing`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        Files.delete(home.resolve("state/claude-head-wrap.json"))
        val result = rig.head.unwrap()
        assertFalse(result.status.isWrapped)
        assertEquals(rig.realBinary, Files.readSymbolicLink(rig.cmd))
        assertEquals(ReconcileResult.NotWrapped, rig.head.reconcile())
    }

    @Test
    fun `missing or invalid state is repaired from claude-unwrapped`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertTrue(rig.head.wrap() is WrapResult.Ok)
        val file = home.resolve("state/claude-head-wrap.json")
        listOf(null, "[]", "not json {{{", "{}").forEach { body ->
            if (body == null) Files.delete(file) else file.writeText(body)
            val chosen = rig.head.claude() as ClaudeToRun.Wrapped
            assertEquals(rig.realBinary.toString(), chosen.path)
            assertEquals(chosen.path, rig.stateStore.read().state?.realBinaryPath)
        }
    }

    @Test
    fun `two runnable installs need a choice and the launcher itself cannot be chosen`(@TempDir home: Path) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        rig.head.wrap()
        rig.stateStore.clear()
        val one = Files.createDirectories(home.resolve("one"))
        val two = Files.createDirectories(home.resolve("two"))
        val first = Files.copy(rig.realBinary, one.resolve("claude"))
        Files.copy(rig.realBinary, two.resolve("claude"))
        val chosen = rig.head.claude(CallerPath("$one:$two:${rig.bin}")) as ClaudeToRun.Lost
        assertEquals(first.toRealPath(), chosen.found.first().toRealPath())
        assertFalse(rig.cmd in chosen.found)
        assertTrue(rig.head.use(rig.shim) is WrapResult.Refused)
        assertTrue(rig.head.use(home.resolve("gone")) is WrapResult.Refused)
        assertTrue(rig.stateStore.read() is StoredWrap.Absent)
        assertTrue(rig.head.use(first) is WrapResult.Ok)
        assertEquals(first.toString(), rig.head.realBinaryPath())
    }

    @Test
    fun `without the shim a bad or missing state file refuses nothing, since bare claude is the real one`(
        @TempDir home: Path,
    ) {
        val rig = WrapRig(home)
        rig.linkCmdToReal()
        assertEquals(ClaudeToRun.ThroughPath, rig.head.claude())

        val stateFile = home.resolve("state/claude-head-wrap.json")
        stateFile.parent.createDirectories()
        stateFile.writeText("[]")
        assertEquals(ClaudeToRun.ThroughPath, rig.head.claude())
        assertEquals(null, rig.head.realBinaryPath())
    }
}
