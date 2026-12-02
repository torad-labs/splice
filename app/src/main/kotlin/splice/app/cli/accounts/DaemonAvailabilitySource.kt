// Control-plane client for the live provider availability the gateway reports.
package splice.app.cli.accounts

import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityReport
import splice.app.cli.AdminSupport
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.MgmtKeyRead

/** Best-effort live availability read; returns null when the daemon is unreachable or gives no valid payload. */
internal interface AvailabilitySource {
    fun read(): AvailabilityReport?
}

/** No-op availability source for offline paths and tests that do not exercise live daemon queries. */
internal object NoAvailability : AvailabilitySource {
    override fun read(): AvailabilityReport? = null
}

/** Minimal HTTP GET seam so fallback behavior can be verified without binding a live daemon. */
internal interface AvailabilityTransport {
    fun get(path: String): ControlReply?
}

/** Loopback control-plane GET transport authenticated with the local management key. */
internal class ControlPlaneAvailabilityTransport(private val env: EnvReader) : AvailabilityTransport {
    override fun get(path: String): ControlReply? {
        val key = (AdminSupport.readMgmtKey(env) as? MgmtKeyRead.Present)?.key ?: return null
        val url = "http://127.0.0.1:${AdminSupport.controlPort(env)}$path"
        return ControlPlaneClient.send(url, "GET", key, readTimeoutMs = AVAILABILITY_READ_TIMEOUT_MS)
    }
}

/** Reads `GET /api/accounts/availability`; a daemon without the route, or before its gateway opens, gives none. */
internal class DaemonAvailabilitySource(
    private val env: EnvReader = EnvReader(System::getenv),
    private val transport: AvailabilityTransport = ControlPlaneAvailabilityTransport(env),
) : AvailabilitySource {

    override fun read(): AvailabilityReport? = transport.get(AVAILABILITY_PATH)
        ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
        ?.let { AccountAvailabilityJson.decode(it.body) }
}

internal const val AVAILABILITY_PATH: String = "/api/accounts/availability"

// why: 1.5s read timeout keeps CLI listings and pre-launch checks snappy while giving a busy daemon room to reply.
private const val AVAILABILITY_READ_TIMEOUT_MS = 1_500
