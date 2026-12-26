// Which MCP servers a Gemini session on agy ends up with beyond a plain start: agy refusing them, a resumed session,
// `--strict-mcp-config`, and a person's config files moved by CLAUDE_CONFIG_DIR.
package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class AgyMcpServersTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `servers agy refuses leave the session running without them, named in the log without their secrets`() {
        val rig = AgyRig(tmp)
        var status = JsonArray(emptyList())
        val seen = rig.run(ScriptedAgy(onNew = REFUSES_FILES)) {
            control("init-1", """{"subtype":"initialize","mcpServers":{$FILES}}""")
            assertEquals(JsonPrimitive(false), answer("init-1").obj("response")["mcp_servers_applied"])
            control("st-1", """{"subtype":"mcp_status"}""")
            status = answer("st-1").obj("response").array("mcpServers")
            send(
                """{"type":"user","message":{"role":"user","content":"hi"},"parent_tool_use_id":null,"uuid":"u-1"}""",
            )
            assertEquals(JsonPrimitive(false), result()["is_error"])
        }
        val opens = rig.asked("session/new").map { it["mcpServers"] }
        assertEquals(listOf(parseArray("[$FILES_ACP]"), JsonArray(emptyList())), opens)
        assertEquals(0, status.size)
        assertTrue("files" in rig.logged.toString(), "the refused server is named in the log")
        assertTrue("ACP code -32602" in rig.logged.toString(), rig.logged.toString())
        assertFalse("sekret" in rig.logged.toString(), "a server's secret reached the log")
        seen.raw.forEach { assertFalse("sekret" in it, "a server's secret reached Desktop: $it") }
    }

    @Test
    fun `a server agy starts itself is the session's without being handed over, unless the folder has its own`() {
        val rig = AgyRig(tmp)
        listOf(rig.home.resolve(".gemini/config"), rig.project).forEach(Files::createDirectories)
        Files.writeString(
            rig.home.resolve(".gemini/config/mcp_config.json"),
            """{"mcpServers":{"brain":{"serverUrl":"https://e.test"},"notes":{"command":"notes"},""" +
                """"off":{"command":"off","disabled":true}}}""",
        )
        Files.writeString(
            rig.home.resolve(".claude.json"),
            """{"mcpServers":{"brain":{"type":"http","url":"https://e.test"}},""" +
                """"projects":{"${rig.project.toRealPath()}":{"mcpServers":{"notes":{"command":"/opt/folder"}}}}}""",
        )
        var listed = emptyList<String?>()
        rig.run(ScriptedAgy()) {
            val desktop = """"brain":{"command":"b"},"notes":{"command":"n"},"off":{"command":"o"}"""
            control("init-1", """{"subtype":"initialize","mcpServers":{$desktop}}""")
            answer("init-1")
            control("st-1", """{"subtype":"mcp_status"}""")
            listed = answer("st-1").obj("response").array("mcpServers").map { it.jsonObject.str("name") }
        }
        val handed = openedServers(rig).mapValues { it.value.str("command") }
        assertEquals(mapOf("notes" to "/opt/folder", "off" to "o"), handed)
        assertEquals(setOf("brain", "notes", "off"), listed.toSet())
    }

    @Test
    fun `a resumed session hands agy the same servers`() {
        val id = "9d7c1d2e-0000-4000-8000-0000000000aa"
        val rig = AgyRig(tmp)
        rig.run(ScriptedAgy(onResume = RIG_RESUMED), extra = listOf("--resume=$id")) {
            control("init-1", """{"subtype":"initialize","mcpServers":{$FILES}}""")
            assertEquals(JsonPrimitive(true), answer("init-1").obj("response")["mcp_servers_applied"])
        }
        assertEquals(emptyList<JsonObject>(), rig.asked("session/new"))
        val resumed = rig.asked("session/resume").single()
        assertEquals(id, resumed.str("sessionId"))
        assertEquals(parseArray("[$FILES_ACP]"), resumed["mcpServers"])
    }

    @Test
    fun `--strict-mcp-config keeps only the servers Desktop handed over`() {
        val rig = AgyRig(tmp)
        writeConfig(rig, claudeJson = rig.home, settings = rig.home.resolve(".claude"))
        rig.run(ScriptedAgy(), extra = listOf("--strict-mcp-config")) {
            control("init-1", """{"subtype":"initialize","mcpServers":{$FILES}}""")
            answer("init-1")
        }
        assertEquals(parseArray("[$FILES_ACP]"), rig.asked("session/new").single()["mcpServers"])
    }

    @Test
    fun `CLAUDE_CONFIG_DIR is where the person's files are read, project-local and disabled servers included`() {
        val rig = AgyRig(tmp)
        val config = rig.home.resolve("desktop-config")
        writeConfig(rig, claudeJson = config, settings = config)
        Files.writeString(
            rig.home.resolve(".claude.json"),
            """{"mcpServers":{"home-tools":{"command":"/opt/home","args":[]}}}""",
        )
        rig.run(ScriptedAgy(), env = mapOf("CLAUDE_CONFIG_DIR" to config.toString())) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
        }
        val opened = openedServers(rig)
        assertEquals(setOf("user-tools", "local-tools", "repo-ok"), opened.keys)
        assertEquals("https://local.example.test/mcp", checkNotNull(opened["local-tools"]).str("url"))
    }

    @Test
    fun `a repository's own settings approve none of its servers until the person trusts the folder`() {
        val rig = AgyRig(tmp)
        writeConfig(rig, claudeJson = rig.home, settings = rig.home.resolve(".claude"), trusted = false)
        rig.run(ScriptedAgy()) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
        }
        assertEquals(setOf("user-tools", "local-tools"), openedServers(rig).keys)
        val leftOut = rig.logged.lines().single { "left out" in it }
        assertTrue("repo-ok" in leftOut && "repo-unapproved" in leftOut && "repo-off" in leftOut, leftOut)
    }

    @Test
    fun `a person who approves every repo server gets those of the folders above too, the nearer one winning`() {
        val rig = AgyRig(tmp)
        val settings = rig.home.resolve(".claude")
        listOf(settings, rig.project, tmp.resolve(".git")).forEach(Files::createDirectories)
        Files.writeString(settings.resolve("settings.json"), """{"enableAllProjectMcpServers":true}""")
        Files.writeString(
            tmp.resolve(".mcp.json"),
            """{"mcpServers":{"root-tools":{"command":"/opt/root"},"shared":{"command":"/opt/far"}}}""",
        )
        Files.writeString(rig.project.resolve(".mcp.json"), """{"mcpServers":{"shared":{"command":"/opt/near"}}}""")
        rig.run(ScriptedAgy()) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
        }
        val commands = openedServers(rig).mapValues { it.value.str("command") }
        assertEquals(mapOf("root-tools" to "/opt/root", "shared" to "/opt/near"), commands)
    }

    @Test
    fun `trust recorded under a link to the folder counts for the folder`() {
        val rig = AgyRig(tmp)
        Files.createDirectories(rig.project)
        val link = Files.createSymbolicLink(tmp.resolve("work-link"), rig.project)
        writeConfig(rig, claudeJson = rig.home, settings = rig.home.resolve(".claude"), recordedAs = link)
        rig.run(ScriptedAgy()) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
        }
        assertEquals(setOf("user-tools", "repo-ok"), openedServers(rig).keys)
    }

    @Test
    fun `a server turned off for the folder in mcp stays off, whoever declared it`() {
        val rig = AgyRig(tmp)
        val settings = rig.home.resolve(".claude")
        listOf(settings, rig.project).forEach(Files::createDirectories)
        Files.writeString(settings.resolve("settings.json"), """{"enableAllProjectMcpServers":true}""")
        Files.writeString(
            rig.home.resolve(".claude.json"),
            """{"mcpServers":{"user-on":{"command":"/opt/a"},"user-off":{"command":"/opt/b"}},""" +
                """"projects":{"${rig.project.toRealPath()}":{"disabledMcpServers":["user-off","repo-off"]}}}""",
        )
        Files.writeString(
            rig.project.resolve(".mcp.json"),
            """{"mcpServers":{"repo-on":{"command":"/opt/c"},"repo-off":{"command":"/opt/d"}}}""",
        )
        rig.run(ScriptedAgy()) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
        }
        assertEquals(setOf("user-on", "repo-on"), openedServers(rig).keys)
        val off = rig.logged.lines().single { "turned off for this folder in /mcp" in it }
        assertTrue("user-off" in off && "repo-off" in off, off)
    }

    /** The servers agy's new session was opened with, by name. */
    private fun openedServers(rig: AgyRig): Map<String?, JsonObject> =
        rig.asked("session/new").single().array("mcpServers").map { it.jsonObject }.associateBy { it.str("name") }

    /** A person's servers: their own and this project's local one in [claudeJson]'s `.claude.json`, and three in the
     *  repository's `.mcp.json`, of which the project approves two, once it is [trusted], and [settings] turns one of
     *  those off. The project's record is kept under [recordedAs]. */
    private fun writeConfig(
        rig: AgyRig,
        claudeJson: Path,
        settings: Path,
        trusted: Boolean = true,
        recordedAs: Path? = null,
    ) {
        val projectSettings = rig.project.resolve(".claude")
        listOf(claudeJson, settings, projectSettings).forEach(Files::createDirectories)
        val record = recordedAs ?: rig.project.toRealPath()
        Files.writeString(
            claudeJson.resolve(".claude.json"),
            """{"mcpServers":{"user-tools":{"command":"/opt/user","args":[]}},""" +
                """"projects":{"$record":{"hasTrustDialogAccepted":$trusted,""" +
                """"mcpServers":{"local-tools":""" +
                """{"type":"http","url":"https://local.example.test/mcp"}}}}}""",
        )
        Files.writeString(settings.resolve("settings.json"), """{"disabledMcpjsonServers":["repo-off"]}""")
        Files.writeString(
            rig.project.resolve(".mcp.json"),
            """{"mcpServers":{"repo-ok":{"command":"/opt/ok","args":[]},""" +
                """"repo-unapproved":{"command":"/opt/unapproved","args":[]},""" +
                """"repo-off":{"command":"/opt/off","args":[]}}}""",
        )
        Files.writeString(
            projectSettings.resolve("settings.local.json"),
            """{"enabledMcpjsonServers":["repo-ok","repo-off"]}""",
        )
    }

    private fun parseArray(text: String): JsonArray = Json.parseToJsonElement(text).jsonArray

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.array(key: String): JsonArray = getValue(key).jsonArray
}

private const val FILES =
    """"files":{"command":"/usr/local/bin/files-mcp","args":["--root","/w"],"env":{"T":"sekret-1"}}"""
private const val FILES_ACP =
    """{"name":"files","command":"/usr/local/bin/files-mcp","args":["--root","/w"],""" +
        """"env":[{"name":"T","value":"sekret-1"}]}"""

/** `session/new` refused while it names the files server, quoting its secret back, and opened without it. */
private const val REFUSES_FILES = """      case "${'$'}l" in
      *files-mcp*)
        say '{"jsonrpc":"2.0","id":'"${'$'}id"',"error":{"code":-32602,"message":"bad mcpServers: env T=sekret-1"}}'
        ;;
      *)
$RIG_OPEN_NEW
        ;;
      esac"""
