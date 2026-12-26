// NEW: v0.4.0 FEATURES.md §5 — the daemon's in-flight count as `splice upgrade` reads it — the sum
// of every head's and every gateway provider route's gate.inflight on /api/heads, with the mgmt key. Split from
// UpgradeDaemon.kt (concentration, 2026-09-13). V4-216: `splice restart` reads it too, for the compact slots alone.
package splice.lifecycle.upgrade

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.http.HttpClients
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration

// why: how often a waiter re-reads the count — `splice upgrade` for every turn, `splice restart` for
// compactions (V4-216). A read is one loopback GET; two seconds keeps the printed wait current
// without polling a busy daemon several times a second.
internal const val INFLIGHT_POLL_MS = 2_000L

private const val PROBE_TIMEOUT_S = 5L
private const val CONNECT_TIMEOUT_MS = 2_000
private const val HTTP_OK = 200

/** What one read of the in-flight count established: a number, a proven absence of any daemon
 *  (nothing to wait for), or nothing at all — a missing key, a timeout, a 401, a body without every
 *  head's gate.inflight. Unknown is never zero: an upgrade that cannot see the turns waits or refuses.
 *  [Count.compactions] are the turns among them that are compactions (V4-213's live rows), which a
 *  restart waits for; a daemon that lists no live rows has none to show. */
internal sealed class InflightRead {
    data class Count(
        val turns: Int,
        val compactions: List<CompactionSlot> = emptyList(),
        val stopWholeHeads: Set<String> = emptySet(),
    ) : InflightRead()
    data object NoDaemon : InflightRead()
    data class Unknown(val reason: String) : InflightRead()
}

/** A compaction in flight on [head], [ageMs] since its slot was taken. */
public data class CompactionSlot(val head: String, val ageMs: Long)

internal fun interface UpgradeInflight {
    operator fun invoke(): InflightRead

    /** Holds new compactions on [heads] (every head when null) for [forMs] (CompactionWait, before its first read):
     *  null once they are held, else why they could not be (a daemon from before the hold, a refused key), which the
     *  wait says and goes on without. A read with no daemon behind it holds nothing. */
    fun hold(forMs: Long, heads: Collection<String>? = null): String? = null
}

internal class JdkUpgradeInflight(
    env: EnvReader,
    private val port: Int,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val keyFile: Path = TopologyStatePaths(env).current().mgmtKeyFile,
) : UpgradeInflight {
    private val json = SpliceJson.ignoreUnknown
    private val client = HttpClients().jdk()

    /** POST /api/daemon/compactions/hold with the mgmt key, the daemon that reads /api/heads for the same restart. */
    override fun hold(forMs: Long, heads: Collection<String>?): String? {
        val key = (MgmtKeyFile().read(keyFile) as? MgmtKeyRead.Present)?.key ?: return "the mgmt key is not readable"
        val query = if (heads.isNullOrEmpty()) "ms=$forMs" else "ms=$forMs&heads=${heads.joinToString(",")}"
        return Cancellables.runCatchingBestEffort {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/daemon/compactions/hold?$query"))
                .timeout(Duration.ofSeconds(PROBE_TIMEOUT_S))
                .header("Authorization", "Bearer $key")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
            val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status == HTTP_OK) null else "the daemon answered HTTP $status"
        }.getOrElse { failure ->
            HandledFailures.record("upgrade_inflight.hold_compactions", failure)
            "the daemon did not answer"
        }
    }

    override fun invoke(): InflightRead {
        absent()?.let { return it }
        val key = (MgmtKeyFile().read(keyFile) as? MgmtKeyRead.Present)?.key
            ?: return InflightRead.Unknown("the mgmt key is not readable")
        return Cancellables.runCatchingBestEffort {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/heads"))
                .timeout(Duration.ofSeconds(PROBE_TIMEOUT_S))
                .header("Authorization", "Bearer $key")
                .GET()
                .build()
            val reply = client.send(request, HttpResponse.BodyHandlers.ofString())
            val status = reply.statusCode()
            if (status != HTTP_OK) InflightRead.Unknown("/api/heads answered HTTP $status") else counted(reply.body())
        }.getOrElse { failure ->
            HandledFailures.record("upgrade_inflight.read_heads", failure)
            InflightRead.Unknown("/api/heads did not answer")
        }
    }

    /** POSITIVE absence evidence only: a refused connect on the control port proves nothing listens.
     *  A timeout or any other transport failure is Unknown, and a listener that answers /api/heads
     *  badly (stale daemon, foreign process, 401) is Unknown further down — never "no daemon". */
    private fun absent(): InflightRead? = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs) }
        null
    } catch (failure: ConnectException) {
        HandledFailures.record("upgrade_inflight.connect_refused", failure)
        InflightRead.NoDaemon
    } catch (e: IOException) {
        InflightRead.Unknown("the control port did not answer (${SafeFailureText.render(e)})")
    }

    /** Every head, and every route the gateway serves for a provider (`providers`, which a daemon from before the
     *  gateway does not list), must report gate.inflight; one that does not makes the whole read Unknown. */
    private fun counted(body: String): InflightRead {
        val listing = json.parseToJsonElement(body).jsonObject
        val heads = (listing.getValue("heads").jsonArray + (listing["providers"] as? JsonArray).orEmpty())
            .map { it.jsonObject }
        val counts = heads.map { head ->
            JsonScalars.str(head["gate"] as? JsonObject, "inflight")?.toIntOrNull()
        }
        val missing = heads.filterIndexed { i, _ -> counts[i] == null }
            .map { JsonScalars.str(it, "key") ?: "?" }
        val stopWhole = heads.filter { JsonScalars.str(it, "hands_over") == "false" }
            .mapNotNull { JsonScalars.str(it, "key") }
            .toSet()
        return if (missing.isEmpty()) {
            InflightRead.Count(counts.sumOf { it ?: 0 }, heads.flatMap(::compactions), stopWhole)
        } else {
            InflightRead.Unknown("no in-flight count for head(s) $missing")
        }
    }

    private fun compactions(head: JsonObject): List<CompactionSlot> {
        val live = (head["gate"] as? JsonObject)?.get("live") as? JsonArray ?: return emptyList()
        return live.mapNotNull { it as? JsonObject }
            .filter { JsonScalars.str(it, "compact") == "true" }
            .map { CompactionSlot(JsonScalars.str(head, "key") ?: "?", JsonScalars.long(it, "age_ms") ?: 0) }
    }
}
