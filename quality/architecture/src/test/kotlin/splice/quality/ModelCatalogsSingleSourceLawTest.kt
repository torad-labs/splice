// V4-98 (updated for live API discovery): built-in provider profiles in AddProfileCatalog.kt must NOT hardcode
// model rows, and DEFAULT_TOML in TopologyLoader.kt must NOT preselect any provider.
//
// WHY THIS EXISTS. Built-in cloud providers publish live `/models` endpoints that Splice polls at startup, on
// credential changes, periodically, and on demand. Hardcoding model IDs in AddProfileCatalog.kt caused newly added
// configs to pin stale models and hide newly released ones. Only custom inference endpoints and local runtimes accept
// operator-supplied `[[providers.*.models]]` rows at `splice add` time.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object ModelRosters {
    const val STARTER_MARKER = "DEFAULT_TOML"

    private const val RAW_QUOTE = "\"\"\""
    private const val BLOCK_CLOSE = "*/"

    private val TABLE = Regex("^[ \\t]*(\\[\\[?)([^\\[\\]\\n]+)\\]\\]?[ \\t]*\\z")
    private val ADD_MODEL_CALL = Regex("\\bAddModel\\s*\\(")
    private val ADD_PROFILE_CALL = Regex("\\bAddProfile\\s*\\(")

    data class Starter(val text: String?, val problems: List<String>)

    fun stripKotlinComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            i = when {
                source.startsWith(RAW_QUOTE, i) -> copyRawString(source, i, out)
                ch == '"' || ch == '\'' -> copyQuoted(source, i, out)
                source.startsWith("//", i) -> skipLineComment(source, i)
                source.startsWith("/*", i) -> skipBlockComment(source, i)
                else -> {
                    out.append(ch)
                    i + 1
                }
            }
        }
        return out.toString()
    }

    private fun copyRawString(source: String, at: Int, out: StringBuilder): Int {
        out.append(RAW_QUOTE)
        var i = at + RAW_QUOTE.length
        while (i < source.length && !source.startsWith(RAW_QUOTE, i)) {
            out.append(source[i])
            i += 1
        }
        val closed = i < source.length
        if (closed) out.append(RAW_QUOTE)
        return if (closed) i + RAW_QUOTE.length else i
    }

    private fun copyQuoted(source: String, at: Int, out: StringBuilder): Int {
        val quote = source[at]
        out.append(quote)
        var i = at + 1
        var escape = false
        while (i < source.length) {
            val ch = source[i]
            out.append(ch)
            i += 1
            val closes = !escape && ch == quote
            escape = !escape && ch == '\\'
            if (closes) break
        }
        return i
    }

    private fun skipLineComment(source: String, at: Int): Int {
        val newline = source.indexOf('\n', at)
        return if (newline < 0) source.length else newline
    }

    private fun skipBlockComment(source: String, at: Int): Int {
        val end = source.indexOf(BLOCK_CLOSE, at + 2)
        return if (end < 0) source.length else end + BLOCK_CLOSE.length
    }

    fun extractStarterToml(source: String, label: String): Starter {
        val anchor = source.indexOf(STARTER_MARKER)
        val open = if (anchor < 0) -1 else source.indexOf(RAW_QUOTE, anchor)
        val close = if (open < 0) -1 else source.indexOf(RAW_QUOTE, open + RAW_QUOTE.length)
        return when {
            anchor < 0 ->
                Starter(null, listOf("$label: $STARTER_MARKER not found — the starter roster's source is absent"))
            open < 0 ->
                Starter(null, listOf("$label: $STARTER_MARKER is not followed by a raw string literal"))
            close < 0 ->
                Starter(null, listOf("$label: $STARTER_MARKER's raw string is unterminated"))
            else -> Starter(source.substring(open + RAW_QUOTE.length, close), emptyList())
        }
    }

    fun starterProviders(toml: String): List<String> = toml.lines().mapNotNull { raw ->
        val line = raw.substringBefore('#')
        val header = TABLE.find(line) ?: return@mapNotNull null
        val parts = header.groupValues[2].trim().split(".")
        parts.getOrNull(1)?.takeIf { parts.firstOrNull() == "providers" }
    }.distinct()

    fun profileCount(source: String): Int = ADD_PROFILE_CALL.findAll(stripKotlinComments(source)).count()

    fun hardcodedModelCount(source: String): Int = ADD_MODEL_CALL.findAll(stripKotlinComments(source)).count()
}

internal object ModelCatalogsSingleSource {
    const val CATALOG_IN_CONFIGURATION = "splice/configuration/add/AddProfileCatalog.kt"
    const val STARTER_IN_TOPOLOGY = "splice/topology/TopologyLoader.kt"

