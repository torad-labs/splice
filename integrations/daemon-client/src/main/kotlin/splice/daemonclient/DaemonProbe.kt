// NEW: HTTP probes of a running splice daemon (/health, /api/heads, /api/auth), moved from app's
// DaemonLock.kt (LAYOUT-01). The single-flight lock stays in app; the probe is the client both the
// lock loser and the CLI verbs read the daemon through.
package splice.daemonclient

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.FormEncoding
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.daemonclient.health.DaemonAuthReading
import splice.daemonclient.health.DaemonHealthReading
import splice.daemonclient.health.HeadRuntimeReading
import splice.daemonclient.http.DaemonConnection
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException

/**
 * HTTP probes of a running daemon — the lock loser health-checks the winner, and doctor/restart
 * read the same /health and /api surfaces.
 */
public object DaemonProbe {

    internal val json = SpliceJson.ignoreUnknown

    private val runtimes = HeadRuntimeReading()

    /** What listens on [port], as its /health says. Unlike AdminSupport.daemonUp this accepts a STALE
     *  daemon: restart must be able to stop one. */
    public fun healthProbe(port: Int): HealthProbe = readHealth(port, DaemonConnection.LIVENESS_TIMEOUT_MS)

    /** Status needs the health document itself, including the daemon's configuration findings. */
    public fun statusHealth(port: Int): HealthProbe = readHealth(port, DaemonConnection.STATUS_TIMEOUT_MS)

    private fun readHealth(port: Int, readTimeoutMs: Int): HealthProbe {
        var waitingMs = DaemonConnection.LIVENESS_TIMEOUT_MS
        return Cancellables.runCatchingCancellable {
            val connection = DaemonConnection.open("http://127.0.0.1:$port/health", readTimeoutMs)
            try {
                connection.connect()
                waitingMs = readTimeoutMs
                val status = connection.responseCode
                healthAnswer(status, if (status in ControlPlaneClient.OK_RANGE) body(connection) else "")
            } finally {
                connection.disconnect()
            }
        }.getOrElse { failure ->
            when (failure) {
                is ConnectException -> HealthProbe.Down
                is SocketTimeoutException -> HealthProbe.Slow(waitingMs)
                else -> HealthProbe.Odd(SafeFailureText.render(failure))
            }
        }
    }

    /** Classifies an answer already received; the HTTP path alone owns the probe's timing window. */
    internal fun healthAnswer(status: Int, body: String): HealthProbe =
        if (status !in ControlPlaneClient.OK_RANGE) {
            HealthProbe.Odd("it answered HTTP $status")
        } else {
            Cancellables.runCatchingCancellable { HealthProbe.Up(parseHealth(body)) }
                .getOrElse { failure ->
                    HandledFailures.record("daemonClient.probe.parseHealth", failure)
                    HealthProbe.Odd("its answer is not splice's /health")
                }
        }

    /** The /health payload of any splice-shaped listener, or null when none answered: the probe's
     *  other cases, for a caller that only asks whether one did. */
    public fun healthView(port: Int): HealthView? = (healthProbe(port) as? HealthProbe.Up)?.view

    /** A /health body, read the one way the probe and the daemon's own doctor both read it. str()
     *  (JsonNull-filtering) keeps a foreign listener's {"version": null} from reading back as the
     *  literal string "null". */
    public fun parseHealth(body: String): HealthView = DaemonHealthReading.parse(body)

    public fun healthVersion(port: Int): String? = healthView(port)?.version

    public fun headsRuntime(port: Int, bearer: String): Reading<List<HeadRuntime>> =
        Unanswered.readOrRefused {
            request("http://127.0.0.1:$port/api/heads", bearer = bearer) { parseHeadsRuntime(body(it)) }
        }

    /** An /api/heads body's per-head counters: a head without a key or a health object is skipped. */
    public fun parseHeadsRuntime(body: String): List<HeadRuntime> {
        val obj = json.parseToJsonElement(body).jsonObject
        return (obj["heads"] as? JsonArray).orEmpty().mapNotNull { el ->
            val head = el as? JsonObject ?: return@mapNotNull null
            val health = head["health"] as? JsonObject ?: return@mapNotNull null
            runtimes.read(JsonScalars.str(head, "key") ?: return@mapNotNull null, health)
        }
    }

