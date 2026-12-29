package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.Knob
import splice.core.config.headOnlyKnobKeys
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

/** A commented `# key = value` line of the example's KNOB REFERENCE block. */
private val KNOB_LINE = Regex("""# [A-Za-z][A-Za-z0-9]* = .*""")

class ExampleKnobReferenceTest {

    // The KNOB REFERENCE gives each key's value as the string maps take it, so a bare number or boolean is refused at
    // boot. The whole block, each line uncommented where its key may be set ([defaults], or a provider's overrides for
    // the keys only a route sets for itself), must boot with nothing refused, and every key it names must be a knob.
    @Test
    fun `the knob reference uncommented where each key may be set boots with nothing refused and names only knobs`(
        @TempDir dir: Path,
    ) {
        val reference = knobReference()
        val (perRoute, shared) = reference.partition { it.substringBefore(" = ") in headOnlyKnobKeys }
        val file = Files.writeString(dir.resolve("splice.toml"), configured(shared, perRoute))

        val loaded = TopologyLoader.loadForBoot(file)

        assertEquals(emptyList<String>(), loaded.topology.off.map { it.text() }, "what boot refuses")
        assertEquals(emptyList<String>(), loaded.warnings.map { it.text() }, "what boot warns of")
        val set = loaded.declared.defaults.keys + loaded.declared.providers.getValue("demo").overrides.keys
        assertEquals(reference.size, set.size, "every reference line is one entry: $set")
        val knobs = Knob.entries.map { it.key }.toSet()
        assertEquals(emptyList<String>(), set.filter { it !in knobs }, "reference keys that are no knob")
    }

    private fun configured(shared: List<String>, perRoute: List<String>): String = """
        |[defaults]
        |${shared.joinToString("\n")}
        |
        |[providers.demo]
        |dialect = "openai-chat"
        |base_url = "https://example.invalid/v1"
        |auth = { kind = "api-key", env = "DEMO_KEY" }
        |[[providers.demo.models]]
        |id = "demo-model"
        |context_window = 200000
        |[providers.demo.overrides]
        |${perRoute.joinToString("\n")}
        |
    """.trimMargin()

    /** The block's `# key = value` lines, uncommented; its prose and continuation lines are no keys. */
    private fun knobReference(): List<String> {
        val lines = exampleToml().lines()
        val start = lines.indexOfFirst { "KNOB REFERENCE" in it }
        val end = lines.indexOfFirst { it.startsWith("# ── ENVIRONMENT") }
        check(start in 0 until end) { "the KNOB REFERENCE block is not where the example keeps it" }
        return lines.subList(start, end).filter { KNOB_LINE.matches(it) }.map { it.removePrefix("# ") }
            .also { check(it.isNotEmpty()) { "no `# key = value` line in the KNOB REFERENCE block" } }
    }

    private fun exampleToml(): String =
        checkNotNull(javaClass.getResourceAsStream("/splice.example.toml")) {
            "splice.example.toml is not on the classpath"
        }.bufferedReader().use { it.readText() }
}
