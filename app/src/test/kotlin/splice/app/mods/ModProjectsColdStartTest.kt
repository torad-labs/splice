// Regression tests for trusted project mod persistence across daemon restarts and idle expiry:
// Desktop only reads claude_desktop_config.json at launch, so a project mod that was served once must keep its
// advertised name across daemon restarts and idle eviction (and wake on demand via InProcessMcp.prepare) until
// trust is revoked, `.splice/mods` is removed, or an active scan sees the mod itself removed.
package splice.app.mods

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.control.mcp.inprocess.InProcessMcp
import splice.control.mcp.inprocess.InProcessMcpHost
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.util.EnvReader
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ModProjectsColdStartTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `remembered trusted project survives restart and idle expiry until untrusted or removed`() {
        val home = prepareDir(temp.resolve("home"))
        val project = prepareDir(temp.resolve("project"))
        val modsDir = prepareDir(project.resolve(".splice/mods"))
        val realProject = project.toRealPath()
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state"),
            homeDir = home,
        )
        writeTrust(home, realProject, trusted = true)

        val now = AtomicLong(1_000L)
        val first = ModProjects(statePaths, {}, home = home, clock = WallClock { now.get() })
        assertTrue(first.serve(realProject))
        first.recordDesktopServers(realProject, setOf("research-deadbeef"))

        // Persisted owner-only beside the daemon's mod records.
        val record = statePaths.modsDir.resolve("projects.json")
        assertTrue(Files.isRegularFile(record))
        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(record))
        assertEquals("rw-------", perms)

        // Fresh ModProjects (simulating daemon restart): unserved, yet still advertises and resolves ownerOf.
        val restarted = ModProjects(statePaths, {}, home = home, clock = WallClock { now.get() })
        assertTrue(restarted.active().isEmpty())
        assertFalse(restarted.served(realProject))
        assertEquals(setOf("research-deadbeef"), restarted.rememberedServers(excluding = emptySet()))
        assertEquals(realProject, restarted.ownerOf("research-deadbeef"))

        // Idle expiry (past 30 minutes) drops active() while preserving Desktop listing and wake target.
        assertTrue(restarted.serve(realProject))
        assertEquals(setOf(realProject), restarted.active())
        now.addAndGet(31 * 60 * 1_000L)
        assertTrue(restarted.active().isEmpty())
        assertFalse(restarted.served(realProject))
        assertEquals(setOf("research-deadbeef"), restarted.rememberedServers(excluding = emptySet()))
        assertEquals(realProject, restarted.ownerOf("research-deadbeef"))

        // Re-serving after idle expiry notifies listeners again so the folder wakes up.
        val woken = mutableListOf<Path>()
        restarted.onServe { woken.add(it) }
        assertTrue(restarted.serve(realProject))
        assertEquals(listOf(realProject), woken)
        assertEquals(setOf(realProject), restarted.active())

        // Revoking trust immediately hides the remembered server and refuses wake.
        now.addAndGet(10_000L)
        writeTrust(home, realProject, trusted = false)
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("research-deadbeef"))

        // Restoring trust brings it back; removing `.splice/mods` hides it again.
        now.addAndGet(10_000L)
        writeTrust(home, realProject, trusted = true)
        assertEquals(setOf("research-deadbeef"), restarted.rememberedServers(excluding = emptySet()))
        Files.delete(modsDir)
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("research-deadbeef"))
    }

    @Test
    fun `active scanned project updates remembered servers when its mods are removed`() {
        val home = prepareDir(temp.resolve("home2"))
        val project = prepareDir(temp.resolve("project2"))
        prepareDir(project.resolve(".splice/mods"))
        val realProject = project.toRealPath()
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state2"),
            homeDir = home,
        )
        writeTrust(home, realProject, trusted = true)

        val projects = ModProjects(statePaths, {}, home = home)
        assertTrue(projects.serve(realProject))
        projects.recordDesktopServers(realProject, setOf("alpha-12345678"))
        assertEquals(setOf("alpha-12345678"), projects.rememberedServers(excluding = emptySet()))
        assertTrue(projects.rememberedServers(excluding = setOf(realProject)).isEmpty())

        projects.recordDesktopServers(realProject, emptySet())
        val restarted = ModProjects(statePaths, {}, home = home)
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("alpha-12345678"))
    }

    @Test
    fun `InProcessMcpHost invokes prepare before resolving the server on POST`() = runBlocking {
        val prepared = AtomicBoolean(false)
        val server = object : InProcessMcpServer {
            override fun tools() = kotlinx.serialization.json.JsonArray(emptyList())

            override suspend fun call(
                tool: String,
                arguments: kotlinx.serialization.json.JsonObject,
                session: String?,
            ) = kotlinx.serialization.json.JsonObject(emptyMap())

            override fun resources() = kotlinx.serialization.json.JsonArray(emptyList())
        }
        val mcp = object : InProcessMcp {
            override suspend fun prepare(name: String, head: String?, caller: String?) {
                if (name == "research-deadbeef") prepared.set(true)
            }

            override fun server(name: String, head: String?, caller: String?): InProcessMcpServer? =
                server.takeIf { prepared.get() && name == "research-deadbeef" }
        }
        val host = InProcessMcpHost(servers = mcp)

        val reply = host.post(
            "research-deadbeef",
            sessionId = null,
            body = """{"jsonrpc":"2.0","id":1,"method":"ping","params":{}}""",
            head = null,
            caller = "desktop",
        )

        assertTrue(prepared.get())
        assertEquals(200, reply?.status)
    }

    private fun prepareDir(path: Path): Path {
        Files.createDirectories(path)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        return path
    }

    private fun writeTrust(home: Path, project: Path, trusted: Boolean) {
        val file = home.resolve(".claude.json")
        Files.writeString(file, """{"projects":{"$project":{"hasTrustDialogAccepted":$trusted}}}""")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }
}
