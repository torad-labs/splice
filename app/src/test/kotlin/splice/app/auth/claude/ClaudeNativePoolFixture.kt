// synthetic native-login assembly shared by selector, quota and captured-owner controls.
package splice.app.auth.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import splice.accounts.claude.ClaudeAccountIdentity
import splice.app.ControlPlane
import splice.app.DaemonEnvironment
import splice.app.TokenUrlRefreshCall
import splice.app.control.ControlServer
import splice.app.control.ManagedHead
import splice.app.control.SilentHeadProbes
import splice.app.control.providerBooks
import splice.app.daemon.BootedModelSources
import splice.app.daemon.BootedTopology
import splice.app.daemon.LaunchTopology
import splice.app.head.HeadServerFactory
import splice.app.head.HeadServing
import splice.app.head.LaunchSpecFactory
import splice.app.head.ManagedHeadFactory
import splice.app.head.books.QuotaPollSeams
import splice.app.head.books.StartQuotaPoller
import splice.app.provider.ProviderBuild
import splice.app.provider.UpstreamFaultPlan
import splice.auth.claude.ClaudeAccountFolders
import splice.auth.claude.ClaudeAccountLanding
import splice.auth.claude.ClaudeCredentialProfiles
import splice.auth.claude.ClaudeLoginLocations
import splice.core.auth.CredentialKey
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.turn.WatchdogBudget
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.EnvReader
import splice.core.util.WallClock
import splice.head.usage.CredentialQuotaFiles
import splice.head.usage.QuotaTracker
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.topology.TopologyLoader
import splice.usage.quota.ClientUserAgent
import splice.usage.quota.QuotaCadence
import splice.usage.quota.QuotaPoller
import splice.usage.quota.QuotaProbes
import splice.usage.quota.QuotaSnapshotSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val MESSAGE_START =
    """{"type":"message_start","message":{"id":"msg_synthetic","type":"message","role":"assistant",""" +
        """"model":"synthetic-model","content":[],"stop_reason":null,""" +
        """"usage":{"input_tokens":1,"output_tokens":0}}}"""
