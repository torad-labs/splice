// A presented row uses the named model's own window: 200k for an ordinary model, or 1M for a native-million
// model. The launch's compaction cap must leave room for that window so the scaled usage can fill the row.
// The head's rows reach its OWN settings.json only: a launch through the wrapped `claude` writes the
// operator's ~/.claude, and that file keeps exactly the overrides the operator wrote.
package splice.launch.recipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.client.wrap.WrapState
import splice.client.wrap.WrapStateStore
import splice.client.wrap.WrappedHead
import splice.core.model.ClientWindow
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.WindowUsage
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchGateway
import splice.launch.LaunchModels
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.ModelTiers
import splice.launch.launch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories

class PresentedRowLaunchTest(@param:TempDir private val tmp: Path) {
    private val service = LaunchService(ClaudeConfigMaterializer(tmp))

    private fun catalog(window: Long, clientModel: String? = "claude-sonnet-4-6") = ModelCatalog(
        discoveryPrefix = "claude-bonsai--",
        models = listOf(ModelEntry("bonsai-2-27b", "Bonsai", contextWindow = window, clientModel = clientModel)),
        defaultContextWindow = window,
        pinnedModel = "bonsai-2-27b",
    )

    private fun spec(cat: ModelCatalog) = LaunchSpec(
        trees = HeadTrees(tmp.resolve(".claude-bonsai")),
        models = LaunchModels(
            pinnedModel = cat.pinnedModel,
            availableModelIds = cat.availableModelIds(),
            modelLabels = mapOf("bonsai-2-27b" to "Bonsai"),
            discoveryPrefix = cat.discoveryPrefix,
            tiers = ModelTiers(modelOverrides = cat.presented.overrides),
            contextWindow = cat.clientLaunchWindow,
            modelOptionsCache = buildJsonObject { },
        ),
        signIn = LaunchSignIn(
            loginCommand = "claude-bonsai login",
            signInLabel = "Bonsai",
        ),
        gateway = LaunchGateway(
            statuslineCommand = "true",
            port = 3108,
            bearer = GatewayBearer.Planted("test-inference-token"),
            apiTimeoutMs = 960_000,
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )

    private fun settings(file: Path): JsonObject = Json.parseToJsonElement(Files.readString(file)).jsonObject

    /** The client's compaction ceiling for the pinned row, in the runtime's REAL tokens. */
    private fun realCeiling(cat: ModelCatalog): Double {
        val env = service.launch(spec(cat), emptyList(), dangerouslySkipPermissions = false).env
        val compact = env.getValue("CLAUDE_CODE_AUTO_COMPACT_WINDOW").toLong()
        val sizing = WindowUsage(cat).of("bonsai-2-27b", ClientWindow.Hint())
        return minOf(checkNotNull(sizing.contextWindow), compact) / sizing.factor
    }

    @Test
    fun `a legacy client_model runtime under 200k keeps its declared ceiling without hardcoded 200k scaling`() {
        assertEquals(32_768.0, realCeiling(catalog(32_768L)), 1e-6)
    }

    @Test
    fun `a legacy client_model runtime over 200k keeps its declared ceiling without hardcoded 200k scaling`() {
        assertEquals(245_760.0, realCeiling(catalog(245_760L)), 1e-6)
    }

    @Test
    fun `a legacy client_model name never fabricates a hardcoded 1M auto-compact window`() {
        val cat = catalog(500_000, clientModel = "claude-opus-5-5")
        val env = service.launch(spec(cat), emptyList(), dangerouslySkipPermissions = false).env
        assertEquals("500000", env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"])
    }

    @Test
    fun `the head's settings json carries no mapping of the presented Claude model`() {
        service.launch(spec(catalog(245_760L)), emptyList(), dangerouslySkipPermissions = false)

        // head-catalog: no modelOverrides. The presented spelling stays in the launch's tier env.
        val written = settings(tmp.resolve(".claude-bonsai/settings.json"))
        assertFalse("modelOverrides" in written, written.toString())
        assertFalse("availableModels" in written)
    }

    @Test
    fun `a presented row's repeated tier is its Claude model, not a wrapped id the client does not know`() {
        val env = service.launch(spec(catalog(245_760L)), emptyList(), dangerouslySkipPermissions = false).env
        val tiers = listOf("OPUS", "SONNET", "HAIKU", "FABLE").associateWith { env["ANTHROPIC_DEFAULT_${it}_MODEL"] }

        assertEquals(1, tiers.values.count { it == "bonsai-2-27b" }, "the first tier plants the row: $tiers")
        assertEquals(3, tiers.values.count { it == "claude-sonnet-4-6" }, "each repeat plants its Claude model: $tiers")
    }

    @Test
    fun `an unpresented row's repeated tiers keep the wrapped spelling`() {
        val env = service.launch(spec(catalog(245_760L, clientModel = null)), emptyList(), false).env
        val tiers = listOf("OPUS", "SONNET", "HAIKU", "FABLE").associateWith { env["ANTHROPIC_DEFAULT_${it}_MODEL"] }

        assertEquals(3, tiers.values.count { it == "claude-bonsai--bonsai-2-27b" }, "$tiers")
    }

    @Test
    fun `a head presenting nothing writes no overrides and plants the window it always did`() {
        val cat = catalog(32_768L, clientModel = null)
        val env = service.launch(spec(cat), emptyList(), dangerouslySkipPermissions = false).env

        assertEquals("32768", env["CLAUDE_CODE_MAX_CONTEXT_TOKENS"])
        assertEquals("60000", env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"], "the 60k floor")
        assertNull(settings(tmp.resolve(".claude-bonsai/settings.json"))["modelOverrides"])
    }

    @Test
    fun `a launch through the wrapped claude leaves the operator's own overrides exactly as written`() {
        val home = tmp.resolve("wrapped-home").createDirectories()
        val operators = buildJsonObject { put("claude-opus-4-6", "operator-profile-arn") }
        home.resolve(".claude").createDirectories()
        val own = buildJsonObject { put("modelOverrides", operators) }
        Files.writeString(home.resolve(".claude/settings.json"), own.toString())
        val stateStore = WrapStateStore(file = tmp.resolve("wrapped-state/claude-head-wrap.json"))
        stateStore.write(WrapState("/opt/claude/2.1.283", "/opt/claude/2.1.283", "/share/splice-launch", "", "", 0L))
        val materializer = ClaudeConfigMaterializer(home)
        val wrap = WrappedHead(home, stateStore = stateStore)
        val wrapping = LaunchService(materializer, wrap = wrap)
        val through = wrapping.wrap.launchThrough("claude") ?: error("a wrap state is present: claude must resolve")

        wrapping.launch(
            spec(catalog(245_760L)),
            emptyList(),
            dangerouslySkipPermissions = false,
            caller = LaunchCaller(wrapped = through),
        )

        assertEquals(operators, settings(home.resolve(".claude/settings.json"))["modelOverrides"])
    }
}
