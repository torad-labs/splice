// NEW: V4-128 — the TopologyWriter arms that do not need a TOML parser: the boot checks it adds, and
// every refusal, each pinned as a byte-identical file with no backup taken. The parser here is a
// lookup table from exact text to topology, so a composed file the test did not predict byte for byte
// is "unparseable" and refused. What the loader itself says about the writer's output is
// app/console/v4128/TopologyWriterRoundTripTest's job, against the real TopologyLoader.parse.
package splice.topology
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.DiscoveredModel
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.HeadModel
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyWriteResult
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

/** 2026-09-18T12:00:00Z. */
private const val NOW = 1_789_732_800_000L
private const val PORT = 8801
private const val WINDOW = 128_000L
private const val FILE = "[heads.ex]\nport = 8801 # the head\n"
private const val EDITED = "[heads.ex]\nport = 8802 # the head\n"

class TopologyWriterTest {

    @TempDir
    lateinit var tmp: Path

    private val file by lazy { tmp.resolve("splice.toml").also { Files.writeString(it, FILE) } }

    private fun topology(port: Int = PORT, head: HeadConfig = head(port)): Topology = Topology(
        providers = mapOf(
            "ex" to ProviderConfig(
                Dialect.OPENAI_CHAT,
                "https://api.example.com/v1",
                AuthConfig("api-key", env = "EX_KEY"),
                models = listOf(ModelEntry("m1", contextWindow = WINDOW)),
            ),
        ),
        heads = mapOf("ex" to head),
    )

    private fun head(port: Int): HeadConfig = HeadConfig("ex", port, "ex/", "m1")

    private fun writer(table: Map<String, Topology>, parse: TopologyParse? = null): TopologyWriter = TopologyWriter(
        file,
        tmp.resolve("backups"),
        parse ?: TopologyParse { text ->
            table[text] ?: throw IllegalArgumentException("not a text this test predicted")
        },
        WallClock { NOW },
    )

    /** [requested], built from what [FILE] decodes to, as every edit here is. */
    private fun TopologyWriter.edit(requested: Topology): TopologyWriteResult = write(requested, tree(topology()))

    /** What sits beside splice.toml besides it and the empty lock every save takes. */
    private fun backups(): List<String> = Files.list(tmp).use { paths ->
        paths.map { it.fileName.toString() }.filter { it != "splice.toml" && it != ".splice.toml.lock" }.toList()
    }

    /** The refusal left the file exactly as it was and wrote nothing beside it. */
    private fun untouched(result: TopologyWriteResult): List<TopologyFinding> {
        assertTrue(result is TopologyWriteResult.Refused, "expected a refusal: $result")
        assertEquals(FILE, Files.readString(file))
        assertEquals(emptyList<String>(), backups())
        return (result as TopologyWriteResult.Refused).findings
    }

    @Test
    fun `a changed value lands, with the old bytes in a dated backup`() {
        val result = writer(mapOf(FILE to topology(), EDITED to topology(port = 8802))).edit(topology(port = 8802))
        assertEquals(EDITED, Files.readString(file))
        val backup = (result as TopologyWriteResult.Written).backup
        assertEquals("splice.toml.bak-20260918T120000Z-", backup?.fileName.toString().substringBeforeLast('-') + "-")
        assertEquals(FILE, backup?.let(Files::readString))
    }

    @Test
    fun `a head naming an undeclared provider is refused by name`() {
        val stray = topology(head = HeadConfig("nope", PORT, "ex/", "m1"))
        val findings = untouched(writer(mapOf(FILE to topology())).edit(stray))
        assertEquals(listOf("heads.ex.provider"), findings.map { it.path })
    }

    @Test
    fun `a port outside the TCP range is refused by name`() {
        val findings = untouched(writer(mapOf(FILE to topology())).edit(topology(port = 0)))
        val expected = TopologyFinding("heads.ex.port", "port 0 is outside 1-65535; use a port in that range")
        assertEquals(expected, findings.single())
    }

