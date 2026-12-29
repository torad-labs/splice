// NEW: Dec 29, 2026 — POST /api/peers/prune with a `dryRun` or `purge` that is not true or false. A preview asked for
// in the wrong shape must not turn into the removal it was to preview.
package splice.sessions.peercontrol

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

class PeerPruneFlagsTest {
    @TempDir
    lateinit var dir: Path

    private val rig by lazy { PeerRouteRig(dir) }

    @Test
    fun `a prune whose dryRun or purge is not a boolean removes nothing and says which shape works`() =
        testApplication {
            rig.quietPeers("old-peer")
            rig.mailTo("old-peer", Instant.now().minusMillis(TimeUnit.DAYS.toMillis(20)))
            rig.serve(this)

            val bodies = listOf(
                """{"staleDays": 7, "purge": true, "dryRun": 1}""",
                """{"staleDays": 7, "purge": true, "dryRun": "true"}""",
                """{"staleDays": 7, "purge": "true"}""",
                """{"staleDays": 7, "purge": true, "dryRun": tru""",
            )
            for (body in bodies) {
                val reply = client.post("/api/peers/prune") { setBody(body) }
                assertEquals(HttpStatusCode.BadRequest, reply.status, "$body: ${reply.bodyAsText()}")
                assertTrue("must be true or false" in reply.bodyAsText(), reply.bodyAsText())
                assertNotNull(rig.store.get("old-peer"), "$body revoked the peer")
                assertTrue(Files.exists(rig.journal("old-peer")), "$body deleted its mail")
            }

            val preview = client.post("/api/peers/prune") { setBody("""{"staleDays": 7, "dryRun": true}""") }
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())
            val named = Json.parseToJsonElement(preview.bodyAsText()).jsonObject.getValue("pruned").jsonArray
            assertEquals(listOf("old-peer"), named.map { it.jsonPrimitive.content })
            assertNotNull(rig.store.get("old-peer"))
        }
}
