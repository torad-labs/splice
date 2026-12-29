// Verifies Claude Desktop 3P library, beside() discovery, and managed-policy path resolution across Linux and macOS.
package splice.client.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

internal fun envOf(vararg entries: Pair<String, String>): EnvReader {
    val map = entries.toMap()
    return EnvReader { map[it] }
}

class DesktopAppConfigTest {
    @Test
    fun `explicit XDG_CONFIG_HOME overrides linux only and is ignored on macos`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val xdg = tmp.resolve("custom-xdg")
        val env = envOf(HOME_KEY to home.toString(), XDG_KEY to xdg.toString())

        assertEquals(
            xdg.resolve(RELATIVE_LIBRARY),
            DesktopAppConfig(env, osName = LINUX_OS).library,
        )
        assertEquals(
            home.resolve(MAC_APP_SUPPORT_REL).resolve(RELATIVE_LIBRARY),
            DesktopAppConfig(env, osName = MAC_OS).library,
        )
    }

    @Test
    fun `blank XDG_CONFIG_HOME falls back to dot config on linux`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val env = envOf(HOME_KEY to home.toString(), XDG_KEY to "   ")

        assertEquals(
            home.resolve(".config").resolve(RELATIVE_LIBRARY),
            DesktopAppConfig(env, osName = LINUX_OS).library,
        )
    }

    @Test
    fun `beside discovers sibling libraries on linux and ignores non-library folders`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val configRoot = home.resolve(".config")
        val alphaLib = Files.createDirectories(configRoot.resolve("alpha").resolve(RELATIVE_LIBRARY))
        val betaLib = Files.createDirectories(configRoot.resolve("claude-splice").resolve(RELATIVE_LIBRARY))
        Files.createDirectories(configRoot.resolve("unrelated"))

        val found = DesktopAppConfig(envOf(HOME_KEY to home.toString()), osName = LINUX_OS).beside()

        assertEquals(listOf(alphaLib, betaLib), found.map(DesktopAppConfig::library))
        assertEquals(listOf(LINUX_OS, LINUX_OS), found.map(DesktopAppConfig::osName))
    }

    @Test
    fun `beside discovers sibling libraries on macos under Library Application Support ignoring XDG`(
        @TempDir tmp: Path,
    ) {
        val home = tmp.resolve("home")
        val xdg = tmp.resolve("ignored-xdg")
        Files.createDirectories(xdg.resolve("xdg-only").resolve(RELATIVE_LIBRARY))
        val appSupport = home.resolve(MAC_APP_SUPPORT_REL)
        val sideBySideLib = Files.createDirectories(appSupport.resolve("claude-splice").resolve(RELATIVE_LIBRARY))
        val secondLib = Files.createDirectories(appSupport.resolve("work-desktop").resolve(RELATIVE_LIBRARY))
        Files.createDirectories(appSupport.resolve("Claude"))

        val env = envOf(HOME_KEY to home.toString(), XDG_KEY to xdg.toString())
        val found = DesktopAppConfig(env, osName = MAC_OS).beside()

        assertEquals(listOf(sideBySideLib, secondLib), found.map(DesktopAppConfig::library))
        assertEquals(listOf(MAC_OS, MAC_OS), found.map(DesktopAppConfig::osName))
    }

    @Test
    fun `a config home that does not exist has none beside it, and its configurations are read as Desktop reads them`(
        @TempDir tmp: Path,
    ) {
        val missingHome = tmp.resolve("missing-home")

        assertEquals(
            emptyList<DesktopAppConfig>(),
            DesktopAppConfig(envOf(HOME_KEY to missingHome.toString()), osName = MAC_OS).beside(),
        )

        val config = DesktopAppConfig(envOf(HOME_KEY to missingHome.toString()), osName = MAC_OS)
        assertNull(DesktopConfigId.safeFile(config, "a\u0000b"), "an id no path can spell names no file")

        val other = """{"id":"other","name":"theirs"}"""
        val mine = """{"id":"$SPLICE_ID","name":"mine"}"""
        val twice = json("""{"entries":[$mine,$other,{"id":"$SPLICE_ID","name":"again"}]}""")
        assertEquals(
            json("""{"appliedId":"$SPLICE_ID","entries":[$mine,$other]}"""),
            config.withSplice(twice, SPLICE_ID),
            "listed once, under the name it had first",
        )

        fun markets(url: String, repo: String) =
            """{"source":"url","url":"$url"},{"source":"github","repo":"$repo"}"""
        val filled = config.withPolicy(
            json("""{"allowedPluginMarketplaces":[${markets("https://h.example/Team", repo = "Acme/Tools")}]}"""),
            json("""{"allowedPluginMarketplaces":[${markets("https://h.example/team", repo = "acme/tools")}]}"""),
        )
        val urls = filled.getValue("allowedPluginMarketplaces").jsonArray
            .map { it.jsonObject["url"]?.jsonPrimitive?.content }
        assertEquals(listOf("https://h.example/Team", null, "https://h.example/team"), urls)
    }

    @Test
    fun `managedFiles uses etc file on linux and MDM plists on macos`() {
        val env = envOf()
        val linux = DesktopAppConfig(env, osName = LINUX_OS, userName = "alice")
        val macWithUser = DesktopAppConfig(env, osName = MAC_OS, userName = "alice")
        val macNoUser = DesktopAppConfig(env, osName = MAC_OS, userName = "")

        assertEquals(listOf(Path.of(DESKTOP_MANAGED_FILE)), linux.managedFiles)
        assertEquals(
            listOf(
                Path.of(MAC_MACHINE_PLIST),
                Path.of("/Library/Managed Preferences/alice/com.anthropic.claudefordesktop.plist"),
            ),
            macWithUser.managedFiles,
        )
        assertEquals(listOf(Path.of(MAC_MACHINE_PLIST)), macNoUser.managedFiles)
    }
}

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private const val SPLICE_ID = "0c55b4b2-2dc7-4f0a-9d5e-6b1f0f6f7a10"
private const val HOME_KEY = "HOME"
private const val XDG_KEY = "XDG_CONFIG_HOME"
private const val LINUX_OS = "Linux"
private const val MAC_OS = "Mac OS X"
private const val MAC_APP_SUPPORT_REL = "Library/Application Support"
private const val RELATIVE_LIBRARY = "Claude-3p/configLibrary"
private const val MAC_MACHINE_PLIST = "/Library/Managed Preferences/com.anthropic.claudefordesktop.plist"
