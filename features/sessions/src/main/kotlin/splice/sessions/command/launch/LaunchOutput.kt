// NEW: output, brief delivery state, and profile-guidance formatting for `splice launch claude`.
package splice.sessions.command.launch

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.accounts.availability.LaunchAvailabilityWarning
import splice.core.util.SafeFailureText
import splice.sessions.command.seat.PeerLookupOutcome
import java.nio.file.Path

internal sealed class BriefDelivery {
    data object None : BriefDelivery()

    data object PromptArg : BriefDelivery()

    data class PeerSent(val msgId: String?) : BriefDelivery()

    data class PeerFailed(val reason: String) : BriefDelivery()
}

internal data class DetachedLaunchSummary(
    val seatName: String,
    val workDir: Path,
    val options: ClaudeLaunchOptions,
    val pid: Long?,
    val peer: PeerLookupOutcome,
    val brief: BriefDelivery,
    val availabilityWarning: LaunchAvailabilityWarning? = null,
)

internal object LaunchOutput {
    fun formatDetachedText(summary: DetachedLaunchSummary): String = buildList {
        add("seat=${summary.seatName}")
        add("peer=${summary.seatName}(${peerStateLabel(summary.peer)})")
        add("workDir=${summary.workDir}")
        summary.options.model?.let { add("model=$it") }
        summary.pid?.let { add("pid=$it") }
        briefStateLabel(summary.brief)?.let { add("brief=$it") }
    }.joinToString(" ")

    fun formatDetachedJson(summary: DetachedLaunchSummary): String = buildJsonObject {
        put("ok", summary.brief !is BriefDelivery.PeerFailed)
        put("seat", summary.seatName)
        put("peer", summary.seatName)
        put("peerAttached", summary.peer is PeerLookupOutcome.Attached)
        put("workDir", summary.workDir.toString())
        summary.options.model?.let { put("model", it) }
        summary.options.profile?.let { put("profile", it) }
        summary.pid?.let { put("pid", it) }
        putBriefFields(this, summary.brief)
        if (summary.peer is PeerLookupOutcome.Unavailable) put("peerWarning", summary.peer.reason)
        summary.availabilityWarning?.let { warning ->
            put("availabilityWarning", warning.message)
            putJsonArray("availableModels") { warning.availableModels.forEach { add(it) } }
        }
    }.toString()

    fun formatExhaustedRefusalJson(warning: LaunchAvailabilityWarning): String = buildJsonObject {
        put("ok", false)
        put("error", warning.message)
        put("availabilityWarning", warning.message)
        putJsonArray("availableModels") { warning.availableModels.forEach { add(it) } }
    }.toString()

    fun missingProfileMessage(profile: String, known: Set<String>): String = if (known.isEmpty()) {
        "splice launch: no launch profile named '$profile' is configured in splice.toml; " +
            "add a [launch.profiles.$profile] (or [profiles.$profile]) table and restart splice, " +
            "or pass --model <model> directly"
    } else {
        val list = known.sorted().joinToString(", ")
        "splice launch: no launch profile named '$profile' in splice.toml (configured: $list); " +
            "add [launch.profiles.$profile] and restart splice, or pass --model <model> directly"
    }

    fun unreadableConfigMessage(profile: String, failure: Throwable): String =
        "splice launch: splice.toml could not be read, so launch profile '$profile' was not found: " +
            "${SafeFailureText.render(failure)}\nWithout --profile, or with --model <model>, this launch starts anyway"

    private fun peerStateLabel(peer: PeerLookupOutcome): String = when (peer) {
        is PeerLookupOutcome.Attached -> "attached"
        PeerLookupOutcome.Pending -> "attaching"
        is PeerLookupOutcome.Unavailable -> "unavailable"
    }

    private fun briefStateLabel(brief: BriefDelivery): String? = when (brief) {
        BriefDelivery.None -> null
        BriefDelivery.PromptArg -> "prompt"
        is BriefDelivery.PeerSent -> "peer"
        is BriefDelivery.PeerFailed -> "failed"
    }

    private fun putBriefFields(builder: JsonObjectBuilder, brief: BriefDelivery) {
        when (brief) {
            BriefDelivery.None -> Unit
            BriefDelivery.PromptArg -> {
                builder.put("briefSent", true)
                builder.put("briefChannel", "prompt")
            }
            is BriefDelivery.PeerSent -> {
                builder.put("briefSent", true)
                builder.put("briefChannel", "peer")
                brief.msgId?.let { builder.put("briefMsgId", it) }
            }
            is BriefDelivery.PeerFailed -> {
                builder.put("briefSent", false)
                builder.put("briefChannel", "peer")
                builder.put("briefError", brief.reason)
            }
        }
    }
}
