package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal class ServerTelemetryLaneConfigTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `telemetry lane attributes boot when explicitly mapped with approved values`() {
        val entries = """
            "X-Splice-Lane-Branch" = { attribute = "work.branch", values = ["main", "release/stable"] }
            X-Splice-Lane-Worktree = { attribute = "work.tree", values = ["docs"] }
        """.trimIndent()
        val read = read(entries)
        val telemetry = assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString()).topology.server.telemetry
        val branch = checkNotNull(telemetry).laneHeaders.toMap().getValue("X-Splice-Lane-Branch")
        assertEquals("work.branch", branch.attribute)
        assertEquals(listOf("main", "release/stable"), branch.values)
    }

    @Test
    fun `telemetry lane config refuses unsafe names, ambiguous mappings and unbounded or unsafe values`() {
        val valid = lane("X-Splice-Lane-One")
        val cases = listOf(
            lane("Authorization"),
            lane("X-Splice-Lane-${"a".repeat(65)}"),
            lane("X-Splice-Lane-"),
            lane("X-Splice-Lane-K"),
            "$valid\n${lane("x-splice-lane-one", "work.two")}",
            "$valid\n${lane("X-Splice-Lane-Two", "WORK.ONE")}",
            lane("X-Splice-Lane-One", "work one"),
            lane("X-Splice-Lane-One", "w".repeat(65)),
            lane("X-Splice-Lane-One", "splice.person"),
            lane("X-Splice-Lane-One", "user.email"),
            lane("X-Splice-Lane-One", "splice.team"),
            lane("X-Splice-Lane-One", "org.person"),
            lane("X-Splice-Lane-One", "org.email"),
            lane("X-Splice-Lane-One", "org.team"),
            lane("X-Splice-Lane-One", "splice.actor"),
            lane("X-Splice-Lane-One", "splice.actor.id"),
            lane("X-Splice-Lane-One", values = ""),
            lane("X-Splice-Lane-One", values = "\"a\", \"a\""),
            lane("X-Splice-Lane-One", values = "\"with space\""),
            lane("X-Splice-Lane-One", values = "\"ghp_${"a".repeat(36)}\""),
            lane("X-Splice-Lane-One", values = "\"a${"b".repeat(64)}\""),
            lane("X-Splice-Lane-One", values = (1..33).joinToString { "\"lane-$it\"" }),
            (1..9).joinToString("\n") { lane("X-Splice-Lane-$it", "work.lane$it") },
        )
        for ((index, entries) in cases.withIndex()) {
            val findings = assertInstanceOf(ConfigRead.Refused::class.java, read(entries), "case $index").findings
            assertTrue(findings.any { it.path == "server.telemetry.lane_attributes" }, "case $index: $findings")
        }
    }

    private fun lane(header: String, attribute: String = "work.one", values: String = "\"main\""): String =
        "\"$header\" = { attribute = \"$attribute\", values = [$values] }"

    private fun read(entries: String): ConfigRead {
        val toml = """
        [providers.box]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:8080/v1"
        auth = { kind = "api-key", env = "FIXTURE_KEY" }
        [server]
        listen = "127.0.0.1:3443"
        commands = ["box"]
        [server.telemetry]
        forward_to = "https://collector.example"
        [server.telemetry.identity_attributes]
        person = "org.person"
        email = "org.email"
        team = "org.team"
        [server.telemetry.lane_attributes]
        """.trimIndent() + "\n" + entries
        return ConfigFindings.read(toml, directory, configDir = directory)
    }
}