    @Test
    fun `a head on the control plane's port is refused at the head, which is the one that gives way`() {
        val findings = untouched(writer(mapOf(FILE to topology())).edit(topology(port = 3096)))
        assertEquals(listOf("heads.ex.port"), findings.map { it.path })
    }

    @Test
    fun `a head with an empty discovery prefix is refused and the file keeps its bytes`() {
        val unbootable = topology(head = head(PORT).copy(discoveryPrefix = ""))
        val findings = untouched(writer(mapOf(FILE to topology())).edit(unbootable))
        assertEquals(listOf("heads.ex.models"), findings.map { it.path })
        assertTrue(findings.single().message.contains("discovery prefix"), findings.toString())
    }

    // A console edit is checked as boot checks the file: two rows presenting one Claude model leave the daemon no
    // catalog to build for the provider, so the write is refused at the provider's rows instead of landing a file
    // boot then refuses.
    @Test
    fun `two rows presenting one Claude model are refused at the provider's rows`() {
        val rows = listOf("m1", "m2").map { ModelEntry(it, contextWindow = WINDOW, clientModel = "claude-sonnet-4-6") }
        val twice = topology().let { it.copy(providers = it.providers.mapValues { (_, p) -> p.copy(models = rows) }) }
        val findings = untouched(writer(mapOf(FILE to topology())).edit(twice))
        assertEquals(listOf("providers.ex"), findings.map { it.path })
    }

    // 2026-09-23: only a provider that lists nothing can call an unknown id a misspelling. One whose
    // endpoint could list it drops the row at boot instead (Topology.modelsFor), so the edit passes here.
    @Test
    fun `a head roster naming a model its provider cannot list is refused by name`() {
        val roster = head(PORT).copy(models = listOf(HeadModel("m1"), HeadModel("m9")))
        val off = ModelDiscoveryConfig(exclude = listOf("*"))
        val unlisting = topology(head = roster).let { t ->
            t.copy(providers = t.providers.mapValues { (_, p) -> p.copy(discovery = off) })
        }
        val findings = untouched(writer(mapOf(FILE to topology())).edit(unlisting))
        assertEquals(listOf("heads.ex.models"), findings.map { it.path })
        assertTrue(findings.single().message.contains("'m9'"), findings.toString())
        val listing = untouched(writer(mapOf(FILE to topology())).edit(topology(head = roster)))
        assertTrue(listing.none { it.path == "heads.ex.models" }, listing.toString())
    }

    // 2026-09-22: a model the head's endpoint served at start may be named by its allowlist, and the
    // console validates that edit exactly as boot will resolve it. The edit then stops at the parse
    // table — this test predicts no composed text — which is the proof the roster check let it by.
    @Test
    fun `a head roster naming a model its endpoint served is not refused as undeclared`() {
        val roster = head(PORT).copy(models = listOf(HeadModel("m1"), HeadModel("m9")))
        val served = TopologyWriter(
            file,
            tmp.resolve("backups"),
            TopologyParse { text -> topology().also { require(text == FILE) { "unpredicted" } } },
            WallClock { NOW },
            discovered = { key -> if (key == "ex") listOf(DiscoveredModel("m9")) else emptyList() },
        )
        val findings = untouched(served.edit(topology(head = roster)))
        assertTrue(findings.none { it.path == "heads.ex.models" }, findings.toString())
        assertTrue(findings.single().message.startsWith("the edit would not parse"), findings.toString())
    }

