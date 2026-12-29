// What the pilot's routes refuse: an order over the size they state, and a tab with no name of its own.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.mount.ConsolePilotMount
import splice.core.util.LogSink
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

class ConsolePilotRouteTest {
    private fun served(tmp: Path, check: suspend (HttpClient, String) -> Unit) = testApplication {
        val key = MgmtKey(StatePaths(baseOverride = tmp))
        application { routing { ConsolePilotMount(ControlAuth(key, LogSink {}).guard()).register(this) } }
        check(client, "Bearer ${key.get()}")
    }

    @Test
    fun `an order is measured in bytes, as its limit is said`(@TempDir tmp: Path) = served(tmp) { client, bearer ->
        // 30,000 three-byte letters: under 65,536 characters and over 64 KiB
        val reply = client.post("/api/console/pilot") {
            header("Authorization", bearer)
            setBody("""{"action":"fill","text":"${"\u20ac".repeat(30_000)}"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, reply.status, reply.bodyAsText())
        assertTrue("64 KiB" in reply.bodyAsText(), reply.bodyAsText())
    }

    @Test
    fun `a tab with an empty name gets no queue`(@TempDir tmp: Path) = served(tmp) { client, bearer ->
        val reply = client.get("/api/console/pilot/next?tab=") { header("Authorization", bearer) }

        assertEquals(HttpStatusCode.BadRequest, reply.status, reply.bodyAsText())
    }
}
