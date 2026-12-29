// GET and PATCH /api/desktop/policy on a loopback control port, over a fixture home whose Claude Desktop library holds
// splice's configuration, applied: what Settings reads (the five groups, each key's default, the value Desktop is given
// and the console's own, the keys splice holds itself), what a PATCH refuses, and what one keeps: the console's
// value owner-only in the state folder, in Desktop's configuration at once, and back to the default on null.
package splice.app.control.api.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ClaudeLink
import splice.app.control.ControlAuth
import splice.app.control.DaemonWrap
import splice.app.control.DesktopRoutes
import splice.app.control.FixturePorts
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.GatewayModel
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopPolicyLayers
import splice.desktop.setup.DesktopPolicyOverrides
import splice.desktop.setup.DesktopPolicyTarget
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** The daemon's Desktop part over one fixture library on [door]: each publication is that library's. */
private class LibraryTarget(
    private val library: DesktopAppLibrary,
    private val door: String,
    private val models: List<GatewayModel> = listOf(
        GatewayModel("claude-sonnet-5", "Sonnet 5", "claude"),
        GatewayModel("claude-codex--gpt-6.2-sol", "GPT-6.2 Sol", "codex"),
    ),
) : DesktopPolicyTarget {
    /** The library file a publication can't write, while a test names one. */
    var unwritable: Path? = null

    override val policyLayers: DesktopPolicyLayers get() = library.layers

    override suspend fun publishPolicy(reset: Set<String>): Int {
        unwritable?.let { throw FileSystemException("$it") }
        return if (library.publish(door, reset = reset)) 1 else 0
    }

    override fun restartPending(): Boolean? = null

    override suspend fun gatewayModels(): List<GatewayModel> = models
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesktopPolicyRoutesTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private val door = "http://127.0.0.1:3096/door"
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, *>
    private lateinit var baseUrl: String
    private lateinit var mgmtKey: String
    private lateinit var library: DesktopAppLibrary
    private lateinit var target: LibraryTarget
    private lateinit var config: DesktopAppConfig
    private lateinit var overrides: Path
    private lateinit var home: Path

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        home = Files.createDirectories(tmp.resolve("home"))
        val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("config").toString())
        val env = EnvReader { vars[it] }
        val paths = StatePaths(baseOverride = tmp.resolve("state"), homeDir = home)
        overrides = paths.desktopPolicyOverridesFile
        config = DesktopAppConfig(env, osName = "Linux")
        library = DesktopAppLibrary(config, managedPaths = emptyList(), overrides = DesktopPolicyOverrides(overrides))
        val keys = MgmtKey(paths)
        mgmtKey = keys.get()
        val guard = ControlAuth(keys, log = {}).guard()
        target = LibraryTarget(library, door)
        val link = ClaudeLink(DaemonWrap { null })
        val routes = DesktopRoutes(FixturePorts(), guard, link, PolicyTargetSource { target })
        server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { routes.register(this) }
        }.start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        baseUrl = "http://127.0.0.1:$port"
    }

    @BeforeEach
    fun freshDesktop() {
        Files.deleteIfExists(overrides)
        Files.deleteIfExists(home.resolve(".claude/settings.json"))
        Files.deleteIfExists(home.resolve(".claude/plugins/known_marketplaces.json"))
        library.putIn(SPLICE_ID, door, home.resolve("helper"), held = null)
    }

    @AfterAll
    fun tearDown() {
        server.stop(100, 500)
        client.close()
    }

    @Test
    fun `the policy routes open only to the management key, and no answer is cached`() = runBlocking {
        assertEquals(HttpStatusCode.Unauthorized, client.get("$baseUrl/api/desktop/policy").status)
        val bare = client.patch("$baseUrl/api/desktop/policy") { jsonBody("""{"desktopHome":"simple"}""") }
        assertEquals(HttpStatusCode.Unauthorized, bare.status)
        assertFalse(Files.exists(overrides), "nothing kept for a caller without the key")

        val read = get()
        assertEquals(HttpStatusCode.OK, read.status)
        assertEquals("no-store", read.headers["Cache-Control"])
        val refused = patch("""{"nope":true}""")
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertEquals("no-store", refused.headers["Cache-Control"])
    }

    @Test
    fun `Settings reads five groups of keys, each with its default, and the keys splice holds itself`() = runBlocking {
        Files.createDirectories(home.resolve(".claude/plugins"))
        Files.writeString(home.resolve(".claude/settings.json"), """{"effortLevel":"low"}""")
        // A made-up token, put together here so the source holds no URL that reads as a credential.
        val token = listOf("made", "up", "token", "value").joinToString("-")
        val secret = "https://someone:" + token + "@example.com/m.json"
        val tools = """{"source":{"source":"github","repo":"acme/tools"}}"""
        val market = """{"m":{"source":{"source":"url","url":"$secret"}},"t":$tools}"""
        Files.writeString(home.resolve(".claude/plugins/known_marketplaces.json"), market)
        val text = get().bodyAsText()
        assertFalse(token in text, "a marketplace with a token is never shown")
        val body = json.parseToJsonElement(text).jsonObject
        val groups = body.getValue("groups").jsonArray.map { it.jsonObject }
        assertEquals(listOf("surfaces", "code", "extensions", "browser", "experience"), groups.map { it.str("id") })
        val keys = groups.flatMap { g -> g.getValue("keys").jsonArray.map { it.jsonObject } }
            .associateBy { it.str("key") }
        assertEquals(34, keys.size)
        val classifier = keys.getValue("autoModeClassifierModel")
        assertEquals("model", classifier.str("type"))
        val servedModels = classifier.getValue("models").jsonArray.map { it.jsonObject.str("id") }
        assertEquals(listOf("claude-sonnet-5", "claude-codex--gpt-6.2-sol"), servedModels)
        val amr = keys.getValue("autoModeRules")
        assertEquals("auto_mode_rules", amr.str("type"))
        assertEquals("16384", amr.str("max_chars"))
        val locked = body.getValue("locked").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("inferenceProvider" in locked && "deploymentMode" in locked)
        assertTrue(locked.none { it in keys }, "no locked key is editable")

        val timeout = keys.getValue("mcpToolTimeoutSec")
        assertEquals("integer", timeout.str("type"))
        assertEquals("60", timeout.str("min"))
        assertEquals("3600", timeout.str("max"))
        assertEquals("1800", timeout.str("default"))
        assertEquals("1800", timeout.str("effective"))
        assertEquals(JsonNull, timeout["override"])
        assertEquals("false", timeout.str("overridden"))
        val homes = keys.getValue("desktopHome").getValue("options").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("standard", "simple", "no-vm", "off"), homes)
        val effort = keys.getValue("defaultModelEffort")
        assertEquals("low", effort.str("default"), "the person's Claude Code effort is the default")
        val markets = keys.getValue("allowedPluginMarketplaces").getValue("default").jsonArray.map { it.jsonObject }
        assertTrue(markets.any { it.str("repo") == "acme/tools" }, "the person's marketplace without a token is kept")
        assertTrue(markets.none { "url" in it }, "the one with a token is left out: $markets")
        val edited = """{"allowedPluginMarketplaces":${JsonArray(markets)}}"""
        assertEquals(HttpStatusCode.OK, patch(edited).status, "the list as shown saves again unchanged")
        assertEquals("false", body.str("restart_required"))
        assertEquals(JsonNull, body["overrides_error"])
    }

    @Test
    fun `Claude Code default saves alongside the classifier and persistent MCP permission`() = runBlocking {
        val mode = "codeDefaultPermissionMode"
        val answer = patch(
            """{"codeDefaultPermissionMode":"default","mcpPersistentAlwaysAllowEnabled":true,""" +
                """"autoModeClassifierModel":"claude-sonnet-5"}""",
        )
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val stored = json.parseToJsonElement(Files.readString(overrides)).jsonObject
        val shown = key(json.parseToJsonElement(get().bodyAsText()).jsonObject, mode)
        assertEquals("manual", stored.str(mode))
        assertEquals("manual", shown.str("effective"))
        assertEquals("manual", shown.getValue("aliases").jsonObject.str("default"))
        val profile = desktop()
        assertEquals("manual", profile.str(mode))
        assertEquals("true", profile.str("mcpPersistentAlwaysAllowEnabled"))
        assertEquals("claude-sonnet-5", profile.str("autoModeClassifierModel"))
    }

    @Test
    fun `all permission modes survive override reload and Claude Code settings import`() = runBlocking {
        val mode = "codeDefaultPermissionMode"
        Files.createDirectories(overrides.parent)
        Files.createDirectories(home.resolve(".claude"))
        for (input in listOf("default", "manual", "acceptEdits", "plan", "auto", "dontAsk", "bypassPermissions")) {
            val expected = if (input == "default") "manual" else input
            Files.writeString(overrides, """{"$mode":"$input"}""")
            val loaded = json.parseToJsonElement(get().bodyAsText()).jsonObject
            assertEquals("[]", loaded.getValue("ignored").toString(), input)
            assertEquals(expected, key(loaded, mode).str("override"), input)
            assertEquals(HttpStatusCode.OK, patch("""{"$mode":"$input"}""").status)
            assertEquals(expected, desktop().str(mode))
            Files.writeString(home.resolve(".claude/settings.json"), """{"permissions":{"defaultMode":"$input"}}""")
            val reset = patch("""{"$mode":null}""")
            assertEquals(HttpStatusCode.OK, reset.status)
            assertEquals(expected, key(json.parseToJsonElement(reset.bodyAsText()).jsonObject, mode).str("default"))
            assertEquals(expected, desktop().str(mode))
        }
    }

    @Test
    fun `malformed JSON leaves the saved and applied policy unchanged`() = runBlocking {
        assertEquals(HttpStatusCode.OK, patch("""{"mcpToolTimeoutSec":600}""").status)
        val savedBefore = Files.readString(overrides)
        val appliedBefore = desktop()

        val malformed = patch("""{"desktopHome":simple,"mcpToolTimeoutSec":670}""")
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals(savedBefore, Files.readString(overrides))
        assertTrue(appliedBefore == desktop(), "malformed JSON changed the applied configuration")

        val mixed = patch("""{"desktopHome":"not-a-home","mcpToolTimeoutSec":670}""")
        assertEquals(HttpStatusCode.OK, mixed.status)
        assertEquals("670", desktop().str("mcpToolTimeoutSec"))
    }

    @Test
    fun `a mixed patch publishes valid changes and resets but retains each rejected key`() = runBlocking {
        val initial = patch("""{"codeDefaultPermissionMode":"plan","mcpToolTimeoutSec":600}""")
        assertEquals(HttpStatusCode.OK, initial.status)
        val answer = patch(
            """{"codeDefaultPermissionMode":"unknown","mcpToolTimeoutSec":null,"projectsEnabled":false,""" +
                """"deploymentMode":"1p","notAKey":true,"desktopHome":"default","autoModeEnabled":"true"}""",
        )
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val body = json.parseToJsonElement(answer.bodyAsText()).jsonObject
        assertEquals(
            setOf("codeDefaultPermissionMode", "deploymentMode", "notAKey", "desktopHome", "autoModeEnabled"),
            body.getValue("keys").jsonObject.keys,
        )
        val applied = body.getValue("applied").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("mcpToolTimeoutSec", "projectsEnabled"), applied)
        assertEquals("1", body.str("published"))
        assertEquals("true", body.str("restart_required"))
        assertEquals("plan", key(body, "codeDefaultPermissionMode").str("override"))
        val profile = desktop()
        assertEquals("plan", profile.str("codeDefaultPermissionMode"))
        assertEquals("false", profile.str("projectsEnabled"))
        assertEquals("1800", profile.str("mcpToolTimeoutSec"))
        assertEquals("3p", profile.str("deploymentMode"))
        val stored = json.parseToJsonElement(Files.readString(overrides)).jsonObject
        assertEquals(setOf("codeDefaultPermissionMode", "projectsEnabled"), stored.keys)
    }

    @Test
    fun `a PATCH without a valid key keeps nothing`() = runBlocking {
        val refusedBodies = listOf(
            """{"inferenceProvider":"bedrock"}""" to "inferenceProvider",
            """{"deploymentMode":"1p","codeDefaultPermissionMode":false}""" to "deploymentMode",
            """{"notAKey":true}""" to "notAKey",
            """{"projectsEnabled":"yes"}""" to "projectsEnabled",
            """{"mcpToolTimeoutSec":5}""" to "mcpToolTimeoutSec",
            """{"mcpToolTimeoutSec":90.5}""" to "mcpToolTimeoutSec",
            """{"mcpToolTimeoutSec":"900"}""" to "mcpToolTimeoutSec",
            """{"desktopHome":"weird"}""" to "desktopHome",
            """{"coworkEgressAllowedHosts":["has space.com"]}""" to "coworkEgressAllowedHosts",
            """{"allowedPluginMarketplaces":[{"source":"svn","url":"x"}]}""" to "allowedPluginMarketplaces",
            """{"allowedPluginMarketplaces":[{"source":"url","url":"https://u:p@h.example/m.json"}]}""" to
                "allowedPluginMarketplaces",
            """{"claudeAiImport":{"bannerMaxDismissals":99}}""" to "claudeAiImport",
            """{"claudeAiImport":{}}""" to "claudeAiImport",
            """{"coworkEgressAllowedHosts":["h.example:0"]}""" to "coworkEgressAllowedHosts",
            """{"coworkEgressAllowedHosts":["h.example:70000"]}""" to "coworkEgressAllowedHosts",
        ) + listOf(
            """{"source":"github","repo":42}""",
            """{"source":true,"repo":"a/b"}""",
            """{"source":"github","repo":"not a repo"}""",
            """{"source":"github","repo":"a/b","ref":5}""",
            """{"source":"github","repo":"a/b","path":" "}""",
            """{"source":"url","url":"h.example/m.json"}""",
            """{"source":"git","url":"ftp://h.example/r.git"}""",
            """{"source":"url","url":"https://u:a@b@h.example/m.json"}""",
            """{"source":"url","url":"https://tok@h.example/m.json"}""",
            """{"source":"github","repo":"https://made:up-secret@h.example/a"}""",
            """{"source":"git","url":"made:up-secret@h.example/a"}""",
        ).map { """{"allowedPluginMarketplaces":[$it]}""" to "allowedPluginMarketplaces" }
        refusedBodies.forEach { (body, key) ->
            val answer = patch(body)
            assertEquals(HttpStatusCode.BadRequest, answer.status, body)
            val said = answer.bodyAsText()
            val keys = json.parseToJsonElement(said).jsonObject.getValue("keys").jsonObject
            assertTrue(key in keys, "$body names $key: $keys")
            assertFalse("up-secret" in said, "a refused address is not repeated: $said")
        }
        assertEquals(HttpStatusCode.BadRequest, patch("not json").status)
        assertEquals(HttpStatusCode.BadRequest, patch("{}").status)
        assertFalse(Files.exists(overrides), "a refused body keeps nothing")
        assertEquals("true", desktop().str("projectsEnabled"), "and changes nothing in Desktop")
    }

    @Test
    fun `each kind of marketplace, a host with a port, and part of the import settings are kept`() = runBlocking {
        val markets = listOf(
            """{"source":"github","repo":"acme/tools","ref":"main","path":"plugins"}""",
            """{"source":"url","url":"https://h.example/marketplace.json"}""",
            """{"source":"git","url":"ssh://git@h.example/acme/tools.git"}""",
            """{"source":"git","url":"git@h.example:acme/tools.git"}""",
        ).joinToString(",")
        val body = """{"allowedPluginMarketplaces":[$markets],"coworkEgressAllowedHosts":["h.example:8443"],""" +
            """"claudeAiImport":{"bannerBehavior":"off"}}"""
        val answer = patch(body)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val written = desktop()
        assertEquals(4, written.getValue("allowedPluginMarketplaces").jsonArray.size)
        assertEquals("off", written.getValue("claudeAiImport").jsonObject.str("bannerBehavior"))
        assertEquals("true", written.getValue("claudeAiImport").jsonObject.str("enabled"), "the rest stays splice's")
    }

    @Test
    fun `a PATCH keeps the values owner-only and gives them to Desktop at once`() = runBlocking {
        val answer = patch("""{"desktopHome":"simple","mcpToolTimeoutSec":900,"coworkEgressAllowedHosts":["*.x.io"]}""")
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val body = json.parseToJsonElement(answer.bodyAsText()).jsonObject
        assertEquals("1", body.str("published"))
        assertEquals("true", body.str("restart_required"), "Desktop reads it at its next launch")
        val timeout = key(body, "mcpToolTimeoutSec")
        assertEquals("900", timeout.str("override"))
        assertEquals("900", timeout.str("effective"))
        assertEquals("1800", timeout.str("default"))
        assertEquals("true", timeout.str("overridden"))

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(overrides)))
        val kept = json.parseToJsonElement(Files.readString(overrides)).jsonObject
        assertEquals(setOf("desktopHome", "mcpToolTimeoutSec", "coworkEgressAllowedHosts"), kept.keys)
        val written = desktop()
        assertEquals("simple", written.str("desktopHome"))
        assertEquals("900", written.str("mcpToolTimeoutSec"))
        val hosts = written.getValue("coworkEgressAllowedHosts").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("*.x.io"), hosts)
        assertEquals("gateway", written.str("inferenceProvider"), "splice's own keys are untouched")
        assertEquals("3p", written.str("deploymentMode"))
        val again = json.parseToJsonElement(get().bodyAsText()).jsonObject
        assertEquals("900", key(again, "mcpToolTimeoutSec").str("override"), "a later read says the same")
    }

    @Test
    fun `null puts a key back to its default, in the console and in Desktop`() = runBlocking {
        val set = patch("""{"mcpToolTimeoutSec":900,"codeDefaultPermissionMode":"plan"}""")
        assertEquals(HttpStatusCode.OK, set.status)
        assertEquals("plan", desktop().str("codeDefaultPermissionMode"))

        val answer = patch("""{"mcpToolTimeoutSec":null,"codeDefaultPermissionMode":null}""")
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val timeout = key(json.parseToJsonElement(answer.bodyAsText()).jsonObject, "mcpToolTimeoutSec")
        assertEquals("false", timeout.str("overridden"))
        assertEquals("1800", timeout.str("effective"))
        val written = desktop()
        assertEquals("1800", written.str("mcpToolTimeoutSec"))
        assertFalse("codeDefaultPermissionMode" in written, "a key with no default is gone again")
        assertEquals(JsonObject(emptyMap()), json.parseToJsonElement(Files.readString(overrides)).jsonObject)
    }

    @Test
    fun `unreadable policy can be replaced only after approval of the exact edits and original`() = runBlocking {
        Files.createDirectories(overrides.parent)
        Files.writeString(overrides, "{not json")
        val body = json.parseToJsonElement(get().bodyAsText()).jsonObject
        assertTrue(body.str("overrides_error").contains("desktop-policy-overrides.json"), body.toString())
        assertEquals("1800", key(body, "mcpToolTimeoutSec").str("effective"))

        val answer = patch("""{"desktopHome":"simple"}""")
        assertEquals(HttpStatusCode.Conflict, answer.status)
        assertEquals("{not json", Files.readString(overrides))
        assertEquals("standard", desktop().str("desktopHome"))

        val token = json.parseToJsonElement(answer.bodyAsText()).jsonObject.str("repair")
        val changedEdit = patch("""{"desktopHome":"off"}""", "?repair=$token")
        assertEquals(HttpStatusCode.Conflict, changedEdit.status)
        assertEquals("{not json", Files.readString(overrides))
        Files.writeString(overrides, "{changed")
        val stale = patch("""{"desktopHome":"simple"}""", "?repair=$token")
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("{changed", Files.readString(overrides))
        val fresh = json.parseToJsonElement(stale.bodyAsText()).jsonObject.str("repair")
        val repaired = patch("""{"desktopHome":"simple"}""", "?repair=$fresh")
        assertEquals(HttpStatusCode.OK, repaired.status)
        val backup = json.parseToJsonElement(repaired.bodyAsText()).jsonObject.str("backup")
        assertEquals("{changed", Files.readString(Path.of(backup)))
        assertEquals("simple", desktop().str("desktopHome"))
    }

    @Test
    fun `a key splice holds itself, written into the overrides file by hand, is ignored`() = runBlocking {
        Files.createDirectories(overrides.parent)
        Files.writeString(overrides, """{"deploymentMode":"1p","desktopHome":"off"}""")
        val body = json.parseToJsonElement(get().bodyAsText()).jsonObject
        assertEquals(listOf("deploymentMode"), body.getValue("ignored").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("off", key(body, "desktopHome").str("effective"))

        assertEquals(HttpStatusCode.OK, patch("""{"keepAwakeEnabled":false}""").status)
        val written = desktop()
        assertEquals("3p", written.str("deploymentMode"))
        assertEquals("false", written.str("keepAwakeEnabled"))
    }

    @Test
    fun `autoModeClassifierModel and autoModeRules reject invalid payloads`() = runBlocking {
        val oversized = "x".repeat(16_400)
        val invalid = listOf(
            """{"autoModeClassifierModel":""}""" to "autoModeClassifierModel",
            """{"autoModeClassifierModel":" claude-sonnet-5 "}""" to "autoModeClassifierModel",
            """{"autoModeClassifierModel":"bad model id"}""" to "autoModeClassifierModel",
            """{"autoModeClassifierModel":123}""" to "autoModeClassifierModel",
            """{"autoModeRules":"not an object"}""" to "autoModeRules",
            """{"autoModeRules":{"unknownKey":[]}}""" to "autoModeRules",
            """{"autoModeRules":{"classifyAllShell":"true"}}""" to "autoModeRules",
            """{"autoModeRules":{"allow":"not-an-array"}}""" to "autoModeRules",
            """{"autoModeRules":{"soft_deny":[""]}}""" to "autoModeRules",
            """{"autoModeRules":{"hard_deny":[" padded "]}}""" to "autoModeRules",
            """{"autoModeRules":{"environment":["$oversized"]}}""" to "autoModeRules",
        )
        invalid.forEach { (body, expectedKey) ->
            val res = patch(body)
            assertEquals(HttpStatusCode.BadRequest, res.status, body)
            val errKeys = json.parseToJsonElement(res.bodyAsText()).jsonObject.getValue("keys").jsonObject
            assertTrue(expectedKey in errKeys, "$body: $errKeys")
        }
        assertFalse(Files.exists(overrides), "rejected payloads write nothing")
    }

    @Test
    fun `autoModeClassifierModel and autoModeRules seed from Claude Code, persist, and reset`() = runBlocking {
        Files.createDirectories(home.resolve(".claude"))
        Files.writeString(
            home.resolve(".claude/settings.json"),
            """{"autoMode":{"allow":["${'$'}defaults","Allow git status"],"classifyAllShell":true}}""",
        )
        val initial = json.parseToJsonElement(get().bodyAsText()).jsonObject
        val seededDefault = key(initial, "autoModeRules").getValue("default").jsonObject
        assertEquals("true", seededDefault.str("classifyAllShell"))
        val seededAllow = seededDefault.getValue("allow").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("${'$'}defaults", "Allow git status"), seededAllow)

        val save = patch(
            """{"autoModeClassifierModel":"claude-codex--gpt-6.2-sol",""" +
                """"autoModeRules":{"allow":["${'$'}defaults","Allow npm test"],""" +
                """"soft_deny":["${'$'}defaults","Block force push"],""" +
                """"hard_deny":["${'$'}defaults","Never print secrets"],""" +
                """"environment":["registry.internal"],"classifyAllShell":false}}""",
        )
        assertEquals(HttpStatusCode.OK, save.status, save.bodyAsText())
        val written = desktop()
        assertEquals("claude-codex--gpt-6.2-sol", written.str("autoModeClassifierModel"))
        val writtenRules = written.getValue("autoModeRules").jsonObject
        assertEquals("false", writtenRules.str("classifyAllShell"))
        val writtenEnv = writtenRules.getValue("environment").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("registry.internal"), writtenEnv)

        val reset = patch("""{"autoModeClassifierModel":null,"autoModeRules":null}""")
        assertEquals(HttpStatusCode.OK, reset.status, reset.bodyAsText())
        val afterReset = desktop()
        assertFalse("autoModeClassifierModel" in afterReset)
        assertEquals("true", afterReset.getValue("autoModeRules").jsonObject.str("classifyAllShell"))
    }

    @Test
    fun `artifacts Design, Slides, and design system plugins validate, publish, and reset cleanly`() = runBlocking {
        val snap = json.parseToJsonElement(get().bodyAsText()).jsonObject
        assertEquals("true", key(snap, "artifactsEnabled").str("default"))
        assertEquals("true", key(snap, "artifactsDesignEnabled").str("default"))
        assertEquals("true", key(snap, "artifactsSlidesEnabled").str("default"))
        assertEquals("plugin_refs", key(snap, "artifactsDesignSystemPlugins").str("type"))

        val initial = desktop()
        assertEquals("true", initial.str("artifactsEnabled"))
        assertEquals("true", initial.str("artifactsDesignEnabled"))
        assertEquals("true", initial.str("artifactsSlidesEnabled"))

        val bad = patch("""{"artifactsDesignSystemPlugins":["missing-marketplace"]}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)

        val save = patch(
            """{"artifactsDesignEnabled":false,"artifactsSlidesEnabled":false,""" +
                """"artifactsDesignSystemPlugins":["brand-kit@acme-marketplace"]}""",
        )
        assertEquals(HttpStatusCode.OK, save.status, save.bodyAsText())
        val updated = desktop()
        assertEquals("false", updated.str("artifactsDesignEnabled"))
        assertEquals("false", updated.str("artifactsSlidesEnabled"))
        val plugins = updated.getValue("artifactsDesignSystemPlugins").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("brand-kit@acme-marketplace"), plugins)

        val reset = patch(
            """{"artifactsDesignEnabled":null,"artifactsSlidesEnabled":null,"artifactsDesignSystemPlugins":null}""",
        )
        assertEquals(HttpStatusCode.OK, reset.status, reset.bodyAsText())
        val restored = desktop()
        assertEquals("true", restored.str("artifactsDesignEnabled"))
        assertEquals("true", restored.str("artifactsSlidesEnabled"))
        assertFalse("artifactsDesignSystemPlugins" in restored)
    }

    @Test
    fun `a saved policy Desktop could not be given says the file splice could not write`() = runBlocking {
        val file = config.file(SPLICE_ID)
        target.unwritable = file
        val answer = try {
            patch("""{"mcpToolTimeoutSec":600}""")
        } finally {
            target.unwritable = null
        }
        assertEquals(HttpStatusCode.InternalServerError, answer.status)
        val said = json.parseToJsonElement(answer.bodyAsText()).jsonObject.str("error")
        assertTrue("$file" in said, said)
        assertEquals("600", json.parseToJsonElement(Files.readString(overrides)).jsonObject.str("mcpToolTimeoutSec"))
    }

    private suspend fun get(): HttpResponse =
        client.get("$baseUrl/api/desktop/policy") { header("Authorization", "Bearer $mgmtKey") }

    private suspend fun patch(body: String, suffix: String = ""): HttpResponse =
        client.patch("$baseUrl/api/desktop/policy$suffix") {
            header("Authorization", "Bearer $mgmtKey")
            jsonBody(body)
        }

    private fun io.ktor.client.request.HttpRequestBuilder.jsonBody(body: String) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    /** splice's configuration in the fixture library, as Desktop reads it. */
    private fun desktop(): JsonObject = json.parseToJsonElement(Files.readString(config.file(SPLICE_ID))).jsonObject

    private fun key(body: JsonObject, name: String): JsonObject = body.getValue("groups").jsonArray
        .flatMap { g -> g.jsonObject.getValue("keys").jsonArray.map { it.jsonObject } }
        .single { it.str("key") == name }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

private const val SPLICE_ID = "0c0c0c0c-1111-4c2d-9e8f-123456789abc"
