// NEW: a project's tools across a restart. A daemon that hands over stops its mods first and then finishes the answers
// it was giving, for minutes at times, so the model still calls a project's tools there. Those calls go to the next
// daemon, which waits for the project's mods to load, runs the call and sends the answer back.
package splice.modeshost

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.MonoClock
import splice.core.util.SafeFailureText
import splice.harness.agent.AgentToolAnswer
import splice.http.HttpClients
import splice.mods.handover.MOD_HANDOVER_PATH
import splice.mods.run.ModSuccessor
import splice.upstream.LifecycleScope
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter

/** Where the next daemon takes a [ProjectToolCall], with the management key. */
public const val PROJECT_CALL_PATH: String = "$MOD_HANDOVER_PATH/call"

// why: the next daemon boots in seconds, then may wait RELOAD_MS for the mods and 12 s for the tool itself.
private const val RELAY_MS = 60_000L

// why: a connection can reach the inherited socket before the server opens. The same call asked again joins the one
// already running, so a short attempt costs nothing.
private const val RELAY_ATTEMPT_MS = 5_000L
private const val RELAY_RETRY_MS = 100L // why: do not spin on a refused local connection

/** One call of a project's tool: what the model asked, and the session it asked in, which the daemon that offered the
 *  tool has verified to work in [folder]. [id] tells the call from any other, however often it is sent. */
@Serializable
public data class ProjectToolCall(
    val id: String,
    val folder: String,
    val tool: String,
    val input: JsonObject,
    val session: String,
    val sessionFolder: String?,
    val head: String,
    val model: String,
    val caller: String,
)

/** What the call came to: the text the model reads, an error result when [error]. */
@Serializable
public data class ProjectToolReply(val text: String, val error: Boolean)

/** The calls a retired daemon sends to [next], the one it handed over to. */
internal class ProjectToolRelay(
    private val next: ModSuccessor,
    private val log: LogSink,
    private val waiter: Waiter = ProcessWaiter(),
) {
    private var lastFailure: String? = null

    /** The next daemon's answer to [call], asked for until it has one. */
    suspend fun answer(call: ProjectToolCall): AgentToolAnswer {
        val answer = HttpClients().javaEngine(followRedirects = false).use { client ->
            withTimeoutOrNull(RELAY_MS) { asked(client, call) }
        }
        if (answer != null) return answer
        log("[mods] the next daemon did not answer ${call.tool}: ${lastFailure ?: "no answer in time"}\n")
        return AgentToolAnswer("splice restarted, and ${call.tool} did not answer within ${RELAY_MS / 1000} s.", true)
    }

    private suspend fun asked(client: HttpClient, call: ProjectToolCall): AgentToolAnswer {
        while (true) {
            withTimeoutOrNull(RELAY_ATTEMPT_MS) { post(client, call) }?.let { return it }
            waiter.wait(RELAY_RETRY_MS)
        }
    }

    /** Null while the next daemon cannot take the call yet. */
    private suspend fun post(client: HttpClient, call: ProjectToolCall): AgentToolAnswer? =
        Cancellables.runCatchingCancellable {
            val response = client.post("http://127.0.0.1:${next.port}$PROJECT_CALL_PATH") {
                bearerAuth(next.key.get())
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(call))
            }
            when (response.status) {
                HttpStatusCode.OK -> Json.decodeFromString<ProjectToolReply>(response.bodyAsText())
                    .let { AgentToolAnswer(it.text, it.error) }
                HttpStatusCode.ServiceUnavailable -> null
                else -> AgentToolAnswer(
                    "splice restarted, and the new version refused ${call.tool} (HTTP ${response.status.value}).",
                    true,
                )
            }
        }.onFailure { lastFailure = SafeFailureText.render(it) }.getOrNull()
}

/** The calls this daemon answers for the one before it. Each runs once, however often it is asked for. */
public class ProjectToolCalls internal constructor(private val tools: ProjectTools, private val modes: DaemonModes) {
    private val scope = LifecycleScope(ProcessDispatchers().io())
    private val clock = ElapsedClock(MonoClock::nowMs)
    private val taken = LinkedHashMap<String, Taken>()

    /** The answer to [call], or null while this daemon's mods do not run: not yet, or no longer. */
    public suspend fun answer(call: ProjectToolCall): ProjectToolReply? {
        if (!tools.serving) return null
        val answer = running(call).await()
        return ProjectToolReply(answer.text, answer.error)
    }

    @Synchronized
    private fun running(call: ProjectToolCall): Deferred<AgentToolAnswer> = taken.getOrPut(call.id) {
        val now = clock()
        taken.values.removeIf { it.answer.isCompleted && now - it.atMs > RELAY_MS }
        // The scope is this daemon's, not the request's: a sender that asks again joins the same work.
        Taken(now, scope.async { tools.answer(call, modes) })
    }.answer

    /** One call and when it was first asked for: its sender asks again for [RELAY_MS] at most. */
    private data class Taken(val atMs: Long, val answer: Deferred<AgentToolAnswer>)
}
