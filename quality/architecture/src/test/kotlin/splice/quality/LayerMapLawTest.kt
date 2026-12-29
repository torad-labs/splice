// THE LAYER LAW. Every Gradle module plays exactly one role
// (src/test/resources/layer-map.toml), the composition root is one named file, and the roles point
// one way. The import check reads the real sources through Konsist; the owner of an import is the
// layer that owns the longest package the import names, so an unclassified package is never silently
// allowed.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The architectural role of a Gradle module, by the key the map files it under. */
internal enum class Layer(val key: String) {
    DOMAIN("domain"),
    ADAPTER("adapter"),
    FEATURE("feature"),
    COMPOSITION("composition"),
    TOOLING("tooling"),
    MODE("mode"),
}

/** The layers a file in [layer] may import from, read off the direction of the module graph. */
internal fun mayImport(layer: Layer): Set<Layer> = when (layer) {
    Layer.DOMAIN -> setOf(Layer.DOMAIN)
    Layer.ADAPTER -> setOf(Layer.DOMAIN, Layer.ADAPTER)
    Layer.FEATURE -> setOf(Layer.DOMAIN, Layer.ADAPTER, Layer.FEATURE)
    Layer.COMPOSITION -> Layer.entries.toSet()
    // Tooling is graded like every layer: it may import tooling, and no product module.
    Layer.TOOLING -> setOf(Layer.TOOLING)
    Layer.MODE -> setOf(Layer.DOMAIN, Layer.MODE)
}

/** The parsed layer-map.toml: each layer's Gradle module paths, and the composition root's file. */
internal data class LayerMap(
    val modulesOf: Map<Layer, List<String>>,
    val compositionRootFile: String,
)

/** One production source file, as the layer law sees it. */
internal data class ScannedFile(
    val module: String,
    val layer: Layer,
    val name: String,
    val packageName: String?,
    val imports: List<String>,
)

internal fun parseLayerMap(text: String): LayerMap {
    val document = MiniToml.parse(text)
    val modulesOf = Layer.entries.associateWith { layer ->
        checkNotNull(document.tables[layer.key]?.strings("modules")) {
            "layer-map.toml has no [${layer.key}] table with a modules list"
        }
    }
    val root = checkNotNull(document.tables["composition-root"]?.text("file")) {
        "layer-map.toml has no [composition-root] file"
    }
    return LayerMap(modulesOf, root)
}

/** [map] with each pattern entry (`:modes-*`) replaced by the [declared] modules it matches, leaving out a module the map
 *  names exactly: an exact entry wins over a pattern, as in the module law. */
internal fun expandPatterns(map: LayerMap, declared: Set<String>): LayerMap {
    val exact = map.modulesOf.values.flatten().filterNot { it.endsWith("*") }.toSet()
    val expanded = map.modulesOf.mapValues { (_, modules) ->
        modules.flatMap { entry ->
            if (!entry.endsWith("*")) {
                listOf(entry)
            } else {
                declared.filter { it.startsWith(entry.dropLast(1)) && it !in exact }.sorted()
            }
        }
    }
    return map.copy(modulesOf = expanded)
}

/** Every module the build declares must play exactly one layer, and the map may name no other module. */
internal fun classificationProblems(map: LayerMap, declared: Set<String>): List<String> {
    val layersOf = map.modulesOf.entries
        .flatMap { (layer, modules) -> modules.map { module -> module to layer } }
        .groupBy({ it.first }, { it.second })
    val unclassified = declared.sorted()
        .filter { layersOf[it].isNullOrEmpty() }
        .map { "$it is a Gradle module the layer map does not classify — add it to layer-map.toml" }
    val doubled = layersOf.filterValues { it.size > 1 }.toSortedMap()
        .map { (module, layers) ->
            "$module is classified in ${layers.map { it.key }} — a module plays exactly one layer"
        }
    val stale = layersOf.keys.filter { it !in declared }.sorted()
        .map { "$it is in layer-map.toml but the build does not declare it — delete the stale entry" }
    return unclassified + doubled + stale
}

/** The layer that owns [import]: the owner of the longest prefix of it that some source file declares as a package. */
internal fun ownerOf(import: String, owners: Map<String, Layer>): Layer? {
    var name = import
    while (true) {
        owners[name]?.let { return it }
        if ('.' !in name) return null
        name = name.substringBeforeLast('.')
    }
}