    data class Surface(val rel: String, val file: File)
    data class Surfaces(val catalog: Surface, val starter: Surface)

    fun surfaces(map: ProjectMap): Surfaces {
        val catalog = File(map.mainSources(":features-configuration"), CATALOG_IN_CONFIGURATION)
        val starter = File(map.mainSources(":integrations-topology"), STARTER_IN_TOPOLOGY)
        return Surfaces(
            Surface(KotlinText.rel(map, catalog), catalog),
            Surface(KotlinText.rel(map, starter), starter),
        )
    }

    fun audit(surfaces: Surfaces): List<String> {
        val problems = mutableListOf<String>()
        if (!surfaces.catalog.file.isFile) {
            problems += "${surfaces.catalog.rel}: missing"
        } else {
            val text = surfaces.catalog.file.readText()
            val profiles = ModelRosters.profileCount(text)
            if (profiles == 0) {
                problems += "${surfaces.catalog.rel}: parsed 0 AddProfile rows — refusing to pass vacuously"
            }
            val models = ModelRosters.hardcodedModelCount(text)
            if (models > 0) {
                problems += "${surfaces.catalog.rel}: hardcodes $models AddModel row(s) — built-in profiles must " +
                    "discover models from their live API instead of hardcoding them"
            }
        }
        if (!surfaces.starter.file.isFile) {
            problems += "${surfaces.starter.rel}: missing"
        } else {
            val starter = ModelRosters.extractStarterToml(surfaces.starter.file.readText(), surfaces.starter.rel)
            problems += starter.problems
            val providers = starter.text?.let(ModelRosters::starterProviders).orEmpty()
            if (providers.isNotEmpty()) {
                problems += "${surfaces.starter.rel}:${ModelRosters.STARTER_MARKER}: " +
                    "first-run topology preselects provider(s) $providers; choose via splice add instead"
            }
        }
        return problems
    }
}

class ModelCatalogsSingleSourceLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `built-in profiles hardcode no models and starter preselects no providers - V4-98`() {
        val surfaces = ModelCatalogsSingleSource.surfaces(map)
        val problems = ModelCatalogsSingleSource.audit(surfaces)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "NO HARDCODED CLOUD MODELS (V4-98) violated:\n  - ")
        }
    }

    private class Tree(val root: File) {
        private val synthetic = ProjectMap.parse(
            root,
            ":features-configuration=features/configuration;:core=core;:integrations-topology=integrations/topology",
            setOf("build"),
        )
        val surfaces = ModelCatalogsSingleSource.surfaces(synthetic)

        fun write(catalog: String = CATALOG_OK, starter: String = STARTER_OK) {
            for ((surface, text) in listOf(surfaces.catalog to catalog, surfaces.starter to starter)) {
                surface.file.parentFile.mkdirs()
                surface.file.writeText(text)
            }
        }

        fun audit() = ModelCatalogsSingleSource.audit(surfaces)
    }

    @Test
    fun `the law passes when profiles discover live and fails when a model or starter provider is hardcoded - V4-98`(
        @TempDir root: File,
    ) {
        with(Tree(root)) {
            write()
            assertEquals(emptyList<String>(), audit(), "clean live-discovery catalog and empty starter must pass")

            write(catalog = CATALOG_WITH_MODEL)
            val modelHits = audit()
            assertTrue(modelHits.any { "hardcodes 1 AddModel" in it }, "hardcoded AddModel must be RED: $modelHits")

            write(starter = STARTER_WITH_PROVIDER)
            val starterHits = audit()
            assertTrue(starterHits.any { "preselects provider" in it }, "starter provider must be RED: $starterHits")
        }
    }
}

private const val CATALOG_OK = """
internal class AddProfileCatalog {
    val rows = listOf(
        AddProfile(name = "codex", baseUrl = "https://chatgpt.com/backend-api/codex", models = emptyList()),
    )
}
"""

private const val CATALOG_WITH_MODEL = """
internal class AddProfileCatalog {
    val rows = listOf(
        AddProfile(
            name = "codex",
            baseUrl = "https://chatgpt.com/backend-api/codex",
            models = listOf(AddModel("gpt-6-sol", "GPT-6 Sol", 272_000L)),
        ),
    )
}
"""

private const val STARTER_OK = """
private val DEFAULT_TOML = ${"\"\"\""}
[daemon]
control_port = 3096
${"\"\"\""}
"""

private const val STARTER_WITH_PROVIDER = """
private val DEFAULT_TOML = ${"\"\"\""}
[daemon]
control_port = 3096
[providers.codex]
base_url = "https://chatgpt.com/backend-api/codex"
${"\"\"\""}
"""
