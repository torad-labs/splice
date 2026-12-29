// The hooks a Claude Code session posts to the daemon, sent over HTTP as its scripts send them: one that names another
// session's transcript, and two /fast commands that arrive together.
package splice.launch.resume

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudePolicy
import splice.client.resume.TranscriptModelRewrite
import splice.client.resume.originals.TranscriptOriginals
import splice.core.model.DiscoveredModel
import splice.core.model.HeadDiscoveredModels
import splice.core.model.ModelRuntimeMetadata
import splice.core.model.ServiceTier
import splice.core.speed.Speed
import splice.core.speed.SpeedCatalog
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.absentAuth
import splice.launch.launchHeadsOf
import splice.launch.recipe.LaunchSpeeds
import splice.launch.runningHead
import splice.launch.speed.SpeedHookRoute
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val STARTED = "0f6b1c2e-7d3a-4b8e-9c1d-2a5f6e7b8c9d"
private const val ANOTHER = "1a2b3c4d-0000-4000-8000-000000000000"
private const val MODEL = "gpt-5.6-sol"

class SessionHooksHttpTest(@param:TempDir private val home: Path) {
    private val own = home.resolve(".claude-codex")

    private val heads = launchHeadsOf(
        LaunchHead(
            head = runningHead("codex"),
            auth = absentAuth("test"),
            spec = LaunchSpec(
                trees = HeadTrees(own),
                models = LaunchModels(
                    pinnedModel = MODEL,
                    availableModelIds = listOf(MODEL),
                    modelLabels = mapOf(MODEL to MODEL),
                    contextWindow = 1_000,
                    modelOptionsCache = buildJsonObject { },
                ),
                signIn = LaunchSignIn(loginCommand = "", signInLabel = ""),
                gateway = LaunchGateway(
                    statuslineCommand = "",
                    port = 0,
                    bearer = GatewayBearer.Planted("t"),
                    apiTimeoutMs = 1_000,
                ),
                policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
            ),
        ),
    )

    /** Posts every one of [bodies] at once to [hook], each on a thread of its own. */
    private fun posted(bodies: List<String>, hook: suspend (ApplicationCall) -> Unit) = runBlocking {
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { post("/hooks/{head}") { withContext(Dispatchers.IO) { hook(call) } } }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            HttpClient(CIO).use { client ->
                coroutineScope {
                    bodies.map { body ->
                        async { client.post("http://127.0.0.1:$port/hooks/codex") { setBody(body) }.bodyAsText() }
                    }.awaitAll()
                }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `a hook that names another session's transcript neither rewrites it nor records it`() {
        val project = Files.createDirectories(own.resolve("projects/-work-repo"))
        val row = """{"type":"assistant","sessionId":"$ANOTHER","message":{"model":"k3-256k","content":[]}}""" + "\n"
        val transcript = Files.writeString(project.resolve("$ANOTHER.jsonl"), row)
        val rewriter = TranscriptModelRewrite(
            originals = TranscriptOriginals(StatePaths(baseOverride = home.resolve("state"))),
        )
        val route = ResumeHookRoute(heads, log = {}, rewriter = rewriter)
        val bodies = listOf("startup", "resume").map { source ->
            buildJsonObject {
                put("session_id", STARTED)
                put("transcript_path", transcript.toString())
                put("source", source)
                put("cwd", home.toString())
            }.toString()
        }

        posted(bodies, route::resume)

        assertEquals(row, Files.readString(transcript))
        assertFalse(Files.exists(own.resolve("splice-sessions.json")))
    }

    @Test
    fun `two fast commands sent together turn it on and off again`() {
        val sessions = SessionSpeeds()
        sessions.ran(STARTED, MODEL)
        // The first command waits here for a second one that read the speed before it was set.
        val reading = CountDownLatch(2)
        val rosters = object : HeadDiscoveredModels {
            override fun forHead(key: String): List<DiscoveredModel> = metadataForHead(key)

            override fun metadataForHead(key: String): List<DiscoveredModel> {
                reading.countDown()
                reading.await(2, TimeUnit.SECONDS)
                val fast = ServiceTier(id = "priority", name = "Fast", description = "2x speed")
                return listOf(
                    DiscoveredModel(id = MODEL, runtimeMetadata = ModelRuntimeMetadata(serviceTiers = listOf(fast))),
                )
            }
        }
        val speeds = LaunchSpeeds(sessions = sessions, catalog = SpeedCatalog(rosters), chatGpt = { null })
        val route = SpeedHookRoute(heads, speeds, log = {})

        posted(List(2) { """{"session_id":"$STARTED","prompt":"/fast"}""" }, route::speed)

        assertEquals(Speed.STANDARD, sessions.speedOf(STARTED))
    }
}
