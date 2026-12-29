package splice.control.mcp.hub

import kotlinx.serialization.json.JsonObject
import splice.control.mcp.JsonRpcCodec
import splice.core.util.JsonScalars

internal data class ReplacementStart(
    val server: String,
    val launch: String,
    val oldSocket: String,
    val oldGeneration: String,
) {
    fun pin(): HubDrainPinRequest = HubDrainPinRequest(server, launch, oldSocket, oldGeneration)
}

internal data class ReplacementValues(
    val old: ReplacementStart,
    val candidateSocket: String,
    val candidateTuple: String,
    val candidateGeneration: String,
    val claim: String?,
) {
    fun replacement(): HubReplacement = HubReplacement(
        old.oldSocket,
        old.oldGeneration,
        candidateSocket,
        candidateTuple,
        candidateGeneration,
    )
}

internal data class ParsedDrainPin(
    val request: HubDrainPinRequest?,
    val claim: String?,
    val error: String?,
)

internal data class ParsedHolderExit(val socket: String?, val generation: String?)

internal class HubReplacementParser(private val codec: JsonRpcCodec) {
    fun start(body: String): Pair<ReplacementStart?, String?> = oldHolder(codec.parse(body), "the replacement")

    fun pin(body: String): ParsedDrainPin {
        val parsed = codec.parse(body)
        val (old, error) = oldHolder(parsed, "the drain ownership claim")
        return ParsedDrainPin(old?.pin(), JsonScalars.str(parsed, HubFields.CLAIM), error)
    }

    /** The old holder [parsed] names, or the words, opening with [subject], for the first field it lacks. */
    private fun oldHolder(parsed: JsonObject?, subject: String): Pair<ReplacementStart?, String?> {
        val server = JsonScalars.str(parsed, HubFields.SERVER)?.takeIf { it.isNotEmpty() }
        val socket = JsonScalars.str(parsed, HubFields.OLD_SOCKET)
        val generation = JsonScalars.str(parsed, HubFields.OLD_GENERATION)
        val error = when {
            server == null -> "$subject names no server"
            socket == null -> "$subject names no old holder socket"
            generation == null -> "$subject names no old holder generation"
            else -> null
        }
        val request = if (error == null) {
            ReplacementStart(
                server.orEmpty(),
                JsonScalars.str(parsed, HubFields.LAUNCH).orEmpty(),
                socket.orEmpty(),
                generation.orEmpty(),
            )
        } else {
            null
        }
        return request to error
    }

    fun values(body: String): ReplacementValues? {
        val parsed = codec.parse(body)
        val server = JsonScalars.str(parsed, HubFields.SERVER)?.takeIf { it.isNotEmpty() }
        val oldSocket = JsonScalars.str(parsed, HubFields.OLD_SOCKET)
        val oldGeneration = JsonScalars.str(parsed, HubFields.OLD_GENERATION)
        val candidateSocket = JsonScalars.str(parsed, HubFields.CANDIDATE_SOCKET)
        val candidateTuple = JsonScalars.str(parsed, HubFields.CANDIDATE_TUPLE)
        val candidateGeneration = JsonScalars.str(parsed, HubFields.CANDIDATE_GENERATION)
        val required = listOf(server, oldSocket, oldGeneration, candidateSocket, candidateTuple, candidateGeneration)
        return if (required.any { it == null }) {
            null
        } else {
            ReplacementValues(
                ReplacementStart(
                    server.orEmpty(),
                    JsonScalars.str(parsed, HubFields.LAUNCH).orEmpty(),
                    oldSocket.orEmpty(),
                    oldGeneration.orEmpty(),
                ),
                candidateSocket.orEmpty(),
                candidateTuple.orEmpty(),
                candidateGeneration.orEmpty(),
                JsonScalars.str(parsed, HubFields.OWNER_CLAIM),
            )
        }
    }

    fun exit(body: String): ParsedHolderExit {
        val parsed = codec.parse(body)
        return ParsedHolderExit(
            JsonScalars.str(parsed, HubFields.SOCKET),
            JsonScalars.str(parsed, HubFields.GENERATION),
        )
    }
}
