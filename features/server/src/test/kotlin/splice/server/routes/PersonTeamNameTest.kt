// The team a person is put on (docs/specs/server-mode.md, F5 and F12): a name `splice server team set` can name too,
// so the team's own settings can always be set; "" and null still take the person's team back.
package splice.server.routes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.server.ServerRig
import java.nio.file.Path

internal class PersonTeamNameTest {
    @TempDir lateinit var state: Path

    private val rig = ServerRig()

    @AfterEach
    fun stop() {
        rig.close()
    }

    private fun set(api: PersonApi, body: String): ServerAnswer =
        runBlocking { api.set(ADA, Json.parseToJsonElement(body).jsonObject) }

    private fun done(answer: ServerAnswer): JsonObject = assertInstanceOf(ServerAnswer.Done::class.java, answer).body

    @Test
    fun `a team name with a line break in it is refused, as the team's own settings refuse it`() {
        val mode = rig.open(state, emptyList())

        val person = assertInstanceOf(ServerAnswer.Refused::class.java, set(mode.personApi, """{"team":"core\nops"}"""))
        assertTrue("team must be a name" in person.why, person.why)

        val commands = Json.parseToJsonElement("""{"commands":["claude-team"]}""").jsonObject
        val team = runBlocking { mode.teamApi.set("core\nops", commands) }
        assertInstanceOf(ServerAnswer.Refused::class.java, team)
    }

    @Test
    fun `a plain team name is set, and an empty one or null takes it back`() {
        val api = rig.open(state, emptyList()).personApi

        assertEquals("core", done(set(api, """{"team":" core "}""")).getValue("team").jsonPrimitive.content)
        assertEquals(JsonNull, done(set(api, """{"team":""}""")).getValue("team"))
        assertEquals("ops", done(set(api, """{"team":"ops"}""")).getValue("team").jsonPrimitive.content)
        assertEquals(JsonNull, done(set(api, """{"team":null}""")).getValue("team"))
    }
}

private const val ADA = "ada@team.example"
