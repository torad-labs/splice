// Server mode's OpenAI model list over a pool that changes while it is being answered (docs/specs/server-mode.md, F4):
// the catalog and the members' lists are read one after the other, and an answer must hold for one state of the pool.
package splice.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.pool.UpstreamPool
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolModelRow
import splice.server.pool.PoolObservation
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal class ServerOpenAiPoolListTest {
    @TempDir lateinit var state: Path

    private val pool = UpstreamPool("box", listOf(UpstreamConfig("gpu-1", BASE)), LogSink { })

    /** Each member's checked list by its name; a member with none has not been read. */
    private val lists = ConcurrentHashMap(mapOf("gpu-1" to listOf("team-model")))

    private val rig by lazy {
        OpenAiRig(
            state,
            object : HeadUpstreams {
                override fun all(): List<UpstreamPool> = listOf(pool)

                override fun of(head: String): UpstreamPool? = pool.takeIf { head == "team" }

                override fun chat(head: String): ChatServer? = BoxServer(BASE).takeIf { head == "team" }

                override fun modelSnapshot(provider: String): PoolObservation = PoolObservation(
                    provider,
                    pool.probeStates.map { member ->
                        val listed = lists[member.identity.config.name]
                        PoolMemberObservation(member, listed?.map(::PoolModelRow))
                    },
                )
            },
        )
    }

    private val key by lazy { rig.keyFor("ola@example.com") }

    init {
        pool.probeStates.forEach { pool.checked(it.identity, healthy = true, said = "") }
    }

    @AfterEach
    fun stop() = rig.close()

    /** Runs [change] inside the next read of the catalog, which gives [then]; every later read gives [after]. */
    private fun duringTheRead(then: String?, after: String?, change: () -> Unit) {
        rig.catalog.rows = listOfNotNull(after).map(::row)
        rig.catalog.read = {
            change()
            rig.catalog.read = { rig.catalog.rows }
            listOfNotNull(then).map(::row)
        }
    }

    private fun row(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun replaceMembers() {
        pool.updateServers(listOf(UpstreamConfig("gpu-2", BASE)))
    }

    private fun assertNoList(reply: HttpResponse<String>) {
        assertEquals(503, reply.statusCode(), reply.body())
        assertTrue("no current upstream model list is available" in reply.body(), reply.body())
    }

    @Test
    fun `a list over members replaced while it is read is refused, never answered empty`() {
        duringTheRead(then = null, after = null, ::replaceMembers)
        assertNoList(rig.models(key))
    }

    @Test
    fun `a lookup over members replaced while it is read is refused, never answered 404`() {
        duringTheRead(then = null, after = null, ::replaceMembers)
        assertNoList(rig.model(key, "team-model"))
    }

    @Test
    fun `a list and a lookup follow a member whose own list changes while they are read`() {
        // The catalog is read a moment before the member's new list, so it still has the old row.
        duringTheRead(then = CATALOG_MODEL, after = CATALOG_CODER) { lists["gpu-1"] = listOf("team/coder-32b") }
        val listed = rig.models(key)
        assertEquals(200, listed.statusCode(), listed.body())
        val data = Json.parseToJsonElement(listed.body()).jsonObject.getValue("data").jsonArray
        assertEquals(listOf(row(CATALOG_CODER)), data.map { it.jsonObject })

        duringTheRead(then = CATALOG_CODER, after = CATALOG_MODEL) { lists["gpu-1"] = listOf("team-model") }
        val one = rig.model(key, "team-model")
        assertEquals(200, one.statusCode(), one.body())
        assertEquals(row(CATALOG_MODEL), Json.parseToJsonElement(one.body()))
    }
}

private const val BASE = "http://127.0.0.1:9/v1"
