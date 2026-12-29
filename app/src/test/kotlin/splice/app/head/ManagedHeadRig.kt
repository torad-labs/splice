// The head factory over a test's own state folder, with the provider builds and saved logins its tests share.
package splice.app.head

import kotlinx.coroutines.CoroutineScope
import splice.app.TokenUrlRefreshCall
import splice.app.head.books.OnPrimaryQuota
import splice.app.head.books.QuotaPollSeams
import splice.app.head.books.StartQuotaPoller
import splice.app.provider.ClaudeAccountWiring
import splice.app.provider.HeadBuildInputs
import splice.app.provider.ProviderAssembly
import splice.app.provider.ProviderBuild
import splice.app.provider.UpstreamFaultPlan
import splice.auth.SignInPlanner
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.gateway.GatewayProviderRoute
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.models.roster.DeclaredHeads
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** The port a build names where its test never starts the head. */
private const val UNSTARTED_PORT = 3099

/** One daemon's head factory and provider assembly over [statePaths]. No quota poller starts unless [startQuotaPoller]
 *  makes one, and a login refresh fails the test, because nothing here may reach a token endpoint. */
internal class ManagedHeadRig(
    statePaths: StatePaths,
    scope: CoroutineScope,
    declared: DeclaredHeads = DeclaredHeads { emptyMap() },
    startQuotaPoller: StartQuotaPoller = StartQuotaPoller { _, _, _, _ -> null },
    onPrimaryQuota: OnPrimaryQuota = OnPrimaryQuota { _ -> },
) {
    private val log = LogSink { }
    private val config = ConfigService(statePaths)
    private val mgmtKey = MgmtKey(statePaths)
    private val signInPlanner = SignInPlanner()
    private val inputs = HeadBuildInputs(config, signInPlanner)

    val assembly = ProviderAssembly(
        statePaths,
        scope,
        log,
        TokenUrlRefreshCall { _, _ -> error("refresh must not run during assembly") },
        claudeAccounts = ClaudeAccountWiring(statePaths, log, declared = declared),
    )

    val factory = ManagedHeadFactory(
        statePaths = statePaths,
        providerAssembly = assembly,
        serving = HeadServing(HeadServerFactory(config, mgmtKey, log)),
        launchSpecFactory = LaunchSpecFactory(
            topology = Topology(),
            signInPlanner = signInPlanner,
            mgmtKey = mgmtKey,
            buildInputs = inputs,
        ),
        log = log,
        quotaSeams = QuotaPollSeams(
            scope,
            log,
            startQuotaPoller = startQuotaPoller,
            onPrimaryQuota = onPrimaryQuota,
        ),
    )

    /** The gateway's own build of the provider that [ctx]'s head serves. */
    fun gatewayFor(ctx: ProviderBuild): ProviderBuild {
        val provider = ctx.head.provider
        val route = GatewayProviderRoute(provider, ctx.providerCfg.copy(models = ctx.catalog.models))
        return inputs.gatewayContext(provider, route, "providers.$provider")
    }
}

/** The provider builds and saved logins the head factory's tests start from. */
internal object ManagedHeadBuilds {
    /** A head on a ChatGPT login: [authFile] holds the primary, and the accounts added to it live beside it. */
    fun codex(
        statePaths: StatePaths,
        key: String,
        command: String = key,
        discoveryPrefix: String = "claude-$key--",
        provider: String = "codex",
        modelId: String = "gpt-5.6-sol",
        authFile: Path = statePaths.stateDir.resolve("auth.json"),
        quotaPoll: String = "off",
        port: Int = UNSTARTED_PORT,
    ): ProviderBuild {
        val model = ModelEntry(id = modelId, contextWindow = 400_000)
        return ProviderBuild(
            key = key,
            head = HeadConfig(
                provider = provider,
                port = port,
                discoveryPrefix = discoveryPrefix,
                pinnedModel = model.id,
                claude = ClaudeWrapperConfig(command = command, configDir = statePaths.stateDir.toString()),
            ),
            providerCfg = ProviderConfig(
                dialect = Dialect.OPENAI_RESPONSES,
                baseUrl = "https://chatgpt.com/backend-api/codex",
                auth = AuthConfig(kind = "chatgpt-oauth", file = authFile.toString()),
            ),
            catalog = ModelCatalog(
                discoveryPrefix = discoveryPrefix,
                models = listOf(model),
                defaultContextWindow = model.contextWindow,
            ),
            faultPlan = UpstreamFaultPlan(
                watchdog = WatchdogBudget(300.seconds, 300.seconds, 900.seconds),
                loginCommand = "$command login",
            ),
            cfg = ConfigService(statePaths, headOverrides = mapOf("quotaPoll" to quotaPoll)).getConfig(),
        )
    }

    /** A head that forwards the client's own Claude login. */
    fun claude(statePaths: StatePaths, key: String, port: Int = UNSTARTED_PORT): ProviderBuild {
        val model = ModelEntry(id = "claude-test-model", contextWindow = 200_000)
        return ProviderBuild(
            key = key,
            head = HeadConfig(
                provider = "anthropic",
                port = port,
                discoveryPrefix = "claude-$key--",
                pinnedModel = model.id,
                claude = ClaudeWrapperConfig(command = key, configDir = statePaths.stateDir.toString()),
            ),
            providerCfg = ProviderConfig(
                dialect = Dialect.ANTHROPIC_PASSTHROUGH,
                baseUrl = "https://api.anthropic.com",
                auth = AuthConfig(kind = "client"),
            ),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-$key--",
                models = listOf(model),
                defaultContextWindow = model.contextWindow,
            ),
            faultPlan = UpstreamFaultPlan(
                watchdog = WatchdogBudget(300.seconds, 300.seconds, 900.seconds),
                loginCommand = "$key login",
            ),
            cfg = ConfigService(statePaths, headOverrides = mapOf("quotaPoll" to "off")).getConfig(),
        )
    }

    /** Saves a Claude login added to [head] under [label], with synthetic tokens that do not expire. */
    fun seedClaudeAccount(statePaths: StatePaths, head: String, label: String) {
        val dir = statePaths.stateDir.resolve("claude-accounts").resolve(head).resolve(label)
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"synthetic-$label","refreshToken":"synthetic-r-$label",""" +
                """"expiresAt":4102444800000}}""",
        )
        Files.writeString(
            dir.resolve(".claude.json"),
            """{"oauthAccount":{"accountUuid":"uuid-$label","emailAddress":"$label@example.invalid"}}""",
        )
    }
}
