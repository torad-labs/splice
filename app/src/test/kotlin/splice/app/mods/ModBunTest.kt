package splice.app.mods

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.mods.install.BUN_BE_BUN_ENV
import splice.app.mods.install.InstalledMod
import splice.app.mods.install.ModBun
import splice.app.mods.install.ModRecord
import splice.app.mods.run.ModChildEnv
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.Path

class ModBunTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val share = tmp.resolve("share")
    private val bin = tmp.resolve("bin")

    @Test
    fun `standalone bun on PATH wins over seatd-pipe and sets no BUN_BE_BUN env`() {
        val pathDir = tmp.resolve("path-bin")
        val bunExe = executable(pathDir.resolve("bun"))
        executable(home.resolve(".local/lib/splice/seatd/seatd-pipe"))
        val env = envReader("PATH" to pathDir.toString())

        val runtime = UserHome.within(home) { ModBun(env).runtimeFor(recorded = null) }
        assertNotNull(runtime)
        assertEquals(bunExe, checkNotNull(runtime).executable)
        assertTrue(runtime.env.isEmpty(), runtime.env.toString())

        val childEnv = ModChildEnv(env).command(sampleMod(), runtime, tmp.resolve("host.ts"), tmp.resolve("data"))
            .environment()
        assertFalse(BUN_BE_BUN_ENV in childEnv, childEnv.toString())
    }

    @Test
    fun `SPLICE_BUN wins over PATH bun and seatd-pipe`() {
        val pathDir = tmp.resolve("path-bin")
        executable(pathDir.resolve("bun"))
        val customBun = executable(tmp.resolve("custom/bun"))
        executable(home.resolve(".local/lib/splice/seatd/seatd-pipe"))
        val env = envReader("PATH" to pathDir.toString(), "SPLICE_BUN" to customBun.toString())

        val runtime = UserHome.within(home) { ModBun(env).runtimeFor(recorded = null) }
        assertEquals(customBun, checkNotNull(runtime).executable)
        assertTrue(runtime.env.isEmpty())
    }

    @Test
    fun `falls back to seatd-pipe under local lib splice seatd with BUN_BE_BUN=1 when bun is absent`() {
        val pipe = executable(home.resolve(".local/lib/splice/seatd/seatd-pipe"))
        val env = envReader()

        val modBun = ModBun(env)
        val runtime = UserHome.within(home) { modBun.runtimeFor(recorded = null) }
        assertNotNull(runtime)
        assertEquals(pipe, checkNotNull(runtime).executable)
        assertEquals(mapOf(BUN_BE_BUN_ENV to "1"), runtime.env)
        assertEquals(pipe, UserHome.within(home) { modBun.atInstall() })

        val childEnv = ModChildEnv(env).command(sampleMod(), runtime, tmp.resolve("host.ts"), tmp.resolve("data"))
            .environment()
        assertEquals("1", childEnv[BUN_BE_BUN_ENV])
    }

    @Test
    fun `falls back to InstallPaths desktopPipe and PATH seatd-pipe with BUN_BE_BUN=1`() {
        val env = envReader()
        val pinnedPipe = InstallPaths(envReader = env).desktopPipe
        assertNotNull(pinnedPipe)
        val installedPinned = executable(checkNotNull(pinnedPipe))

        val pinnedRuntime = UserHome.within(home) { ModBun(env).runtimeFor(recorded = null) }
        assertEquals(installedPinned, checkNotNull(pinnedRuntime).executable)
        assertEquals(mapOf(BUN_BE_BUN_ENV to "1"), pinnedRuntime.env)

        Files.delete(installedPinned)
        val pathDir = tmp.resolve("seatd-path")
        val onPathPipe = executable(pathDir.resolve("seatd-pipe"))
        val pathEnv = envReader("PATH" to pathDir.toString())
        val pathRuntime = UserHome.within(home) { ModBun(pathEnv).runtimeFor(recorded = null) }
        assertEquals(onPathPipe, checkNotNull(pathRuntime).executable)
        assertEquals(mapOf(BUN_BE_BUN_ENV to "1"), pathRuntime.env)
    }

    @Test
    fun `newly available standalone bun takes priority over a recorded seatd-pipe fallback`() {
        val pipe = executable(home.resolve(".local/lib/splice/seatd/seatd-pipe"))
        val pathDir = tmp.resolve("path-bin")
        val bunExe = executable(pathDir.resolve("bun"))
        val env = envReader("PATH" to pathDir.toString())

        val runtime = UserHome.within(home) { ModBun(env).runtimeFor(recorded = pipe.toString()) }
        assertEquals(bunExe, checkNotNull(runtime).executable)
        assertTrue(runtime.env.isEmpty())
    }

    @Test
    fun `missing message names seatd-pipe fallback and setup update guidance`() {
        val env = envReader()
        val modBun = ModBun(env)
        assertNull(UserHome.within(home) { modBun.runtimeFor(recorded = null) })
        val message = modBun.missing("board")
        assertTrue("seatd-pipe" in message, message)
        assertTrue("SPLICE_BUN" in message, message)
        assertTrue("splice setup --update" in message, message)
    }

    private fun envReader(vararg extra: Pair<String, String>): EnvReader {
        val vars = mapOf(
            "HOME" to home.toString(),
            "SPLICE_SHARE_DIR" to share.toString(),
            "SPLICE_BIN_DIR" to bin.toString(),
        ) + extra.toMap()
        return EnvReader { vars[it] }
    }

    private fun executable(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\nexit 0\n")
        assertTrue(path.toFile().setExecutable(true))
        return path.toAbsolutePath().normalize()
    }

    private fun sampleMod(): InstalledMod {
        val root = Files.createDirectories(tmp.resolve("mod-root"))
        val manifest = buildJsonObject {
            put("name", "sample")
            put("version", "1.0.0")
            put("description", "Sample mod.")
        }
        return InstalledMod(ModRecord(manifest, source = root.toString(), linkedPath = root.toString()), root)
    }
}
