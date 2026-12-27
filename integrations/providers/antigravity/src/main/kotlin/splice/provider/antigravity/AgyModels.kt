// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 1). Asks `agy acp` what it offers the account
// signed in to it: the open [AgyOpener] shares with Desktop's sessions — `initialize`, then `session/new` in a scratch
// folder ([AgyScratch]) — answers with the models and their levels, then `session/close`. No prompt is sent, so
// nothing is spent from the account. The context window comes from the `usage_update` agy sends after a session
// opens. What agy offers comes back as the catalog splice lists.
package splice.provider.antigravity

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import splice.core.model.ModelCatalog
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import java.io.IOException
import java.nio.file.Path

/** What asking agy came to. */
public sealed class AgyRead {
    /** The models it offers, as a catalog. */
    public data class Offered(val catalog: ModelCatalog, val roster: AgyRoster) : AgyRead()

    /** It is signed in to no account. */
    public data object SignedOut : AgyRead()

    /** There is no agy to ask: it is not installed, or can't be run, and why. */
    public data class Absent(val reason: String) : AgyRead()

    /** It could not be asked, or offered nothing splice can list, and why. */
    public data class Failed(val reason: String) : AgyRead()
}

/** Asks the `agy` started as [command], reading its output on [io] in [scope]; what agy left unsaid goes to [log]. */
public class AgyModels(
    private val log: LogSink,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val command: List<String> = agyCommand,
    home: Path? = null,
) {
    private val keyring = home?.let { AgyKeyring(it, log) }
    private val reader = AgyRosterReader()
    private val requests = AcpRequests()

    /** What agy offers now. */
    public suspend fun read(): AgyRead = withContext(io) {
        val first = readOn()
        if (first is AgyRead.SignedOut && keyring?.retry() == true) readOn() else first
    }

    private suspend fun readOn(): AgyRead {
        val scratch = AgyFolders().make()
        val folder = scratch.path ?: return AgyRead.Failed(scratch.reason)
        try {
            return readIn(folder)
        } finally {
            scratch.remove(log)
        }
    }

    /** Diagnostic text is logged during refresh. Never forward arbitrary stdout, stderr or ACP error text. */
    private suspend fun readIn(scratch: Path): AgyRead {
        val errors = scratch.resolve("agy.err").toFile()
        val agy = try {
            AcpConnection(command, scratch, errors, scope, io)
        } catch (notStarted: IOException) {
            val reason = AgyStartFailure.reason(scratch, notStarted)
            return AgyRead.Absent("agy could not be started ($reason)")
        }
        return agy.use { ask(it, scratch.toString()) }
    }

    private suspend fun ask(agy: AcpConnection, folder: String): AgyRead {
        val opens = AgyOpener(agy, folder, AGY_ANSWER_MS)
        val hello = opens.hello()
        if (hello !is AcpAnswer.Result) return refusal(hello)
        val (session, answered) = opens.opened(null)
        if (answered !is AcpAnswer.Result) return refusal(answered)
        val window = withTimeoutOrNull(AGY_SHORT_MS) { windowOf(agy, session) }
            ?: AGY_WINDOW.also { log("[antigravity] agy reported no context window; every model gets $it tokens\n") }
        if (session != null) {
            answer(agy, "session/close", requests.sessionOf(session), AGY_SHORT_MS)
        }
        val roster = reader.of(answered.result, window)
        return roster.catalog()?.let { AgyRead.Offered(it, roster) }
            ?: AgyRead.Failed("agy offers no listable model (${roster.models.size} listed; Claude ids are left out)")
    }

    /** What agy answered [method] within [ms], or a refusal saying it gave no answer in time. */
    private suspend fun answer(agy: AcpConnection, method: String, params: JsonObject, ms: Long): AcpAnswer =
        withTimeoutOrNull(ms) { agy.request(method, params) } ?: AcpAnswer.Refused(0, "no answer to $method in time")

    /** The window the first `usage_update` of [session] gives, or null when agy's output ends first. */
    private suspend fun windowOf(agy: AcpConnection, session: String?): Long? {
        for (message in agy.incoming) {
            val params = message["params"] as? JsonObject
            val update = params?.get("update") as? JsonObject
            val ofSession = JsonScalars.str(params, "sessionId") == session
            if (ofSession && JsonScalars.str(update, "sessionUpdate") == "usage_update") {
                return JsonScalars.long(update, "size")
            }
        }
        return null
    }

    /** What agy's answer, which gave no session, reads as here; a signed-out account is its own outcome. */
    private fun refusal(answer: AcpAnswer): AgyRead = when (answer) {
        is AcpAnswer.Refused -> when (answer.code) {
            AUTH_REQUIRED -> AgyRead.SignedOut
            else -> AgyRead.Failed("agy refused discovery (ACP code ${answer.code})")
        }
        AcpAnswer.Ended -> AgyRead.Failed("agy ended before it answered")
        is AcpAnswer.Result -> AgyRead.Failed("agy answered out of turn")
    }
}

/** Resolve the bare command in the environment of the process running it. */
public val agyCommand: List<String> = listOf("agy", "acp")

/** ACP's error code for "authentication required". */
internal const val AUTH_REQUIRED: Int = -32000

/** How long agy has to answer `initialize` and `session/new`: `session/new` asks Google for the account's models. */
private const val AGY_ANSWER_MS = 60_000L

/** How long the window waits for its `usage_update`, and `session/close` for its answer. */
private const val AGY_SHORT_MS = 5_000L

/** The window agy 1.5.14 reports for every model (`usage_update.size`), taken when it sends none. */
internal const val AGY_WINDOW: Long = 1_048_576L
