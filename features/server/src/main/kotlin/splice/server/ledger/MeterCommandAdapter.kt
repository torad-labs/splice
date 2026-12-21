// Wave 6: the CLI command side of the meter signal probe, split from MeterSignals.
package splice.server.ledger

import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStdin
import splice.storage.process.ProcessStdout
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** CLI command probe for a cost meter: exit 0 within the probe timeout means the meter is active. */
internal class MeterCommandAdapter(private val configDir: Path) {
    fun active(argv: List<String>): Boolean {
        val request = ProcessRequest(
            argv,
            TimeUnit.SECONDS.toMillis(METER_PROBE_SECONDS),
            stdout = ProcessStdout.DISCARD,
            stdin = ProcessStdin.CLOSE,
            context = ProcessContext(configDir, inherit = false),
            killProcessTree = true,
        )
        return ProcessRunner().run(request).exitOrThrow()?.code == 0
    }
}
