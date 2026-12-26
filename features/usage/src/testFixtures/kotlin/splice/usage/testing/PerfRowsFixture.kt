package splice.usage.testing

import splice.usage.sources.PerfRowsFileSource
import splice.usage.sources.PerfSessionAccountIndex
import java.nio.file.Path

/** Open synthetic generations and measure parsing without exposing cache controls on the daemon reader. */
object PerfRowsFixture {
    fun open(
        file: Path,
        archiveDir: Path? = null,
        sessionAccounts: PerfSessionAccountIndex = PerfSessionAccountIndex(),
    ): PerfRowsFileSource = PerfRowsFileSource(file, archiveDir, sessionAccounts = sessionAccounts)

    fun parsedLines(source: PerfRowsFileSource): Long = source.parsedLines
}
