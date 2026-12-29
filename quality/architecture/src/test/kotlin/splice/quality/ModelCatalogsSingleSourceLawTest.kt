// V4-98 (updated for live API discovery and the JSON profile catalogue): built-in provider profiles in
// add-profiles.json must NOT hardcode model rows or prices, and DEFAULT_TOML in TopologyLoader.kt must NOT preselect any
// provider.
//
// WHY THIS EXISTS. Built-in cloud providers publish live `/models` endpoints that Splice polls at startup, on
// credential changes, periodically, and on demand. Hardcoding model IDs in AddProfileCatalog caused newly added
// configs to pin stale models and hide newly released ones. Only custom inference endpoints and local runtimes accept
// operator-supplied `[[providers.*.models]]` rows at `splice add` time. Prices live in `published-rates.tsv`, not in
// the profile catalogue, so the two cannot drift.
package splice.quality

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object ModelRosters {
    const val STARTER_MARKER = "DEFAULT_TOML"

    private const val RAW_QUOTE = "\"\"\""

    private val STARTER_DECLARATION = Regex("\\bval\\s+$STARTER_MARKER\\b[^=\\n]*=\\s*")
    private val TABLE = Regex("^[ \\t]*(\\[\\[?)([^\\[\\]\\n]+)\\]\\]?[ \\t]*\\z")
    private val PRICE_FIELD = Regex("\"(?:rates|prices|input|output|cache_read)\"\\s*:")

    data class Starter(val text: String?, val problems: List<String>)

    fun extractStarterToml(source: String, label: String): Starter {
        // The declaration itself: a comment or a reference that names the starter says nothing of its text.
        val declaration = STARTER_DECLARATION.find(KotlinText.blankComments(source))
        val value = declaration?.range?.last?.plus(1)
        val open = value?.takeIf { source.startsWith(RAW_QUOTE, it) } ?: -1
        val close = if (open < 0) -1 else source.indexOf(RAW_QUOTE, open + RAW_QUOTE.length)
        return when {
            declaration == null ->
                Starter(null, listOf("$label: $STARTER_MARKER not found — the starter roster's source is absent"))
            open < 0 ->
                Starter(null, listOf("$label: $STARTER_MARKER is not declared as a raw string literal"))
            close < 0 ->
                Starter(null, listOf("$label: $STARTER_MARKER's raw string is unterminated"))
            else -> Starter(source.substring(open + RAW_QUOTE.length, close), emptyList())
        }
    }

    fun starterProviders(toml: String): List<String> = toml.lines().mapNotNull { raw ->
        val line = raw.substringBefore('#')
        val header = TABLE.find(line) ?: return@mapNotNull null
        val parts = header.groupValues[2].split(".").map { it.trim() }
        parts.getOrNull(1)?.takeIf { parts.firstOrNull() == "providers" }
    }.distinct()

    fun parseProfiles(source: String, label: String): Pair<List<JsonObject>, List<String>> {
        val parsed = runCatching { Json.parseToJsonElement(source).jsonArray }.getOrElse { failure ->
            return emptyList<JsonObject>() to listOf("$label: is not a JSON array (${failure.message})")
        }
        val profiles = parsed.mapNotNull { it as? JsonObject }
        val problems = if (profiles.size != parsed.size) {
            listOf("$label: every profile row must be a JSON object")
        } else {
            emptyList()
        }
        return profiles to problems
    }

    fun hardcodedModelCount(profiles: List<JsonObject>): Int = profiles.sumOf { profile ->
        (profile["models"] as? JsonArray)?.count { it is JsonObject } ?: 0
    }

    fun priceFieldCount(source: String): Int = PRICE_FIELD.findAll(source).count()
}

internal object ModelCatalogsSingleSource {
    const val CATALOG_IN_ONBOARDING = "src/main/resources/add-profiles.json"
    const val STARTER_IN_TOPOLOGY = "splice/topology/TopologyLoader.kt"

    data class Surface(val rel: String, val file: File)
    data class Surfaces(val catalog: Surface, val starter: Surface)

