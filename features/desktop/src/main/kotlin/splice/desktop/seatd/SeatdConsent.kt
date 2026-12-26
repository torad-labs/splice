package splice.desktop.seatd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.storage.io.FileStateRecords
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Path

@Serializable
public enum class SeatdChoice {
    @SerialName("opted_in")
    OPTED_IN,

    @SerialName("declined")
    DECLINED,
}

/** A download decision belongs to this installation, not to splice.toml or the Desktop mode switch. */
public class SeatdConsent(env: EnvReader) {
    public val file: Path = TopologyStatePaths(env).current().stateDir.resolve("seatd.json")
    private val record = FileStateRecords(file, SeatdDecision.serializer(), SeatdDecision(), "seatd", LogSink { })

    public fun choice(): SeatdChoice? = record.get().choice

    public fun save(choice: SeatdChoice): String? = try {
        record.update { SeatdDecision(choice) }
        null
    } catch (failure: IOException) {
        HandledFailures.record("seatd.consent.save", failure)
        "Could not save your seatd choice at $file. Make the state folder writable, then run " +
            "`splice setup --update` to record a choice if seatd is still missing."
    }
}

@Serializable
private data class SeatdDecision(val choice: SeatdChoice? = null)
