package splice.server.ledger

import kotlinx.coroutines.runInterruptible
import splice.core.topology.ServerCostMeter
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Only affirmative signals can advance a meter. A probe never uses credentials from a request. */
internal class MeterSignals(private val configDir: Path) {
    private val http = MeterHttpProbe()
    private val command = MeterCommandAdapter(configDir)

    fun close() {
        http.close()
    }

    suspend fun running(meter: ServerCostMeter): Boolean = try {
        when {
            meter.file != null -> runInterruptible { activeFile(configDir.resolve(checkNotNull(meter.file))) }
            meter.url != null -> runInterruptible { http.active(checkNotNull(meter.url)) }
            else -> runInterruptible { command.active(checkNotNull(meter.argv)) }
        }
    } catch (failure: IOException) {
        HandledFailures.record("meter_signals.probe", failure)
        false
    }

    private fun activeFile(path: Path): Boolean = Files.isRegularFile(path) &&
        Files.newInputStream(path).use { it.readNBytes(MAX_SIGNAL_BYTES + 1) }.let {
            it.size <= MAX_SIGNAL_BYTES && it.decodeToString().trim() == "true"
        }
}

// why: a probe answers a yes/no about local or LAN state, so five seconds is ample for a healthy source, and well under
// the default sixty-second poll so a hung one cannot stack probes; the gap tolerance adds it to the poll period.
internal const val METER_PROBE_SECONDS = 5L

// why: a file signal is the word `true` with maybe a newline; reading at most 64 bytes refuses a file that holds
// anything else (a log, a binary) without ever loading it.
private const val MAX_SIGNAL_BYTES = 64
