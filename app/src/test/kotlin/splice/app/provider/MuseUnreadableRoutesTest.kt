// Goal: when the file holding the routes Muse conversations moved to cannot be reached, the daemon's log says so and
// the head still answers. This starts a real claude-muse head over a routes file behind a folder it may not enter, and
// sends it a turn over HTTP.
package splice.app.provider

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.TokenUrlRefreshCall
import splice.app.provider.muse.MuseResponsesArm
import splice.core.auth.RefreshAttempt
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.provider.muse.MuseKeyMintCall
import splice.provider.muse.MuseMintAttempt
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.upstream.Provider
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private const val MODEL = "muse-wonder-full-1.0"
private const val ROUTES_FILE = "muse-gateway-routes.json"

class MuseUnreadableRoutesTest {

    @Test
    fun `a routes file behind a closed folder is named in the log and the head still answers`(
        @TempDir root: Path,
    ) = runBlocking {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val closed = Files.createDirectories(root.resolve("closed"))
        val saved = Files.writeString(closed.resolve(ROUTES_FILE), """{"muse:sess-moved":"route-it-moved-to"}""")
        val stateDir = Files.createDirectories(paths.headsDir.resolve("claude-muse"))
        Files.createSymbolicLink(stateDir.resolve(ROUTES_FILE), saved)
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"))
        val logged = CopyOnWriteArrayList<String>()
        try {
            val answer = askThrough(root, paths, LogSink { logged += it })

            assertTrue(META_ANSWER in answer, "the head answers without its saved routes: $answer")
            assertTrue(
                logged.any { "could not read the gateway route moves" in it && "AccessDenied" in it },
                "the log names the file it could not read: $logged",
            )
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private suspend fun askThrough(root: Path, paths: StatePaths, log: LogSink): String {
        val gateway = MetaGatewayUpstream()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = HttpClient(CIO)
        val head = HeadServer(provider(root, paths, gateway, scope, log), listenPort = 0, deps = headDeps(root))
        try {
            head.start()
            awaitListening(head.port)
            return client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                header("x-claude-code-session-id", "sess-moved")
                setBody(
                    """{"model":"claude-muse--$MODEL","stream":true,"max_tokens":64,
                        "messages":[{"role":"user","content":"hello"}]}""",
                )
            }.bodyAsText()
        } finally {
            head.stop()
            client.close()
            gateway.stop()
            scope.cancel()
        }
    }

    private fun provider(
        root: Path,
        paths: StatePaths,
        gateway: MetaGatewayUpstream,
        scope: CoroutineScope,
        log: LogSink,
    ): Provider {
        val authFile = root.resolve("muse-auth.json")
        Files.writeString(authFile, """{"access_token":"account-primary","api_key":"key-primary"}""")
        val topology = TopologyLoader.parse(
            """
            [providers.muse]
            dialect = "openai-responses"
            base_url = "${gateway.baseUrl}"
            auth = { kind = "muse-oauth", file = "$authFile" }

            [[providers.muse.models]]
            id = "$MODEL"
            context_window = 1000000

            [heads.claude-muse]
            provider = "muse"
            port = 31393
            discovery_prefix = "claude-muse--"
            pinned_model = "$MODEL"
            """.trimIndent(),
        )
        val head = topology.heads.getValue("claude-muse")
        val muse = topology.providers.getValue("muse")
        val noMint = MuseKeyMintCall { _, _ -> MuseMintAttempt.Denied("no mint in this test") }
        return ProviderAssembly(
            paths,
            scope,
            log = log,
            refreshCall = TokenUrlRefreshCall { _, _ -> RefreshAttempt.Denied("synthetic") },
            museArm = MuseResponsesArm(paths, log, scope, noMint),
        ).buildProvider(
            ProviderBuild(
                key = "claude-muse",
                head = head,
                providerCfg = muse,
                catalog = muse.catalogFor(head),
                faultPlan = UpstreamFaultPlan(
                    watchdog = WatchdogBudget(30.seconds, 30.seconds, 60.seconds),
                    loginCommand = "claude-muse login",
                ),
                cfg = ConfigService(paths).getConfig("claude-muse"),
            ),
        ).provider
    }
}
