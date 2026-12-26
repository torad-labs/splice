package splice.usage.perf.query

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import splice.usage.perf.query.PerfQueryJson.queryError

/** Used inside the host's existing authenticated loopback routes and blocking query executor. */
public object PerfQueryHttp {
    /** Legacy formats keep their serializers but refuse selectors they cannot honor. */
    public suspend fun refusedLegacy(call: ApplicationCall, operation: String): Boolean {
        val problem = when (call.request.queryParameters["contract"]) {
            null -> PerfLegacyParameters.problem(call.request.queryParameters, operation)
            "1" -> "contract_service_unavailable"
            else -> "unsupported_contract"
        } ?: return false
        call.respondText(
            queryError("unsupported_query", problem, "unsupported").toString(),
            ContentType.Application.Json,
            HttpStatusCode.UnprocessableEntity,
        )
        return true
    }

    /** The caller owns admission, serialization and release of the returned query reply. */
    public fun evaluate(
        parameters: Map<String, String>,
        service: PerfQueryService,
        operation: String,
        nowMs: Long,
    ): JsonObject {
        val parsed = PerfQueryParser.parse(parameters, nowMs)
        val query = parsed.query ?: return requireNotNull(parsed.error)
        return dispatch(query, service, operation, parameters)
    }

    private fun dispatch(
        query: PerfQuery,
        service: PerfQueryService,
        operation: String,
        parameters: Map<String, String>,
    ): JsonObject {
        val size = parameters["page_size"]?.toIntOrNull() ?: PerfQueryParser.DEFAULT_PAGE_SIZE
        return when (operation) {
            "summary" -> service.summary(query)
            "series" -> service.series(query)
            "diagnose" -> service.diagnose(query)
            "schema" -> service.schema()
            "rows" -> service.rows(query, parameters["cursor"], size)
            "observations" -> service.observations(query, parameters["cursor"], size)
            else -> queryError("unknown_operation", "unsupported_query_operation")
        }
    }
}
