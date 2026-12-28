// A launch of a head whose rows are handed to Claude Code with the 1M hint. Claude Code 2.1.283
// keeps 100 images in a request and 600 for an id matching /\[1m\]/i, so a screenshot session on an 872k
// row lost every image past the hundredth while the backend had room for them. The client's model id is a
// value the launch authors; what the row is called everywhere else does not change.
package splice.launch.recipe

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.core.model.CLAUDE_CODE_ONE_MILLION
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

class OneMillionSpellingLaunchTest(@param:TempDir private val tmp: Path) {
    private val service = LaunchService(ClaudeConfigMaterializer(tmp))

    private val sol = ModelEntry("gpt-6-sol", "Sol", contextWindow = 872_000L)
    private val mid = ModelEntry("gpt-5.6-sol", "Sol 5.6", contextWindow = 272_000L)

    private fun catalog(vararg rows: ModelEntry, pinned: String = rows.first().id) = ModelCatalog(
        discoveryPrefix = "claude-codex--",
        models = rows.toList(),
        defaultContextWindow = 272_000L,
        pinnedModel = pinned,
    )

    private fun spec(cat: ModelCatalog, forwardClientAuth: Boolean = false) = LaunchSpec(
        trees = HeadTrees(tmp.resolve(".claude-codex")),
        models = LaunchModels(
            pinnedModel = cat.pinnedModel,
            availableModelIds = cat.availableModelIds(),
            modelLabels = cat.models.associate { it.id to it.label },
            tiers = ModelTiers(byTier = mapOf("opus" to "gpt-6-sol", "sonnet" to "gpt-5.6-sol")),
            discoveryPrefix = cat.discoveryPrefix,
            contextWindow = cat.clientLaunchWindow,
            modelOptionsCache = buildJsonArray {
                cat.models.forEach {
                    val value = JsonPrimitive(it.id)
                    val window = JsonPrimitive(it.contextWindow)
                    add(JsonObject(mapOf("value" to value, "context_window" to window)))
                }
            },
        ),
        signIn = LaunchSignIn(
            loginCommand = "claudex login",
            signInLabel = "Codex",
        ),
        gateway = LaunchGateway(
            statuslineCommand = "true",
            port = 3101,
            bearer = GatewayBearer.Planted("test-inference-token"),
            apiTimeoutMs = 960_000,
            forwardClientAuth = forwardClientAuth,
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )

    private fun launch(cat: ModelCatalog, forwardClientAuth: Boolean = false) =
        service.launch(spec(cat, forwardClientAuth).withWindows(cat), emptyList(), dangerouslySkipPermissions = false)

    /** The rule Claude Code applies to the model it holds: `Kd`, /\[1m\]/i (bundle 2.1.283). */
    private fun oneMillion(id: String?) = id != null && Regex("\\[1m]", RegexOption.IGNORE_CASE).containsMatchIn(id)

    @Test
    fun `an 872k head is launched on an id Claude Code counts as 1M-context`() {
        val env = launch(catalog(sol, mid)).env

        assertTrue(oneMillion(env["ANTHROPIC_MODEL"]), "the active model: ${env["ANTHROPIC_MODEL"]}")
        assertEquals("gpt-6-sol[1m]", env["ANTHROPIC_MODEL"])
        assertEquals("gpt-6-sol[1m]", env["ANTHROPIC_DEFAULT_OPUS_MODEL"], "a subagent on the tier keeps images too")
        assertEquals("gpt-5.6-sol", env["ANTHROPIC_DEFAULT_SONNET_MODEL"], "a 272k row is left as it was")
    }

    @Test
    fun `the env window stays the pinned row's, and the auto-compact window rises to the client's 1M`() {
        val cat = catalog(sol, mid)
        val env = launch(cat).env

        assertEquals("872000", env["CLAUDE_CODE_MAX_CONTEXT_TOKENS"], "an unspelled row still scales against this")
        assertEquals(CLAUDE_CODE_ONE_MILLION.toString(), env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"])
        val sizing = WindowUsage(cat).of("gpt-6-sol[1m]", ClientWindow.Hint())
        val held = checkNotNull(sizing.contextWindow)
        val compact = env.getValue("CLAUDE_CODE_AUTO_COMPACT_WINDOW").toLong()
        val real = minOf(held, compact) / sizing.factor
        assertEquals(872_000.0, real, 1e-6, "the client's ceiling, in the backend's real tokens, is its window")
    }

    @Test
    fun `a client-auth head keeps the ids the client owns`() {
        val native = catalog(
            ModelEntry("claude-opus-4-6", "Opus", contextWindow = 1_000_000L),
            ModelEntry("gpt-6-sol", "Sol", contextWindow = 872_000L),
        )
        val env = launch(native, forwardClientAuth = true).env

        assertEquals("claude-opus-4-6", env["ANTHROPIC_MODEL"])
        assertFalse(Files.readString(tmp.resolve(".claude-codex/settings.json")).contains("gpt-6-sol[1m]"))
    }
}
