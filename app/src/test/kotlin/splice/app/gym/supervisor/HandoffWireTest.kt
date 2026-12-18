package splice.app.gym.supervisor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.gym.protocol.HandoffEpisode
import splice.app.gym.protocol.HandoffGrant
import splice.app.gym.protocol.HandoffInbound
import splice.app.gym.protocol.HandoffOutbound
import splice.app.gym.protocol.HandoffTarget
import splice.app.gym.protocol.HandoffWire
import splice.core.util.JsonScalars

private const val RUN = "aaaaaaaa-0000-4000-a000-000000000001"
private const val EPISODE = "bbbbbbbb-0000-4000-8000-000000000002"
private const val SCHEMA = "splice.gym.handoff.v1"

// why: the compatibility alias a gym written before the rename still sends.
private const val EARLIER_SCHEMA = "qgre.gym.splice-handoff.v1"

// why: the largest v1 datagram, measured in bytes.
private const val MAX_BYTES = 16_384

class HandoffWireTest {
    private val episode = HandoffEpisode(RUN, EPISODE)
    private val fields = """"schema":"$SCHEMA","run_id":"$RUN","episode_id":"$EPISODE""""
    private val ready = """{$fields,"kind":"ready","ordinal":0}"""
    private val finished = """{$fields,"kind":"finished"}"""

    @Test
    fun `grant is the only frame that discloses credentials`() {
        val target = HandoffTarget("http://[::1]:3100", "chat", "cccccccc-0000-4000-8000-000000000003")
        val secrets = HandoffGrant("owner", "test-proof", "test-authorization")
        val grant = HandoffOutbound.Grant(episode, target, secrets)
        val expected = mapOf(
            "server_origin" to target.serverOrigin,
            "command" to target.command,
            "session_id" to target.sessionId,
            "launch_owner" to secrets.launchOwner,
            "proof" to secrets.proof,
            "authorization" to secrets.authorization,
        )
        checkFrame(grant, "grant", expected)
        checkFrame(HandoffOutbound.Unsupported(episode, "unavailable"), "unsupported", mapOf("reason" to "unavailable"))
        checkFrame(HandoffOutbound.Cancel(episode), "cancel", emptyMap())
        for (text in listOf(grant.toString(), secrets.toString())) {
            assertFalse(secrets.proof in text || secrets.authorization in text)
        }
        val large = HandoffGrant("owner", "proof", "é".repeat(MAX_BYTES / 2))
        assertNull(HandoffWire.encode(HandoffOutbound.Grant(episode, target, large)))
    }

    private fun checkFrame(frame: HandoffOutbound, kind: String, extras: Map<String, String>) {
        val bytes = requireNotNull(HandoffWire.encode(frame))
        val common = mapOf("schema" to SCHEMA, "kind" to kind, "run_id" to RUN, "episode_id" to EPISODE)
        val body = JsonScalars.strictObjectOrNull(Json, bytes.decodeToString(throwOnInvalidSequence = true))
        assertEquals(JsonObject((common + extras).mapValues { JsonPrimitive(it.value) }), body)
    }

    @Test
    fun `ready preserves the full unsigned range and finished omits ordinal`() {
        for (ordinal in listOf(0uL, 1uL, ULong.MAX_VALUE)) {
            val bytes = ready.replace(":0}", ":$ordinal}").encodeToByteArray()
            assertEquals(HandoffInbound.Ready(RUN, EPISODE, ordinal), HandoffWire.decode(bytes))
        }
        assertEquals(HandoffInbound.Finished(RUN, EPISODE), HandoffWire.decode(finished.encodeToByteArray()))
    }

    @Test
    fun `a gym that sends the earlier schema id is read and answered in it`() {
        val earlier = ready.replace(SCHEMA, EARLIER_SCHEMA).encodeToByteArray()
        assertEquals(HandoffInbound.Ready(RUN, EPISODE, 0uL, EARLIER_SCHEMA), HandoffWire.decode(earlier))
        val bytes = requireNotNull(HandoffWire.encode(HandoffOutbound.Cancel(episode), EARLIER_SCHEMA))
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        assertEquals(JsonPrimitive(EARLIER_SCHEMA), JsonScalars.strictObjectOrNull(Json, text)?.get("schema"))
    }

    @Test
    fun `invalid datagrams cannot extend the closed handoff schema`() {
        val bad = listOf(
            """{$fields,"kind":"finished","ordinal":1}""",
            """{$fields,"kind":"finished","kind":"finished"}""",
            """{$fields,"kind":"ready","ordinal":0,"extra":null}""",
            """{$fields,"kind":"ready"}""",
            ready.replace(SCHEMA, "other"),
            ready.replace(RUN, RUN.uppercase()),
            ready.replace(EPISODE, EPISODE.replace("-4000-", "-1000-")),
            ready.replace("ready", "cancel"),
            "[]",
        )
        for (input in bad) assertInvalid(input.encodeToByteArray())
        for (ordinal in listOf("-1", "-0", "+1", "\"1\"", "01", "1.0", "1e0", "18446744073709551616", "null")) {
            assertInvalid(ready.replace(":0}", ":$ordinal}").encodeToByteArray())
        }
        assertInvalid(ready.padEnd(MAX_BYTES + 1).encodeToByteArray())
        assertInvalid(ready.encodeToByteArray() + byteArrayOf(-1))
        assertTrue(HandoffWire.decode(ready.padEnd(MAX_BYTES).encodeToByteArray()) is HandoffInbound.Ready)
    }

    private fun assertInvalid(bytes: ByteArray) {
        assertTrue(HandoffWire.decode(bytes) is HandoffInbound.Invalid)
    }
}
