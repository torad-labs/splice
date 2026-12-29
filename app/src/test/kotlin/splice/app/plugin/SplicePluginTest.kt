package splice.app.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.launch.plugin.PluginLayResult
import splice.launch.plugin.PluginRetireResult
import splice.launch.plugin.PluginTargetState
import splice.launch.plugin.SplicePlugin
import java.nio.file.Files
import java.nio.file.Path

// The installed plugin must retain these wire markers even if implementation constants change.
private const val SPLICE_PLUGIN_MARKER = ".splice-managed"
internal const val SPLICE_PLUGIN_SENTINEL = "<!-- splice-managed: splice-plugin -->"

class SplicePluginTest {
    private val plugin = SplicePlugin()

    @Test
    fun `all 11 bundled resources load, plugin json has real version, and copied refs match sources`() {
        assertEquals(
            listOf("splice", "splice-peer", "splice-mods", "splice-desktop-policy"),
            plugin.skillNames(),
        )
        assertNull(plugin.readSkill("nonexistent"))
        assertNull(plugin.readSkill("splice-usage"))

        val loader = SplicePlugin::class.java.classLoader
        val manifestText = requireNotNull(loader.getResourceAsStream("splice/plugin/.claude-plugin/plugin.json"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val manifest = Json.parseToJsonElement(manifestText).jsonObject
        assertEquals("splice", manifest["name"]?.jsonPrimitive?.content)
        val version = manifest["version"]?.jsonPrimitive?.content
        assertNotEquals("@SPLICE_VERSION@", version)
        assertTrue(Regex("""^\d+\.\d+\.\d+.*$""").matches(version.orEmpty()), "unexpected version: $version")
        assertFalse("skills" in manifest, "Claude Code auto-discovers skills/*/SKILL.md without a skills field")

        plugin.skillNames().forEach { name ->
            val markdown = requireNotNull(plugin.readSkill(name))
            assertTrue(SPLICE_PLUGIN_SENTINEL in markdown, "$name must carry the splice-managed sentinel")
            assertTrue("name: $name" in markdown, "$name frontmatter must match skill name")
        }

        val expectedResources = listOf(
            ".claude-plugin/plugin.json",
            "skills/splice/SKILL.md",
            "skills/splice/references/cli-and-api.md",
            "skills/splice-peer/SKILL.md",
            "skills/splice-mods/SKILL.md",
            "skills/splice-mods/references/ts-mod-v2.md",
            "skills/splice-mods/references/external-jar-mode.md",
            "skills/splice-mods/references/contract.ts",
            "skills/splice-desktop-policy/SKILL.md",
            "skills/splice-desktop-policy/references/policy-catalog.md",
            "skills/splice-desktop-policy/references/ccd-policy.json",
        )
        expectedResources.forEach { rel ->
            val bytes = loader.getResourceAsStream("splice/plugin/$rel")?.use { it.readBytes() }
            assertTrue(bytes != null && bytes.isNotEmpty(), "missing or empty classpath resource: $rel")
        }
        assertCopiedRefsMatchSources(loader)
    }

    private fun assertCopiedRefsMatchSources(loader: ClassLoader) {
        val contractPath = listOf(Path.of("../mods/contract/index.ts"), Path.of("mods/contract/index.ts"))
            .first { Files.isRegularFile(it) }
        val bundledContract = requireNotNull(
            loader.getResourceAsStream("splice/plugin/skills/splice-mods/references/contract.ts"),
        ).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals(Files.readString(contractPath), bundledContract)

        val policyPath = listOf(
            Path.of("../features/desktop/src/main/resources/claude-code-desktop-policy/ccd-policy.json"),
            Path.of("features/desktop/src/main/resources/claude-code-desktop-policy/ccd-policy.json"),
        ).first { Files.isRegularFile(it) }
        val bundledPolicy = requireNotNull(
            loader.getResourceAsStream("splice/plugin/skills/splice-desktop-policy/references/ccd-policy.json"),
        ).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals(Files.readString(policyPath), bundledPolicy)
    }

    @Test
    fun `layPlugin writes full tree plus marker, is idempotent, and refreshes stale copies`(@TempDir root: Path) {
        val target = root.resolve("splice")

        assertEquals(PluginLayResult.Written(target), plugin.layPlugin(target))
        assertTrue(Files.isRegularFile(target.resolve(SPLICE_PLUGIN_MARKER)))
        assertTrue(Files.isRegularFile(target.resolve(".claude-plugin/plugin.json")))
        assertTrue(Files.isRegularFile(target.resolve("skills/splice/references/cli-and-api.md")))
        assertTrue(Files.isRegularFile(target.resolve("skills/splice-peer/SKILL.md")))
        assertTrue(Files.isRegularFile(target.resolve("skills/splice-mods/references/contract.ts")))
        assertTrue(Files.isRegularFile(target.resolve("skills/splice-desktop-policy/references/ccd-policy.json")))

        assertEquals(PluginLayResult.Current(target), plugin.layPlugin(target))

        Files.writeString(target.resolve("skills/splice/SKILL.md"), "$SPLICE_PLUGIN_SENTINEL\nstale\n")
        assertEquals(PluginLayResult.Written(target), plugin.layPlugin(target))
        assertEquals(plugin.readSkill("splice"), Files.readString(target.resolve("skills/splice/SKILL.md")))
    }

    @Test
    fun `upgrade from splice-usage to splice prunes managed legacy dir and protects user-authored files`(
        @TempDir home: Path,
    ) {
        val env = EnvReader { if (it == "HOME") home.toString() else null }
        UserHome.within(home) {
            val pluginDir = home.resolve(".claude/skills/splice")
            val agentsDir = home.resolve(".agents/skills")

            // Seed a pre-rename managed install in both the plugin tree and standalone .agents/skills.
            assertEquals(PluginLayResult.Written(pluginDir), plugin.layPlugin(pluginDir))
            val legacyPluginDir = Files.createDirectories(pluginDir.resolve("skills/splice-usage/references"))
            Files.writeString(
                pluginDir.resolve("skills/splice-usage/SKILL.md"),
                "---\nname: splice-usage\n---\n$SPLICE_PLUGIN_SENTINEL\nold\n",
            )
            Files.writeString(legacyPluginDir.resolve("cli-and-api.md"), "old ref\n")

            val legacyAgentRefs = Files.createDirectories(agentsDir.resolve("splice-usage/references"))
            Files.writeString(
                agentsDir.resolve("splice-usage/SKILL.md"),
                "---\nname: splice-usage\n---\n$SPLICE_PLUGIN_SENTINEL\nold\n",
            )
            Files.writeString(legacyAgentRefs.resolve("cli-and-api.md"), "old ref\n")

            // Status notices the retired managed skill inside the plugin dir as outdated.
            assertEquals(PluginTargetState.Outdated, plugin.statusDefaults(env).first().state)

            val laid = plugin.layDefaults(env)
            assertEquals(PluginLayResult.Written(pluginDir), laid.plugin)
            assertFalse(Files.exists(pluginDir.resolve("skills/splice-usage")), "retired plugin skill must be removed")
            assertFalse(Files.exists(agentsDir.resolve("splice-usage")), "retired standalone skill must be removed")
            assertTrue(Files.isRegularFile(pluginDir.resolve("skills/splice/SKILL.md")))
            assertTrue(Files.isRegularFile(agentsDir.resolve("splice/SKILL.md")))
            assertStatus(home, env, PluginTargetState.Installed)

            // A user-authored splice-usage without the splice-managed sentinel must never be touched.
            val userLegacyDir = Files.createDirectories(agentsDir.resolve("splice-usage"))
            val userLegacyText = "---\nname: splice-usage\n---\n# My custom notes\n"
            Files.writeString(userLegacyDir.resolve("SKILL.md"), userLegacyText)
            plugin.layAgentSkills(agentsDir)
            assertEquals(userLegacyText, Files.readString(userLegacyDir.resolve("SKILL.md")))
            plugin.retireAgentSkills(agentsDir)
            assertEquals(userLegacyText, Files.readString(userLegacyDir.resolve("SKILL.md")))
        }
    }

    @Test
    fun `user-authored plugin dir without marker or sentinel is never overwritten or removed`(@TempDir root: Path) {
        val target = Files.createDirectories(root.resolve("splice/.claude-plugin")).parent
        val userManifest = """{"name":"splice","version":"9.9.9"}"""
        Files.writeString(target.resolve(".claude-plugin/plugin.json"), userManifest)

        assertEquals(PluginLayResult.SkippedUserOwned(target), plugin.layPlugin(target))
        assertEquals(userManifest, Files.readString(target.resolve(".claude-plugin/plugin.json")))
        assertFalse(Files.exists(target.resolve(SPLICE_PLUGIN_MARKER)))
        assertFalse(Files.exists(target.resolve("skills")))

        assertEquals(PluginRetireResult.SkippedUserOwned(target), plugin.retirePlugin(target))
        assertEquals(userManifest, Files.readString(target.resolve(".claude-plugin/plugin.json")))
    }

    @Test
    fun `agent skills install, retire, and protect user-authored skills`(@TempDir root: Path) {
        val agentsSkills = root.resolve(".agents/skills")
        val userDir = Files.createDirectories(agentsSkills.resolve("splice"))
        val userContent = "---\nname: splice\n---\n# My own splice notes\n"
        Files.writeString(userDir.resolve("SKILL.md"), userContent)

        val laid = plugin.layAgentSkills(agentsSkills)
        assertEquals(
            listOf(
                PluginLayResult.SkippedUserOwned(userDir),
                PluginLayResult.Written(agentsSkills.resolve("splice-peer")),
                PluginLayResult.Written(agentsSkills.resolve("splice-mods")),
                PluginLayResult.Written(agentsSkills.resolve("splice-desktop-policy")),
            ),
            laid,
        )
        assertEquals(userContent, Files.readString(userDir.resolve("SKILL.md")))
        assertTrue(Files.isRegularFile(agentsSkills.resolve("splice-peer/SKILL.md")))
        assertTrue(Files.isRegularFile(agentsSkills.resolve("splice-mods/references/contract.ts")))
        assertTrue(Files.isRegularFile(agentsSkills.resolve("splice-desktop-policy/references/ccd-policy.json")))

        val retired = plugin.retireAgentSkills(agentsSkills)
        assertEquals(
            listOf(
                PluginRetireResult.SkippedUserOwned(userDir),
                PluginRetireResult.Removed(agentsSkills.resolve("splice-peer")),
                PluginRetireResult.Removed(agentsSkills.resolve("splice-mods")),
                PluginRetireResult.Removed(agentsSkills.resolve("splice-desktop-policy")),
            ),
            retired,
        )
        assertFalse(Files.exists(agentsSkills.resolve("splice-peer")))
        assertFalse(Files.exists(agentsSkills.resolve("splice-mods")))
        assertFalse(Files.exists(agentsSkills.resolve("splice-desktop-policy")))
        assertEquals(userContent, Files.readString(userDir.resolve("SKILL.md")))
    }

    @Test
    fun `retirePlugin removes managed files and empty dirs while preserving unrelated files`(@TempDir root: Path) {
        val clean = root.resolve("clean/splice")
        assertEquals(PluginLayResult.Written(clean), plugin.layPlugin(clean))
        assertEquals(PluginRetireResult.Removed(clean), plugin.retirePlugin(clean))
        assertFalse(Files.exists(clean), "empty plugin directory should be removed")
        assertEquals(PluginRetireResult.Absent(clean), plugin.retirePlugin(clean))

        val shared = root.resolve("shared/splice")
        assertEquals(PluginLayResult.Written(shared), plugin.layPlugin(shared))
        val extra = shared.resolve("my-notes.md")
        Files.writeString(extra, "keep me")
        assertEquals(PluginRetireResult.Removed(shared), plugin.retirePlugin(shared))
        assertFalse(Files.exists(shared.resolve(SPLICE_PLUGIN_MARKER)))
        assertFalse(Files.exists(shared.resolve(".claude-plugin")))
        assertFalse(Files.exists(shared.resolve("skills")))
        assertTrue(Files.isRegularFile(extra), "unrelated user file must remain untouched")
    }

    @Test
    fun `defaults install, report status, detect outdated, and retire`(@TempDir home: Path) {
        val env = EnvReader { if (it == "HOME") home.toString() else null }
        UserHome.within(home) {
            assertStatus(home, env, PluginTargetState.NotInstalled)

            val laid = plugin.layDefaults(env)
            assertEquals(PluginLayResult.Written(home.resolve(".claude/skills/splice")), laid.plugin)
            assertEquals(4, laid.agentSkills.size)
            assertTrue(laid.agentSkills.all { it is PluginLayResult.Written })
            assertStatus(home, env, PluginTargetState.Installed)

            Files.writeString(
                home.resolve(".claude/skills/splice/skills/splice-mods/SKILL.md"),
                "$SPLICE_PLUGIN_SENTINEL\noutdated\n",
            )
            val statusAfterEdit = plugin.statusDefaults(env)
            assertEquals(PluginTargetState.Outdated, statusAfterEdit.first().state)

            val retired = plugin.retireDefaults(env)
            assertEquals(PluginRetireResult.Removed(home.resolve(".claude/skills/splice")), retired.plugin)
            assertEquals(agentSkillDirs(home).map(PluginRetireResult::Removed), retired.agentSkills)
            assertStatus(home, env, PluginTargetState.NotInstalled)
        }
    }

    /** `splice plugin status` names the plugin folder and each standalone skill's, every one of them [state]. */
    private fun assertStatus(home: Path, env: EnvReader, state: PluginTargetState) {
        val targets = listOf(home.resolve(".claude/skills/splice")) + agentSkillDirs(home)
        assertEquals(targets.map { it to state }, plugin.statusDefaults(env).map { it.dir to it.state })
    }

    /** The standalone skills' folders, in the order splice lays them. */
    private fun agentSkillDirs(home: Path): List<Path> =
        listOf("splice", "splice-peer", "splice-mods", "splice-desktop-policy")
            .map { home.resolve(".agents/skills").resolve(it) }
}
