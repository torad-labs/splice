// Control-plane client for the live provider availability the gateway reports.
package splice.accounts.command

import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityReport
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.LocalDaemon

/** Best-effort live availability read; returns null when the daemon is unreachable or gives no valid payload. */
public interface AvailabilitySource {
    public fun read(): AvailabilityReport?
}

/** No-op availability source for offline paths and tests that do not exercise live daemon queries. */
public object NoAvailability : AvailabilitySource {
    override fun read(): AvailabilityReport? = null
}

/** Minimal HTTP GET seam so fallback behavior can be verified without binding a live daemon. */
internal interface AvailabilityTransport {
    fun get(path: String): ControlReply?
}

/** Loopback control-plane GET transport authenticated with the local management key. */
internal class ControlPlaneAvailabilityTransport(env: EnvReader, errors: TerminalOutput) : AvailabilityTransport {
    private val daemon = LocalDaemon(env, errors)

    override fun get(path: String): ControlReply? {
        val key = daemon.key() ?: return null
        return ControlPlaneClient.send(daemon.url(path), "GET", key, readTimeoutMs = AVAILABILITY_READ_TIMEOUT_MS)
    }
}

/** Reads `GET /api/accounts/availability`; a daemon without the route, or before its gateway opens, gives none. */
internal class RoutedAvailability(private val transport: AvailabilityTransport) : AvailabilitySource {
    override fun read(): AvailabilityReport? = transport.get(AVAILABILITY_PATH)
        ?.takeIf { it.status in ControlPlaneClient.OK_RANGE }
        ?.let { AccountAvailabilityJson.decode(it.body) }
}

/** The running daemon's own availability ([RoutedAvailability]), asked with the local management key. */
public class DaemonAvailabilitySource(env: EnvReader, errors: TerminalOutput) :
    AvailabilitySource by RoutedAvailability(ControlPlaneAvailabilityTransport(env, errors))

internal const val AVAILABILITY_PATH: String = "/api/accounts/availability"

// why: 1.5s read timeout keeps CLI listings and pre-launch checks snappy while giving a busy daemon room to reply.
private const val AVAILABILITY_READ_TIMEOUT_MS = 1_500
