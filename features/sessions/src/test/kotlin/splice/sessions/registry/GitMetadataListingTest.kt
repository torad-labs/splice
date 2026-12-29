// NEW: Dec 29, 2026 — the Sessions listing over checkouts whose git files hold what splice must not show or cannot use:
// a token in the origin's address, an address that is none, a pointer no path can spell or far too long. Each session is
// still listed, named by its folder where the origin says nothing usable. The files are the ones git keeps.
package splice.sessions.registry

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.http.SessionSettings
import splice.sessions.http.SessionsRoutes
import splice.sessions.http.TestTranscripts
import splice.sessions.http.TranscriptRoots
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_789_725_600_000L

// Past the 1 MiB splice reads of a git file.
private const val TOO_LONG = 1_048_576

class GitMetadataListingTest {
    @TempDir
    lateinit var tmp: Path

    private val base by lazy { tmp.toRealPath() }

    /** The listing as the control server mounts it, with the checkouts' folder among the git roots. */
    private fun ApplicationTestBuilder.serve() {
        val settings = object : SessionSettings {
            override fun transcriptView(): Boolean = true

            override fun gitRoots(head: String?): List<String> = listOf(base.toString())
        }
        val registry = SessionRegistry(
            base.resolve("sessions"),
            RouteOfPid { SessionRoute.Direct },
            pidAlive = { true },
            clock = { NOW },
        )
        val roots = TranscriptRoots(vanilla = base.resolve(".claude"))
        val routes = SessionsRoutes(registry, TestTranscripts(), roots, settings)
        application { routing { get("/api/sessions") { call.respondText(routes.sessionsJson()) } } }
    }

    private fun session(pid: Int, folder: Path) {
        val file = Files.createDirectories(base.resolve("sessions")).resolve("$pid.json")
        Files.writeString(file, """{"pid":$pid,"sessionId":"s-$pid","cwd":"$folder","updatedAt":$NOW}""")
    }

    /** A main checkout whose origin is [url], quoted as git writes an address that holds a comment sign. */
    private fun checkout(name: String, url: String): Path {
        val git = Files.createDirectories(base.resolve(name).resolve(".git"))
        origin(git, url)
        return git.parent
    }

    private fun origin(git: Path, url: String) {
        Files.writeString(git.resolve("config"), "[remote \"origin\"]\n\turl = \"$url\"\n")
    }

    /** A checkout whose `.git` is a file that names its git folder, which names the shared one by [commondir]. */
    private fun linked(name: String, commondir: String): Path {
        val shared = Files.createDirectories(base.resolve("$name-shared"))
        origin(shared, "https://example.invalid/torad/splice.git")
        val own = Files.createDirectories(shared.resolve("worktrees/w"))
        Files.writeString(own.resolve("commondir"), commondir)
        val folder = Files.createDirectories(base.resolve(name))
        Files.writeString(folder.resolve(".git"), "gitdir: $own\n")
        return folder
    }

    private suspend fun ApplicationTestBuilder.listing(): String = client.get("/api/sessions").bodyAsText()

    private fun rows(body: String): Map<String, JsonObject> =
        Json.parseToJsonElement(body).jsonObject.getValue("sessions").jsonArray.map { it.jsonObject }
            .associateBy { it.getValue("session_id").jsonPrimitive.content }

    /** The name of the project each session is listed under, by session. */
    private fun projects(body: String): Map<String, String> = rows(body)
        .mapValues { (_, row) -> row.getValue("project").jsonObject.getValue("name").jsonPrimitive.content }

    @Test
    fun `a token in the query or the fragment of an origin is not in the listing`() = testApplication {
        serve()
        session(1, checkout("one", "https://example.invalid/torad/splice.git?token=private"))
        session(2, checkout("two", "https://work@example.invalid/torad/console.git#private"))

        val body = listing()

        assertEquals(mapOf("s-1" to "splice", "s-2" to "console"), projects(body))
        assertFalse("private" in body, body)
    }

    @Test
    fun `a session whose origin is no address is listed under its folder`() = testApplication {
        serve()
        session(1, checkout("bad-escape", "https://example.invalid/torad/r%zz"))
        session(2, checkout("bad-space", "https://example.invalid/torad/my repo.git"))

        assertEquals(mapOf("s-1" to "bad-escape", "s-2" to "bad-space"), projects(listing()))
    }

    @Test
    fun `a pointer to the shared git folder longer than splice reads names no origin`() = testApplication {
        serve()
        session(1, linked("long-pointer", "../.." + "\n".repeat(TOO_LONG)))

        assertEquals(mapOf("s-1" to "long-pointer"), projects(listing()))
    }

    @Test
    fun `a session in a checkout whose git pointers no path can spell is still listed`() = testApplication {
        serve()
        val unspelled = Files.createDirectories(base.resolve("bad-gitdir"))
        Files.writeString(unspelled.resolve(".git"), "gitdir: a\u0000b\n")
        session(1, unspelled)
        session(2, linked("bad-commondir", "a\u0000b\n"))

        val rows = rows(listing())

        val first = rows.getValue("s-1").getValue("repo").jsonObject
        assertEquals("no_repo", first.getValue("reason_code").jsonPrimitive.content)
        val second = rows.getValue("s-2")
        assertEquals("bad-commondir", second.getValue("project").jsonObject.getValue("name").jsonPrimitive.content)
    }
}
