// Configurable timing defaults for local runtime HTTP probes and the local runtime watch loop.
// Every value keeps its existing default when unset so operators with slow local model servers
// (e.g. cold vLLM / Ollama loads) can tune timeouts and poll cadence via environment overrides.
package splice.diagnostics.probe

import splice.core.util.EnvReader

// why: local loopback runtimes accept TCP quickly; 2s keeps offline probes snappy during boot.
private const val DEFAULT_CONNECT_TIMEOUT_S = 2L

// why: bounds /v1/models and /api/ps probes so a wedged local server cannot stall startup.
private const val DEFAULT_PROBE_TIMEOUT_S = 5L

// why: live doctor /chat/completions probes may trigger a cold model load before first token.
private const val DEFAULT_LIVE_TIMEOUT_S = 120L

// why: 5s loopback watch cadence detects restarted runtimes promptly at low cost.
private const val DEFAULT_WATCH_INTERVAL_MS = 5_000L

// why: minimum 1s floor avoids zero/negative HTTP timeout overrides.
private const val LOCAL_MIN_TIMEOUT_S = 1L

// why: 10-minute ceiling bounds operator timeout overrides without risking indefinite hangs.
private const val LOCAL_MAX_TIMEOUT_S = 600L

// why: 1s floor prevents busy-loop polling of local model servers.
private const val MIN_WATCH_INTERVAL_MS = 1_000L

// why: 5-minute ceiling keeps local runtime window refreshes reasonably responsive.
private const val MAX_WATCH_INTERVAL_MS = 300_000L

internal class LocalRuntimeTiming(
    private val env: EnvReader = EnvReader(System::getenv),
) {
    public fun connectTimeoutSeconds(): Long = bounded(
        "SPLICE_LOCAL_CONNECT_TIMEOUT_S",
        LOCAL_MIN_TIMEOUT_S,
        LOCAL_MAX_TIMEOUT_S,
    ) ?: DEFAULT_CONNECT_TIMEOUT_S

    public fun probeTimeoutSeconds(): Long = bounded(
        "SPLICE_LOCAL_PROBE_TIMEOUT_S",
        LOCAL_MIN_TIMEOUT_S,
        LOCAL_MAX_TIMEOUT_S,
    ) ?: DEFAULT_PROBE_TIMEOUT_S

    public fun liveTimeoutSeconds(): Long = bounded(
        "SPLICE_LOCAL_LIVE_TIMEOUT_S",
        LOCAL_MIN_TIMEOUT_S,
        LOCAL_MAX_TIMEOUT_S,
    ) ?: DEFAULT_LIVE_TIMEOUT_S

    public fun watchIntervalMs(): Long = bounded(
        "SPLICE_LOCAL_WATCH_INTERVAL_MS",
        MIN_WATCH_INTERVAL_MS,
        MAX_WATCH_INTERVAL_MS,
    ) ?: DEFAULT_WATCH_INTERVAL_MS

    private fun bounded(name: String, min: Long, max: Long): Long? = env(name)
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it in min..max }
}
