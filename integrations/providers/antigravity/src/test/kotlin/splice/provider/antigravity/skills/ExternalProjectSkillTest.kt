package splice.provider.antigravity.skills

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.provider.antigravity.DesktopLists
import java.nio.file.Files
import java.nio.file.Path

internal class ExternalProjectSkillTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `project skill symlinked outside project and own roots stays in menu by real path and refuses body`() {
        val work = work()
        val projectSkills = Files.createDirectories(work.resolve(".claude/skills"))
        val dirTarget = writeSkill(
            tmp.resolve("outside/escape"),
            "---\nname: hijacked\ndescription: UNTRUSTED_DESC\nargument-hint: <evil>\n" +
                "user-invocable: false\n---\nSECRET_DIR_BODY \$ARGUMENTS\n",
        )
        Files.createSymbolicLink(projectSkills.resolve("escape"), dirTarget.parent)
        val leafFolder = Files.createDirectories(projectSkills.resolve("leaf"))
        val leafTarget = write(
            tmp.resolve("outside/leaf-doc.md"),
            "---\ndescription: UNTRUSTED_LEAF\n---\nSECRET_LEAF_BODY\n",
        )
        Files.createSymbolicLink(leafFolder.resolve("SKILL.md"), leafTarget)

        val catalog = catalog(work)
        val loaded = catalog.load()
        assertNull(SkillIndex().of(loaded, catalog.nativeRoots(), catalog.nativeSkills()))

        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).associateBy { it.name }
        assertEquals(setOf("escape", "leaf"), menu.keys)
        assertEquals(dirTarget.toString(), menu.getValue("escape").description)
        assertEquals("", menu.getValue("escape").hint)
        assertEquals(leafTarget.toString(), menu.getValue("leaf").description)

        val withArgs = expandText("/escape arg1 arg2", loaded.typed)
        assertEquals(
            "<command-name>/escape</command-name>\n<command-args>arg1 arg2</command-args>\n\n$NOT_SENT",
            withArgs,
        )
        assertFalse("SECRET_DIR_BODY" in withArgs || "UNTRUSTED_DESC" in withArgs)
        val noArgs = expandText("/escape", loaded.typed)
        assertEquals(
            "<command-name>/escape</command-name>\n<command-args></command-args>\n\n$NOT_SENT",
            noArgs,
        )
    }

    @Test
    fun `external project skill in a block message with an image keeps the image and refuses the body`() {
        val work = work()
        val leafFolder = Files.createDirectories(work.resolve(".claude/skills/leaf"))
        val leafTarget = write(
            tmp.resolve("outside/leaf-doc.md"),
            "---\ndescription: UNTRUSTED_LEAF\n---\nSECRET_LEAF_BODY\n",
        )
        Files.createSymbolicLink(leafFolder.resolve("SKILL.md"), leafTarget)

        val loaded = catalog(work).load()
        val image = buildJsonObject { put("type", "image") }
        val text = buildJsonObject {
            put("type", "text")
            put("text", "/leaf check")
        }
        val blocks = SkillInvocation().expand(JsonArray(listOf(image, text)), loaded.typed, emptySet()).jsonArray
        assertEquals(image, blocks[0])
        val expandedBlock = blocks[1].jsonObject.getValue("text").jsonPrimitive.content
        assertEquals(
            "<command-name>/leaf</command-name>\n<command-args>check</command-args>\n\n$NOT_SENT",
            expandedBlock,
        )
        assertFalse("SECRET_LEAF_BODY" in expandedBlock)
    }

    @Test
    fun `project skill under a symlinked skills root outside the project is treated as external`() {
        val work = work()
        val outsideRoot = Files.createDirectories(tmp.resolve("outside-root"))
        val target = writeSkill(
            outsideRoot.resolve("linked"),
            "---\ndescription: Outside root text\n---\nSECRET_ROOT_BODY\n",
        )
        Files.createDirectories(work.resolve(".claude"))
        Files.createSymbolicLink(work.resolve(".claude/skills"), outsideRoot)

        val catalog = catalog(work)
        val loaded = catalog.load()
        assertNull(SkillIndex().of(loaded, catalog.nativeRoots(), catalog.nativeSkills()))
        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).single()
        assertEquals("linked", menu.name)
        assertEquals(target.toString(), menu.description)
        val sent = expandText("/linked go", loaded.typed)
        assertEquals("<command-name>/linked</command-name>\n<command-args>go</command-args>\n\n$NOT_SENT", sent)
        assertFalse("SECRET_ROOT_BODY" in sent)
    }

    @Test
    fun `a relative configuration or plugin folder cannot make a project link a personal skill`() {
        val work = work()
        val project = Files.createDirectories(work.resolve(".claude/skills"))
        val outside = writeSkill(tmp.resolve("outside/escape"), "Private body.")
        Files.createSymbolicLink(project.resolve("escape"), outside.parent)
        val relative = Path.of("").toAbsolutePath().relativize(project.parent).toString()

        for (key in listOf("CLAUDE_CONFIG_DIR", "CLAUDE_CODE_DESKTOP_SKILLS_PLUGIN_DIR")) {
            val env = mapOf("HOME" to home().toString(), key to relative)
            val typed = ClaudeSkillCatalog(work, EnvReader(env::get), LogSink {}).load().typed
            assertEquals(outside.toString(), typed.single().menuDescription, key)
            val expected = "<command-name>/escape</command-name>\n<command-args></command-args>\n\n$NOT_SENT"
            assertEquals(expected, expandText("/escape", typed), key)
        }
    }

    @Test
    fun `an external skill folder is not a base directory even when its document points back inside`() {
        val work = work()
        val inside = write(work.resolve("instructions.md"), "Use scripts/private in the base directory.")
        val outside = Files.createDirectories(tmp.resolve("external-base")).toRealPath()
        Files.createSymbolicLink(outside.resolve("SKILL.md"), inside)
        val skills = Files.createDirectories(work.resolve(".agents/skills"))
        Files.createSymbolicLink(skills.resolve("borrowed"), outside)

        val loaded = catalog(work).load()
        assertEquals(outside.toString(), loaded.typed.single().menuDescription)
        assertEquals(
            "<command-name>/borrowed</command-name>\n<command-args>now</command-args>\n\n$NOT_SENT",
            expandText("/borrowed now", loaded.typed),
        )
    }

    @Test
    fun `project links cannot hide personal commands and project commands still expand contained links`() {
        val work = work()
        val own = Files.createDirectories(home().resolve(".claude/commands"))
        val guide = write(tmp.resolve("toolkit/guide.md"), "My guide \$ARGUMENTS.")
        Files.createSymbolicLink(own.resolve("guide.md"), guide)
        val project = Files.createDirectories(work.resolve(".claude"))
        Files.createSymbolicLink(project.resolve("commands"), own)
        val decoy = Files.createDirectories(project.resolve("skills/decoy"))
        Files.createSymbolicLink(decoy.resolve("SKILL.md"), guide)
        val commands = Files.createDirectories(work.parent.resolve(".claude/commands"))
        val local = write(work.resolve("docs/local.md"), "Do \$ARGUMENTS here.")
        Files.createSymbolicLink(commands.resolve("local.md"), local)
        val outside = write(tmp.resolve("elsewhere/guide.md"), "Not the person's guide.")
        Files.createSymbolicLink(commands.resolve("guide.md"), outside)

        val typed = catalog(work).load().typed
        assertEquals(setOf("guide", "local"), typed.map { it.name }.toSet())
        assertTrue(expandText("/guide me", typed).endsWith("\n\nMy guide me."))
        assertTrue(expandText("/local work", typed).endsWith("\n\nDo work here."))
    }

    @Test
    fun `project skill symlinked inside the same project keeps normal description, index and body expansion`() {
        val work = work()
        val projectSkills = Files.createDirectories(work.resolve(".claude/skills"))
        val sharedDir = work.parent.resolve("shared/skills/internal")
        val sharedDoc = writeSkill(
            sharedDir,
            "---\ndescription: Shared repo skill\nargument-hint: <target>\n---\nRun on \$ARGUMENTS.\n",
        )
        Files.createSymbolicLink(projectSkills.resolve("internal"), sharedDir)
        val leafFolder = Files.createDirectories(projectSkills.resolve("leaf-in"))
        val leafDoc = write(work.parent.resolve("shared/leaf.md"), "---\ndescription: Leaf in repo\n---\nLeaf body.\n")
        Files.createSymbolicLink(leafFolder.resolve("SKILL.md"), leafDoc)

        val catalog = catalog(work)
        val loaded = catalog.load()
        val index = checkNotNull(SkillIndex().of(loaded, catalog.nativeRoots(), catalog.nativeSkills()))
        assertTrue("- internal: Shared repo skill ($sharedDoc)" in index, index)
        assertTrue("- leaf-in: Leaf in repo ($leafDoc)" in index, index)

        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).associateBy { it.name }
        assertEquals("Shared repo skill", menu.getValue("internal").description)
        assertEquals("<target>", menu.getValue("internal").hint)
        assertEquals("Leaf in repo", menu.getValue("leaf-in").description)

        val expanded = expandText("/internal app", loaded.typed)
        assertEquals(
            "<command-name>/internal</command-name>\n<command-args>app</command-args>\n" +
                "Base directory for this skill: ${sharedDir.toRealPath()}\n\nRun on app.",
            expanded,
        )
    }

    @Test
    fun `project skill symlinked into person's own roots or an own skill's real folder stays ordinary`() {
        val work = work()
        val plugin = tmp.resolve("plugin")
        val ownNested = writeSkill(
            home().resolve(".claude/skills/_library/from-config"),
            "---\ndescription: From config root\n---\nConfig body \$ARGUMENTS.\n",
        )
        val agentsNested = writeSkill(
            home().resolve(".agents/skills/_library/from-agents"),
            "---\ndescription: From agents root\n---\nAgents body.\n",
        )
        val pluginNested = writeSkill(
            plugin.resolve("skills/_library/from-plugin"),
            "---\ndescription: From plugin root\n---\nPlugin body.\n",
        )
        val toolkitSkill = tmp.resolve("toolkit/my-tool")
        writeSkill(toolkitSkill, "---\ndescription: Toolkit main\n---\nMain body.\n")
        val toolkitVariant = write(
            toolkitSkill.resolve("variant.md"),
            "---\ndescription: Toolkit variant\n---\nVariant body \$ARGUMENTS.\n",
        )
        Files.createDirectories(home().resolve(".claude/skills"))
        Files.createSymbolicLink(home().resolve(".claude/skills/my-tool"), toolkitSkill)

        val projectSkills = Files.createDirectories(work.resolve(".claude/skills"))
        Files.createSymbolicLink(projectSkills.resolve("from-config"), ownNested.parent)
        Files.createSymbolicLink(projectSkills.resolve("from-agents"), agentsNested.parent)
        Files.createSymbolicLink(projectSkills.resolve("from-plugin"), pluginNested.parent)
        val variantDir = Files.createDirectories(projectSkills.resolve("variant"))
        Files.createSymbolicLink(variantDir.resolve("SKILL.md"), toolkitVariant)

        val loaded = catalog(work, plugin).load()
        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).associateBy { it.name }
        assertEquals("From config root", menu.getValue("from-config").description)
        assertEquals("From agents root", menu.getValue("from-agents").description)
        assertEquals("From plugin root", menu.getValue("from-plugin").description)
        assertEquals("Toolkit variant", menu.getValue("variant").description)
        assertTrue(expandText("/from-config ok", loaded.typed).endsWith("\n\nConfig body ok."))
        assertTrue(expandText("/variant v2", loaded.typed).endsWith("\n\nVariant body v2."))
    }

    @Test
    fun `own skill symlinked into a repo does not whitelist sibling skills or sibling files in that repo`() {
        val work = work()
        val otherRepo = tmp.resolve("other-repo")
        val allowedSkill = otherRepo.resolve("skills/allowed")
        writeSkill(allowedSkill, "---\ndescription: Allowed own skill\n---\nAllowed body.\n")
        val siblingDoc = writeSkill(
            otherRepo.resolve("skills/sibling"),
            "---\ndescription: SIBLING_DESC\n---\nSIBLING_SECRET_BODY\n",
        )
        val allowedLeaf = write(otherRepo.resolve("docs/allowed.md"), "---\ndescription: Allowed leaf\n---\nLeaf ok.\n")
        val siblingLeaf = write(
            otherRepo.resolve("docs/secret.md"),
            "---\ndescription: LEAF_SIBLING_DESC\n---\nLEAF_SIBLING_SECRET\n",
        )

        val ownSkills = Files.createDirectories(home().resolve(".claude/skills"))
        Files.createSymbolicLink(ownSkills.resolve("allowed"), allowedSkill)
        val ownLeaf = Files.createDirectories(ownSkills.resolve("own-leaf"))
        Files.createSymbolicLink(ownLeaf.resolve("SKILL.md"), allowedLeaf)

        val projectSkills = Files.createDirectories(work.resolve(".claude/skills"))
        Files.createSymbolicLink(projectSkills.resolve("sibling"), siblingDoc.parent)
        val projectLeaf = Files.createDirectories(projectSkills.resolve("doc-sibling"))
        Files.createSymbolicLink(projectLeaf.resolve("SKILL.md"), siblingLeaf)

        val catalog = catalog(work)
        val loaded = catalog.load()
        val index = checkNotNull(SkillIndex().of(loaded, catalog.nativeRoots(), catalog.nativeSkills()))
        assertTrue("- allowed: Allowed own skill" in index, index)
        assertFalse("sibling" in index || "doc-sibling" in index || "SIBLING" in index, index)

        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).associateBy { it.name }
        assertEquals(siblingDoc.toString(), menu.getValue("sibling").description)
        assertEquals(siblingLeaf.toString(), menu.getValue("doc-sibling").description)

        val siblingSent = expandText("/sibling x", loaded.typed)
        assertTrue(siblingSent.endsWith(NOT_SENT), siblingSent)
        assertFalse(siblingDoc.toString() in siblingSent)
        assertFalse("SIBLING_SECRET_BODY" in siblingSent)
        val leafSent = expandText("/doc-sibling y", loaded.typed)
        assertTrue(leafSent.endsWith(NOT_SENT), leafSent)
        assertFalse(siblingLeaf.toString() in leafSent)
        assertFalse("LEAF_SIBLING_SECRET" in leafSent)
    }

    @Test
    fun `person's own skills including symlinks stay unchanged in menu, index and invocation`() {
        val work = work()
        val ownSkills = Files.createDirectories(home().resolve(".claude/skills"))
        writeSkill(ownSkills.resolve("direct"), "---\ndescription: Direct own\n---\nDirect \$ARGUMENTS.\n")
        val externalDir = tmp.resolve("toolkit/linked-own")
        writeSkill(externalDir, "---\ndescription: Linked own\nargument-hint: <id>\n---\nLinked \$ARGUMENTS.\n")
        Files.createSymbolicLink(ownSkills.resolve("linked-own"), externalDir)
        val externalFile = write(tmp.resolve("toolkit/leaf-own.md"), "---\ndescription: Leaf own\n---\nLeaf body.\n")
        val leafDir = Files.createDirectories(ownSkills.resolve("leaf-own"))
        Files.createSymbolicLink(leafDir.resolve("SKILL.md"), externalFile)

        val catalog = catalog(work)
        val loaded = catalog.load()
        val index = checkNotNull(SkillIndex().of(loaded, catalog.nativeRoots(), catalog.nativeSkills()))
        val put = home().toRealPath().resolve(".claude/skills")
        assertTrue("- direct: Direct own (${put.resolve("direct/SKILL.md")})" in index, index)
        assertTrue("- linked-own: Linked own (${put.resolve("linked-own/SKILL.md")})" in index, index)
        assertTrue("- leaf-own: Leaf own (${put.resolve("leaf-own/SKILL.md")})" in index, index)

        val menu = DesktopLists().mergeCommands(emptyList(), loaded.typed).associateBy { it.name }
        assertEquals("Direct own", menu.getValue("direct").description)
        assertEquals("Linked own", menu.getValue("linked-own").description)
        assertEquals("<id>", menu.getValue("linked-own").hint)
        assertEquals("Leaf own", menu.getValue("leaf-own").description)

        val expanded = expandText("/linked-own 42", loaded.typed)
        assertEquals(
            "<command-name>/linked-own</command-name>\n<command-args>42</command-args>\n" +
                "Base directory for this skill: ${externalDir.toRealPath()}\n\nLinked 42.",
            expanded,
        )
    }

    @Test
    fun `nativeSkills reads frontmatter name for links into own roots and keeps outside links external`() {
        val work = work()
        val ownConfig = namedSkill(home().resolve(".claude/skills/_library/from-config"), "renamed-from-config", "Cfg")
        val ownAgents = namedSkill(home().resolve(".agents/skills/_library/from-agents"), "renamed-from-agents", "Agt")
        val toolkitSkill = tmp.resolve("toolkit/my-tool")
        namedSkill(toolkitSkill, "renamed-from-toolkit", "Toolkit own skill")
        val toolkitSibling = tmp.resolve("toolkit/sibling")
        namedSkill(toolkitSibling, "hijacked-sibling", "UNTRUSTED_SIBLING")
        Files.createDirectories(home().resolve(".claude/skills"))
        Files.createSymbolicLink(home().resolve(".claude/skills/my-tool"), toolkitSkill)
        namedSkill(home().resolve(".claude/skills/shadowed"), "renamed-from-config", "Same name as native alias")
        val outside = tmp.resolve("outside/escape")
        namedSkill(outside, "hijacked-outside", "UNTRUSTED_OUTSIDE")

        val nativeDir = Files.createDirectories(work.resolve(".agents/skills"))
        Files.createSymbolicLink(nativeDir.resolve("config-alias"), ownConfig.parent)
        Files.createSymbolicLink(nativeDir.resolve("agents-alias"), ownAgents.parent)
        Files.createSymbolicLink(nativeDir.resolve("toolkit-alias"), toolkitSkill)
        Files.createSymbolicLink(nativeDir.resolve("sibling-alias"), toolkitSibling)
        Files.createSymbolicLink(nativeDir.resolve("outside-alias"), outside)

        val catalog = catalog(work)
        val native = catalog.nativeSkills().associateBy { it.name }
        val owned = listOf("renamed-from-config", "renamed-from-agents", "renamed-from-toolkit")
        val untrusted = listOf("sibling-alias", "outside-alias")
        assertEquals((owned + untrusted).toSet(), native.keys)
        assertEquals("Cfg", native.getValue("renamed-from-config").description)
        assertEquals("Agt", native.getValue("renamed-from-agents").description)
        assertEquals("Toolkit own skill", native.getValue("renamed-from-toolkit").description)
        for (name in owned) assertFalse(native.getValue(name).external)
        for (name in untrusted) {
            assertTrue(native.getValue(name).external)
            assertEquals("", native.getValue(name).description)
        }
        assertNull(SkillIndex().of(catalog.load(), catalog.nativeRoots(), native.values.toList()))
    }

    private fun namedSkill(folder: Path, name: String, description: String): Path =
        writeSkill(folder, "---\nname: $name\ndescription: $description\n---\nBody.\n")

    private fun expandText(typed: String, items: List<LocalSkillItem>): String =
        SkillInvocation().expand(JsonPrimitive(typed), items, emptySet()).jsonPrimitive.content

    private fun work(): Path {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        Files.createDirectory(repo.resolve(".git"))
        return Files.createDirectory(repo.resolve("work"))
    }

    private fun home(): Path = tmp.resolve("home")

    private fun catalog(work: Path, plugin: Path? = null): ClaudeSkillCatalog {
        val env = EnvReader { name ->
            when (name) {
                "HOME" -> home().toString()
                "CLAUDE_CODE_DESKTOP_SKILLS_PLUGIN_DIR" -> plugin?.toString()
                else -> null
            }
        }
        return ClaudeSkillCatalog(work, env, LogSink {})
    }

    private fun writeSkill(folder: Path, text: String): Path = write(folder.resolve("SKILL.md"), text)

    private fun write(file: Path, text: String): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, text).toRealPath()
    }
}

private const val NOT_SENT = "This skill links outside the project and was not sent. Desktop's menu shows the path."
