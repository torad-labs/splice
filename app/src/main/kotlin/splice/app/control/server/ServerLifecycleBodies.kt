// JSON response builders for ServerLifecycleRoutes so status, configure, start and stop stay small and uniform.
package splice.app.control.server

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.control.ServerLifecycleOutcome
import splice.core.server.UpstreamState
import splice.core.server.UpstreamStateReading
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.http.JsonReply
import splice.topology.ServerCommandCatalog

/** splice.toml as the status read it: where it is, and why it could not be read. The settings beside an error are the
 *  ones the daemon started with, not the file's. */
internal data class ConfigFile(val path: String?, val error: String?)

internal object ServerLifecycleBodies {
    fun status(
        topology: Topology,
        running: Boolean,
        reason: String?,
        reading: UpstreamStateReading?,
        config: ConfigFile,
    ): JsonReply {
        val server = topology.server
        val (eligible, ineligible) = ServerCommandCatalog(topology).candidates().partition { it.reason == null }
        val body = buildJsonObject {
            put("enabled", server.declared)
            put(KEY_RUNNING, running)
            put(KEY_REASON, reason)
            put(KEY_LISTEN, server.listen.takeIf(String::isNotBlank))
            put("tls", !server.tlsCert.isNullOrBlank() && !server.tlsKey.isNullOrBlank())
            put("tls_cert", server.tlsCert)
            put("tls_key", server.tlsKey)
            putJsonArray("commands") { server.commands.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("admins") { server.admins.forEach { add(JsonPrimitive(it)) } }
            put("drain_seconds", server.drainSeconds)
            put("drain_max_seconds", server.drainMaxSeconds)
            put("key_prefix", server.keyPrefix)
            put("backup_configured", server.backup.to.isNotBlank())
            put(KEY_SHARE_CONFLICT, topology.share.enabled)
            put("eligible_commands", commands(eligible))
            put("ineligible_commands", commands(ineligible))
            put("state", reading?.let(::stateJson) ?: JsonNull)
            putJsonArray("dynamic_upstreams") {
                server.upstreams.keys.sorted().forEach { add(JsonPrimitive(it)) }
            }
            put("config_path", config.path)
            put("config_error", config.error)
        }
        return JsonReply(HttpStatusCode.OK, body.toString())
    }

    private fun commands(rows: List<ServerCommandCatalog.Candidate>): JsonArray = JsonArray(
        rows.map { entry ->
            buildJsonObject {
                put("name", entry.name)
                put("provider", entry.provider)
                put("dialect", entry.dialect)
                put("kind", entry.kind)
                put("auth_kind", entry.authKind)
                entry.reason?.let { put(KEY_REASON, it) }
            }
        },
    )

    private fun putOutcome(body: JsonObjectBuilder, outcome: ServerLifecycleOutcome, listen: String) {
        body.put(KEY_STARTED, outcome.started)
        body.put(KEY_RUNNING, outcome.running)
        body.put(KEY_RESTART_REQUIRED, outcome.restartRequired)
        body.put(KEY_REASON, outcome.reason)
        body.put(KEY_LISTEN, listen)
    }

    fun configured(outcome: ServerLifecycleOutcome, listen: String): JsonReply {
        val body = buildJsonObject {
            put("configured", true)
            putOutcome(this, outcome, listen)
        }
        return JsonReply(HttpStatusCode.OK, body.toString())
    }

    fun started(outcome: ServerLifecycleOutcome, listen: String): JsonReply {
        val failed = !outcome.started && !outcome.restartRequired
        val status = if (failed) HttpStatusCode.Conflict else HttpStatusCode.OK
        val body = buildJsonObject {
            putOutcome(this, outcome, listen)
            if (failed) put(SERVER_ERROR_FIELD, outcome.reason ?: "server mode did not start")
        }
        return JsonReply(status, body.toString())
    }

    fun stopped(outcome: ServerLifecycleOutcome): JsonReply {
        val status = if (outcome.running) HttpStatusCode.Conflict else HttpStatusCode.OK
        val body = buildJsonObject {
            put("stopped", !outcome.running)
            put(KEY_RUNNING, outcome.running)
            put(KEY_REASON, outcome.reason)
            if (outcome.running) put(SERVER_ERROR_FIELD, outcome.reason ?: "server mode did not stop")
        }
        return JsonReply(status, body.toString())
    }

    fun findings(findings: List<TopologyFinding>): JsonReply {
        val summary = findings.firstOrNull()?.text() ?: "invalid server configuration"
        val body = buildJsonObject {
            put(SERVER_ERROR_FIELD, summary)
            put(
                "findings",
                buildJsonArray {
                    findings.forEach { finding ->
                        add(
                            buildJsonObject {
                                put("path", finding.path)
                                put("message", finding.message)
                            },
                        )
                    }
                },
            )
        }
        return JsonReply(HttpStatusCode.BadRequest, body.toString())
    }

    fun shareConflict(message: String): JsonReply {
        val body = buildJsonObject {
            put(SERVER_ERROR_FIELD, message)
            put(KEY_SHARE_CONFLICT, true)
        }
        return JsonReply(HttpStatusCode.Conflict, body.toString())
    }

    fun error(status: HttpStatusCode, message: String): JsonReply =
        JsonReply(status, buildJsonObject { put(SERVER_ERROR_FIELD, message) }.toString())

    private fun stateJson(reading: UpstreamStateReading): JsonObject = buildJsonObject {
        val signal = reading.signal
        put(
            "state",
            when (signal.state) {
                UpstreamState.Up -> "up"
                UpstreamState.Starting -> "starting"
                is UpstreamState.Off -> "off"
            },
        )
        put("until", (signal.state as? UpstreamState.Off)?.until?.toString())
        put("message", signal.message)
        put("last_error", reading.lastError)
        put("last_checked", reading.lastChecked?.toString())
    }
}

private const val SERVER_ERROR_FIELD = "error"
private const val KEY_LISTEN = "listen"
private const val KEY_REASON = "reason"
private const val KEY_RUNNING = "running"
private const val KEY_STARTED = "started"
private const val KEY_RESTART_REQUIRED = "restart_required"
private const val KEY_SHARE_CONFLICT = "share_conflict"
