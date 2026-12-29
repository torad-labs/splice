package splice.sessions.testing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import splice.sessions.teams.TeamStore
import java.nio.file.Files
import java.nio.file.Path

/** The three registered sessions and the atlas team that team and project tests read, written under a test's own
 *  folder. */
object AtlasFixture {
    /** 2026-09-18T10:00:00Z. */
    const val AT: Long = 1_789_725_600_000L
    const val LEAD: String = "a1a1a1a1-0000-4000-8000-000000000001"
    const val BUILDER: String = "b2b2b2b2-0000-4000-8000-000000000002"
    const val OUTSIDER: String = "c3c3c3c3-0000-4000-8000-000000000003"

    /** The builder's slot held this session before [BUILDER]; it is in the history, not the registry. */
    const val OLD_BUILDER: String = "d4d4d4d4-0000-4000-8000-000000000004"

    /** The lead and the builder in [repo] and an outsider elsewhere, registered in [tmp]'s `sessions` folder. */
    fun registry(tmp: Path, repo: Path): SessionRegistry {
        val dir = Files.createDirectories(tmp.resolve("sessions"))
        val elsewhere = Files.createDirectories(tmp.resolve("elsewhere"))
        listOf(LEAD to repo, BUILDER to repo, OUTSIDER to elsewhere).forEachIndexed { index, (id, cwd) ->
            val pid = index + 1
            val name = if (pid == 1) ""","name":"lead"""" else ""
            val row = """{"pid":$pid,"sessionId":"$id","cwd":"$cwd","updatedAt":${AT + pid},""" +
                """"messagingSocketPath":"/run/$pid.sock"$name}"""
            Files.writeString(dir.resolve("$pid.json"), row)
        }
        return SessionRegistry(
            sessionsDir = dir,
            routeOf = { pid -> SessionRoute.Head(if (pid == 1L) "claude" else "codex") },
            pidAlive = { true },
            clock = { AT },
        )
    }

    /** The team in [store]: a lead on claude and a builder on codex whose slot was rebound once. */
    fun team(store: TeamStore, repo: Path): Team {
        val id = store.upsert(
            Team(
                name = "atlas",
                goal = "ship",
                repo = repo.toString(),
                slots = listOf(
                    TeamSlot(id = "lead", role = "orchestrator", head = "claude", lead = true),
                    TeamSlot(id = "b1", role = "builder", head = "codex"),
                ),
            ),
        ).id
        store.bind(id, mapOf("lead" to LEAD, "b1" to OLD_BUILDER))
        return store.bind(id, mapOf("b1" to BUILDER))
    }

    fun json(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    /** The object in [array] of [body] whose [field] is [value]. */
    fun find(body: JsonObject, array: String, field: String, value: String): JsonObject =
        body.getValue(array).jsonArray.map { it.jsonObject }
            .single { it.getValue(field).jsonPrimitive.content == value }
}