    @Test
    fun `a tier naming an unavailable model is refused at model_slots without editing the file`() {
        val mapped = head(PORT).copy(modelSlots = mapOf("sonnet" to "m9"))
        val unlisting = topology(head = mapped).let { t ->
            t.copy(
                providers = t.providers.mapValues { (_, p) ->
                    p.copy(discovery = ModelDiscoveryConfig(exclude = listOf("*")))
                },
            )
        }
        val findings = untouched(writer(mapOf(FILE to topology())).edit(unlisting))
        assertTrue(findings.any { it.path == "heads.ex.model_slots" && "sonnet" in it.message }, findings.toString())
        val served = TopologyWriter(
            file,
            tmp.resolve("backups"),
            TopologyParse { text -> topology().also { require(text == FILE) { "unpredicted" } } },
            WallClock { NOW },
            discovered = { key -> if (key == "ex") listOf(DiscoveredModel("m9")) else emptyList() },
        )
        val candidate = topology(head = mapped).let { t ->
            t.copy(providers = t.providers.mapValues { (_, p) -> p.copy(modelSlots = mapped.modelSlots) })
        }
        val accepted = untouched(served.edit(candidate))
        assertTrue(accepted.none { it.path == "heads.ex.model_slots" }, accepted.toString())
        assertTrue(accepted.single().message.startsWith("the edit would not parse"), accepted.toString())
    }

    @Test
    fun `a file that does not parse is never edited`() {
        val findings = untouched(writer(emptyMap()).edit(topology()))
        assertTrue(findings.single().message.startsWith("splice.toml on disk does not parse"), findings.toString())
    }

    @Test
    fun `an edit that would not parse is refused before any byte moves`() {
        val findings = untouched(writer(mapOf(FILE to topology())).edit(topology(port = 8802)))
        assertTrue(findings.single().message.startsWith("the edit would not parse"), findings.toString())
    }

    @Test
    fun `an edit the loader reads back differently is refused at the key that drifted`() {
        val table = mapOf(FILE to topology(), EDITED to topology(port = 8803))
        val findings = untouched(writer(table).edit(topology(port = 8802)))
        val drift = TopologyFinding("heads.ex.port", "the writer cannot express this edit; nothing was written")
        assertEquals(drift, findings.single())
    }

    @Test
    fun `a file changed while the write was prepared is left as the other writer made it`() {
        val other = "# someone else\n$FILE"
        val racing = TopologyParse { text ->
            if (text == EDITED) Files.writeString(file, other)
            mapOf(FILE to topology(), EDITED to topology(port = 8802)).getValue(text)
        }
        val result = writer(emptyMap(), racing).edit(topology(port = 8802))
        assertTrue(result is TopologyWriteResult.Refused, result.toString())
        assertEquals(other, Files.readString(file))
        assertEquals(emptyList<String>(), backups(), "no backup and no temp file")
    }

    // Config audit, Nov 2026: an edit built from an earlier read, after another save changed the file, would patch that
    // save back out. It is refused, and the file keeps the other save.
    @Test
    fun `an edit built from a read the file no longer holds is refused and the other save stays`() {
        val stale = writer(mapOf(FILE to topology())).tree(topology(port = 8803))
        val result = writer(mapOf(FILE to topology())).write(topology(port = 8802), stale)
        val findings = untouched(result)
        assertTrue(findings.single().message.contains("changed while this write was prepared"), findings.toString())
    }

    @Test
    fun `an existing backup of the same name is never overwritten`() {
        val first = writer(mapOf(FILE to topology(), EDITED to topology(port = 8802))).edit(topology(port = 8802))
        val backup = checkNotNull((first as TopologyWriteResult.Written).backup)
        Files.writeString(backup, "kept")
        Files.writeString(file, FILE)
        writer(mapOf(FILE to topology(), EDITED to topology(port = 8802))).edit(topology(port = 8802))
        assertEquals("kept", Files.readString(backup))
    }

    @Test
    fun `the canonical tree drops TOML key quoting and default values`() {
        val quoted = topology().let { t ->
            t.copy(providers = t.providers.mapValues { (_, p) -> p.copy(extraHeaders = mapOf("\"x-api-key\"" to "k")) })
        }
        val tree = writer(mapOf(FILE to quoted)).current()
        val headers = tree.getValue("providers").jsonObject.getValue("ex").jsonObject["extra_headers"]
        assertEquals("{\"x-api-key\":\"k\"}", headers.toString())
        assertEquals(setOf("providers", "heads"), tree.keys)
    }
}
