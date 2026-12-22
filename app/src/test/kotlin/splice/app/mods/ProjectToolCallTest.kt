// A trusted project's tools as the model calls them: the session is verified when its request is offered the tools, and
// a call that offer led to runs for that project, however the request looks by the time the call is made. Only Claude
// Code's own folder trust, withdrawn, stops it.
package splice.app.mods

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.engine.ControlRouteClaims
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.desktop.ProjectRegistration
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.ProjectIdentity
import splice.head.port.VerifiedProject
import splice.modeshost.DaemonModes
import splice.modeshost.ModeBoot
import splice.modeshost.ModeTools
import splice.modeshost.ProjectTools
import splice.mods.ModProjects
import splice.mods.run.ModRunner
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class ProjectToolCallTest {
    @TempDir
    lateinit var temp: Path

    private val log = CopyOnWriteArrayList<String>()
    private val now = AtomicLong(1_000L)

    @Test
    fun `an offered tool answers after its request can no longer be verified, until the folder's trust is withdrawn`() {
        val home = Files.createDirectory(temp.resolve("home")).toRealPath()
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"))
        val project = Files.createDirectory(temp.resolve("harbor")).toRealPath()
        toolkit(project.resolve(".splice/mods/toolkit"))
        trust(home, project, true)
        val rig = RunnerTestRig(home)
        val projects = ModProjects(rig.paths, {}, ProjectRegistration(home), home, WallClock(now::get))
        val runner = ModRunner(rig.paths, rig.mods, {}, projects = projects)
        val boot = ModeBoot(claimsFactory = ::ControlRouteClaims)
        val tools = ProjectTools(rig.paths, boot, runner, LogSink { log += it })
        val modes = DaemonModes(boot.fixed, emptyMap(), emptyList(), rig.paths.stateDir, projects = tools)
        runner.start()
        runBlocking {
            try {
                var verified: VerifiedProject? = VerifiedProject(project, "folder")
                val session = AgentSession("s1", "$project", "claude", "opus", "door", ProjectIdentity { verified })
                val ping = rig.eventually {
                    ModeTools(modes, "claude").offer(session).tools.firstOrNull { it.name == PING }
                }

                verified = null
                assertEquals(AgentToolAnswer("pong", false), ping.call(session))
                now.addAndGet(IDLE_MS)
                assertEquals(AgentToolAnswer("pong", false), ping.call(session), "a turn longer than the idle window")

                trust(home, project, false)
                val refused = ping.call(session)
                assertTrue(refused.error && "no longer trusts harbor" in refused.text, refused.text)
                assertTrue(log.any { "refused $PING" in it }, log.toString())
            } finally {
                runner.stop()
            }
        }
    }

    private suspend fun AgentOfferedTool.call(session: AgentSession): AgentToolAnswer =
        checkNotNull(source).answer(name, JsonObject(emptyMap()), session)

    private fun toolkit(folder: Path) {
        val files = mapOf(
            ".splice-mod/mod.json" to
                """{"name":"toolkit","version":"1.0.0","description":"Pings","surfaces":["mcp"],"tools":["ping"]}""",
            "hooks/hooks.json" to """{"modules":["./register.ts"]}""",
            "hooks/register.ts" to "export function register(on) { " +
                """on("tool.call", { server: "toolkit", tool: "ping" }, """ +
                """async () => ({ content: [{ type: "text", text: "pong" }] })); }""",
            "tools/ping.json" to """{"type":"object"}""",
            "tools/ping.md" to "Ping",
        )
        files.forEach { (name, text) ->
            val file = folder.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
    }

    private fun trust(home: Path, project: Path, trusted: Boolean) {
        val file = home.resolve(".claude.json")
        Files.writeString(file, """{"projects":{"$project":{"hasTrustDialogAccepted":$trusted}}}""")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }
}

private const val PING = "mcp__project_toolkit__ping"
private const val IDLE_MS = 31 * 60 * 1_000L
