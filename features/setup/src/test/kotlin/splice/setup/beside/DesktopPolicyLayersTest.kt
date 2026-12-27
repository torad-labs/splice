// What Claude Desktop reads, layer by layer, on a fixture home: splice's default, the person's Claude Code over it, the
// console's values over that, and splice's own keys over everything; for the configuration splice writes and for one
// on the door the person made or edited themselves.
package splice.setup.beside

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ManagedSettings
import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopCodeLaunch
import splice.desktop.setup.DesktopPolicyOverrides
import splice.desktop.setup.PolicyOverridesRead
import java.nio.file.Files
import java.nio.file.Path

class DesktopPolicyLayersTest {
    @TempDir
    lateinit var tmp: Path

    private val door = "http://127.0.0.1:3096/door"
    private val env by lazy {
        val vars = mapOf(
            "HOME" to tmp.resolve("home").toString(),
            "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
        )
        EnvReader { vars[it] }
    }
    private val config by lazy { DesktopAppConfig(env, osName = "Linux") }
    private val overrides by lazy { DesktopPolicyOverrides(tmp.resolve("state/desktop-policy-overrides.json")) }
    private val library by lazy { DesktopAppLibrary(config, managedPaths = emptyList(), overrides = overrides) }

    @Test
    fun `malformed overrides never contribute a partial policy`() {
        Files.createDirectories(overrides.file.parent)
        for (invalid in listOf(
            """{"keepAwakeEnabled":false,"desktopHome":simple}""",
            """{"keepAwakeEnabled":false,"keepAwakeEnabled":true}""",
        )) {
            Files.writeString(overrides.file, invalid)
            assertTrue(overrides.read() is PolicyOverridesRead.Unreadable)
            assertTrue(overrides.values().isEmpty())
            assertEquals(invalid, Files.readString(overrides.file))
        }
    }

    @Test
    fun `the console's value wins over the build's default and the person's Claude Code, never over splice's keys`() {
        val claude = Files.createDirectories(tmp.resolve("home/.claude"))
        Files.writeString(claude.resolve("settings.json"), """{"effortLevel":"low"}""")
        Files.createDirectories(overrides.file.parent)
        Files.writeString(overrides.file, """{"defaultModelEffort":"max","inferenceProvider":"bedrock"}""")
        library.putIn(ID, door, tmp.resolve("helper"), held = null)
        val written = desktop()
        assertEquals("max", written.str("defaultModelEffort"))
        assertEquals("gateway", written.str("inferenceProvider"))
        assertEquals("3p", written.str("deploymentMode"))
        assertEquals("standard", written.str("desktopHome"), "a key the console leaves alone keeps the default")
        assertEquals("true", written.str("artifactsEnabled"))
        assertEquals("true", written.str("artifactsDesignEnabled"))
        assertEquals("true", written.str("artifactsSlidesEnabled"))
    }

    @Test
    fun `a value the person edited in their configuration gives way to the console's, and comes back on reset`() {
        library.putIn(ID, door, tmp.resolve("helper"), held = null)
        val edited = JsonObject(desktop() + mapOf("mcpToolTimeoutSec" to Json.parseToJsonElement("120")))
        Files.writeString(config.file(ID), edited.toString())
        assertEquals(false, library.publish(door), "with no console value, the person's edit stays")
        assertEquals("120", desktop().str("mcpToolTimeoutSec"))

        overrides.write(Json.parseToJsonElement("""{"mcpToolTimeoutSec":600}""").jsonObject)
        assertTrue(library.publish(door))
        assertEquals("600", desktop().str("mcpToolTimeoutSec"))

        overrides.write(JsonObject(emptyMap()))
        assertTrue(library.publish(door, reset = setOf("mcpToolTimeoutSec")))
        assertEquals("1800", desktop().str("mcpToolTimeoutSec"), "back to splice's default")
    }

    @Test
    fun `part of the import settings in the console keeps the rest of splice's`() {
        overrides.write(Json.parseToJsonElement("""{"claudeAiImport":{"bannerBehavior":"off"}}""").jsonObject)
        library.putIn(ID, door, tmp.resolve("helper"), held = null)
        val import = desktop().getValue("claudeAiImport").jsonObject
        assertEquals("off", import.str("bannerBehavior"))
        assertEquals("true", import.str("enabled"))
        assertEquals("10", import.str("bannerMaxDismissals"))
    }

