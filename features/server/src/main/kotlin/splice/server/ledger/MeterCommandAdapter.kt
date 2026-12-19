// Wave 6: the CLI command side of the meter signal probe, split from MeterSignals.
package splice.server.ledger

import splice.core.process.ProcessTree
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** CLI command probe for a cost meter: exit 0 within the probe timeout means the meter is active. */
internal class MeterCommandAdapter(private val configDir: Path) {
    fun active(argv: List<String>): Boolean {
        val process = ProcessBuilder(argv).directory(configDir.toFile())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().clear() }
            .start()
        return try {
            process.outputStream.close()
            process.waitFor(METER_PROBE_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) ProcessTree(process).kill()
        }
    }
}