private const val MESSAGE_DELTA =
    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}"""

internal class ClaudeNativePoolFixture(private val home: Path) {
    val paths = StatePaths(
        baseOverride = home.resolve(".splice/state"),
        envReader = EnvReader { name -> home.toString().takeIf { name == "HOME" } },
    )

    fun seed(place: String, expiresAt: Long = NATIVE_ACCESS_EXPIRY, quota: QuotaSnapshot? = null) {
        val directory = home.resolve(".claude")
        Files.createDirectories(directory)
        val token = "synthetic-$place"
        Files.writeString(
            directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"must-not-be-used","expiresAt":$expiresAt}}""",
        )
        Files.writeString(directory.resolve(".claude.json"), """{"oauthAccount":{"accountUuid":"copied-stale"}}""")
        val key = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")))
        ClaudeCredentialProfiles(paths.stateDir, {}).observed(key, ClaudeAccountIdentity("account-$place", null))
        CredentialQuotaFiles(paths.quotaFile(NATIVE_HEAD), {}).observed(
            key,
            quota ?: QuotaSnapshot(
                plan = "synthetic",
                fiveHour = QuotaWindow(10.0, 4_102_000_000L, 18_000L),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** A second login, labelled "added", landed in the command's account folders the way a finished sign-in lands. */
    fun addLogin() {
        val folders = ClaudeAccountFolders(paths.stateDir, now = WallClock { 1000 })
        val pending = folders.pending(NATIVE_HEAD, "added")
        Files.createDirectories(pending.directory)
        Files.writeString(
            pending.directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"synthetic-added",""" +
                """"refreshToken":"must-not-be-used","expiresAt":4102444800000}}""",
        )
        Files.writeString(pending.directory.resolve(".claude.json"), """{"oauthAccount":{"accountUuid":"stale"}}""")
        val credential = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer synthetic-added")))
        ClaudeCredentialProfiles(paths.stateDir, {}).observed(credential, ClaudeAccountIdentity("added-account", null))
        assertEquals(ClaudeAccountLanding.Added("added"), runBlocking { folders.land(pending) })
        val account = folders.accounts(NATIVE_HEAD).single()
        QuotaTracker(account.directory.resolve("quota.json")).record(
            QuotaSnapshot(fiveHour = QuotaWindow(27.0, 4_102_000_000L, 18_000L), updatedAt = 1000),
        )
    }

    fun delayedClient(entered: CompletableDeferred<Unit>, released: CompletableDeferred<Unit>): HttpClient = HttpClient(
        MockEngine {
            if (it.headers["Authorization"] == "Bearer synthetic-native") {
                entered.complete(Unit)
                released.await()
                respond(
                    """{"type":"error","error":{"type":"rate_limit_error","message":"synthetic old refusal"}}""",
                    HttpStatusCode.TooManyRequests,
                    headersOf(
                        "anthropic-ratelimit-unified-status" to listOf("rejected"),
                        "anthropic-ratelimit-unified-representative-claim" to listOf("seven_day"),
                        "anthropic-ratelimit-unified-reset" to listOf(
                            (System.currentTimeMillis() / 1_000L + 3_600L).toString(),
                        ),
                    ),
                )
            } else {
                assertEquals("Bearer synthetic-replacement", it.headers["Authorization"])
                respond("{}", HttpStatusCode.OK)
            }
        },
    )

    fun replaceNative(): Path {
        val file = home.resolve(".claude/.credentials.json")
        Files.writeString(
            file,
            """{"claudeAiOauth":{"accessToken":"synthetic-replacement","expiresAt":$NATIVE_ACCESS_EXPIRY}}""",
        )
        val key = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer synthetic-replacement")))
        ClaudeCredentialProfiles(paths.stateDir, {}).observed(key, ClaudeAccountIdentity("replacement", null))
        return file
    }

    private fun topologyFile(upstreamUrl: String): Path {
        val file = home.resolve("splice.toml")
        Files.writeString(
            file,
            """
            [providers.native]
            dialect = "anthropic-passthrough"
            base_url = "$upstreamUrl"
            [providers.native.auth]
            kind = "client"
            [heads.claude]
            provider = "native"
            port = 3100
            discovery_prefix = "synthetic--"
            """.trimIndent(),
        )
        return file
    }

    private fun configuration(probes: QuotaProbes?): ConfigService = ConfigService(
        paths,
        headOverrides = mapOf("quotaPoll" to if (probes == null) "off" else "auto"),
    )

    private fun plane(
        file: Path,
        topology: Topology,
        config: ConfigService,
        key: MgmtKey,
    ) = ControlPlane(
        DaemonEnvironment(paths, config, key, {}),
        {},
        BootedTopology(
            path = file,
            launches = LaunchTopology(
                logins = ClaudeLoginLocations(paths, topology.providers.getValue("native").baseUrl).read(topology),
            ),
            models = BootedModelSources(DeclaredHeads { mapOf(NATIVE_HEAD to DeclaredHead("native", null)) }),
        ),
        TokenUrlRefreshCall { _, _ -> error("native credentials must never be refreshed") },
        performanceHeads = setOf(NATIVE_HEAD),
    )

    private fun factory(
        plane: ControlPlane,
        topology: Topology,
        config: ConfigService,
        key: MgmtKey,
        probes: QuotaProbes?,
    ): ManagedHeadFactory = ManagedHeadFactory(
        statePaths = paths,
        providerAssembly = plane.providerAssembly,
        probes = probes,
        serving = HeadServing(
            HeadServerFactory(
                config,
                key,
                {},
                sentCredentials = plane.sentCredentials,
                credentialAccountNames = plane.credentialAccountNames,
                performance = plane.performance,
            ),
            plane.playgroundProviders,
        ),
        launchSpecFactory = LaunchSpecFactory(topology, plane.signInPlanner, key, plane.buildInputs),
        log = {},
        quotaSeams = QuotaPollSeams(
            plane.probeScope,
            {},
            startQuotaPoller = StartQuotaPoller { head, probe, tracker, interval ->
                check(probes != null) { "polling was not enabled in this fixture" }
                QuotaPoller(
                    plane.probeScope,
                    head,
                    probe,
                    QuotaSnapshotSink(tracker::record),
                    {},
                    cadence = QuotaCadence(intervalMs = interval),
                )
                    .also { it.start() }
            },
            clientUserAgent = ClientUserAgent { "synthetic-client" },
        ),

    )

    suspend fun rig(
        probes: QuotaProbes? = null,
        upstreamUrl: String = "https://synthetic.example",
    ): Rig {
        val file = topologyFile(upstreamUrl)
        val topology = TopologyLoader.read(file)
        val config = configuration(probes)
        val key = MgmtKey(paths)
        val plane = plane(file, topology, config, key)
        var started: ManagedHead? = null
        var rig: Rig? = null
        try {
            plane.performance.start()
            val head = managedHead(plane, topology, config, key, probes)
            started = head
            head.head.start()
            val heads = mapOf(NATIVE_HEAD to head)
            val services = splice.app.ControlStart(books = providerBooks(heads))
            val server = requireNotNull(plane.start(0, heads, { 0 }, 1, SilentHeadProbes, services))
            return Rig(plane, head, server, key).also { rig = it }
        } finally {
            // No caller holds a rig that never came up, so what did start is stopped here.
            if (rig == null) {
                started?.head?.stop()
                plane.cancelProbes()
                plane.performance.close()
            }
        }
    }

    private fun managedHead(
        plane: ControlPlane,
        topology: Topology,
        config: ConfigService,
        key: MgmtKey,
        probes: QuotaProbes?,
    ): ManagedHead {
        val model = ModelEntry("synthetic-model", contextWindow = 4_000)
        // A second model, as a session's helpers ask for: no login has a week of its own for it.
        val helper = ModelEntry("small-helper", contextWindow = 4_000)
        val factory = factory(plane, topology, config, key, probes)
        val ctx = ProviderBuild(
            NATIVE_HEAD,
            topology.heads.getValue(NATIVE_HEAD).copy(port = 0),
            topology.providers.getValue("native"),
            ModelCatalog("synthetic--", listOf(model, helper), defaultContextWindow = 4_000),
            config.getConfig(NATIVE_HEAD),
            UpstreamFaultPlan(WatchdogBudget(60.seconds, 60.seconds, 600.seconds), "synthetic login"),
        )
        return factory.assembleHead(ctx, 0)
    }

    fun nativeUpstream(
        sent: MutableList<String?>,
        bodies: MutableList<String>,
        refusedCredential: String? = "Bearer synthetic-native",
        claim: String = "seven_day",
    ) =
        embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post("/v1/messages") {
                    val credential = call.request.headers["Authorization"]
                    sent.add(credential)
                    bodies.add(call.receiveText())
                    if (credential == refusedCredential) {
                        call.response.header("anthropic-ratelimit-unified-status", "rejected")
                        call.response.header("anthropic-ratelimit-unified-representative-claim", claim)
                        call.response.header(
                            "anthropic-ratelimit-unified-reset",
                            (System.currentTimeMillis() / 1_000L + 3_600L).toString(),
                        )
                        call.respondText(
                            """{"type":"error","error":{"type":"rate_limit_error",""" +
                                """"message":"synthetic weekly limit"}}""",
                            ContentType.Application.Json,
                            HttpStatusCode.TooManyRequests,
                        )
                    } else {
                        call.respondText(
                            """
                            event: message_start
                            data: $MESSAGE_START

                            event: content_block_start
                            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                            event: content_block_delta
                            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}

                            event: content_block_stop
                            data: {"type":"content_block_stop","index":0}

                            event: message_delta
                            data: $MESSAGE_DELTA

                            event: message_stop
                            data: {"type":"message_stop"}

                            """.trimIndent() + "\n\n",
                            ContentType.Text.EventStream,
                        )
                    }
                }
            }
        }

    class Rig(
        val plane: ControlPlane,
        val head: ManagedHead,
        val server: ControlServer,
        val key: MgmtKey,
    ) {
        /** The launch proof a session splice launched on this head names (PR #247 review, Oct 29). */
        val proof: String get() = TurnKey(key).get()

        suspend fun close() {
            server.stop()
            head.head.stop()
            plane.cancelProbes()
            plane.performance.close()
        }
    }
}
