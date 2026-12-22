package splice.app.control.perf

import io.ktor.server.application.ApplicationCall
import splice.usage.observability.PerfTelemetry
import splice.usage.perf.query.PerfQueryHttp

/** Selection validation and computation use the feature's parser/service; this adapter owns HTTP response lifetime. */
internal class PerfQueryRoutes(private val work: PerfHttpWork) {
    suspend fun selected(call: ApplicationCall, telemetry: PerfTelemetry?, kind: String): Boolean {
        if (call.request.queryParameters["contract"] != "1") {
            return PerfQueryHttp.refusedLegacy(call, kind)
        }
        respond(call, telemetry, kind)
        return true
    }

    suspend fun respond(call: ApplicationCall, telemetry: PerfTelemetry?, kind: String) {
        work.respond(call, telemetry) read@{
            if (telemetry == null) return@read work.unavailable()
            val entries = call.request.queryParameters.entries()
            if (entries.any { it.value.size != 1 }) return@read work.error("error", "duplicate_parameter")
            val parameters = entries.associate { it.key to it.value.first() }
            PerfQueryHttp.evaluate(parameters, telemetry.inspection.query, kind, System.currentTimeMillis())
        }
    }
}
