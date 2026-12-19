// NEW: Dec 16, 2026 — the credential an operator's Prometheus holds to scrape GET /api/perf/metrics, and nothing else.
// Before this the scrape opened only to the management key or the console key, which opens what the management key
// does, so wiring the machine's Prometheus meant handing a system account full control of the daemon.
//
// DERIVED, not minted, the TurnKey shape: HMAC-SHA256 of the management key under its own scope. Holding it reveals
// nothing of the management key, and rotating the management key rotates this with it.
package splice.app.control.perf

import splice.core.auth.BearerScheme
import splice.core.auth.ScopedKey
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.security.MessageDigest

internal class MetricsKey(private val management: MgmtKey) {
    fun get(): String = ScopedKey.derive(management.get(), METRICS_SCOPE)

    /** Constant-time bearer check, scheme parsing shared with [MgmtKey.matchesBearer]. */
    fun matchesBearer(header: String?): Boolean {
        val presented = BearerScheme.bearerToken(header)?.toByteArray(UTF_8) ?: return false
        val expected = get().toByteArray(UTF_8)
        return presented.size == expected.size && MessageDigest.isEqual(presented, expected)
    }

    /**
     * The 0600 file beside the management key holding only this key, the shape Prometheus's
     * `authorization.credentials_file` reads. Rewritten whenever it does not hold the current key, so after a rotation
     * the operator's copy is the one thing that can be stale, and the scrape says so with 401.
     */
    fun credentialsFile(paths: StatePaths): Path {
        val path = paths.mgmtKeyFile.resolveSibling(METRICS_KEY_FILE)
        do {
            val mgmt = management.get()
            val wanted = ScopedKey.derive(mgmt, METRICS_SCOPE)
            if (PathProbe.text(path) != wanted) SecureFile.writeAtomic0600(path, wanted)
        } while (management.get() != mgmt)
        return path
    }

    /** Writes [credentialsFile] without ever aborting daemon boot on an I/O or runtime failure. */
    fun writeCredentials(paths: StatePaths, log: LogSink) {
        Cancellables.runCatchingBestEffort { credentialsFile(paths) }.onFailure { failure ->
            log("[daemon][telemetry] metrics key file not written: ${LogSafe.str(SafeFailureText.render(failure))}\n")
        }
    }
}

// Versioned so a future change of what this key opens can re-derive it at once.
internal const val METRICS_SCOPE = "splice:metrics-scrape:v1"

// Beside the management key, so it moves with the state directory.
private const val METRICS_KEY_FILE = "metrics-key"
