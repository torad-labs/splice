package splice.storage.install

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException

/** The reviewed release data, bundled unchanged from the release tool's input. */
public val seatdPipePinDocument: JsonObject? by lazy { SeatdPinResource.read() }

public val seatdPipeRepository: String by lazy {
    JsonScalars.str(seatdPipePinDocument, "repository").orEmpty()
}

public const val SEATD_PIPE_EXPLANATION: String =
    "seatd is the optional open-source runtime that powers Claude Code in Desktop gateway mode, " +
        "live model switching across providers, Gemini/Antigravity support, " +
        "and Splice session launching and inspection."

private object SeatdPinResource {
    fun read(): JsonObject? = try {
        javaClass.getResourceAsStream("/seatd.json")?.bufferedReader()?.use {
            Json.parseToJsonElement(it.readText()) as? JsonObject
        }
    } catch (failure: SerializationException) {
        HandledFailures.record("seatd_pin_resource.parse", failure)
        null
    } catch (failure: IOException) {
        HandledFailures.record("seatd_pin_resource.read", failure)
        null
    }
}