    /** The head ports the RUNNING daemon actually holds, or [Reading.Refused] when /api/heads is unreachable, [Reading.Malformed] when it answered nonsense.
     *
     *  The running daemon — not splice.toml — is authoritative for what is BOUND, and the two
     *  disagree in exactly the case `splice restart` exists to serve: an operator edits the file
     *  (including changing a head's port) and restarts to pick it up. Reading ports from the edited
     *  file would then check the NEW port while the old daemon still holds the OLD one, so the stop
     *  reports success against a port nothing ever bound. It also survives a malformed TOML, which
     *  no file-sourced list can. */
    public fun headPorts(port: Int, bearer: String): Reading<List<Int>> =
        Unanswered.readOrRefused {
            request(
                "http://127.0.0.1:$port/api/heads",
                bearer = bearer,
                readTimeoutMs = DaemonConnection.STATUS_TIMEOUT_MS,
            ) { connection ->
                val obj = json.parseToJsonElement(body(connection)).jsonObject
                val heads = requireNotNull(obj["heads"] as? JsonArray) { "no list of heads" }
                heads.map { requireNotNull(JsonScalars.int(it as? JsonObject, "port")) { "a head with no port" } }
            }
        }

    /** Per-head credential state as the DAEMON sees it (`/api/auth`): [Reading.Refused] when unreachable, [Reading.Malformed] when the body is unreadable.
     *  Doctor compares presence against the shell's to catch the exported-after-boot trap, and reads
     *  a client head's verdict because only the daemon sees upstream's answers. */
    public fun authSeen(port: Int, key: String): Reading<Map<String, HeadAuthSeen>> =
        Unanswered.readOrRefused {
            request("http://127.0.0.1:$port/api/auth", bearer = key) { parseAuthSeen(body(it)) }
        }

    /** An /api/auth body's per-head credential state. */
    public fun parseAuthSeen(body: String): Map<String, HeadAuthSeen> =
        json.parseToJsonElement(body).jsonObject.mapValues { (_, v) -> DaemonAuthReading.read(v.jsonObject) }

    internal fun <T> request(
        url: String,
        readTimeoutMs: Int = DaemonConnection.LIVENESS_TIMEOUT_MS,
        bearer: String? = null,
        read: ControlPlaneClient.Answer<T>,
    ): T? {
        val connection = DaemonConnection.open(url, readTimeoutMs, bearer = bearer)
        return try {
            if (connection.responseCode in ControlPlaneClient.OK_RANGE) read(connection) else null
        } finally {
            connection.disconnect()
        }
    }

    internal fun body(connection: HttpURLConnection): String =
        connection.inputStream.bufferedReader().use { it.readText() }
}

/** One head's effective trace switch from the daemon's guarded config route. This is the same
 *  request shape doctor uses for a stopped-versus-booted comparison, not a fresh topology read. */
public class TraceConfigProbe {
    /** Null means no trustworthy answer, never trace off. */
    public fun read(port: Int, bearer: String, head: String): HeadTrace? =
        Cancellables.runCatchingCancellable {
            val key = FormEncoding.percentEncode(head)
            DaemonProbe.request("http://127.0.0.1:$port/api/config?head=$key", bearer = bearer) {
                parse(DaemonProbe.body(it))
            }
        }.getOrElse { failure ->
            HandledFailures.record("daemonClient.traceConfigProbe.read", failure)
            null
        }

    /** Parse only the typed effective switch; a missing or non-Boolean trace is not "off". */
    public fun parse(body: String): HeadTrace? {
        val effective = DaemonProbe.json.parseToJsonElement(body).jsonObject["effective"] as? JsonObject ?: return null
        val enabled = (effective["trace"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.booleanOrNull ?: return null
        return HeadTrace(enabled)
    }
}
