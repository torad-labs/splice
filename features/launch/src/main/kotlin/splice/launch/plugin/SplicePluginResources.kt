// Packaged resource catalog and readers for the bundled Splice Claude Code plugin.
package splice.launch.plugin

import splice.client.mcp.CLAUDE_PLUGIN_DIR
import splice.client.mcp.PLUGIN_JSON_FILE

internal const val SPLICE_PLUGIN_NAME: String = "splice"
internal const val SPLICE_PLUGIN_SENTINEL: String = "<!-- splice-managed: splice-plugin -->"
internal const val SPLICE_PLUGIN_MARKER: String = ".splice-managed"
internal const val PLUGIN_SKILLS_DIR: String = "skills"
internal const val PLUGIN_REFERENCES_DIR: String = "references"
internal const val PLUGIN_SKILL_MD: String = "SKILL.md"
internal const val PLUGIN_MANIFEST_PATH: String = "$CLAUDE_PLUGIN_DIR/$PLUGIN_JSON_FILE"

internal class SplicePluginResources(private val classLoader: ClassLoader? = null) {
    public fun skillNames(): List<String> = SKILL_NAMES

    public fun retiredSkillFiles(): Map<String, List<String>> = RETIRED_SKILL_FILES

    public fun readSkill(name: String): String? =
        if (name in SKILL_NAMES) readResource("$PLUGIN_SKILLS_DIR/$name/$PLUGIN_SKILL_MD") else null

    public fun pluginFiles(): Map<String, String> =
        PLUGIN_FILES.associateWith(::readResource) + (SPLICE_PLUGIN_MARKER to SPLICE_PLUGIN_MARKER_TEXT)

    public fun skillFiles(name: String): Map<String, String> =
        skillRelativeFiles(name).associateWith { rel -> readResource("$PLUGIN_SKILLS_DIR/$name/$rel") }

    public fun pluginManagedPaths(): List<String> = PLUGIN_FILES + SPLICE_PLUGIN_MARKER

    public fun skillRelativeFiles(name: String): List<String> {
        val prefix = "$PLUGIN_SKILLS_DIR/$name/"
        return PLUGIN_FILES.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
    }

    private fun readResource(relative: String): String {
        val loader = classLoader ?: javaClass.classLoader
        val stream = loader.getResourceAsStream("$RESOURCE_ROOT/$relative")
            ?: error("the packaged Splice plugin file $relative is missing")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}

private const val RESOURCE_ROOT = "splice/plugin"
private const val SPLICE_PLUGIN_MARKER_TEXT = "splice-plugin\n"

private val SKILL_NAMES = listOf("splice", "splice-peer", "splice-mods", "splice-desktop-policy")

// Previously bundled skill folders renamed or retired across releases; cleaned up on install/upgrade/uninstall
// ONLY when their SKILL.md carries SPLICE_PLUGIN_SENTINEL so user-authored skills are never touched. Files go in this
// order, SKILL.md last, so a removal that fails partway still finds the sentinel on its next run.
private val RETIRED_SKILL_FILES: Map<String, List<String>> = mapOf(
    "splice-usage" to listOf(
        "$PLUGIN_REFERENCES_DIR/cli-and-api.md",
        PLUGIN_SKILL_MD,
    ),
)

// Explicit manifest of every packaged plugin file so install/retire never scans JAR entries at runtime.
private val PLUGIN_FILES = listOf(
    PLUGIN_MANIFEST_PATH,
    "$PLUGIN_SKILLS_DIR/splice/$PLUGIN_SKILL_MD",
    "$PLUGIN_SKILLS_DIR/splice/$PLUGIN_REFERENCES_DIR/cli-and-api.md",
    "$PLUGIN_SKILLS_DIR/splice-peer/$PLUGIN_SKILL_MD",
    "$PLUGIN_SKILLS_DIR/splice-mods/$PLUGIN_SKILL_MD",
    "$PLUGIN_SKILLS_DIR/splice-mods/$PLUGIN_REFERENCES_DIR/ts-mod-v2.md",
    "$PLUGIN_SKILLS_DIR/splice-mods/$PLUGIN_REFERENCES_DIR/external-jar-mode.md",
    "$PLUGIN_SKILLS_DIR/splice-mods/$PLUGIN_REFERENCES_DIR/contract.ts",
    "$PLUGIN_SKILLS_DIR/splice-desktop-policy/$PLUGIN_SKILL_MD",
    "$PLUGIN_SKILLS_DIR/splice-desktop-policy/$PLUGIN_REFERENCES_DIR/policy-catalog.md",
    "$PLUGIN_SKILLS_DIR/splice-desktop-policy/$PLUGIN_REFERENCES_DIR/ccd-policy.json",
)
