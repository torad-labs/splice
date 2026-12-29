// Turning capture off persists a literal trace = "false" in the PROVIDER's overrides (an absent override means on),
// keeps the retention and body-cap siblings, and moves the switch the provider's turns read. Every turn is recorded by
// its provider's store, so the head's own table is never written: this pinned `[heads.local.overrides]` before, and was
// deliberately changed when a walk found trace still recording after capture was switched off. The fixture's head and
// provider have DIFFERENT names; with one name they share one set of books and the two switches cannot disagree.
package splice.app.quota

import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.Knob
import splice.core.topology.Topology
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.wire.CaptureRoutes
import splice.head.wire.TraceSwitch
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyWriter
import splice.topology.TopologyWriterSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private const val BASE = """
[providers.local]
dialect = "openai-chat"
base_url = "http://127.0.0.1:3105/v1"
auth = { kind = "api-key", env = "LOCAL_API_KEY" }
[[providers.local.models]]
id = "m"
label = "M"
context_window = 200000
[heads.claude-local]
provider = "local"
port = 3102
discovery_prefix = "claude-local--"
pinned_model = "m"
"""

/** [BASE] with no command on the provider. */
private val HEADLESS = BASE.substringBefore("[heads.")

private const val PROVIDER_TABLE = "[providers.local.overrides]\n"

class CaptureToggleTest {
    /** [route] is the switch the provider's turns read; [head] is the head's own, which no turn reads. */
    private data class Fixture(
        val route: CaptureRoutes,
        val file: Path,
        val boot: Topology,
        val provider: TraceSwitch,
        val head: TraceSwitch,
    ) {
        fun current(): Topology = TopologyLoader.parse(Files.readString(file))

        fun table(): Map<String, String> = current().providers.getValue("local").overrides
    }

    private fun fixture(root: Path, extra: String = "", base: String = BASE): Fixture {
        val file = root.resolve("splice.toml")
        val initial = base.trimIndent() + "\n" + extra
        Files.writeString(file, initial)
        val boot = TopologyLoader.parse(initial)
        val writer = TopologyWriter(file, root.resolve("backups"), TopologyParse(TopologyLoader::parse))
        val booted = boot.providers.getValue("local").overrides[Knob.TRACE.key] != "false"
        val provider = TraceSwitch(booted)
        val head = TraceSwitch(booted)
        val compact = object : HeadCompactSource {
            override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
        }
        val lookup = TurnsHeadLookup { name ->
            when (name) {
                in boot.heads -> listOf(TurnsHead(name, compact, trace = head))
                in boot.providers -> listOf(TurnsHead(name, compact, trace = provider))
                else -> emptyList()
            }
        }
        val config = ConfigService(StatePaths(baseOverride = root.resolve("state")))
        return Fixture(CaptureRoutes(lookup, config, TopologyWriterSource { writer }), file, boot, provider, head)
    }

    @Test
    fun `on then off persists the opt-out in the provider and never in the head`(@TempDir root: Path) {
        val f = fixture(root)
        assertEquals(HttpStatusCode.OK, f.route.write("claude-local", """{"enabled":true}""").status)
        assertEquals("true", f.table()[Knob.TRACE.key])

        assertEquals(HttpStatusCode.OK, f.route.write("claude-local", """{"enabled":false}""").status)
        assertEquals(mapOf(Knob.TRACE.key to "false"), f.table())
        assertEquals(emptyMap<String, String>(), f.current().heads.getValue("claude-local").overrides)
        assertNotEquals(f.boot.withoutWindows(), f.current().withoutWindows())
        assertTrue(Files.readString(f.file).contains("trace = \"false\""))
    }

    /** The switch the provider's turns read moves at once, whichever name the write used; a refused write moves
     *  nothing. Off needs no restart, so the answer says so. */
    @Test
    fun `off overrides a boot-time true and the provider's turns follow with no restart`(@TempDir root: Path) {
        val f = fixture(root, PROVIDER_TABLE + "trace = \"true\"\n")
        assertTrue(f.provider.on, "the provider booted recording")

        val reply = f.route.write("claude-local", """{"enabled":false}""")

        assertEquals(HttpStatusCode.OK, reply.status)
        assertEquals("false", f.table()[Knob.TRACE.key])
        assertFalse(f.provider.on, "the provider's next request is no longer recorded")
        assertFalse(f.head.on, "and the head's own switch tells the same truth")
        assertTrue("\"restart_required\":false" in reply.body, "on or off alone needs no restart: ${reply.body}")
        assertTrue("\"enabled\":false" in f.route.read("claude-local").body)
        assertTrue("\"enabled\":false" in f.route.read("local").body)
        assertEquals(HttpStatusCode.OK, f.route.write("claude-local", """{"enabled":true}""").status)
        assertTrue(f.provider.on, "and on again records the very next request")
        assertTrue("\"enabled\":true" in f.route.read("local").body, "GET reports what the provider is doing now")
    }

    @Test
    fun `a provider with no head is switched by its own key, and an unknown name is refused`(@TempDir root: Path) {
        val f = fixture(root, base = HEADLESS)
        assertEquals(emptySet<String>(), f.boot.heads.keys)
        assertEquals(HttpStatusCode.OK, f.route.write("local", """{"enabled":false}""").status)
        assertEquals("false", f.table()[Knob.TRACE.key])
        assertFalse(f.provider.on)

        val unknown = f.route.write("nobody", """{"enabled":false}""")
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertTrue("unknown head: nobody" in unknown.body, unknown.body)
    }

    @Test
    fun `changing a size still says a restart is needed, and a write that fails moves nothing`(@TempDir root: Path) {
        val f = fixture(root, PROVIDER_TABLE + "trace = \"true\"\n")

        // splice.toml is backed up before it is written, so a file where the backups go stops the write.
        val backups = Files.writeString(root.resolve("backups"), "")
        val before = Files.readString(f.file)
        assertThrows(IOException::class.java) { f.route.write("claude-local", """{"enabled":false}""") }
        assertEquals(before, Files.readString(f.file), "a write that failed leaves splice.toml as it was")
        assertTrue(f.provider.on, "a write that failed leaves it recording")
        assertTrue(f.head.on, "and the head's own switch with it")
        Files.delete(backups)

        val sized = f.route.write("claude-local", """{"enabled":true,"retention_days":3}""")
        assertTrue("\"restart_required\":true" in sized.body, "a size is read when the store is built: ${sized.body}")
    }

    @Test
    fun `off keeps retention and body limits while setting trace false`(@TempDir root: Path) {
        val siblings = mapOf(Knob.TRACE_RETENTION_DAYS.key to "5", Knob.TRACE_MAX_BODY_CHARS.key to "4096")
        val extra = PROVIDER_TABLE +
            "${Knob.TRACE.key} = \"true\"\n" +
            siblings.entries.joinToString("\n", postfix = "\n") { (key, value) -> "$key = \"$value\"" }
        val f = fixture(root, extra)
        assertEquals(HttpStatusCode.OK, f.route.write("claude-local", """{"enabled":false}""").status)
        assertEquals(siblings + (Knob.TRACE.key to "false"), f.table())
    }

    @Test
    fun `an empty overrides table is the same topology as no table`() {
        val absent = TopologyLoader.parse(BASE.trimIndent() + "\n")
        val empty = TopologyLoader.parse(BASE.trimIndent() + "\n[heads.claude-local.overrides]\n")
        assertEquals(absent.withoutWindows(), empty.withoutWindows())
    }
}
