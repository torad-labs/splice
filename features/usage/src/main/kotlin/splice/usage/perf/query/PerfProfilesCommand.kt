package splice.usage.perf.query

import kotlinx.serialization.json.JsonObject
import splice.observability.runtime.PerfProfileRequest
import splice.observability.runtime.PerfProfiles
import splice.usage.perf.query.PerfQueryJson.queryError

/** Shared validation for local CLI profile control; artifact paths remain owned by PerfProfiles. */
public class PerfProfilesCommand(private val profiles: PerfProfiles) : PerfProfileCommand {
    override fun execute(args: List<String>): JsonObject {
        val action = args.firstOrNull() ?: "status"
        val values = PerfCliArguments.read(args.drop(1)) ?: return invalid()
        return dispatch(action, values)
    }

    private fun dispatch(action: String, values: Map<String, String>): JsonObject = when (action) {
        "capabilities" -> if (values.isEmpty()) profiles.capabilities() else invalid()
        "status" -> if (values.keys.all { it == "id" }) profiles.status(values["id"]) else invalid()
        "stop" -> if (values.keys == setOf("id")) profiles.stop(values.getValue("id")) else invalid()
        "start" -> start(values)
        else -> invalid()
    }

    private fun start(values: Map<String, String>): JsonObject {
        if (values.keys.any { it !in setOf("profiler", "mode", "duration") }) return invalid()
        val duration = if ("duration" in values) {
            values["duration"]?.toIntOrNull()
        } else {
            PerfProfileRequest().durationSeconds
        }
        return if (duration == null || duration !in 1..MAX_CLI_PROFILE_SECONDS) {
            invalid()
        } else {
            profiles.start(PerfProfileRequest(values["profiler"] ?: "jfr", values["mode"] ?: "cpu", duration))
        }
    }

    private fun invalid(): JsonObject = queryError(
        "invalid_profile_arguments",
        "unsupported_profile_action_or_settings",
    )
}

// Bound CLI duration parsing to one hour; the selected profiler still applies its own stricter capture limit.
private const val MAX_CLI_PROFILE_SECONDS = 3_600
