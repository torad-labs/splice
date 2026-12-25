package splice.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedTokens
import splice.core.server.ServedTurn
import splice.core.server.ServedTurnBoard
import splice.core.server.TurnPace
import splice.core.topology.ServerConfig
import splice.server.audit.ServerAudit
import splice.server.caller.DelegationVerdict
import splice.server.keys.ServiceGrant
import splice.server.ledger.LedgerEnd
import splice.server.ledger.LedgerParts
import splice.server.ledger.LedgerRows
import splice.server.ledger.ROUTE_MESSAGES
import splice.server.ledger.TurnLedger
import splice.server.ledger.UsageLedger
import splice.server.load.ServerLoad
import splice.server.metrics.MetricPeople
import splice.server.metrics.ServerMetrics
import splice.server.profile.KeyRequest
import splice.server.profile.PersonLimits
import splice.server.profile.ServerKeys
import splice.server.profile.ServerPeople
import splice.server.relay.HeadUpstreams
import splice.server.relay.ProviderCommand
import splice.server.relay.UpstreamApi
import splice.server.routes.ServerAnswer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal class DelegatedLedgerTest {
    @TempDir lateinit var folder: Path

    private val clock = SetClock()
    private val io = Dispatchers.IO

    @Test
    fun `effective owner keeps the real tokens and spend while actor attribution stays beside the audit`(): Unit =
        runBlocking {
            val keys = ServerKeys(folder.resolve("keys.json"), io, clock)
            keys.mint(KeyRequest("alice"))
            val service = keys.mint(KeyRequest("fixture-service", service = ServiceGrant(setOf("alice"))))
            val read = keys.delegation(service.reveal(), listOf("alice"))
            val principal = assertInstanceOf(DelegationVerdict.Granted::class.java, read).principal
            val parts = books(keys)
            parts.people.set("alice") { it.copy(team = "docs") }
            val audit = ServerAudit(folder.resolve("audit.jsonl"), io, clock)
            val turns = TurnLedger(parts, io, {}, audit)
            try {
                val turn = turns.arrived(principal, ProviderCommand("fixture", setOf("fixture")), ROUTE_MESSAGES)
                assertTrue(turns.recordDelegation(turn))
                parts.ledger.add(LedgerRows(parts).of(turn, LedgerEnd(200, 5, completed())))
                val windowEnd = clock.instant().plusSeconds(1)
                val restored = books(keys).ledger.between(Instant.EPOCH, windowEnd, "alice").single()
                assertEquals("alice", restored.person)
                assertEquals("docs", restored.team)
                assertEquals(120L, restored.promptTokens)
                assertEquals(7L, restored.completionTokens)
                assertEquals(0.25, restored.costUsd)
                assertFalse(service.row.prefix in restored.toString())

                audit.record("control", "key.revoke", "alice")
                val listed = assertInstanceOf(ServerAnswer.Done::class.java, audit.list()).body.getValue("entries")
                assertEquals(
                    listOf("key.revoke"),
                    listed.jsonArray.map { it.jsonObject.getValue("action").jsonPrimitive.content },
                    "a delegated turn took a place among the admin actions",
                )
                val delegated = Files.readAllLines(folder.resolve("delegated-turns.jsonl"))
                val entry = Json.parseToJsonElement(delegated.single()).jsonObject
                assertEquals("fixture-service", entry.getValue("actor").jsonPrimitive.content)
                assertEquals("service", entry.getValue("actor_kind").jsonPrimitive.content)
                assertEquals("alice", entry.getValue("target").jsonPrimitive.content)
                assertEquals(turn.id, entry.getValue("details").jsonObject.getValue("turn_id").jsonPrimitive.content)
                assertFalse(service.reveal() in entry.toString())
                assertFalse(service.row.hash in entry.toString())
            } finally {
                turns.close()
            }
        }

    private fun books(keys: ServerKeys): LedgerParts {
        val config = ServerConfig()
        val people = ServerPeople(folder.resolve("people.json"), io)
        val upstreams = UpstreamApi(object : HeadUpstreams {})
        val limits = PersonLimits(config.limits, people, config.teams, clock, ServerLoad(config.limits, upstreams))
        val metrics = ServerMetrics(MetricPeople(keys, people, config.teams, limits), clock, config.metricsPrefix)
        return LedgerParts(
            UsageLedger(folder.resolve("ledger.jsonl"), io),
            ServedTurnBoard(),
            people,
            config.teams,
            upstreams,
            clock,
            metrics,
        )
    }

    private fun completed(): ServedTurn = ServedTurn(
        model = "fixture",
        upstream = null,
        outcome = "ok",
        tokens = ServedTokens(prompt = 120, cached = 0, completion = 7),
        costUsd = 0.25,
        pace = TurnPace(ttftMs = 1),
        speed = null,
    )
}