    fun surfaces(map: ProjectMap): Surfaces {
        val catalog = File(map.dir(":features-onboarding"), CATALOG_IN_ONBOARDING)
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
            val (profiles, parseProblems) = ModelRosters.parseProfiles(text, surfaces.catalog.rel)
            problems += parseProblems
            if (parseProblems.isEmpty()) {
                if (profiles.isEmpty()) {
                    problems += "${surfaces.catalog.rel}: parsed 0 AddProfile rows — refusing to pass vacuously"
                }
                val models = ModelRosters.hardcodedModelCount(profiles)
                if (models > 0) {
                    problems += "${surfaces.catalog.rel}: hardcodes $models AddModel row(s) — built-in profiles must " +
                        "discover models from their live API instead of hardcoding them"
                }
                val prices = ModelRosters.priceFieldCount(text)
                if (prices > 0) {
                    problems += "${surfaces.catalog.rel}: carries $prices price field(s) — prices live in " +
                        "published-rates.tsv so a profile cannot drift from the shipped table"
                }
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
    fun `built-in profiles hardcode no models or prices and starter preselects no providers - V4-98`() {
        val surfaces = ModelCatalogsSingleSource.surfaces(map)
        val problems = ModelCatalogsSingleSource.audit(surfaces)
        assertTrue(problems.isEmpty()) {
            problems.joinToString(separator = "\n  - ", prefix = "NO HARDCODED CLOUD MODELS (V4-98) violated:\n  - ")
        }
    }

    private class Tree(val root: File) {
        private val synthetic = ProjectMap.parse(
            root,
            ":features-onboarding=features/onboarding;:core=core;:integrations-topology=integrations/topology",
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
    fun `profiles discover live, and a hardcoded model, price or starter provider fails - V4-98`(
        @TempDir root: File,
    ) {
        with(Tree(root)) {
            write()
            assertEquals(emptyList<String>(), audit(), "clean live-discovery catalog and empty starter must pass")

            write(catalog = CATALOG_WITH_MODEL)
            val modelHits = audit()
            assertTrue(modelHits.any { "hardcodes 1 AddModel" in it }, "hardcoded AddModel must be RED: $modelHits")

            write(catalog = CATALOG_WITH_PRICE)
            val priceHits = audit()
            assertTrue(priceHits.any { "price field" in it }, "hardcoded price must be RED: $priceHits")

            write(starter = STARTER_WITH_PROVIDER)
            val starterHits = audit()
            assertTrue(starterHits.any { "preselects provider" in it }, "starter provider must be RED: $starterHits")

            write(starter = STARTER_WITH_PROVIDER.replace("[providers.codex]", "[providers . codex]"))
            assertEquals(starterHits, audit(), "a spaced table header names the same provider")

            write(starter = STARTER_DECOY + STARTER_WITH_PROVIDER)
            assertEquals(starterHits, audit(), "a comment that names the starter is not its declaration")
        }
    }
}

private const val CATALOG_OK = """
[
  {
    "name": "codex",
    "base_url": "https://chatgpt.com/backend-api/codex",
    "dialect": "openai-responses",
    "auth_kind": "chatgpt-oauth",
    "head_key": "codex",
    "summary": "ChatGPT subscription over the Responses API (browser sign-in)",
    "discover_models": true
  }
]
"""

private const val CATALOG_WITH_MODEL = """
[
  {
    "name": "codex",
    "models": [
      {"id": "gpt-6-sol", "label": "GPT-6 Sol", "context_window": 272000}
    ]
  }
]
"""

private const val CATALOG_WITH_PRICE = """
[
  {
    "name": "codex",
    "rates": {"input": 1.0, "output": 4.0}
  }
]
"""

private const val STARTER_OK = """
private val DEFAULT_TOML = ${"\"\"\""}
[daemon]
control_port = 3096
${"\"\"\""}
"""

private const val STARTER_DECOY = """
// DEFAULT_TOML is written on the first run.
private val OTHER = ${"\"\"\""}safe${"\"\"\""}
"""

private const val STARTER_WITH_PROVIDER = """
private val DEFAULT_TOML = ${"\"\"\""}
[daemon]
control_port = 3096
[providers.codex]
base_url = "https://chatgpt.com/backend-api/codex"
${"\"\"\""}
"""
