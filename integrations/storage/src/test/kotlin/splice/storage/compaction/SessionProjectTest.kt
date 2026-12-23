package splice.storage.compaction

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.ElapsedClock
import java.nio.file.Files
import java.nio.file.Path

class SessionProjectTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `live session registry cwd wins over the transcript fallback`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val live = tmp.resolve("live-project").toAbsolutePath()
        val transcript = tmp.resolve("old-project").toAbsolutePath()
        Files.writeString(
            sessions.resolve("4101.json"),
            """{"sessionId":"session-1","cwd":"$live"}""",
        )
        val encoded = Files.createDirectories(projects.resolve("-old-project"))
        Files.writeString(
            encoded.resolve("session-1.jsonl"),
            """{"sessionId":"session-1","cwd":"$transcript"}
""",
        )

        assertEquals(live.normalize(), SessionProject(sessions, projects).projectFor("session-1"))
    }

    @Test
    fun `transcript cwd is used when the live registry has no matching session`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val cwd = tmp.resolve("fallback-project").toAbsolutePath()
        val encoded = Files.createDirectories(projects.resolve("-fallback-project"))
        Files.writeString(
            encoded.resolve("session-2.jsonl"),
            """{"sessionId":"other","cwd":"${tmp.toAbsolutePath()}"}
{"sessionId":"session-2","cwd":"$cwd"}
""",
        )

        assertEquals(cwd.normalize(), SessionProject(sessions, projects).projectFor("session-2"))
    }

    @Test
    fun `unknown malformed and relative projects degrade to no project`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        Files.writeString(sessions.resolve("4102.json"), "not json")
        Files.writeString(
            sessions.resolve("4103.json"),
            """{"sessionId":"relative","cwd":"not/absolute"}""",
        )

        val resolver = SessionProject(sessions, projects)
        assertNull(resolver.projectFor("missing"))
        assertNull(resolver.projectFor("relative"))
        assertNull(resolver.projectFor("../escape"))
        assertNull(resolver.projectFor(null))
    }

    /** The folder is shared: only the name Claude Code gives a registration makes a file one, whatever it holds. */
    @Test
    fun `a file not named for a pid names no project`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val cwd = tmp.resolve("live-project").toAbsolutePath()
        val row = """{"sessionId":"shared","cwd":"$cwd"}"""
        for (name in listOf("acp-map-4101.json", "4101-copy.json", "04101.json", "4101.json.tmp", "4101")) {
            Files.writeString(sessions.resolve(name), row)
        }
        val resolver = SessionProject(sessions, projects)
        assertNull(resolver.projectFor("shared"))

        Files.writeString(sessions.resolve("4101.json"), row)
        assertEquals(cwd.normalize(), resolver.projectFor("shared"))
    }

    @Test
    fun `successful registry lookup is invalidated by registry disappearance`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val cwd = tmp.resolve("cached-project").toAbsolutePath()
        val registry = sessions.resolve("4101.json")
        Files.writeString(registry, """{"sessionId":"cached","cwd":"$cwd"}""")
        var now = 0L
        val resolver = SessionProject(sessions, projects, ElapsedClock { now })

        assertEquals(cwd.normalize(), resolver.projectFor("cached"))
        Files.delete(registry)
        now = 60_000L
        assertNull(resolver.projectFor("cached"))
    }

    @Test
    fun `negative lookup observes a new registry entry without waiting`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val cwd = tmp.resolve("new-project").toAbsolutePath()
        var now = 0L
        val resolver = SessionProject(sessions, projects, ElapsedClock { now })

        assertNull(resolver.projectFor("new"))
        Files.writeString(sessions.resolve("4104.json"), """{"sessionId":"new","cwd":"$cwd"}""")
        assertEquals(cwd.normalize(), resolver.projectFor("new"))
        now = 5_000L
        assertEquals(cwd.normalize(), resolver.projectFor("new"))
    }

    @Test
    fun `failed directory lookup recovers immediately through a new transcript`() {
        val sessions = tmp.resolve("sessions")
        val projects = tmp.resolve("projects")
        val cwd = tmp.resolve("headless-project").toAbsolutePath()
        var now = 0L
        val resolver = SessionProject(sessions, projects, ElapsedClock { now })
        assertNull(resolver.projectFor("headless"))

        val encoded = Files.createDirectories(projects.resolve("-headless-project"))
        Files.writeString(encoded.resolve("headless.jsonl"), """{"sessionId":"headless","cwd":"$cwd"}""")
        assertEquals(cwd.normalize(), resolver.projectFor("headless"))
        now = 5_000L
        assertEquals(cwd.normalize(), resolver.projectFor("headless"))
    }

    @Test
    fun `new registrations stay visible after unrelated misses`() {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        val projects = Files.createDirectories(tmp.resolve("projects"))
        val cwd = tmp.resolve("cached-project").toAbsolutePath()
        val registry = sessions.resolve("4101.json")
        Files.writeString(registry, """{"sessionId":"cached","cwd":"$cwd"}""")
        val resolver = SessionProject(sessions, projects, ElapsedClock { 0L })
        assertEquals(cwd.normalize(), resolver.projectFor("cached"))
        Files.delete(registry)
        assertNull(resolver.projectFor("oldest"))
        repeat(1_024) { assertNull(resolver.projectFor("missing-$it")) }

        Files.writeString(registry, """{"sessionId":"oldest","cwd":"$cwd"}""")
        assertEquals(cwd.normalize(), resolver.projectFor("oldest"))
        assertNull(resolver.projectFor("cached"))
    }
}
