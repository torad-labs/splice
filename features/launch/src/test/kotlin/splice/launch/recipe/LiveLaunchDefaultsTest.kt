package splice.launch.recipe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.core.client.DOOR_HOOK_KEY
import splice.core.model.CatalogWindows
import splice.core.model.ClientModelPolicy
import splice.core.model.FirstModelDefaults
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.speed.SpeedCatalog
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchOutcome
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.absentAuth
import splice.launch.launchHeadsOf
import splice.launch.runningHead
import splice.launch.speed.SpeedHookRoute
import splice.storage.speed.SessionSpeeds
import java.nio.file.Path

class LiveLaunchDefaultsTest(@param:TempDir private val root: Path) {
    private var current = published("retired-model")
    private val head = head(current.copy(windows = CatalogWindows(liveWindows = { current })))
    private val launch = HeadlessLaunch(LaunchService(ClaudeConfigMaterializer(root)))

    @Test
    fun `a headless launch follows the live pin and refuses after the last published model disappears`() {
        current = published("next-model")
        val ready = assertInstanceOf(LaunchOutcome.Ready::class.java, launch.of(head, root))
        assertEquals("next-model", ready.recipe.env["ANTHROPIC_MODEL"]?.removePrefix(PREFIX))

        current = published("")
        val refused = assertInstanceOf(LaunchOutcome.Refused::class.java, launch.of(head, root))
        assertTrue("no live published model" in refused.reason, refused.reason)
    }

    @Test
    fun `a literal pin and a client-owned default still launch without discovery`() {
        val literal = head(fixed("literal-model"))
        val ready = assertInstanceOf(LaunchOutcome.Ready::class.java, launch.of(literal, root))
        assertEquals("literal-model", ready.recipe.env["ANTHROPIC_MODEL"]?.removePrefix(PREFIX))

        val native = head(fixed("", ClientModelPolicy(open = true)))
        val nativeLaunch = assertInstanceOf(LaunchOutcome.Ready::class.java, launch.of(native, root))
        assertEquals(null, nativeLaunch.recipe.env["ANTHROPIC_MODEL"])
    }

    @Test
    fun `door ultrafast without a first turn checks the current legacy head when no door target exists`() {
        val speeds = LaunchSpeeds(
            SessionSpeeds(),
            SpeedCatalog { emptyList() },
            chatGpt = { current.pinnedModel.takeIf(String::isNotBlank) },
        )
        val hook = SpeedHookRoute(launchHeadsOf(head), speeds, log = {})
        current = published("next-model")
        val reply = hook.decide(DOOR_HOOK_KEY, """{"session_id":"fresh-session","prompt":"/ultrafast on"}""")
        val reason = reply.getValue("reason").jsonPrimitive.content
        assertTrue("next-model does not offer" in reason, reason)
    }

    private fun head(catalog: ModelCatalog): LaunchHead {
        val clientOwnsModel = catalog.client.open
        return LaunchHead(
            runningHead("codex"),
            absentAuth(if (clientOwnsModel) "client" else "chatgpt-oauth"),
            LaunchSpec(
                trees = HeadTrees(root.resolve(".claude-codex")),
                models = LaunchModels(
                    pinnedModel = catalog.pinnedModel,
                    availableModelIds = catalog.models.map(ModelEntry::id),
                    modelLabels = catalog.models.associate { it.id to it.label },
                    contextWindow = catalog.clientLaunchWindow,
                    modelOptionsCache = JsonArray(emptyList()),
                    discoveryPrefix = PREFIX,
                ),
                signIn = LaunchSignIn("splice login codex", "Codex", headKey = "codex"),
                gateway = LaunchGateway(
                    statuslineCommand = "true",
                    port = 3101,
                    bearer = GatewayBearer.Planted("fixture-token"),
                    apiTimeoutMs = 120_000,
                    forwardClientAuth = clientOwnsModel,
                ),
                policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
            ),
            catalog,
        )
    }

    private fun published(pin: String): ModelCatalog = fixed(
        pin,
        ClientModelPolicy(firstModel = FirstModelDefaults(pin = true, tiers = emptySet())),
    )

    private fun fixed(pin: String, policy: ClientModelPolicy = ClientModelPolicy()) = ModelCatalog(
        discoveryPrefix = PREFIX,
        models = listOfNotNull(pin.takeIf(String::isNotEmpty)?.let { ModelEntry(it, it, contextWindow = 131_072) }),
        defaultContextWindow = 131_072,
        pinnedModel = pin,
        client = policy,
    )
}

private const val PREFIX = "claude-codex--"
