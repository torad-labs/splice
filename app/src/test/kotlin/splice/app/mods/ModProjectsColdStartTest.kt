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
import splice.desktop.ProjectRegistration
import splice.mods.ModProjects
import splice.mods.install.ModProject
import splice.mods.testing.observeServed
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
        val first =
            ModProjects(
                statePaths,
                {},
                registration = ProjectRegistration(home),
                home = home,
                clock = WallClock { now.get() },
            )
        assertTrue(first.serve(realProject))
        first.recordDesktopServers(realProject, setOf("research"))

        // Persisted owner-only beside the daemon's mod records.
        val record = statePaths.modsDir.resolve("projects.json")
        assertTrue(Files.isRegularFile(record))
        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(record))
        assertEquals("rw-------", perms)

        // Fresh ModProjects (simulating daemon restart): unserved, yet still advertises and resolves ownerOf.
        val restarted =
            ModProjects(
                statePaths,
                {},
                registration = ProjectRegistration(home),
                home = home,
                clock = WallClock { now.get() },
            )
        assertTrue(restarted.active().isEmpty())
        assertFalse(restarted.served(realProject))
        assertEquals(setOf("research"), restarted.rememberedServers(excluding = emptySet()))
        assertEquals(realProject, restarted.ownerOf("research"))

        // Idle expiry (past 30 minutes) drops active() while preserving Desktop listing and wake target.
        assertTrue(restarted.serve(realProject))
        assertEquals(setOf(realProject), restarted.active())
        now.addAndGet(31 * 60 * 1_000L)
        assertTrue(restarted.active().isEmpty())
        assertFalse(restarted.served(realProject))
        assertEquals(setOf("research"), restarted.rememberedServers(excluding = emptySet()))
        assertEquals(realProject, restarted.ownerOf("research"))

        // Re-serving after idle expiry notifies listeners again so the folder wakes up.
        val woken = mutableListOf<Path>()
        restarted.observeServed { woken.add(it) }
        assertTrue(restarted.serve(realProject))
        assertEquals(listOf(realProject), woken)
        assertEquals(setOf(realProject), restarted.active())

        // Revoking trust immediately hides the remembered server and refuses wake.
        writeTrust(home, realProject, trusted = false)
        assertFalse(restarted.served(realProject))
        assertFalse(restarted.serve(realProject))
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("research"))

        // Restoring trust brings it back; removing `.splice/mods` hides it again.
        writeTrust(home, realProject, trusted = true)
        assertEquals(setOf("research"), restarted.rememberedServers(excluding = emptySet()))
        Files.delete(modsDir)
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("research"))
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

        val projects = ModProjects(statePaths, {}, registration = ProjectRegistration(home), home = home)
        assertTrue(projects.serve(realProject))
        projects.recordDesktopServers(realProject, setOf("alpha"))
        assertEquals(setOf("alpha"), projects.rememberedServers(excluding = emptySet()))
        assertTrue(projects.rememberedServers(excluding = setOf(realProject)).isEmpty())

        projects.recordDesktopServers(realProject, emptySet())
        val restarted = ModProjects(statePaths, {}, registration = ProjectRegistration(home), home = home)
        assertTrue(restarted.rememberedServers(excluding = emptySet()).isEmpty())
        assertNull(restarted.ownerOf("alpha"))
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
                if (name == "research") prepared.set(true)
            }

            override fun server(name: String, head: String?, caller: String?): InProcessMcpServer? =
                server.takeIf { prepared.get() && name == "research" }
        }
        val host = InProcessMcpHost(servers = mcp)

        val reply = host.post(
            "research",
            sessionId = null,
            body = """{"jsonrpc":"2.0","id":1,"method":"ping","params":{}}""",
            head = null,
            caller = "desktop",
        )

        assertTrue(prepared.get())
        assertEquals(200, reply?.status)
    }

    @Test
    fun `linked worktree roots and legacy hash tags migrate to one clean project name`() {
        val home = prepareDir(temp.resolve("home-legacy"))
        val main = prepareDir(temp.resolve("torad-interop-research"))
        val git = prepareDir(main.resolve(".git"))
        val worktree = prepareDir(temp.resolve("worktree"))
        val gitDir = prepareDir(git.resolve("worktrees/research"))
        Files.writeString(gitDir.resolve("commondir"), "../..\n")
        Files.writeString(worktree.resolve(".git"), "gitdir: ${gitDir.toAbsolutePath()}\n")
        prepareDir(main.resolve(".splice/mods"))
        prepareDir(worktree.resolve(".splice/mods"))
        val realMain = main.toRealPath()
        val realWorktree = worktree.toRealPath()
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state-legacy"),
            homeDir = home,
        )
        writeTrusts(home, listOf(realMain, realWorktree))
        val modsDir = Files.createDirectories(statePaths.modsDir)
        Files.setPosixFilePermissions(modsDir, PosixFilePermissions.fromString("rwx------"))
        val record = statePaths.modsDir.resolve("projects.json")
        Files.writeString(record, """{"$realMain":["research-58173ce5"],"$realWorktree":["research-60b421de"]}""")
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))

        val projects = ModProjects(statePaths, {}, registration = ProjectRegistration(home), home = home)
        val migrated = Files.readString(record)
        assertTrue(migrated.contains(realMain.toString()))
        assertFalse(migrated.contains(realWorktree.toString()))
        assertFalse(migrated.contains("58173ce5") || migrated.contains("60b421de"))
        assertEquals(setOf("research"), projects.rememberedServers(excluding = emptySet()))
        assertEquals(realMain, projects.ownerOf("research"))
        assertTrue(projects.serve(realWorktree))
        assertEquals(setOf(realMain), projects.active())
        assertEquals(realMain, projects.projectRoot(realWorktree))
        projects.recordDesktopServers(realWorktree, setOf("research"))
        assertEquals(setOf("research"), projects.rememberedServers(excluding = emptySet()))
        assertEquals(realMain, projects.ownerOf("research"))
        assertEquals("research", ModProject(realWorktree, projects).key("research"))
        assertEquals("research", ModProject(realMain, projects).key("research"))
    }

    @Test
    fun `colliding project names use a readable repo slug and clean names stay clean`() {
        val home = prepareDir(temp.resolve("home-names"))
        val first = prepareDir(temp.resolve("repo-one"))
        val second = prepareDir(temp.resolve("repo-two"))
        val third = prepareDir(temp.resolve("repo-three"))
        listOf(first, second, third).forEach { prepareDir(it.resolve(".splice/mods")) }
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state-names"),
            homeDir = home,
        )
        val realFirst = first.toRealPath()
        val realSecond = second.toRealPath()
        val realThird = third.toRealPath()
        writeTrusts(home, listOf(realFirst, realSecond, realThird))

        val projects =
            ModProjects(
                statePaths,
                {},
                registration = ProjectRegistration(home),
                home = home,
                reserved = { setOf("alpha") },
            )
        assertTrue(projects.serve(realFirst))
        assertTrue(projects.serve(realSecond))
        assertTrue(projects.serve(realThird))
        assertEquals("research", ModProject(realFirst, projects).key("research"))
        assertEquals("research-repo-two", ModProject(realSecond, projects).key("research"))
        assertEquals("alpha-repo-three", ModProject(realThird, projects).key("alpha"))
        projects.recordDesktopServers(realFirst, setOf("research"))
        projects.recordDesktopServers(realSecond, setOf("research-repo-two"))

        val restarted =
            ModProjects(
                statePaths,
                {},
                registration = ProjectRegistration(home),
                home = home,
                reserved = { setOf("alpha") },
            )
        assertEquals("research", ModProject(realFirst, restarted).key("research"))
        assertEquals("research-repo-two", ModProject(realSecond, restarted).key("research"))
        assertEquals(setOf("research", "research-repo-two"), restarted.rememberedServers(excluding = emptySet()))
        assertEquals(realSecond, restarted.ownerOf("research-repo-two"))
    }

    @Test
    fun `legacy hash tag migrating to a reserved name uses the repo slug`() {
        val home = prepareDir(temp.resolve("home-reserved"))
        val project = prepareDir(temp.resolve("alpha-repo"))
        prepareDir(project.resolve(".splice/mods"))
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state-reserved"),
            homeDir = home,
        )
        val realProject = project.toRealPath()
        writeTrusts(home, listOf(realProject))
        val modsDir = Files.createDirectories(statePaths.modsDir)
        Files.setPosixFilePermissions(modsDir, PosixFilePermissions.fromString("rwx------"))
        val record = statePaths.modsDir.resolve("projects.json")
        Files.writeString(record, """{"$realProject":["alpha-deadbeef"]}""")
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))

        val projects =
            ModProjects(
                statePaths,
                {},
                registration = ProjectRegistration(home),
                home = home,
                reserved = { setOf("alpha") },
            )
        assertEquals(setOf("alpha-alpha-repo"), projects.rememberedServers(excluding = emptySet()))
        assertEquals(realProject, projects.ownerOf("alpha-alpha-repo"))
        assertEquals("alpha-alpha-repo", ModProject(realProject, projects).key("alpha"))
    }

    @Test
    fun `sibling linked worktrees fold into one identity even when main checkout lacks splice mods`() {
        val home = prepareDir(temp.resolve("home-wt-fold"))
        val main = prepareDir(temp.resolve("toolkit-main"))
        val git = prepareDir(main.resolve(".git"))
        val wtA = prepareDir(temp.resolve("wt-alpha"))
        val wtB = prepareDir(temp.resolve("wt-beta"))
        for ((name, wt) in listOf("wt-a" to wtA, "wt-b" to wtB)) {
            val gitDir = prepareDir(git.resolve("worktrees/$name"))
            Files.writeString(gitDir.resolve("commondir"), "../..\n")
            Files.writeString(wt.resolve(".git"), "gitdir: ${gitDir.toAbsolutePath()}\n")
            prepareDir(wt.resolve(".splice/mods"))
        }
        // Main checkout intentionally has NO .splice/mods (e.g. on an older branch).
        val realMain = main.toRealPath()
        val realA = wtA.toRealPath()
        val realB = wtB.toRealPath()
        val statePaths = StatePaths(
            envReader = EnvReader { null },
            baseOverride = temp.resolve("state-wt-fold"),
            homeDir = home,
        )
        writeTrusts(home, listOf(realMain, realA, realB))

        // Seed stale worktree-slugged projects.json from before the fix and verify load folds both into one "toolkit".
        val modsDir = Files.createDirectories(statePaths.modsDir)
        Files.setPosixFilePermissions(modsDir, PosixFilePermissions.fromString("rwx------"))
        val record = statePaths.modsDir.resolve("projects.json")
        Files.writeString(
            record,
            """{"$realA":["toolkit"],"$realB":["toolkit-wt-beta"]}""",
        )
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))

        val projects = ModProjects(statePaths, {}, registration = ProjectRegistration(home), home = home)
        assertEquals(realMain, projects.repoIdentity(realA))
        assertEquals(realMain, projects.repoIdentity(realB))
        assertEquals(realMain, projects.repoForCwd(realB.toString()))
        val nested = prepareDir(realB.resolve("nested"))
        assertEquals(realMain, projects.repoForCwd(nested.toString()))
        val untrusted = prepareDir(temp.resolve("untrusted"))
        Files.copy(realB.resolve(".git"), untrusted.resolve(".git"))
        assertEquals(null, projects.repoForCwd(untrusted.toString()))
        assertEquals(setOf("toolkit"), projects.rememberedServers(excluding = emptySet()))
        assertTrue(projects.serve(realA))
        assertTrue(projects.serve(realB))
        assertTrue(projects.serve(realMain))
        assertEquals(1, projects.active().size)
    }

    private fun prepareDir(path: Path): Path {
        Files.createDirectories(path)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        return path
    }

    private fun writeTrusts(home: Path, projects: List<Path>) {
        val body = projects.joinToString(",") { "\"$it\":{\"hasTrustDialogAccepted\":true}" }
        val file = home.resolve(".claude.json")
        Files.writeString(file, """{"projects":{$body}}""")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }

    private fun writeTrust(home: Path, project: Path, trusted: Boolean) {
        val file = home.resolve(".claude.json")
        Files.writeString(file, """{"projects":{"$project":{"hasTrustDialogAccepted":$trusted}}}""")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }
}