/** Each declared package belongs to one layer. A package split across layers is a breach of both. */
internal fun packageOwners(files: List<ScannedFile>): Pair<Map<String, Layer>, List<String>> {
    val layersOf = files
        .mapNotNull { file -> file.packageName?.let { it to file.layer } }
        .groupBy({ it.first }, { it.second })
    val problems = layersOf.filterValues { it.distinct().size > 1 }.toSortedMap()
        .map { (pkg, layers) ->
            "package $pkg is declared in ${layers.distinct().map { it.key }} — a package belongs to one layer"
        }
    val owners = layersOf.mapValues { (_, layers) -> layers.first() }
    return owners to problems
}

/** Modules that declare main sources but yielded no scanned file, so their imports would go ungraded. */
internal fun unreadModules(withSources: List<String>, files: List<ScannedFile>): List<String> =
    withSources.filter { module -> files.none { it.module == module } }

/** Every import that reaches a layer the importing file's layer may not reach, or one of ours that no layer owns. */
internal fun importBreaches(files: List<ScannedFile>, owners: Map<String, Layer>): List<String> =
    files.flatMap { file ->
        file.imports.mapNotNull { import ->
            val owner = ownerOf(import, owners)
            when {
                owner == null && import.startsWith(OWN_PACKAGES) ->
                    "${file.module}/${file.name} (${file.layer.key}) imports $import, whose package no scanned " +
                        "module declares — its layer is unknown, so the import cannot be graded"
                owner == null || owner in mayImport(file.layer) -> null
                else -> {
                    val allowed = mayImport(file.layer).map { it.key }.sorted()
                    "${file.module}/${file.name} (${file.layer.key}) imports $import, owned by ${owner.key}; " +
                        "${file.layer.key} may import $allowed"
                }
            }
        }
    }

/** The files under [tree], a directory of [map]'s, that declare a `main` function, one entry for each. */
internal fun processEntries(map: ProjectMap, tree: File): List<String> =
    LawScopes.of(map, tree).files.flatMap { file ->
        file.functions(includeNested = true, includeLocal = true)
            .filter { it.name == "main" }
            .map { File(file.path).canonicalFile.relativeTo(map.root.canonicalFile).invariantSeparatorsPath }
    }

private const val OWN_PACKAGES = "splice."
private const val LAYER_MAP_RESOURCE = "/layer-map.toml"
private const val COMPOSITION_MODULE = ":app"

class LayerMapLawTest {

    // P0: the module set and every directory come from the BUILD, through the one channel that fails
    // by name when absent (ProjectMap.kt).
    private val map = ProjectMap.fromSystemProperties()

    private val layerMap: LayerMap by lazy {
        val stream = checkNotNull(LayerMapLawTest::class.java.getResourceAsStream(LAYER_MAP_RESOURCE)) {
            "no $LAYER_MAP_RESOURCE on the test classpath — the layer law has no map to read"
        }
        expandPatterns(parseLayerMap(stream.use { it.readBytes().decodeToString() }), map.modules)
    }

    private fun scanned(): List<ScannedFile> = layerMap.modulesOf
        .flatMap { (layer, modules) -> modules.flatMap { scanModule(it, layer) } }

    private fun productionRoots(module: String): List<File> =
        listOf(map.mainSources(module), File(map.dir(module), "src/linuxX64Main/kotlin")).filter { it.isDirectory }

    private fun scanModule(module: String, layer: Layer): List<ScannedFile> =
        productionRoots(module).flatMap { root ->
            LawScopes.of(map, root).files.map { file ->
                ScannedFile(module, layer, file.name, file.packagee?.name, file.imports.map { it.name })
            }
        }