    @Test
    fun `Claude Code autoMode seeds Desktop autoModeRules and yields cleanly to console overrides`() {
        val claude = Files.createDirectories(tmp.resolve("home/.claude"))
        Files.writeString(
            claude.resolve("settings.json"),
            """{"autoMode":{"allow":["${'$'}defaults","Allow tests"],"classifyAllShell":true}}""",
        )
        library.putIn(ID, door, tmp.resolve("helper"), held = null)
        val seeded = desktop().getValue("autoModeRules").jsonObject
        assertEquals("true", seeded.str("classifyAllShell"))

        overrides.write(
            Json.parseToJsonElement(
                """{"autoModeRules":{"environment":["internal.example"]}}""",
            ).jsonObject,
        )
        assertTrue(library.publish(door))
        val overridden = desktop().getValue("autoModeRules").jsonObject
        assertEquals(setOf("environment"), overridden.keys, "override replaces autoModeRules whole")

        overrides.write(JsonObject(emptyMap()))
        assertTrue(library.publish(door, reset = setOf("autoModeRules")))
        assertEquals("true", desktop().getValue("autoModeRules").jsonObject.str("classifyAllShell"))
    }

    @Test
    fun `a launch choice survives refresh without changing the gateway or permission mode`() {
        val toml = Files.createDirectories(tmp.resolve("config/splice")).resolve("splice.toml")
        val key = "claudeCodeProcessWrapperEnabled"
        val helper = tmp.resolve("state/desktop-credential")
        overrides.write(Json.parseToJsonElement("""{"codeDefaultPermissionMode":"plan"}""").jsonObject)
        library.putIn(ID, door, helper, held = null)
        val original = desktop()
        assertEquals("true", original.str(key))
        Files.writeString(toml, "desktop.code_launcher = \"native\"")
        assertTrue(library.publish(door))
        assertEquals("false", desktop().str(key))
        assertEquals(original - key, desktop() - key)
        assertEquals(false, library.publish(door))
        val isolated = library.isolated
        isolated.putIn(ID, door, helper, held = null)
        val written = requireNotNull(isolated.onDoor(door)).second
        assertEquals("false", written.str(key))
        assertEquals("plan", written.str("codeDefaultPermissionMode"))
        Files.writeString(toml, "desktop.code_launcher = \"managed\"")
        assertTrue(library.publish(door))
        assertEquals(original, desktop())
    }

    @Test
    fun `automatic launch follows bypass without dropping the managed harnesses or a custom config directory`() {
        val root = Files.createDirectories(tmp.resolve("config/splice"))
        val toml = root.resolve("splice.toml")
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val reader = EnvReader { if (it == "PATH") bin.toString() else env(it) }
        val managed = ManagedSettings("Linux", platformDir = tmp.resolve("etc"))
        val launch = DesktopCodeLaunch(reader, overrides.file.parent, managed)
        val profile = config.config(door, tmp.resolve("state/desktop-credential").toString())
        Files.writeString(toml, "desktop.code_launcher = \"auto\"")
        val bypass = JsonObject(profile + ("codeDefaultPermissionMode" to JsonPrimitive("bypassPermissions")))
        val key = "claudeCodeProcessWrapperEnabled"
        assertEquals("true", launch.applyTo(profile).str(key))
        overrides.write(JsonObject(mapOf("codeDefaultPermissionMode" to JsonPrimitive("bypassPermissions"))))
        assertEquals("false", launch.applyTo(bypass).str(key))
        val custom = config.config(door, "/org/credential", bypass)
        assertEquals(custom, launch.applyTo(custom))
        Files.writeString(toml, "desktop.code_config_dir = \"~/.work\"")
        assertEquals("true", launch.applyTo(bypass).str(key))
        Files.writeString(toml, "desktop.code_launcher = \"auto\"")
        Files.createDirectories(managed.file.parent)
        Files.writeString(managed.file, """{"processWrapper":"/org/launcher"}""")
        assertEquals("true", launch.applyTo(bypass).str(key))
        Files.writeString(toml, "desktop.code_launcher = \"native\"")
        assertEquals("true", launch.applyTo(bypass).str(key), "an explicit choice cannot replace an admin launcher")
        Files.writeString(managed.file, """{"env":{"CLAUDE_CODE_PROCESS_WRAPPER":"/org/wrapper"}}""")
        assertEquals("true", launch.applyTo(bypass).str(key))
        Files.delete(managed.file)
        val remote = Files.createDirectories(tmp.resolve("home/.claude")).resolve("remote-settings.json")
        Files.writeString(remote, """{"processWrapper":"/org/remote"}""")
        assertEquals("true", launch.applyTo(bypass).str(key))
        Files.delete(remote)
        val dropIn = Files.createDirectories(managed.file.parent.resolve("managed-settings.d")).resolve("org.json")
        Files.writeString(dropIn, "{")
        assertEquals("true", launch.applyTo(bypass).str(key))
        Files.delete(dropIn)
        Files.writeString(toml, "desktop.code_launcher = \"auto\"")
        val agy = Files.createFile(bin.resolve("agy"))
        assertTrue(agy.toFile().setExecutable(true))
        assertEquals("true", launch.applyTo(bypass).str(key))
    }

    private fun desktop(): JsonObject = Json.parseToJsonElement(Files.readString(config.file(ID))).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

private const val ID = "0d0d0d0d-1111-4c2d-9e8f-123456789abc"
