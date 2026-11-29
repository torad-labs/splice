package splice.core.topology.metering

import splice.core.topology.OtlpIdentityAttributes
import splice.core.topology.ServerTelemetry
import splice.core.topology.TopologyFinding
import splice.core.topology.telemetry.MAX_OTLP_LANE_VALUES
import splice.core.topology.telemetry.MAX_OTLP_LANE_VALUE_LENGTH

/** Config errors are reported without echoing any of the operator's input values. */
internal class ServerTelemetryLaneChecks(private val telemetry: ServerTelemetry) {
    fun findings(): List<TopologyFinding> {
        val entries = telemetry.laneHeaders
        val headers = entries.map { (name, _) -> name.lowercase() }
        val targets = entries.map { (_, lane) -> lane.attribute.lowercase() }
        val reserved = reservedTargets()
        return listOfNotNull(
            finding("configure at most $MAX_OTLP_LANE_HEADERS lane headers")
                .takeIf { entries.size > MAX_OTLP_LANE_HEADERS },
            finding("header names must be X-Splice-Lane- followed by 1–$MAX_SUFFIX letters, digits or hyphens")
                .takeUnless { entries.all { (name, _) -> headerShape.matches(name) } },
            finding("header names must be unique irrespective of case").takeUnless { unique(headers) },
            finding(
                "target keys must be 1–$MAX_ATTRIBUTE characters, start with a letter and use letters, " +
                    "digits, underscores, hyphens or dots",
            ).takeUnless { entries.all { (_, lane) -> targetShape.matches(lane.attribute) } },
            finding("target keys must be unique irrespective of case").takeUnless { unique(targets) },
            finding("target keys must not overlap server identity or actor attributes")
                .takeIf { targets.any { it in reserved || isActor(it) } },
            finding(
                "each header needs 1–$MAX_OTLP_LANE_VALUES unique allowed values: labels up to " +
                    "$MAX_OTLP_LANE_VALUE_LENGTH ASCII letters, digits, dots, underscores, slashes or hyphens, " +
                    "starting with a letter or digit and not shaped like credentials",
            ).takeUnless { entries.all { (_, lane) -> lane.hasValidValues() } },
        )
    }

    private fun reservedTargets(): Set<String> =
        listOf(telemetry.identityAttributes, OtlpIdentityAttributes()).flatMapTo(HashSet()) { names ->
            listOf(names.person.lowercase(), names.email.lowercase(), names.team.lowercase())
        }

    private fun unique(names: List<String>): Boolean = names.toSet().size == names.size

    private fun isActor(key: String): Boolean =
        actorNamespaces.any { key == it || key.startsWith("$it.") }

    private fun finding(reason: String): TopologyFinding = TopologyFinding("server.telemetry.lane_attributes", reason)
}

// why: a handful of team labels is enough to group telemetry; cap lookups per export and extra attributes per resource.
private const val MAX_OTLP_LANE_HEADERS = 8

// why: a 48-character suffix leaves room for the lane name while keeping the full X-Splice-Lane- header under 64 bytes.
private const val MAX_SUFFIX = 48

// why: 64 ASCII bytes leaves room for dotted namespaces and bounds the key replicated onto every resource.
private const val MAX_ATTRIBUTE = 64
private val headerShape = Regex("(?i)x-splice-lane-[a-z0-9][a-z0-9-]{0,${MAX_SUFFIX - 1}}")
private val targetShape = Regex("[A-Za-z][A-Za-z0-9_.-]{0,${MAX_ATTRIBUTE - 1}}")
private val actorNamespaces = listOf("actor", "splice.actor")
