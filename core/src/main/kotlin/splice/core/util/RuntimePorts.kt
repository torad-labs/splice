// NEW: the recurring runtime ROLES, named (HD-21): one interface per role, never per shape. [LogSink] and [EnvReader]
// are shape-identical and not interchangeable, and a raw lambda lets one be passed for the other. The clocks are two
// roles for the same reason. A monotonic reading persisted as a `ts` is not a real epoch, and a wall reading where
// elapsed time is meant lets an NTP step or a suspend/resume abort a healthy turn or pin a gate slot forever.
//
// Each method is `operator fun invoke`, so a call reads `log(...)`, `env(...)`, `clock()`. The production defaults are
// supplied at the composition roots.
package splice.core.util

/**
 * Where a component writes its diagnostics.
 *
 * The daemon's sink is [DaemonLog], installed once by Main with the persistent logger that writes
 * BOTH stderr and `daemon.log` (which is what `/mgmt/logs` tails). Head-scoped components wrap it
 * through [HeadScopedLogs.headScopedLog] so every line carries its `[<headKey>]` prefix. A test
 * wires a collecting sink and asserts on the lines.
 *
 * Uninstalled it is a no-op, never stderr: a component that wants output says so by injecting one.
 */
public fun interface LogSink {
    public operator fun invoke(message: String)
}

/**
 * Reads one environment variable by name, or null when it is unset.
 *
 * Threaded rather than read globally so a caller can pin a hermetic environment — the very first CI
 * run of `splice install` failed on the runner's ambient `XDG_CONFIG_HOME`, and doctor/status must
 * be able to resolve ports without touching the real process environment. Production wires
 * `System::getenv`; the kt-no-system-getenv wall keeps every other site off the global.
 *
 * The two historical spellings `env` and `envReader` are this one role, and both now name this one
 * type: `InstallCommand.localBin(env)` already passed its `env` straight into
 * `InstallPaths(envReader = ...)`.
 */
public fun interface EnvReader {
    public operator fun invoke(name: String): String?
}

/** Process variables are fixed for the VM lifetime; injected readers may change. */
public object ProcessEnv : EnvReader by EnvReader(System::getenv)

/**
 * Reads UNIX epoch milliseconds — a real point in calendar time, comparable across processes,
 * across restarts, and with timestamps this daemon did not produce.
 *
 * Production wires `System::currentTimeMillis` at every one of its 9 sites. Required wherever the
 * reading CROSSES A BOUNDARY and is therefore read by something that does not share this JVM's
 * arbitrary origin:
 *  - persisted — [splice.head.perf.PerfStats] and `CompactStats` write it as the `ts` of a JSONL
 *    row, `UsageHud` as `updated_at`, and both are read back after a restart and plotted;
 *  - minted — `MgmtKey.mintedAtMs`, which doctor/status compare against daemon uptime;
 *  - compared against a foreign epoch — the codex/grok/kimi providers weigh it against a token's
 *    `expires`/`exp` and against `Files.getLastModifiedTime`, neither of which this process authored.
 *
 * An [ElapsedClock] reading is NOT an epoch and must never be substituted here: it re-anchors once
 * per JVM start and thereafter tracks `System.nanoTime`, so after an NTP step or a suspend/resume
 * every value above would silently stop being true calendar time for the life of the process.
 *
 * The inverse substitution is the one [ElapsedClock] exists to prevent; read its KDoc before moving
 * a site between the two. Also distinct from HD-19's Waiter, which SPENDS time rather than reads it.
 *
 * Wave 4b resolved the two seams this KDoc left open. `nowEpochMs` (UpstreamClient.retryAfterMs) IS
 * this role in this unit and now names this type; `nowIso` is this role in a DIFFERENT unit and is
 * [WallClockIso], because an epoch-ms reading and an ISO-8601 rendering are not interchangeable at
 * a `put(...)` call however identical their origin.
 */
public fun interface WallClock {
    public operator fun invoke(): Long
}

/**
 * Reads wall time already rendered as an ISO-8601 instant — the same reading as [WallClock], in the
 * form a credential file stores it.
 *
 * Production wires `Instant.ofEpochMilli(System.currentTimeMillis()).toString()` at both of its
 * sites (codex and grok), each of which writes it as `last_refresh` in the persisted `auth.json`.
 * That is why it is wall and not [ElapsedClock]: the value outlives the process that wrote it and
 * is read by a human and by the next daemon.
 *
 * A SEPARATE type from [WallClock] rather than a `String` alias for it, on the evidence of the two
 * call sites: both are `put(FIELD_LAST_REFRESH, JsonPrimitive(nowIso()))`, where a [WallClock]
 * would also compile and would silently persist `1755400000000` where an operator, and every other
 * `last_refresh` ever written, expects `2026-08-17T…Z`. The unit is part of the role here.
 */
public fun interface WallClockIso {
    public operator fun invoke(): String
}

/**
 * Reads a MONOTONIC timebase in milliseconds. A single reading means nothing on its own; only the
 * difference between two readings does. For budgets, deadlines, watchdog caps and elapsed timings.
 *
 * Production wires [MonoClock.nowMs] at every one of its 9 sites, which advances only with monotonic
 * nano time — so a sleep/wake or NTP step cannot abort a healthy turn ([splice.spi.Watchdog]),
 * pin a gate slot forever (`InflightGate.Slot`), evict a live reasoning entry, or corrupt a turn's
 * latency row. That is the incident [MonoClock] was introduced for, and this type is what keeps a
 * wall reading from being wired back in by hand.
 *
 * A test wires a virtual clock it steps by hand, which is what turns a watchdog cap from a
 * wall-clock wait into an assertion.
 *
 * NEVER persist a reading, put one on the wire, or compare one against a file mtime or a token
 * expiry — its origin is arbitrary and per-process. That is [WallClock]'s role.
 */
public fun interface ElapsedClock {
    public operator fun invoke(): Long
}
