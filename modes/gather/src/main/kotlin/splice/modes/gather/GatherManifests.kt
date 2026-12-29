// Compact, secret-free summaries of common project build manifests and repository documentation headings.
package splice.modes.gather

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.nio.file.Path

/** why: 8 scripts are enough to show build/test/lint entry points without cluttering the brief. */
private const val MAX_SCRIPTS = 8

/** why: 8 targets capture the primary Makefile entry points cleanly. */
private const val MAX_MAKE_TARGETS = 8

/** why: headings start with `# ` or `## ` plus at least one character of title text. */
private const val MIN_HEADING_CHARS = 3

private const val PRESENT = "present"

private val MANIFEST_FILES = listOf(
    "package.json",
    "settings.gradle.kts",
    "settings.gradle",
    "build.gradle.kts",
    "build.gradle",
    "Cargo.toml",
    "pyproject.toml",
    "go.mod",
    "pom.xml",
    "Makefile",
)

private val DOC_FILES = listOf(
    "AGENTS.md",
    "CLAUDE.md",
    "README.md",
    "CONTRIBUTING.md",
)

private val MAKE_TARGET = Regex("^([A-Za-z0-9_.-]+)\\s*:(?!=)")
private val TOML_NAME = Regex("^name\\s*=\\s*\"([^\"]+)\"")
private val GO_MODULE = Regex("^module\\s+(\\S+)")
private val GRADLE_INCLUDE = Regex("include\\(([^)]+)\\)")
private val GRADLE_COMMENT = Regex("/\\*[\\s\\S]*?\\*/|//[^\\n]*")

/** A module path written out in full: a string with nothing filled in when the build runs. */
private val GRADLE_LITERAL = Regex("\"[^\"$]+\"|'[^']+'")

/** One summarized manifest or doc file. */
internal data class NamedSummary(val file: String, val summary: String)

/** Extracts concise, secret-free metadata from top-level manifests and docs inside a workspace root. */
internal class GatherManifests(private val policy: GatherPolicy) {
    fun manifests(root: Path): List<NamedSummary> = MANIFEST_FILES.mapNotNull { file ->
        policy.readBoundedText(root, root.resolve(file))?.let { NamedSummary(file, summarizeManifest(file, it)) }
    }

    fun docs(root: Path): List<NamedSummary> = DOC_FILES.mapNotNull { file ->
        val headings = policy.readBoundedText(root, root.resolve(file))?.let(::extractHeadings).orEmpty()
        if (headings.isEmpty()) null else NamedSummary(file, headings.joinToString(" | "))
    }

    private fun summarizeManifest(file: String, text: String): String = when (file) {
        "package.json" -> summarizePackageJson(text)
        "Cargo.toml", "pyproject.toml" -> summarizeTomlManifest(text)
        "go.mod" -> summarizeGoMod(text)
        "Makefile" -> summarizeMakefile(text)
        "settings.gradle.kts", "settings.gradle" -> summarizeGradleSettings(text)
        else -> PRESENT
    }

    private fun summarizePackageJson(text: String): String {
        val obj = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: SerializationException) {
            HandledFailures.record("modes.gather.manifests.parsePackageJson", failure)
            null
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("modes.gather.manifests.packageJsonArgument", failure)
            null
        } ?: return PRESENT
        val parts = buildList {
            JsonScalars.str(obj, "name")?.let { add("name=${policy.oneLine(it)}") }
            val scripts = (obj["scripts"] as? JsonObject)?.keys?.sorted()?.take(MAX_SCRIPTS).orEmpty()
            if (scripts.isNotEmpty()) add(policy.oneLine("scripts=[${scripts.joinToString(", ")}]"))
        }
        return parts.joinToString(", ").ifEmpty { PRESENT }
    }

    private fun summarizeTomlManifest(text: String): String {
        val name = text.lineSequence().mapNotNull { TOML_NAME.find(it.trim())?.groupValues?.get(1) }.firstOrNull()
        return if (name != null) "name=${policy.oneLine(name)}" else PRESENT
    }

    private fun summarizeGoMod(text: String): String {
        val module = text.lineSequence().mapNotNull { GO_MODULE.find(it.trim())?.groupValues?.get(1) }.firstOrNull()
        return if (module != null) "module=${policy.oneLine(module)}" else PRESENT
    }

    private fun summarizeMakefile(text: String): String {
        val targets = text.lineSequence()
            .mapNotNull { MAKE_TARGET.find(it)?.groupValues?.get(1) }
            .filterNot { it.startsWith(".") }
            .distinct()
            .take(MAX_MAKE_TARGETS)
            .toList()
        return if (targets.isEmpty()) PRESENT else "targets=[${targets.joinToString(", ")}]"
    }

    private fun summarizeGradleSettings(text: String): String {
        val modules = GRADLE_INCLUDE.findAll(text.replace(GRADLE_COMMENT, ""))
            .flatMap { match -> match.groupValues[1].split(',').map(String::trim).filter(String::isNotEmpty) }
            .toList()
        return when {
            modules.isEmpty() -> PRESENT
            modules.all(GRADLE_LITERAL::matches) -> "Gradle multi-module (${modules.size} included)"
            // An include the build computes can stand for any number of modules.
            else -> "Gradle multi-module"
        }
    }

    private fun extractHeadings(text: String): List<String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("# ") || it.startsWith("## ") }
        .map { policy.oneLine(it) }
        .filter { it.length >= MIN_HEADING_CHARS }
        .take(MAX_DOC_HEADINGS)
        .toList()
}
