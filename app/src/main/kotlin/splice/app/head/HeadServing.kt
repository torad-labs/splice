package splice.app.head

import splice.app.HeadSentCredentials
import splice.app.head.books.ProviderBooks
import splice.app.head.route.RouteScope
import splice.app.provider.ProviderBuild
import splice.auth.Wired
import splice.core.auth.ClientAuthProvider
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.topology.Dialect
import splice.core.topology.ProjectConfig
import splice.core.topology.ProviderConfig
import splice.diagnostics.probe.PlaygroundProviders
import splice.dialect.responses.ResponsesStandingPrompt
import splice.head.HeadDeps
import splice.head.HeadModels
import splice.head.OtherHeads
import splice.head.ProviderRuntime
import splice.storage.compaction.SessionProject
import splice.upstream.credentials.ApiKeyAuthProvider
import java.nio.file.Path

/** A route's credential and the books it spends from. Forwarding is a property of the wired
 *  credential, never of the declared auth string; the listener, launch and gateway must agree. */
internal class PreparedProvider(val wired: Wired, val books: ProviderBooks) {
    val forwardClientAuth: Boolean = wired.auth is ClientAuthProvider

    /** Each launch observes changes to the key, rather than remembering presence from assembly. */
    fun keyPresence(): splice.launch.KeyPresenceProbe = splice.launch.KeyPresenceProbe {
        (wired.auth as? ApiKeyAuthProvider)?.hasKeyNow() != false
    }
}

/** The head server factory and the Playground registry a head is bound into once it is built. */
internal class HeadServing(
    private val headServerFactory: HeadServerFactory,
    /** V4-444: where each assembled head's provider is registered for the Playground's one call. */
    private val playgroundProviders: PlaygroundProviders = PlaygroundProviders(),
) {
    /** Assembly binds independent replies to this head before the head is exposed to the control plane. */
    fun observedHead(ctx: ProviderBuild, prepared: PreparedProvider) = with(prepared) {
        val stores = books.stores
        headServerFactory.headServerFor(ctx, wired.provider, stores, forwardClientAuth, books.recordings)
            .also {
                playgroundProviders.bind(ctx.key, wired, stores.accounts.pool, it.providerReplies, it.compareSends)
            }
    }

    /** Gateway routes own the live console registries; only listeners bind into the Playground. */
    fun runtimeFor(ctx: ProviderBuild, prepared: PreparedProvider, scope: RouteScope): ProviderRuntime =
        with(prepared) {
            headServerFactory.runtimeFor(ctx, wired.provider, books.stores, books.recordings, scope)
        }
}

/** The requests each head hands to other heads, by the head's key. */
internal fun interface HeadOthers {
    fun forHead(key: String): OtherHeads
}

/** The published catalog's model list each legacy head serves on `GET /v1/models`. */
internal fun interface HeadModelLists {
    fun forHead(provider: String, catalog: ModelCatalog): HeadModels
}

/** One head's view of the daemon's credential resolver: it names through that resolver and reports each sent digest
 *  under its own head key, which the daemon-wide resolver cannot know. */
internal class HeadCredentialNames(
    private val head: String,
    private val names: HeadDeps.CredentialAccountNames,
    private val heard: HeadSentCredentials,
) : HeadDeps.CredentialAccountNames {
    override fun forCredential(key: String): String? = names.forCredential(key)

    override fun sent(key: String, session: String?) = heard.sent(head, session, key)
}

/** A provider's default standing prompt, replaced by a head's own text or file. */
internal class ShippedStandingPrompts(private val responses: ResponsesStandingPrompt = ResponsesStandingPrompt()) {
    fun forProvider(provider: ProviderConfig): String? =
        if (provider.dialect == Dialect.OPENAI_RESPONSES) responses.text() else null
}

/** What a head's system-prompt layers resolve from, one bundle because the three are read together
 *  and only for the layers. V4-160 took them out of [HeadServerFactory]'s constructor, which reached
 *  seven subsystems (constructor-width allows six); the defaults are the ones it had. */
internal data class HeadPromptInputs(
    /** The topology's directory: a relative `system_prompt_file` under [splice.core.topology.HeadConfig]
     *  resolves against it, the same rule `[compaction] file =` follows (V4-36). */
    val configDir: Path = UserHome.dir().resolve(".config/splice"),
    /** V4-124: the topology's `[projects."ROOT"]` tables. Every head gets its own layers from them. */
    val projects: Map<String, ProjectConfig> = emptyMap(),
    /** One session-to-cwd resolver for every head's prompt layers. It is consulted only when a
     *  project is configured, and it keeps its own cache. Daemon passes the one built over every
     *  head's projects tree (V4-130); the default reads the vanilla tree only. */
    val sessionProject: SessionProject = SessionProject(),
    /** The `[daemon]` strip layer applied in front of every route's own strip and standing prompt. */
    val daemonStrip: splice.core.prompt.HeadSystemPrompt? = null,
)
