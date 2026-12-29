// NEW: V4-127, FEATURES.md §6 — the body of the ControlServer's UpgradeStatus port.
//
// A VALUE PLUS A REASON, NEVER A BARE BOOLEAN. Two of the three facts can be absent for two different
// reasons, and a payload that collapses them answers "you are up to date" when nothing ever checked.
// So `latest` and `rollback_target` (the value, nullable) each come with an `_unavailable_reason`: a
// NULL value with no reason is a real answer, "no previous release exists", and one with a reason is
// "we could not look".
//
// CHECKED_AT_EPOCH_MILLIS IS ABSOLUTE, NEVER AN AGE. A relative age is computed when the payload is
// built and is wrong the moment it is cached, replayed, or written into a fixture — and this console's
// fixtures are files read back months later. null means the check has NEVER SUCCEEDED: not zero, and
// not the epoch, either of which would date the absence to 1970 and read as a real measurement.
//
// 2026-10-12: latest and checked_at now come from UpgradeChecks, the snapshot of the last TAP on POST /api/upgrade/check.
// This body still never fetches.
//
// THE ROUTE NEVER FETCHES, AND THAT IS A RULED DECISION RATHER THAN A MISSING FEATURE. A polled GET
// that reached the network would hold a Ktor worker behind a 300-second timeout and aim the daemon's
// own request pool at a remote host on every poll — a self-inflicted outage wearing a feature. The
// shape to copy is QuotaPoller's, and it is worth naming because someone WILL try to simplify it away:
// "A failing endpoint is logged once, then silence until it recovers — the bars simply keep the last
// snapshot." A poll that cannot look keeps showing what it last knew, and says when that was. This
// body reads only local state today; when a check writes a snapshot, this reports the snapshot and its
// checked_at, and never performs the check itself.
//
// WHY `latest` IS UNAVAILABLE RATHER THAN GUESSED: reaching it through the machinery that exists is not
// a probe. UpgradeRelease.stage downloads the jar and the shim, checks every asset's sha256 against the
// published sums, and then RUNS the candidate jar to read its version. UpgradeLayout records no last-checked
// version and UpgradeFetch returns a body without the final URL a `/latest/` redirect on splice.torad.ai would
// carry the tag in, so there is no cheaper path in the tree. The field says so instead of inventing one.
package splice.lifecycle.upgrade

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.GATEWAY_VERSION
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText

/** Why `latest` is unavailable: not a failure, an absence of any check at all. */
internal const val LATEST_NOT_CHECKED =
    "no upgrade check has succeeded on this daemon; splice learns the latest version by fetching and " +
        "verifying a release, which no poll may do"

/** Reads the release layout under [env]'s share dir; app hands in the process environment. */
public class ConsoleUpgradeStatus(env: EnvReader, private val checks: UpgradeChecks = UpgradeChecks(env)) {
    private val layout = UpgradeLayout(env)

    /** The upgrade bay's payload: the three facts, and why latest or the rollback target has none. */
    public fun json(): String {
        val rollback = rollbackTarget()
        return buildJsonObject {
            // This endpoint answers what the daemon runs, not a release link that a jar-copy install can leave stale.
            put("installed", GATEWAY_VERSION)

            val found = checks.snapshot()
            put("latest", found.latest?.let(::JsonPrimitive) ?: JsonNull)
            put("latest_unavailable_reason", latestReason(found))

            put("rollback_target", rollback.value)
            put("rollback_unavailable_reason", rollback.reason)

            // Never succeeded — NOT zero and NOT the epoch.
            put("checked_at_epoch_millis", found.readAtMillis?.let(::JsonPrimitive) ?: JsonNull)
        }.toString()
    }

    /** Why latest has no value: nothing was checked, or the last check could not read the release. Null once it did. */
    private fun latestReason(found: UpgradeSnapshot): JsonElement = when (found.state) {
        UpgradeReadState.NEVER -> JsonPrimitive(LATEST_NOT_CHECKED)
        UpgradeReadState.NOT_READ -> JsonPrimitive("the last check could not read the release: ${found.reason}")
        UpgradeReadState.READ -> JsonNull
    }

    /** The previous release, or the reason the layout could not be read.
     *
     *  `pointedVersion` answers null only where there is no link, so a null target means there is no previous
     *  release. A filesystem that REFUSES the read throws, and is never reported as "no previous release". */
    private fun rollbackTarget(): Fact =
        Cancellables.runCatchingCancellable { layout.pointedVersion(layout.previous) }.fold(
            onSuccess = { Fact(value = it, reason = null) },
            onFailure = {
                Fact(value = null, reason = "the release layout could not be read: ${SafeFailureText.render(it)}")
            },
        )

    /** A value, or the reason it could not be read. */
    private data class Fact(val value: String?, val reason: String?)
}