    @Test
    fun `every Gradle module plays exactly one layer`() {
        val problems = classificationProblems(layerMap, map.modules)
        assertTrue(problems.isEmpty()) { "LAYER MAP: ${problems.joinToString("; ")}" }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the composition root is one file, and it is the only process entry in app`(@TempDir temp: File) {
        val root = File(map.root, layerMap.compositionRootFile)
        assertTrue(root.isFile) { "composition root ${layerMap.compositionRootFile} does not exist" }
        val entries = processEntries(map, map.mainSources(COMPOSITION_MODULE))
        assertEquals(listOf(layerMap.compositionRootFile), entries) {
            "the process entry in $COMPOSITION_MODULE must be exactly the composition root; found $entries"
        }

        // Every declaration counts, however it is spaced, and a comment that names one does not.
        val synthetic = ProjectMap.parse(temp, ":app=app", setOf("build"))
        val tree = synthetic.mainSources(COMPOSITION_MODULE)
        check(tree.mkdirs()) { "the fixture module directory was not created" }
        File(tree, "Main.kt").writeText("fun main() {}\n\nfun main (args: Array<String>) {}\n")
        File(tree, "Notes.kt").writeText("// fun main( is declared in Main.kt\nval notes = 1\n")
        val declared = processEntries(synthetic, tree)
        assertEquals(listOf("Main.kt", "Main.kt"), declared.map { it.substringAfterLast('/') })
    }

    @Test
    fun `no package belongs to two layers`() {
        val (_, problems) = packageOwners(scanned())
        assertTrue(problems.isEmpty()) { "LAYER PACKAGES: ${problems.joinToString("; ")}" }
    }

    @Test
    fun `imports point one way through the layers`() {
        val files = scanned()
        val (owners, _) = packageOwners(files)
        val breaches = importBreaches(files, owners)
        assertTrue(breaches.isEmpty()) { "LAYER DIRECTION: ${breaches.joinToString("; ")}" }
    }

    @Test
    fun `tooling is scanned, every module with main sources is read, and the scan reads imports`() {
        val files = scanned()
        assertTrue(files.any { it.layer == Layer.TOOLING }) { "no tooling file was scanned, so it is not graded" }
        val withSources = layerMap.modulesOf.values.flatten().filter { productionRoots(it).isNotEmpty() }
        val unread = unreadModules(withSources, files)
        assertTrue(unread.isEmpty()) {
            "modules with main sources that yielded no file, so their imports are not graded: $unread"
        }
        assertTrue(files.sumOf { it.imports.size } > 0) {
            "the scan read no imports at all, so the import law is vacuous"
        }
    }

    @Test
    fun `a module with no read file is named`() {
        assertEquals(listOf(":core"), unreadModules(listOf(":core"), emptyList()))
        val read = ScannedFile(":core", Layer.DOMAIN, "A.kt", "splice.core", emptyList())
        assertEquals(emptyList<String>(), unreadModules(listOf(":core"), listOf(read)))
    }

    @Test
    fun `an import that reaches a layer the importer may not reach is a breach, and an allowed one is not`() {
        fun file(module: String, layer: Layer, pkg: String, vararg imports: String) =
            ScannedFile(module, layer, "F.kt", pkg, imports.toList())

        val owners = mapOf(
            "splice.core" to Layer.DOMAIN,
            "splice.up" to Layer.ADAPTER,
            "splice.head" to Layer.FEATURE,
            "splice.firchecks" to Layer.TOOLING,
        )
        // (importing file, the one import expected to breach)
        mapOf(
            file(":integrations-x", Layer.ADAPTER, "splice.x", "splice.head.HeadServer") to "splice.head.HeadServer",
            file(":core", Layer.DOMAIN, "splice.core", "splice.up.Client") to "splice.up.Client",
            file(":quality-architecture", Layer.TOOLING, "splice.firchecks.leak", "splice.core.Clock") to
                "splice.core.Clock",
        ).forEach { (importer, imported) ->
            val breaches = importBreaches(listOf(importer), owners)
            assertEquals(1, breaches.size) { "expected one breach for $imported, got $breaches" }
            assertTrue(breaches.single().contains("imports $imported")) { breaches.single() }
        }
        val allowed = listOf(
            file(":features-y", Layer.FEATURE, "splice.head", "splice.core.Clock"),
            file(":quality-architecture", Layer.TOOLING, "splice.firchecks.sub", "splice.firchecks.Registrar"),
        )
        assertEquals(emptyList<String>(), importBreaches(allowed, owners))

        // A package of ours that no scanned module declares has no layer; anyone else's is not ours to grade.
        val unowned = file(":core", Layer.DOMAIN, "splice.core", "splice.unmapped.Generated", "kotlinx.coroutines.Job")
        assertHit(importBreaches(listOf(unowned), owners), "splice.unmapped.Generated") { "it must fail by name" }
        assertEquals(1, importBreaches(listOf(unowned), owners).size)
    }

    @Test
    fun `an unclassified module and a doubly classified module both fail by name`() {
        val map = LayerMap(
            modulesOf = mapOf(
                Layer.DOMAIN to listOf(":core"),
                Layer.ADAPTER to listOf(":core", ":integrations-x"),
                Layer.FEATURE to emptyList(),
                Layer.COMPOSITION to emptyList(),
                Layer.TOOLING to emptyList(),
            ),
            compositionRootFile = "app/Main.kt",
        )
        val problems = classificationProblems(map, setOf(":core", ":integrations-x", ":features-new"))
        assertTrue(problems.any { it.startsWith(":features-new") }) { "$problems" }
        assertTrue(problems.any { it.startsWith(":core") }) { "$problems" }
    }

    @Test
    fun `a package belongs to one layer, and an import to its longest declared package prefix`() {
        val files = listOf(
            ScannedFile(":core", Layer.DOMAIN, "A.kt", "splice.shared", emptyList()),
            ScannedFile(":integrations-x", Layer.ADAPTER, "B.kt", "splice.shared", emptyList()),
        )
        val (_, problems) = packageOwners(files)
        assertEquals(1, problems.size) { "expected one split package, got $problems" }

        val owners = mapOf(
            "splice.core" to Layer.FEATURE,
            "splice.core.util" to Layer.DOMAIN,
            "splice.up" to Layer.ADAPTER,
        )
        assertEquals(Layer.DOMAIN, ownerOf("splice.core.util.Json", owners))
        assertEquals(Layer.FEATURE, ownerOf("splice.core.Clock", owners))
        assertEquals(Layer.ADAPTER, ownerOf("splice.up.Client", owners))
        assertEquals(null, ownerOf("kotlinx.coroutines.Job", owners))
    }

    // MiniToml reads this map and the role registry: what it cannot read whole it refuses, so no entry is lost silently.
    @Test
    fun `a declaration file that cannot be read whole is refused, and a whole one keeps every value`() {
        val whole = MiniToml.parse(
            """
            [x]
            flag = true # on
            list = [ # first
                "a # b", # a comment, with a comma
                false,
            ]
            empty = []
            text = "\u00e9\U0001F600" # escapes
            [[group]]
            names = ["one"] # tail
            [[group]]
            names = ["two"]
            """.trimIndent(),
        )
        val table = whole.tables.getValue("x")
        assertEquals(true, table.flag("flag"))
        assertEquals(
            MiniToml.Items(listOf(MiniToml.Text("a # b"), MiniToml.Flag(false))),
            table.keys["list"],
        )
        assertEquals(emptyList<String>(), table.strings("empty"))
        assertEquals("\u00e9\uD83D\uDE00", table.text("text"))
        assertEquals(listOf("one", "two"), whole.array("group").flatMap { it.strings("names").orEmpty() })

        val triple = "\"\"\""
        listOf(
            "k = true",
            "[x]\nk = true\nk = false",
            "[x]\nk = true\n[y]\n[x]",
            "[[x]]\n[x]",
            "[x]\nk = truejunk",
            "[x]\nk = [\"a\"] junk",
            "[x]\nk = [\n\"a\"\n] junk",
            "[x]\nk = $triple a$triple junk",
            "[x]\nk = $triple a\nb$triple junk",
            "[x]\nk = [true,,false]",
            "[x]\nk = [,]",
            "[x]\nk = \"\\u41\"",
            "[x]\nk = \"\\u+041\"",
            "[x]\nk = \"\\uD800\"",
            "[x]\nk = \"\\U00110000\"",
        ).forEach { text -> assertThrows(MiniToml.ParseError::class.java, { MiniToml.parse(text) }, text) }
    }

    @Test
    fun `a pattern entry classifies every module it matches, and an exact entry wins over it`() {
        val declared = setOf(":core", ":modes-api", ":modes-echo", ":modes-template")
        val map = LayerMap(
            modulesOf = mapOf(Layer.DOMAIN to listOf(":core"), Layer.MODE to listOf(":modes-api", ":modes-*")),
            compositionRootFile = "app/Main.kt",
        )
        val expanded = expandPatterns(map, declared)
        assertEquals(listOf(":modes-api", ":modes-echo", ":modes-template"), expanded.modulesOf[Layer.MODE])
        assertEquals(emptyList<String>(), classificationProblems(expanded, declared))
        val modeImportsFeature =
            ScannedFile(":modes-echo", Layer.MODE, "E.kt", "splice.modes.echo", listOf("splice.head.X"))
        assertEquals(1, importBreaches(listOf(modeImportsFeature), mapOf("splice.head" to Layer.FEATURE)).size)
    }
}
