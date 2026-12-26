// One control-plane call as a CLI verb makes it: which key it presents, and how the answer becomes an exit code. Every
// verb that manages the daemon (`splice peer`, `server`, `mod`) asks through this, so a refusal reads the same in each.
package splice.daemonclient.command

import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.LocalDaemon
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.PostReading

// why: a daemon under load answers a management call within seconds; 20 s tells a slow answer from a dead daemon.
private const val CONTROL_CALL_TIMEOUT_MS: Int = 20_000

/** What a call came to: the daemon's 2xx body, or the exit code with the reason already printed. */
public sealed class ControlAnswer {
    public data class Ok(public val body: JsonObject) : ControlAnswer()

    public data class Exit(public val code: Int, public val body: JsonObject? = null) : ControlAnswer()
}

/** One call on the control plane; [body] goes up as JSON when there is one, and the answer is waited for [waitMs]. */
public data class ControlRequest(
    public val method: String,
    public val path: String,
    public val body: JsonObject? = null,
    public val waitMs: Int = CONTROL_CALL_TIMEOUT_MS,
)

/** Calls the local daemon for the verb [verb], whose name every refusal on [err] carries. */
public open class ControlCall(env: EnvReader, private val err: TerminalOutput, private val verb: String) {
    private val json = SpliceJson.ignoreUnknown
    private val daemon = LocalDaemon(env, err)

    /** Whether this shell can read the management key at all. */
    protected fun managed(): Boolean = daemon.key() != null

    /** The management key, or null with the reason printed. */
    public fun managementKey(): String? = when (val read = daemon.mgmtKey()) {
        is MgmtKeyRead.Present -> read.key
        MgmtKeyRead.Absent -> fail("no management key yet; the daemon mints it on first launch")
        is MgmtKeyRead.Unreadable -> fail("the management key is unreadable: ${read.reason}")
    }

    /** Makes [asked] with [bearer]. A connection cut after a body went up may have acted, and says so. */
    public fun call(asked: ControlRequest, bearer: String): ControlAnswer {
        val url = daemon.url(asked.path)
        val body = asked.body ?: return answer(ControlPlaneClient.send(url, asked.method, bearer, asked.waitMs))
        return when (
            val read = ControlPlaneClient.withBody(url, asked.method, bearer, body.toString(), asked.waitMs)
        ) {
            is PostReading.Answered -> answer(read.reply)
            PostReading.NotConnected -> answer(null)
            PostReading.CutAfterSending -> {
                fail("the daemon stopped answering after the request went up, so it may have run")
                ControlAnswer.Exit(VerbExit.UNREACHABLE)
            }
        }
    }

    private fun answer(reply: ControlReply?): ControlAnswer {
        if (reply == null) {
            fail("the daemon is not answering on :${daemon.controlPort()}. Is it running? (splice status)")
            return ControlAnswer.Exit(VerbExit.UNREACHABLE)
        }
        val body = JsonScalars.objectOrNull(json, reply.body)
        if (reply.status in ControlPlaneClient.OK_RANGE) return ControlAnswer.Ok(body ?: JsonObject(emptyMap()))
        val reason = JsonScalars.str(body, "error") ?: "the daemon answered ${reply.status}"
        fail("$reason (${reply.status})")
        return ControlAnswer.Exit(VerbExit.refused(reply.status), body)
    }

    /** Prints why the verb stops, and answers null for the value it could not give. */
    protected fun fail(message: String): String? {
        err.line("splice $verb: $message")
        return null
    }
}
